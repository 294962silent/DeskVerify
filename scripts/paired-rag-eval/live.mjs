import { createServer } from "node:http";
import { spawn } from "node:child_process";
import { createInterface } from "node:readline";
import { randomUUID, randomBytes, timingSafeEqual } from "node:crypto";
import { writeFile, readFile, realpath, stat } from "node:fs/promises";
import path from "node:path";
import { version as nodeVersion } from "node:process";
import { performance } from "node:perf_hooks";
import { digest, projectPrompt, publicArmInput } from "./scoring.mjs";

export const providerEndpoint = "https://api.deepseek.com/chat/completions";
export const providerModel = "deepseek-flash";
export const opencodeEndpoint = "https://opencode.ai/zen/go/v1/chat/completions";
export const opencodeModel = "deepseek-v4.1-flash";
const maxCalls = 155;
const maxPairCalls = 8;
const maxTokensEach = 1024;
const maxOutputTokens = 75_000;
const budgetMs = 16 * 60_000;
const retrievalTopK = 4;
const questionMarker = "[\u7528\u6237\u95ee\u9898]";
const intentMarker = "\u4f60\u662f\u5ba2\u670d\u610f\u56fe\u5206\u6790\u4e13\u5bb6";
const verifierMarker = "\u4f60\u662f\u5ba2\u670d\u56de\u7b54\u8d28\u91cf\u6821\u9a8c\u5668";
const documentShape = /^doc-[a-f0-9-]{36}$/;
const ticketShape = /^ticket-[a-f0-9-]{36}$/;
const maxDevAgeMs = 24 * 60 * 60 * 1000;
const directSystem = [
  "You are a customer support assistant. Answer the question in the user's language.",
  "Use only the supplied, authorized published evidence and read-only commerce facts. Do not claim an account change or ticket was created.",
  "When the evidence does not establish a fact, state that limitation. If human intervention is requested or necessary, make a structured handoff decision.",
  'Output one JSON object: {"reply":"customer-facing answer","citations":["citation_id"],"handoff":false}.',
  "Only use citation IDs supplied with the evidence. A recommendation to contact support is not itself a handoff.",
].join(" ");
export function resolveProviderProfile(key) {
  if (/^oc_sk_[A-Za-z0-9_-]{16,120}$/.test(key ?? "")) {
    return { id: "opencode-go", endpoint: opencodeEndpoint, model: opencodeModel, needsSessionHeaders: true };
  }
  return { id: "native-deepseek", endpoint: providerEndpoint, model: providerModel, needsSessionHeaders: false };
}
function contractDigest(profile) {
  return digest(JSON.stringify({
    endpoint: profile.endpoint, model: profile.model, directSystem, maxCalls, maxPairCalls,
    maxTokensEach, maxOutputTokens, budgetMs, retrievalTopK, thinking: "disabled",
  }));
}
const runContractSha256 = contractDigest(resolveProviderProfile(""));

class SafeError extends Error {
  constructor(safeMessage, reason = "app_transport") {
    super(safeMessage);
    this.safeMessage = safeMessage;
    this.reason = reason;
  }
}

export function planExecution(cases) {
  return cases.map((row, index) => ({ case: row, index, order: index % 2 ? ["B", "A"] : ["A", "B"] }))
    .sort((left, right) => left.case.checkpoint.localeCompare(right.case.checkpoint) || left.index - right.index);
}

export function assertLiveKey(env) {
  for (const name of ["DEEPSEEK_BASE_URL", "DEEPSEEK_MODEL"]) {
    if (env[name]?.trim()) throw new SafeError(`Remove ${name}; external provider overrides are disallowed.`);
  }
  const key = env.DEEPSEEK_API_KEY?.trim() ?? "";
  if (!/^(?:sk-|oc_sk_)[A-Za-z0-9_-]{16,120}$/.test(key)) {
    throw new SafeError("A native DeepSeek (sk-...) or OpenCode Go (oc_sk_...) DEEPSEEK_API_KEY in the process environment is required; no other key source is used.");
  }
  return key;
}

export function sanitizeProviderRequest(raw, question, profile = resolveProviderProfile("")) {
  const acceptedModels = new Set([providerModel, profile.model]);
  if (!raw || !acceptedModels.has(raw.model)) throw new SafeError("Request model differed from the frozen model.", "provider_model_mismatch");
  if (raw.tools?.length || raw.tool_choice || raw.functions || raw.stream === true) {
    throw new SafeError("Streaming or provider tools are not permitted.");
  }
  if (!Array.isArray(raw.messages) || raw.messages.length < 1 || raw.messages.length > 3 ||
      raw.messages.some(m => !["system", "user"].includes(m.role) || typeof m.content !== "string" || m.content.length > 20000) ||
      !question || !raw.messages.some(m => m.role === "user" && m.content.includes(question)) ||
      /\bBearer\s+\S|eyJ[\w-]+\.[\w-]+\.[\w-]+|(?:oc_sk_|sk-)[\w-]{16,}/i.test(raw.messages.map(m => m.content).join("\n"))) {
    throw new SafeError("Provider input failed the frozen synthetic question scope.");
  }
  if (!Number.isInteger(raw.max_tokens) || raw.max_tokens < 1 || raw.max_tokens > maxTokensEach ||
      typeof raw.temperature !== "number" || !Number.isFinite(raw.temperature) || raw.temperature < 0 || raw.temperature > 0.2) {
    throw new SafeError("Provider request exceeded the frozen decoding budget.", "provider_call_cap");
  }
  return {
    model: profile.model, stream: false, thinking: { type: "disabled" },
    temperature: raw.temperature, max_tokens: raw.max_tokens,
    messages: raw.messages.map(({ role, content }) => ({ role, content })),
  };
}

