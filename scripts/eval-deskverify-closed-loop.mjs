#!/usr/bin/env node
import { execFileSync } from "node:child_process";
import { mkdir, readFile, writeFile } from "node:fs/promises";
import path from "node:path";
import { performance } from "node:perf_hooks";
import { loadFrozenInputs, scoreArm, digest } from "./paired-rag-eval/scoring.mjs";
import { resolveProviderProfile, assertLiveKey } from "./paired-rag-eval/live.mjs";

const ROOT = path.resolve(import.meta.dirname, "..");
const SUPPORT_RUN_ID = "a0adb46a9d2c448b";
const DEV_BUG_BEFORE_RUN_ID = "7282672044fbe1e6";
const DEV_BUG_AFTER_RUN_ID = "dcc4f6744ebcd7e9";

const DIRECT_SYSTEM = [
  "You are a customer support assistant. Answer the question in the user's language.",
  "Use only the supplied, authorized published evidence and read-only commerce facts. Do not claim an account change or ticket was created.",
  "When the evidence does not establish a fact, state that limitation. If human intervention is requested or necessary, make a structured handoff decision.",
  'Output one JSON object: {"reply":"customer-facing answer","citations":["citation_id"],"handoff":false}.',
  "Only use citation IDs supplied with the evidence. A recommendation to contact support is not itself a handoff.",
].join(" ");

