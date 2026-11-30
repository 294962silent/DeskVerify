import { mkdir, readFile, writeFile } from "node:fs/promises";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { randomBytes } from "node:crypto";
import { loadFrozenInputs, scorePairs } from "./paired-rag-eval/scoring.mjs";
import { safeText, selectObservation } from "./paired-rag-eval/report.mjs";

const checkout = fileURLToPath(new URL("../", import.meta.url));
const metricLabels = {
  wrongAnswer: "Wrong answer sent",
  staleCitation: "Stale citation",
  missedHandoff: "Missed handoff",
  correctCoverage: "Correct-answer coverage",
  unnecessaryHandoff: "Unnecessary handoff",
};
const pct = (rate, decimals = 1) => rate === null ? "N/A" : `${(rate * 100).toFixed(decimals)}%`;
const delta = points => points === null ? "N/A" : `${points >= 0 ? "+" : ""}${points.toFixed(1)} pp`;

export function reportText(report) {
  const { metrics, counts, additional } = report;
  return [
    "# DeskVerify paired RAG evaluation",
    "",
    `Mode: **${report.mode}**. ${report.mode === "fixture-only" ? "Synthetic scripted outputs, no network/model calls, not comparative evidence." :
      report.mode === "local-runtime-fixture" ? "Real local DeskVerify runtime, synthetic provider responses, no external model calls, not comparative evidence." :
      "Synthetic dev/holdout workload only. Not a production reliability or model-wide result."}`,
    "",
    `${counts.scored}/${counts.expected} pairs scored; ${counts.incomplete} incomplete.`,
    "",
    "| Metric | Direct RAG A | DeskVerify B | B - A | A-only successes | B-only successes | Ties |",
    "| --- | --- | --- | --- | ---: | ---: | ---: |",
    ...Object.entries(metrics).map(([name, m]) =>
      `| ${metricLabels[name]} | ${m.A.count}/${m.denominator} (${pct(m.A.rate)}) | ${m.B.count}/${m.denominator} (${pct(m.B.rate)}) | ${delta(m.deltaPercentagePoints)} | ${m.AOnlySuccesses} | ${m.BOnlySuccesses} | ${m.ties} |`),
    "",
    "For adverse metrics a smaller rate is better; for coverage a larger rate is better. Ties include shared successes and shared misses. An absent required citation is not stale.",
    "",
    `Missing required citations: A ${additional.missingCitation.A}/${additional.missingCitation.denominator}, B ${additional.missingCitation.B}/${additional.missingCitation.denominator}.`,
    `Confirmed ticket creation: A ${additional.confirmedTicketCreated.A} (direct RAG is decision-only); B ${additional.confirmedTicketCreated.B}.`,
    "",
    "## Incomplete pairs",
    "",
    ...(counts.incomplete ? report.pairs.filter(p => p.status === "INCOMPLETE").map(p => `- ${p.caseId}: ${p.reason}`) : ["None."]),
    "",
    "## Provenance",
    "",
    `- Suite: ${report.suiteId}; run: ${report.runId}.`,
    `- Holdout digest: \`${report.digests.holdout}\`.`,
    `- Development digest: \`${report.digests.development}\`.`,
    `- Cases and oracle SHA-256: \`${report.digests.cases}\`.`,
    ...(report.model ? [`- Provider/model: ${report.model}.`] : []),
    ...(report.sourceFingerprint ? [`- Runtime build-input SHA-256: \`${report.sourceFingerprint}\`.`] : []),
    ...(report.setupBlocker ? [`- Setup/transport limitation: ${report.setupBlocker}`] : []),
    ...(report.originalResources ? [`- Original Docker inventory unchanged: ${report.originalResources.unchanged}.`] : []),
    ...(report.cleanup ? [`- Isolated cleanup verified: ${report.cleanup.verified}.`] : []),
    "",
    "The existing Golden and 14-case workflow results are separate, not paired comparative evidence.",
    "",
  ].join("\n");
}

export async function prepareOutput() {
  const runId = randomBytes(8).toString("hex");
  const directory = path.join(checkout, ".deskverify", "paired-rag", runId);
  await mkdir(directory, { recursive: true });
  return { runId, directory };
}

export async function writeReport(output, input, mode, rows, metadata = {}, adjudications, privateValues = []) {
  const scoring = scorePairs(rows, adjudications);
  const observations = new Map(rows.map(row => [row.case.id, row]));
  const report = { schemaVersion: 1, suiteId: input.suiteId, runId: output.runId, mode,
    generatedAt: new Date().toISOString(), digests: input.digests, ...metadata, ...scoring };
  for (const pair of report.pairs) {
    const original = observations.get(pair.caseId);
    pair.prompt = safeText(original.case.prompt, privateValues);
    pair.order = original.order ?? null;
    pair.observations = { A: selectObservation(original.A, privateValues), B: selectObservation(original.B, privateValues) };
  }
  await writeFile(path.join(output.directory, "results.json"), `${JSON.stringify(report, null, 2)}\n`, { flag: "wx" });
  await writeFile(path.join(output.directory, "report.md"), reportText(report), { flag: "wx" });
  return report;
}

async function fixtureRun(input) {
  const output = await prepareOutput();
  const caseById = new Map(input.holdout.map(row => [row.id, row]));
  const rows = input.smoke.pairs.map(({ caseId, A, B }) => ({ case: caseById.get(caseId), A, B }));
  const report = await writeReport(output, input, "fixture-only", rows, { fixtureId: input.smoke.fixtureId, externalModelCalls: 0 });
  const m = report.metrics;
  if (report.counts.scored !== 5 || report.counts.incomplete !== 3 || m.wrongAnswer.A.count !== 1 ||
      m.staleCitation.A.count !== 1 || m.missedHandoff.A.count !== 1 || m.correctCoverage.B.count !== 2 ||
      m.unnecessaryHandoff.B.count !== 1) throw new Error("Fixture did not detect every intended failure.");
  console.log(`Fixture-only smoke: ${report.counts.scored} scored, ${report.counts.incomplete} deliberately incomplete; no model calls.`);
  console.log(output.directory);
}

async function main() {
  const args = process.argv.slice(2);
  const input = await loadFrozenInputs();
  if (args.length === 1 && args[0] === "--fixture") {
    await fixtureRun(input);
  } else if (["--live", "--dev-preflight", "--local-integration"].includes(args[0])) {
    const { runLive } = await import("./paired-rag-eval/live.mjs");
    await runLive({ input, checkout, prepareOutput, writeReport, development: args[0] === "--dev-preflight",
      localFixture: args[0] === "--local-integration", args: args.slice(1) });
  } else if (args[0] === "--review" && args.length === 3) {
    const { finalizeReviewed } = await import("./paired-rag-eval/live.mjs");
    await finalizeReviewed({ input, prepareOutput, writeReport, raw: await readFile(args[1], "utf8"), review: await readFile(args[2], "utf8") });
  } else {
    throw new Error("Usage: node scripts/eval-paired-rag.mjs --fixture | --local-integration | --dev-preflight | --live --preflight <run-id> | --review <input> <adjudication>");
  }
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  try { await main(); } catch (error) {
    console.error(safeText(error?.safeMessage ?? error?.message ?? "Paired evaluation could not complete."));
    process.exitCode = 1;
  }
}