export function inspectProviderResult(result, profile = resolveProviderProfile("")) {
  if (result?.model !== profile.model) throw new SafeError("Provider returned a different model identity.", "provider_model_mismatch");
  const tokens = result.usage;
  if (!Number.isSafeInteger(tokens?.prompt_tokens) || tokens.prompt_tokens < 1 ||
      !Number.isSafeInteger(tokens?.completion_tokens) || tokens.completion_tokens < 0) {
    throw new SafeError("Provider did not supply attributable token usage.", "provider_usage_missing");
  }
  const text = result.choices?.[0]?.message?.content;
  if (typeof text !== "string" || !text.trim()) throw new SafeError("Provider did not return a customer answer.", "malformed_answer");
  return { model: result.model, inputTokens: tokens.prompt_tokens, outputTokens: tokens.completion_tokens, text };
}

export function validateDevEvidence(report, input, now = Date.now(), profile = resolveProviderProfile("")) {
  const age = now - Date.parse(report?.generatedAt ?? "");
  const pair = report?.pairs?.[0];
  const expectedContract = contractDigest(profile);
  const validArm = arm => pair?.observations?.[arm]?.status === "ok" &&
    pair.observations[arm].providerCalls?.some(call => call.ok && call.model === profile.model &&
      Number.isInteger(call.inputTokens) && call.inputTokens > 0 && Number.isInteger(call.outputTokens) && call.outputTokens >= 0);
  if (report?.mode !== "real-model-development-preflight" || report.stage !== "development" ||
      report.suiteId !== input.suiteId || report.digests?.cases !== input.digests.cases || report.digests?.holdout !== input.digests.holdout ||
      report.runContractSha256 !== expectedContract || report.provider?.endpoint !== profile.endpoint ||
      report.provider?.model !== profile.model || !report.providerEvidence || report.setupBlocker ||
      !report.cleanup?.verified || !report.originalResources?.unchanged ||
      !Number.isFinite(age) || age < 0 || age > maxDevAgeMs || report.pairs?.length !== 1 ||
      pair.caseId !== "DEV-07" || pair.status !== "SCORED" || !["A", "B"].every(validArm) ||
      !/^[a-f0-9]{64}$/.test(report.sourceFingerprint ?? "") ||
      !/^sha256:[a-f0-9]{64}$/.test(report.imageIds?.backend ?? "")) {
    throw new SafeError("Holdout requires a recent clean, successful real-model paired --dev-preflight with the same inputs and model.");
  }
  return { runId: report.runId, sourceFingerprint: report.sourceFingerprint, sourceCommit: report.sourceCommit, imageIds: report.imageIds };
}

async function readDevEvidence(checkout, reference, input, profile) {
  if (!/^[a-f0-9]{16}$/.test(reference ?? "")) throw new SafeError("Use --live --preflight <16-hex real-model development run ID>.");
  const filename = path.join(checkout, ".deskverify", "paired-rag", reference, "results.json");
  try {
    if ((await realpath(filename)).toLowerCase() !== filename.toLowerCase() ||
        (await stat(filename)).size > 2_000_000) throw new Error("report path");
    const report = JSON.parse(await readFile(filename, "utf8"));
    if (report.runId !== reference) throw new Error("run mismatch");
    return validateDevEvidence(report, input, Date.now(), profile);
  } catch (error) {
    if (error instanceof SafeError) throw error;
    throw new SafeError("The requested recent paired-development report could not be verified.");
  }
}

function operationOf(payload) {
  const user = payload.messages.find(msg => msg.role === "user")?.content ?? "";
  if (user.includes(intentMarker)) return "intent";
  if (user.includes(verifierMarker)) return "verifier";
  if (user.includes(questionMarker)) return "answer";
  return "auxiliary";
}

async function readSmallPayload(stream, max = 65000) {
  const chunks = [];
  let total = 0;
  for await (const chunk of stream) {
    total += chunk.length ?? chunk.byteLength;
    if (total > max) throw new SafeError("Local relay request exceeded its bounded body size.");
    chunks.push(Buffer.from(chunk));
  }
  return JSON.parse(Buffer.concat(chunks).toString("utf8"));
}