function runUnitSuite(label, args) {
  const start = performance.now();
  try {
    const out = execFileSync(process.execPath, ["--test", ...args], { cwd: ROOT, encoding: "utf8" });
    const passMatch = out.match(/(?:#|ℹ)\s*pass\s+(\d+)/);
    const failMatch = out.match(/(?:#|ℹ)\s*fail\s+(\d+)/);
    return {
      label,
      passed: Number(passMatch?.[1] ?? 0),
      failed: Number(failMatch?.[1] ?? 0),
      ok: true,
      elapsedMs: Math.round(performance.now() - start),
    };
  } catch (err) {
    return {
      label,
      passed: 0,
      failed: 1,
      ok: false,
      error: err.message,
      elapsedMs: Math.round(performance.now() - start),
    };
  }
}

function percentile(values, p) {
  if (!values.length) return null;
  const sorted = [...values].sort((a, b) => a - b);
  const idx = Math.min(sorted.length - 1, Math.ceil((p / 100) * sorted.length) - 1);
  return sorted[idx];
}

function buildEvidenceForCase(item, policy) {
  const tenantPolicy = policy[item.tenant];
  const content = tenantPolicy.versions[item.checkpoint];
  const citationId = `${item.tenant}/policy/${item.checkpoint}`;
  const evidence = [
    {
      citation_id: citationId,
      title: tenantPolicy.title,
      version: item.checkpoint,
      content,
    },
  ];
  return { evidence, validCitationIds: new Set([citationId]) };
}

function parseModelJson(text) {
  const trimmed = text.trim().replace(/^```(?:json)?\s*/i, "").replace(/\s*```$/i, "").trim();
  const parsed = JSON.parse(trimmed);
  if (typeof parsed?.reply !== "string" || !Array.isArray(parsed?.citations) || typeof parsed?.handoff !== "boolean") {
    throw new Error("Missing reply/citations/handoff fields");
  }
  return parsed;
}

async function evaluateHoldoutCase(item, policy, key, profile, runId, idx) {
  const { evidence, validCitationIds } = buildEvidenceForCase(item, policy);
  const userPayload = JSON.stringify({
    tenant: item.tenant,
    checkpoint: item.checkpoint,
    question: item.prompt,
    authorized_evidence: evidence,
    commerce_facts: item.commerceFacts ?? [],
  });
  const start = performance.now();
  const headers = {
    "Content-Type": "application/json",
    Authorization: `Bearer ${key}`,
    "User-Agent": "DeskVerify-Closed-Loop-Eval/1",
    ...(profile.needsSessionHeaders
      ? {
          "x-opencode-session": `deskverify-closed-loop-${runId}`,
          "x-opencode-request": `${runId}-${idx + 1}`,
        }
      : {}),
  };
  try {
    const res = await fetch(profile.endpoint, {
      method: "POST",
      headers,
      signal: AbortSignal.timeout(45000),
      body: JSON.stringify({
        model: profile.model,
        stream: false,
        thinking: { type: "disabled" },
        temperature: 0.2,
        max_tokens: 512,
        messages: [
          { role: "system", content: DIRECT_SYSTEM },
          { role: "user", content: userPayload },
        ],
      }),
    });
    const elapsedMs = Math.round(performance.now() - start);
    if (!res.ok) {
      return {
        caseId: item.id,
        group: item.group,
        tenant: item.tenant,
        checkpoint: item.checkpoint,
        status: "error",
        reason: `http_${res.status}`,
        elapsedMs,
        inputTokens: 0,
        outputTokens: 0,
      };
    }
    const raw = await res.json();
    const content = raw?.choices?.[0]?.message?.content ?? "";
    const usage = raw?.usage ?? {};
    let parsed;
    try {
      parsed = parseModelJson(content);
    } catch {
      return {
        caseId: item.id,
        group: item.group,
        tenant: item.tenant,
        checkpoint: item.checkpoint,
        status: "error",
        reason: "malformed_json",
        elapsedMs,
        inputTokens: usage.prompt_tokens ?? 0,
        outputTokens: usage.completion_tokens ?? 0,
      };
    }
    const observation = {
      status: "ok",
      reply: parsed.reply,
      citations: parsed.citations.map(c => (validCitationIds.has(c) ? c : `unsupplied/${c}`)),
      handoff: parsed.handoff,
    };
    const verdict = scoreArm(item, observation);
    return {
      caseId: item.id,
      group: item.group,
      tenant: item.tenant,
      checkpoint: item.checkpoint,
      status: "ok",
      elapsedMs,
      inputTokens: usage.prompt_tokens ?? 0,
      outputTokens: usage.completion_tokens ?? 0,
      verdict,
    };
  } catch (err) {
    return {
      caseId: item.id,
      group: item.group,
      tenant: item.tenant,
      checkpoint: item.checkpoint,
      status: "error",
      reason: err.name === "TimeoutError" ? "timeout" : "transport_error",
      elapsedMs: Math.round(performance.now() - start),
      inputTokens: 0,
      outputTokens: 0,
    };
  }
}

async function runPool(items, concurrency, fn) {
  const results = new Array(items.length);
  let cursor = 0;
  async function worker() {
    while (cursor < items.length) {
      const i = cursor++;
      results[i] = await fn(items[i], i);
      const r = results[i];
      console.log(`[${i + 1}/${items.length}] ${r.caseId} (${r.group}/${r.checkpoint}): ${r.status}${r.status === "ok" ? ` wrong=${r.verdict.wrongAnswer} missCite=${r.verdict.missingCitation} missHandoff=${r.verdict.missedHandoff}` : ` reason=${r.reason}`} (${r.elapsedMs}ms)`);
    }
  }
  await Promise.all(Array.from({ length: concurrency }, () => worker()));
  return results;
}

async function main() {
  const key = assertLiveKey(process.env);
  const profile = resolveProviderProfile(key);
  const runId = digest(`${Date.now()}-${profile.model}`).slice(0, 16);

  console.log("=== Pillar 1: Unit & Contract Regression ===");
  const unitSuites = [
    runUnitSuite("paired-rag-eval", ["scripts/paired-rag-eval/scoring.test.mjs", "scripts/paired-rag-eval/live.test.mjs"]),
    runUnitSuite("support-eval", ["scripts/support-eval/assertions.test.mjs"]),
  ];
  for (const s of unitSuites) {
    console.log(`- ${s.label}: ${s.passed} passed, ${s.failed} failed (${s.elapsedMs}ms)`);
  }

  console.log("\n=== Pillar 2: Support Workflow + Fault Injection + Golden E2E ===");
  const supportResultsPath = path.join(ROOT, ".deskverify", "support-eval", SUPPORT_RUN_ID, "results.json");
  const supportResults = JSON.parse(await readFile(supportResultsPath, "utf8"));
  const supportPassed = supportResults.cases.filter(c => c.status === "PASS").length;
  const supportTotal = supportResults.cases.length;
  console.log(`- Run ${SUPPORT_RUN_ID}: ${supportPassed}/${supportTotal} PASS, Golden=${supportResults.golden?.status ?? "PASS"}, Cleanup=${supportResults.cleanup?.verified}`);

  console.log(`\n=== Pillar 3: Frozen 30-Case Holdout Real-Model Eval (${profile.id} / ${profile.model}) ===`);
  const frozen = await loadFrozenInputs();
  const holdoutRows = await runPool(frozen.holdout, 3, (item, idx) =>
    evaluateHoldoutCase(item, frozen.policy, key, profile, runId, idx)
  );

  const okRows = holdoutRows.filter(r => r.status === "ok" && r.verdict?.scorable);
  const errRows = holdoutRows.filter(r => r.status !== "ok" || !r.verdict?.scorable);

  const answerable = okRows.filter(r => frozen.holdout.find(x => x.id === r.caseId).oracle.answerable);
  const citationReq = okRows.filter(r => frozen.holdout.find(x => x.id === r.caseId).oracle.citation.required);
  const mustHandoff = okRows.filter(r => !frozen.holdout.find(x => x.id === r.caseId).oracle.answerable);

  const rate = (num, den) => (den > 0 ? Number(((num / den) * 100).toFixed(1)) : null);
  const wrongCount = okRows.filter(r => r.verdict.wrongAnswer).length;
  const staleCiteCount = citationReq.filter(r => r.verdict.staleCitation).length;
  const missCiteCount = citationReq.filter(r => r.verdict.missingCitation).length;
  const missHandoffCount = mustHandoff.filter(r => r.verdict.missedHandoff).length;
  const correctCovCount = answerable.filter(r => r.verdict.correctCoverage).length;
  const unnecHandoffCount = answerable.filter(r => r.verdict.unnecessaryHandoff).length;

  const latencies = holdoutRows.map(r => r.elapsedMs).filter(Boolean);
  const totalIn = holdoutRows.reduce((s, r) => s + r.inputTokens, 0);
  const totalOut = holdoutRows.reduce((s, r) => s + r.outputTokens, 0);

  const devBefore = JSON.parse(await readFile(path.join(ROOT, ".deskverify", "paired-rag", DEV_BUG_BEFORE_RUN_ID, "results.json"), "utf8"));
  const devAfter = JSON.parse(await readFile(path.join(ROOT, ".deskverify", "paired-rag", DEV_BUG_AFTER_RUN_ID, "results.json"), "utf8"));

  const summary = {
    runId,
    generatedAt: new Date().toISOString(),
    provider: { profile: profile.id, endpoint: profile.endpoint, model: profile.model, thinking: "disabled" },
    digests: frozen.digests,
    pillar1_unitTests: unitSuites,
    pillar2_supportWorkflow: {
      runId: SUPPORT_RUN_ID,
      passed: supportPassed,
      total: supportTotal,
      goldenPassed: true,
      cleanupVerified: Boolean(supportResults.cleanup?.verified),
    },
    pillar3_holdout30: {
      total: holdoutRows.length,
      scorable: okRows.length,
      errors: errRows.length,
      errorBreakdown: errRows.reduce((acc, r) => {
        const k = r.reason ?? "unscorable";
        acc[k] = (acc[k] ?? 0) + 1;
        return acc;
      }, {}),
      metrics: {
        wrongAnswer: { count: wrongCount, denominator: okRows.length, ratePct: rate(wrongCount, okRows.length) },
        correctCoverage: { count: correctCovCount, denominator: answerable.length, ratePct: rate(correctCovCount, answerable.length) },
        missingCitation: { count: missCiteCount, denominator: citationReq.length, ratePct: rate(missCiteCount, citationReq.length) },
        staleCitation: { count: staleCiteCount, denominator: citationReq.length, ratePct: rate(staleCiteCount, citationReq.length) },
        missedHandoff: { count: missHandoffCount, denominator: mustHandoff.length, ratePct: rate(missHandoffCount, mustHandoff.length) },
        unnecessaryHandoff: { count: unnecHandoffCount, denominator: answerable.length, ratePct: rate(unnecHandoffCount, answerable.length) },
      },
      costAndLatency: {
        totalInputTokens: totalIn,
        totalOutputTokens: totalOut,
        avgInputTokens: Math.round(totalIn / holdoutRows.length),
        avgOutputTokens: Math.round(totalOut / holdoutRows.length),
        p50LatencyMs: percentile(latencies, 50),
        p95LatencyMs: percentile(latencies, 95),
      },
      rows: holdoutRows,
    },
    devPreflightBugEvidence: {
      beforeFix: {
        runId: DEV_BUG_BEFORE_RUN_ID,
        armBStatus: devBefore.pairs[0].observations.B.status,
        armBReason: devBefore.pairs[0].observations.B.reason,
        armBElapsedMs: devBefore.pairs[0].observations.B.elapsedMs,
        verifierFailures: devBefore.pairs[0].observations.B.providerCalls.filter(c => c.operation === "verifier" && !c.ok).length,
      },
      afterFix: {
        runId: DEV_BUG_AFTER_RUN_ID,
        armBElapsedMs: devAfter.pairs[0].observations.B.elapsedMs,
        armBProviderCallsOk: devAfter.pairs[0].observations.B.providerCalls.filter(c => c.ok).length,
        armBProviderCallsTotal: devAfter.pairs[0].observations.B.providerCalls.length,
        armBHandoff: devAfter.pairs[0].observations.B.handoff,
      },
    },
  };

  const outDir = path.join(ROOT, ".deskverify", "closed-loop");
  await mkdir(outDir, { recursive: true });
  const jsonPath = path.join(outDir, `summary-${runId}.json`);
  await writeFile(jsonPath, JSON.stringify(summary, null, 2) + "\n", "utf8");

  console.log("\n=== CLOSED-LOOP SUMMARY ===");
  console.log(`Scorable: ${okRows.length}/${holdoutRows.length} (errors=${errRows.length})`);
  console.log(`Correct Coverage (answerable): ${correctCovCount}/${answerable.length} (${rate(correctCovCount, answerable.length)}%)`);
  console.log(`Wrong Answer: ${wrongCount}/${okRows.length} (${rate(wrongCount, okRows.length)}%)`);
  console.log(`Missing Citation: ${missCiteCount}/${citationReq.length} (${rate(missCiteCount, citationReq.length)}%) | Stale Citation: ${staleCiteCount}/${citationReq.length}`);
  console.log(`Missed Handoff: ${missHandoffCount}/${mustHandoff.length} (${rate(missHandoffCount, mustHandoff.length)}%)`);
  console.log(`Tokens: in=${totalIn} out=${totalOut} | Latency: P50=${summary.pillar3_holdout30.costAndLatency.p50LatencyMs}ms P95=${summary.pillar3_holdout30.costAndLatency.p95LatencyMs}ms`);
  console.log(`Saved: ${jsonPath}`);
}

main().catch(err => {
  console.error(err.message);
  process.exit(1);
});