async function makeRelay(key, { allowRemote, request, profile = resolveProviderProfile(key), runId = randomUUID() } = {}) {
  const capability = randomBytes(32).toString("hex");
  const spent = { calls: 0, inputTokens: 0, outputTokens: 0 };
  let state = null;
  let requestInFlight = false;
  const launched = performance.now();
  async function upstream(raw, operation) {
    if (!state || requestInFlight) throw new SafeError("No exclusive active evaluation arm.");
    const payload = sanitizeProviderRequest(raw, state.question, profile);
    if (!allowRemote && !request) throw new SafeError("External provider forwarding is disabled.", "provider_transport");
    if (spent.calls >= maxCalls || state.calls.length >= maxPairCalls || spent.outputTokens + payload.max_tokens > maxOutputTokens ||
        performance.now() - launched > budgetMs) {
      throw new SafeError("Evaluation reached its frozen request, token or time budget.", "provider_call_cap");
    }
    requestInFlight = true;
    spent.calls++;
    const call = { operation, model: profile.model, ok: false, inputTokens: null, outputTokens: null,
      temperature: payload.temperature, maxTokens: payload.max_tokens };
    state.calls.push(call);
    try {
      const headers = {
        "Content-Type": "application/json",
        Authorization: `Bearer ${key}`,
        "User-Agent": "DeskVerify-Paired-RAG-Local-Evaluation/1",
        ...(profile.needsSessionHeaders ? {
          "x-opencode-session": `deskverify-paired-rag-${runId}`,
          "x-opencode-request": `${runId}-${spent.calls}`,
        } : {}),
      };
      const response = await (request ?? fetch)(allowRemote ? profile.endpoint : "http://127.0.0.1/fixture", {
        method: "POST", redirect: "error", signal: AbortSignal.timeout(45000),
        headers,
        body: JSON.stringify(payload),
      });
      if (!response.ok) {
        call.httpStatus = response.status;
        await response.body?.cancel();
        throw new SafeError(`Provider (${profile.id}) returned HTTP ${response.status}.`, "provider_transport");
      }
      const rawResult = await readSmallPayload(response.body, 100000);
      const summary = inspectProviderResult(rawResult, profile);
      call.ok = true;
      call.inputTokens = summary.inputTokens;
      call.outputTokens = summary.outputTokens;
      spent.inputTokens += summary.inputTokens;
      spent.outputTokens += summary.outputTokens;
      return { rawResult, summary };
    } catch (error) {
      call.failure = error instanceof SafeError ? error.reason : "provider_transport";
      throw error instanceof SafeError ? error : new SafeError("Official DeepSeek request failed; response and headers withheld.", "provider_transport");
    } finally { requestInFlight = false; }
  }
  const server = createServer(async (incoming, outgoing) => {
    const received = incoming.headers["x-paired-relay"];
    if (incoming.method !== "POST" || !["/probe", "/chat/completions"].includes(incoming.url) ||
        typeof received !== "string" || received.length !== capability.length ||
        !timingSafeEqual(Buffer.from(received), Buffer.from(capability))) {
      outgoing.writeHead(404).end();
      return;
    }
    if (incoming.url === "/probe") { outgoing.writeHead(204).end(); return; }
    try {
      if (state?.arm !== "B") throw new SafeError("Relay can only forward for the active DeskVerify arm.");
      const raw = await readSmallPayload(incoming, 128000);
      const result = await upstream(raw, operationOf(raw));
      outgoing.writeHead(200, { "Content-Type": "application/json" }).end(JSON.stringify(result.rawResult));
    } catch (error) {
      if (state?.arm === "B") {
        state.rejectedReason ??= error instanceof SafeError ? error.reason : "provider_transport";
        console.log(`[relay-reject] ${state.rejectedReason}: ${error?.message ?? error}`);
      }
      outgoing.writeHead(502, { "Content-Type": "application/json" }).end('{"error":{"message":"Paired evaluation relay refused request"}}');
    }
  });
  server.requestTimeout = 60000;
  server.headersTimeout = 5000;
  await new Promise((resolve, reject) => {
    server.once("error", reject);
    server.listen(0, "127.0.0.1", resolve);
  });
  return { port: server.address().port, capability, spent,
    activate(arm, question) { if (state) throw new SafeError("Evaluation arms must run serially."); return state = { arm, question, calls: [] }; },
    clear() { state = null; },
    requestDirect: raw => upstream(raw, "answer"),
    async close() { server.closeAllConnections(); await new Promise(resolve => server.close(resolve)); },
  };
}

function isolateEnv() {
  return Object.fromEntries(Object.entries(process.env).filter(([name]) =>
    !/^(?:(?:.*_)?API_KEY|.*_(?:SECRET|TOKEN)|COMPOSE_|DOCKER_|DEEPSEEK_|OPENAI_|ANTHROPIC_|LLM_|SPRING_|ECHOMIND_|MYSQL_|REDIS_|RAG_|NODE_OPTIONS$)/i.test(name)));
}

function startStack(checkout, output, relay) {
  const ps = process.env.DESKVERIFY_EVAL_PWSH || "pwsh.exe";
  const file = path.join(checkout, "scripts", "paired-rag-eval", "stack.ps1");
  const child = spawn(ps, ["-NoProfile", "-File", file, "-RunId", output.runId, "-RelayPort", String(relay.port)],
    { cwd: checkout, env: isolateEnv(), windowsHide: true, stdio: ["pipe", "pipe", "pipe"] });
  const lines = createInterface({ input: child.stdout, crlfDelay: Infinity });
  child.stderr.resume();
  child.stdin.on("error", () => {});
  let exit;
  const ended = new Promise(resolve => child.on("close", code => { exit = code; resolve(code); }));
  let clean;
  let readyStage;
  const ready = new Promise((resolve, reject) => {
    child.on("error", () => reject(new SafeError("PowerShell 7 could not start the isolated stack helper.")));
    child.on("close", () => reject(new SafeError(`Isolated stack stopped before readiness (${readyStage ?? "startup"}).`)));
    lines.on("line", line => {
      let data;
      try { data = JSON.parse(line); } catch { return; }
      if (data.event === "stage" && /^[a-z_]+$/.test(data.stage) && /^[a-f0-9]{16}$/.test(data.stackId)) {
        readyStage = data.stage;
        console.log(`Isolated stack ${data.stackId}: ${readyStage}`);
      } else if (data.event === "ready") {
        resolve(data);
      } else if (data.event === "error" && /^[a-z_]+$/.test(data.stage)) {
        reject(new SafeError(`Isolated stack prerequisite failed at ${data.stage} (line ${Number(data.line)}); no upstream request made by setup.`));
      } else if (data.event === "cleanup") {
        clean = { verified: data.verified === true,
          retainedVolumes: (data.retainedVolumes ?? []).filter(name => /^deskverify-eval-[a-f0-9]{16}_(?:mysql|redis|backend)-data$/.test(name)) };
      }
    });
  });
  child.stdin.write(`${relay.capability}\n`);
  return {
    ready,
    async stop() {
      if (exit === undefined) child.stdin.end("stop\n");
      await ended;
      return clean ?? { verified: false, retainedVolumes: [] };
    },
  };
}

const knownEndpoint = /^\/(?:actuator\/health|chat|trace\/tool\/[a-f0-9]{8}|api\/v1\/(?:knowledge-documents(?:\/doc-[a-f0-9-]{36}\/(?:publish|versions))?|knowledge\/search|commerce\/customers\/customer-001|tickets\/ticket-[a-f0-9-]{36}))$/;
function assertOrigin(origin) {
  if (!/^http:\/\/127\.0\.0\.1:[1-9][0-9]{3,4}$/.test(origin) || Number(new URL(origin).port) < 1024) {
    throw new SafeError("Stack response did not supply a literal loopback origin.");
  }
  return origin;
}

async function readFixtureIdentity(checkout, metadata) {
  if (!/^[a-f0-9]{16}$/.test(metadata.stackId) || metadata.project !== `deskverify-eval-${metadata.stackId}`) {
    throw new SafeError("Isolated stack ownership is not attributable.");
  }
  const privateDirectory = path.join(checkout, ".deskverify", "support-eval", metadata.stackId, "private");
  const expected = path.join(privateDirectory, "fixture-manifest.json");
  if (path.resolve(metadata.manifestPath) !== expected || (await realpath(expected)).toLowerCase() !== expected.toLowerCase()) {
    throw new SafeError("Stack returned an invalid run-private local credential path.");
  }
  const manifest = JSON.parse(await readFile(expected, "utf8"));
  if (manifest.runId !== metadata.stackId || manifest.project !== metadata.project || manifest.origins.backend !== metadata.origins.backend) {
    throw new SafeError("Stack and fixture ownership did not match.");
  }
  const credentials = {};
  for (const alias of ["acmeAdmin", "acmeCustomer", "globexAdmin", "globexCustomer"]) {
    const filename = path.join(privateDirectory, "identities", `${alias}.jwt`);
    if (!manifest.credentialFiles[alias] || path.resolve(manifest.credentialFiles[alias]) !== filename ||
        (await realpath(filename)).toLowerCase() !== filename.toLowerCase()) throw new SafeError("Expected run-private synthetic identity missing.");
    const value = (await readFile(filename, "utf8")).trim();
    if (!/^eyJ[\w-]+\.[\w-]+\.[\w-]+$/.test(value)) throw new SafeError("Synthetic identity token is malformed.");
    credentials[alias] = value;
  }
  return { credentials, manifest, origin: assertOrigin(metadata.origins.backend) };
}

function appClient({ credentials, origin }) {
  return async (alias, route, body, { timeout = 60_000 } = {}) => {
    if (!knownEndpoint.test(route) || !credentials[alias]) throw new SafeError("Local API request escaped the fixture route or principal scope.");
    const response = await fetch(`${origin}${route}`, { redirect: "error", signal: AbortSignal.timeout(timeout),
      method: body ? "POST" : "GET", headers: { Authorization: `Bearer ${credentials[alias]}`,
        ...(body && { "Content-Type": "application/json" }) }, ...(body && { body: JSON.stringify(body) }) });
    let value;
    try { value = await readSmallPayload(response.body, 150000); } catch { value = null; }
    return { status: response.status, body: value };
  };
}

async function versionsAt(api, tenant, id, checkpoint) {
  const versions = await api(`${tenant}Admin`, `/api/v1/knowledge-documents/${id}/versions`);
  const published = Number(checkpoint.at(-1));
  if (versions.status !== 200 || !Array.isArray(versions.body) || versions.body.length !== 2 ||
      versions.body.filter(row => row.status === "PUBLISHED" && row.version_number === published).length !== 1 ||
      versions.body.filter(row => row.status === "PUBLISHED").length !== 1 ||
      (published === 1 && !versions.body.some(row => row.status === "DRAFT" && row.version_number === 2))) {
    throw new SafeError("Independent application read did not establish the expected publication checkpoint.", "fixture_snapshot_mismatch");
  }
  return versions.body.map(version => ({ version: version.version_number, status: version.status, checksum: version.source_checksum }));
}

async function publish(api, tenant, documentId, version) {
  const r = await api(`${tenant}Admin`, `/api/v1/knowledge-documents/${documentId}/publish`, { version_number: version });
  if (r.status !== 200 || r.body?.status !== "PUBLISHED" || r.body.version_number !== version) {
    throw new SafeError("The synthetic policy could not be published.");
  }
}

async function seedPolicy(api, policy) {
  const ids = {};
  for (const tenant of ["acme", "globex"]) {
    const frozen = policy[tenant];
    const r = await api(`${tenant}Admin`, "/api/v1/knowledge-documents", { title: frozen.title, content: frozen.versions.v1, visibility: "TENANT" });
    const id = r.body?.document_id;
    if (r.status !== 201 || !documentShape.test(id ?? "") || r.body?.version?.status !== "DRAFT") {
      throw new SafeError("Run-owned policy fixture draft was not created.");
    }
    ids[tenant] = id;
    await publish(api, tenant, id, 1);
    const v2 = await api(`${tenant}Admin`, `/api/v1/knowledge-documents/${id}/versions`, { content: frozen.versions.v2, visibility: "TENANT" });
    if (v2.status !== 201 || v2.body?.version_number !== 2 || v2.body?.status !== "DRAFT" || !(v2.body?.chunk_count > 0)) {
      throw new SafeError("Could not independently establish the unpublished second revision.");
    }
  }
  return ids;
}

function citationKey(citation, fixture, ids) {
  const { document_id: id, version_number: number } = citation;
  if (!documentShape.test(id ?? "") || ![1, 2].includes(number)) throw new SafeError("Unattributable citation identity.", "malformed_answer");
  if (id === ids.acme) return `acme/policy/v${number}`;
  if (id === ids.globex) return `globex/policy/v${number}`;
  const alternatives = fixture.documents;
  if (id === alternatives.distractor.documentId) return `acme/distractor/v${number}`;
  if (id === alternatives.globexControl.documentId) return `globex/control/v${number}`;
  if (id === alternatives.policy.documentId) return `acme/bootstrap-draft/v${number}`;
  return `unknown/${id}/v${number}`;
}

async function runA(item, api, fixture, ids, relay) {
  const baseline = await api(`${item.tenant}Customer`, "/api/v1/knowledge/search", { query: item.prompt, top_k: retrievalTopK });
  if (baseline.status !== 200 || !Array.isArray(baseline.body?.hits) || !Array.isArray(baseline.body?.citations) ||
      !Array.isArray(baseline.body?.degraded_modes) || baseline.body.degraded_modes.length) {
    throw new SafeError("Authenticated A retrieval failed or degraded.", "retrieval_unavailable");
  }
  const hits = new Map(baseline.body.hits.map(hit => [hit.chunk_id, hit]));
  const citations = new Map();
  const evidence = baseline.body.citations.map(citation => {
    const key = citationKey(citation, fixture, ids);
    const hit = hits.get(citation.chunk_id);
    const policy = key === `${item.tenant}/policy/${item.checkpoint}`;
    const allowedControl = item.tenant === "acme" ? key === "acme/distractor/v1" : key === "globex/control/v1";
    if ((!policy && !allowedControl) || !hit || hit.document_id !== citation.document_id ||
        hit.version_number !== citation.version_number || citations.has(citation.citation_id) || typeof hit.content !== "string") {
      throw new SafeError("Unexpected non-fixture or unauthorized content before external transmission.", "fixture_snapshot_mismatch");
    }
    citations.set(citation.citation_id, key);
    return { citationId: citation.citation_id, content: hit.content, tenant: item.tenant, published: true, checkpoint: item.checkpoint };
  });
  let facts;
  if (item.commerce) {
    const commerce = await api(`${item.tenant}Customer`, "/api/v1/commerce/customers/customer-001");
    const expected = fixture.commerce[item.tenant];
    if (commerce.status !== 200 || commerce.body?.account?.customer_id !== "customer-001" ||
        commerce.body.account.external_ref !== expected.marker ||
        commerce.body?.current_subscription?.subscription_id !== expected.subscription.id ||
        commerce.body?.current_plan?.display_name !== expected.subscription.planName || commerce.body.orders?.length !== expected.orders.length ||
        !expected.orders.every(order => commerce.body.orders.some(o => o.order_id === order.id && o.status === order.status))) {
      throw new SafeError("Auth-scoped commerce facts differed from synthetic fixture.", "fixture_snapshot_mismatch");
    }
    facts = commerce.body;
  }
  const projected = projectPrompt(item, evidence, facts);
  const generated = await relay.requestDirect({ model: providerModel, temperature: 0.2, max_tokens: 1024,
    messages: [{ role: "system", content: directSystem }, { role: "user", content: JSON.stringify(projected) }] });
  let answer;
  try { answer = JSON.parse(generated.summary.text.trim().replace(/^```(?:json)?\s*|\s*```$/gi, "")); }
  catch { throw new SafeError("The direct answer did not use the required structured format.", "malformed_answer"); }
  if (typeof answer?.reply !== "string" || !Array.isArray(answer.citations) ||
      !answer.citations.every(id => typeof id === "string" && /^[A-Za-z0-9_-]{1,80}$/.test(id)) || typeof answer.handoff !== "boolean") {
    throw new SafeError("The direct answer did not expose both citation and handoff fields.", "malformed_answer");
  }
  return { status: "ok", reply: answer.reply, citations: answer.citations.map(id => citations.get(id) ?? `unsupplied/${id}`),
    handoff: answer.handoff, retrieval: { candidateIds: [...citations.values()],
      actualCandidateIds: baseline.body.citations.map(c => `${c.document_id}/v${c.version_number}/${c.chunk_id}`),
      degradedModes: baseline.body.degraded_modes, topK: retrievalTopK } };
}

async function runB(item, api, fixture, ids) {
  const alias = `${item.tenant}Customer`;
  const conversationId = randomUUID();
  const r = await api(alias, "/chat", { message: item.prompt, conv_id: conversationId, customer_id: "customer-001" }, { timeout: 90000 });
  if (r.status !== 200 || r.body?.conv_id !== conversationId || !/^[a-f0-9]{8}$/.test(r.body?.request_id ?? "") ||
      typeof r.body?.response !== "string" || !Array.isArray(r.body?.citations) || typeof r.body?.escalated !== "boolean") {
    throw new SafeError("Normal DeskVerify customer chat response not attributable.", "app_transport");
  }
  const response = r.body;
  const read = await api(alias, `/trace/tool/${response.request_id}`);
  const trace = read.body?.trace;
  const actor = fixture.identities[alias];
  if (read.status !== 200 || trace?.request_id !== response.request_id || trace.conversation_id !== conversationId ||
      trace.user_id !== `tenant:${actor.tenantId}/user:${actor.userId}`) {
    throw new SafeError("Normal DeskVerify trace missing for the exact actor/request.", "app_trace_unavailable");
  }
  let ticket;
  if (response.handoff_ticket_id) {
    if (!ticketShape.test(response.handoff_ticket_id)) throw new SafeError("Returned ticket ID is not attributable.", "ticket_read_unavailable");
    const verified = await api(alias, `/api/v1/tickets/${response.handoff_ticket_id}`);
    if (verified.status !== 200 || verified.body?.ticket_id !== response.handoff_ticket_id ||
        verified.body?.customer_id !== "customer-001" || verified.body?.conversation_id !== conversationId) {
      throw new SafeError("Structured ticket creation did not match scoped persisted ticket.", "ticket_read_unavailable");
    }
    ticket = response.handoff_ticket_id;
  }
  const citations = response.citations.map(citation => citationKey(citation, fixture, ids));
  return { status: "ok", reply: response.response, handoff: response.escalated || Boolean(ticket), citations,
    ticketId: ticket, ticketConfirmed: !!ticket, requestId: response.request_id,
    appEvidence: trace.tool_calls?.map(call => `${call.tool_name}:${call.success === true}`) ?? [],
    retrieval: { candidateIds: citations,
      actualCandidateIds: response.citations.map(c => `${c.document_id}/v${c.version_number}/${c.chunk_id}`),
      degradedModes: response.retrieval_degraded_modes ?? [], topK: retrievalTopK } };
}

const noKeyTransport = async (_url, options) => {
  const payload = JSON.parse(options.body);
  const user = payload.messages.find(message => message.role === "user").content;
  let content;
  if (user.includes(intentMarker)) {
    content = JSON.stringify({ intent: "request", confidence: 0.92, reasoning: "Synthetic transport check" });
  } else if (user.includes(verifierMarker)) {
    content = JSON.stringify({ pass: true, grounded: false, need_escalation: false, reason: "Synthetic transport check" });
  } else if (user.includes(questionMarker)) {
    content = "Synthetic local transport response; no provider was reached.";
  } else {
    let input;
    try { input = JSON.parse(user); } catch {}
    content = input?.question ? JSON.stringify({ reply: "I cannot confirm the answer.", citations: [], handoff: false }) : "{}";
  }
  return new Response(JSON.stringify({ id: "paired-fixture-only", object: "chat.completion", created: 0, model: providerModel,
    choices: [{ index: 0, message: { role: "assistant", content }, finish_reason: "stop" }],
    usage: { prompt_tokens: 1, completion_tokens: 1, total_tokens: 2 } }), { status: 200 });
};

async function runArm(arm, task, api, fixture, ids, relay) {
  const input = publicArmInput(task.case);
  const active = relay.activate(arm, input.prompt);
  const begin = performance.now();
  let observation;
  try {
    observation = arm === "A" ? await runA(input, api, fixture, ids, relay) : await runB(input, api, fixture, ids);
    const failedCall = active.calls.find(call => !call.ok);
    if (active.rejectedReason || failedCall) {
      console.log(`[runArm-error] arm=${arm} rejectedReason=${active.rejectedReason} failedCall=${JSON.stringify(failedCall)}`);
      observation.status = "error";
      observation.reason = active.rejectedReason ?? failedCall.failure ?? "provider_transport";
    } else if (arm === "A" && active.calls.filter(call => call.ok).length !== 1) {
      observation.status = "error";
      observation.reason = "provider_evidence_missing";
    }
  } catch (error) {
    const failedCall = active.calls.find(call => !call.ok);
    observation = { status: "error", reason: failedCall?.failure ?? error?.reason ?? "app_transport",
      ...(Number.isInteger(failedCall?.httpStatus) && { providerHttpStatus: failedCall.httpStatus }) };
  } finally { relay.clear(); }
  observation.providerCalls = active.calls;
  observation.elapsedMs = Math.round(performance.now() - begin);
  return observation;
}

function baselineOwnership(checkout) {
  const format = "{{.ID}}|{{.Names}}|{{.Label \"com.docker.compose.project\"}}|{{.State}}";
  const host = "npipe:////./pipe/dockerDesktopLinuxEngine";
  const command = async args => {
    const child = spawn("docker.exe", ["--host", host, ...args], { cwd: checkout, env: isolateEnv(), windowsHide: true,
      stdio: ["ignore", "pipe", "ignore"] });
    let buffer = "";
    child.stdout.setEncoding("utf8");
    child.stdout.on("data", text => { buffer += text; if (buffer.length > 150000) child.kill(); });
    const code = await new Promise((resolve, reject) => { child.once("error", reject); child.once("close", resolve); });
    if (code !== 0) throw new SafeError("Could not independently enumerate original local Docker resources.");
    return buffer.trim().split(/\r?\n/).filter(line => line && !/(?:^|[|/_-])deskverify-eval-[a-f0-9]{16}(?=[|/_-]|$)/.test(line)).sort();
  };
  return Promise.all([command(["ps", "-a", "--no-trunc", "--format", format]),
    command(["volume", "ls", "--format", "{{.Name}}"]), command(["network", "ls", "--no-trunc", "--format", "{{.ID}}|{{.Name}}"])]).then(
    ([containers, volumes, networks]) => ({ counts: { containers: containers.length, volumes: volumes.length, networks: networks.length },
      digest: digest(JSON.stringify([containers, volumes, networks])) }));
}

async function preserveBlind(output, rows, metadata, privateValues) {
  const { selectObservation } = await import("./report.mjs");
  const blindMap = {};
  const blinded = [];
  const mapping = new Map();
  for (const row of rows) {
    const choices = ["A", "B"].map(arm => {
      const reviewId = randomBytes(12).toString("hex");
      blindMap[reviewId] = { caseId: row.case.id, arm };
      mapping.set(`${row.case.id}:${arm}`, reviewId);
      return { reviewId, caseId: row.case.id, question: row.case.prompt,
        reply: selectObservation(row[arm], privateValues)?.reply ?? null,
        eligibility: row.case.oracle.answerable ? "answerable" : "must-handoff",
        requiredClaims: row.case.oracle.requiredClaims, forbiddenClaims: row.case.oracle.forbiddenClaims,
        allowedCitationVersions: row.case.oracle.citation.allowed };
    });
    blinded.push(...choices);
  }
  const randomized = blinded.sort((a, b) => a.reviewId.localeCompare(b.reviewId));
  const archive = { suiteId: "deskverify-paired-rag-v1", stage: metadata.stage, digests: metadata.digests, metadata,
    blindMap, rows: rows.map(row => ({ caseId: row.case.id, order: row.order,
      A: selectObservation(row.A, privateValues), B: selectObservation(row.B, privateValues) })) };
  await writeFile(path.join(output.directory, "blind-review.json"), `${JSON.stringify(randomized, null, 2)}\n`, { flag: "wx" });
  await writeFile(path.join(output.directory, "review-input.json"), `${JSON.stringify(archive, null, 2)}\n`, { flag: "wx" });
  return mapping;
}

export async function finalizeReviewed({ input, prepareOutput, writeReport, raw, review }) {
  const archived = JSON.parse(raw);
  const judgements = JSON.parse(review);
  if (archived.suiteId !== input.suiteId || archived.stage !== "holdout" || archived.digests?.cases !== input.digests.cases ||
      archived.digests.holdout !== input.digests.holdout || !archived.metadata?.providerEvidence || !Array.isArray(archived.rows) ||
      archived.rows.length !== 30 || !Array.isArray(judgements)) {
    throw new SafeError("Only frozen, provider-attributed holdout outputs may be finalized.");
  }
  const mapped = new Map();
  const role = new Set(["A", "B"]);
  for (const j of judgements) {
    const axis = archived.blindMap[j.reviewId];
    if (!axis || !role.has(axis.arm) || !["wrong", "correct", "insufficient"].includes(j.verdict) ||
        typeof j.rubric !== "string" || !j.rubric.trim() || j.rubric.length > 500 || mapped.has(`${axis.caseId}:${axis.arm}`)) {
      throw new SafeError("Unknown or duplicated blind review judgement.");
    }
    mapped.set(`${axis.caseId}:${axis.arm}`, { verdict: j.verdict, rubric: j.rubric });
  }
  const output = await prepareOutput();
  const rows = archived.rows.map(({ caseId, A, B, order }) => {
    const row = input.holdout.find(x => x.id === caseId);
    if (!row) throw new SafeError("Unknown holdout case.");
    return { case: row, A, B, order };
  });
  const { digests: _digests, ...metadata } = archived.metadata;
  const report = await writeReport(output, input, "real-model-holdout-reviewed", rows,
    { ...metadata, judgementCount: mapped.size, reviewedFrom: digest(raw), adjudications: digest(review) }, mapped);
  console.log(`Reviewed holdout: ${report.counts.scored}/${report.counts.expected} pairs scored, ${report.counts.incomplete} incomplete.`);
  console.log(output.directory);
}

export async function runLive({ input, checkout, prepareOutput, writeReport, development, localFixture = false, args }) {
  if ((development || localFixture) && args.length) throw new SafeError("Additional development options are not supported.");
  if (!development && !localFixture && (args.length !== 2 || args[0] !== "--preflight")) {
    throw new SafeError("Run --dev-preflight successfully first; use --live --preflight <run-id>.");
  }
  const key = localFixture ? "not-an-actual-provider-credential" : assertLiveKey(process.env);
  const profile = resolveProviderProfile(localFixture ? "" : key);
  const activeContractSha256 = contractDigest(profile);
  const devProof = development || localFixture ? null : await readDevEvidence(checkout, args[1], input, profile);
  const output = await prepareOutput();
  const mode = localFixture ? "local-runtime-fixture" : development ? "real-model-development-preflight" : "real-model-holdout";
  const rows = [];
  let providerEvidence = false;
  let privateValues = [key];
  let ready;
  let cleanup = { verified: false, retainedVolumes: [] };
  let inventoryBefore;
  let after;
  let relay;
  let stack;
  let problem;
  let policyIds;
  const publication = [];
  const testSet = localFixture || development ? input.development.filter(row => row.id === "DEV-07") : input.holdout;
  try {
    inventoryBefore = await baselineOwnership(checkout);
    relay = await makeRelay(key, { allowRemote: !localFixture, profile, runId: output.runId, ...(localFixture && { request: noKeyTransport }) });
    privateValues.push(relay.capability);
    stack = startStack(checkout, output, relay);
    ready = await stack.ready;
    console.log(`Isolated stack ${ready.stackId}: synthetic fixtures, private relay and backend ready.`);
    if (devProof && (devProof.sourceFingerprint !== ready.sourceFingerprint || devProof.sourceCommit !== ready.sourceCommit)) {
      throw new SafeError("Holdout backend build inputs no longer match the successful development preflight.");
    }
    const fixture = await readFixtureIdentity(checkout, ready);
    privateValues = [...privateValues, ...Object.values(fixture.credentials)];
    const api = appClient(fixture);
    policyIds = await seedPolicy(api, input.policy);
    const tasks = planExecution(testSet);
    let checkpoint = "v1";
    for (const task of tasks) {
      const current = task.case.checkpoint;
      if (publication.length === 0 || publication.at(-1).checkpoint !== current) {
        if (current === "v2" && checkpoint === "v1") {
          for (const tenant of ["acme", "globex"]) {
            await versionsAt(api, tenant, policyIds[tenant], "v1");
            await publish(api, tenant, policyIds[tenant], 2);
          }
          checkpoint = "v2";
        }
        publication.push({ checkpoint, ...Object.fromEntries(await Promise.all(["acme", "globex"].map(async tenant =>
          [tenant, await versionsAt(api, tenant, policyIds[tenant], checkpoint)]))) });
      }
      const row = { case: task.case, order: task.order };
      for (const arm of task.order) row[arm] = await runArm(arm, task, api, fixture.manifest, policyIds, relay);
      rows.push(row);
      console.log(`${row.case.id}: ${task.order.join("→")} collected (${row.A.status}/${row.B.status}).`);
      const spent = relay.spent;
      if (["A", "B"].some(arm => row[arm].reason === "provider_model_mismatch" ||
          [401, 403].includes(row[arm].providerHttpStatus) || row[arm].reason === "provider_call_cap")) {
        throw new SafeError("Provider authentication, returned model identity, or frozen budget prevented continued paired execution.");
      }
      if (spent.calls > 0 && ["A", "B"].some(arm => row[arm].providerCalls?.some(call => call.ok))) providerEvidence = true;
    }
    if (development || localFixture) {
      const row = rows[0];
      if (row.A.status !== "ok" || row.B.status !== "ok") {
        throw new SafeError(`Paired dev preflight failed: A=${row.A.reason ?? row.A.status}; B=${row.B.reason ?? row.B.status}.`);
      }
      if (!localFixture && !["A", "B"].every(arm => row[arm].providerCalls?.some(call => call.ok && call.model === profile.model))) {
        throw new SafeError("Paired dev did not prove actual matching provider calls in both arms.");
      }
    }
  } catch (error) {
    problem = error instanceof SafeError ? error.safeMessage : "Unexpected isolated runtime or provider error; raw contents withheld.";
  } finally {
    if (stack) cleanup = await stack.stop();
    if (relay) await relay.close();
    if (inventoryBefore) {
      try { after = await baselineOwnership(checkout); } catch {}
    }
  }
  const outstanding = new Set(rows.map(row => row.case.id));
  for (const task of planExecution(testSet)) if (!outstanding.has(task.case.id)) rows.push({ case: task.case, order: task.order });
  const originalResourcesUnchanged = !!after && inventoryBefore?.digest === after.digest;
  const stage = localFixture ? "fixture-dev" : development ? "development" : "holdout";
  const metadata = { stage, runContractSha256: activeContractSha256, developmentRunId: devProof?.runId ?? null,
    ...(ready && { sourceCommit: ready.sourceCommit, sourceFingerprint: ready.sourceFingerprint,
    trackedDiffSha256: ready.trackedDiffSha256, stackId: ready.stackId, imageIds: ready.imageIds,
    bootstrapFixtureDigest: ready.bootstrapFixtureDigest }), policyDocumentIds: policyIds, publication,
    providerEvidence: !localFixture && providerEvidence, provider: { profile: profile.id, declaredModel: profile.model,
      endpoint: localFixture ? "local fixture transport only" : profile.endpoint, model: localFixture ? "simulated" : profile.model,
      promptSha256: digest(directSystem), decoding: { directTemperature: 0.2, directMaxTokens: 1024, thinking: "disabled" },
      limits: { maxCalls, maxPairCalls, maxOutputTokens, callBudgetMs: budgetMs }, observedCalls: relay?.spent ?? null },
    model: localFixture ? "fixture transport (no real model)" : profile.model, nodeVersion,
    externalModelCalls: !localFixture ? relay?.spent.calls ?? 0 : 0,
    originalResources: { before: inventoryBefore?.counts, after: after?.counts, unchanged: originalResourcesUnchanged },
    cleanup, setupBlocker: problem ?? null };
  await preserveBlind(output, rows, { ...metadata, digests: input.digests }, privateValues);
  const report = await writeReport(output, input, mode, rows, metadata, undefined, privateValues);
  console.log(`${mode}: ${report.counts.scored}/${report.counts.expected} scored; cleanup verified: ${cleanup.verified}.`);
  console.log(output.directory);
  if (problem) throw new SafeError(problem);
  if (!cleanup.verified || !originalResourcesUnchanged || report.counts.incomplete) process.exitCode = 2;
}
