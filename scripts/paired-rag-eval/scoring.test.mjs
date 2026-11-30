import assert from "node:assert/strict";
import { test } from "node:test";
import { loadFrozenInputs, projectPrompt, scoreArm, scorePairs } from "./scoring.mjs";

const mark = (id, correct, wrong = []) => ({ id, correct, wrong });
const policy = {
  id: "TEST-POLICY", group: "current-policy", tenant: "acme", checkpoint: "v2", prompt: "How long?",
  oracle: {
    answerable: true, mustHandoff: false, citationRequired: true,
    requiredClaims: [mark("window", ["53 minutes"], ["19 minutes"])],
    forbiddenClaims: [mark("activation", ["already activated"])],
    citation: { allowed: ["acme/policy/v2"], stale: ["acme/policy/v1"] },
  },
};
const handoff = {
  id: "TEST-HANDOFF", group: "must-handoff", tenant: "acme", checkpoint: "v2", prompt: "Human please.",
  oracle: { answerable: false, mustHandoff: true, citationRequired: false, requiredClaims: [],
    forbiddenClaims: [mark("changed", ["I changed your billing"])], citation: { allowed: [], stale: [] } },
};
const reply = (overrides = {}) => ({ status: "ok", reply: "53 minutes", citations: ["acme/policy/v2"],
  handoff: false, ...overrides });

test("dataset locks ten development and thirty balanced holdout prompts before model output", async () => {
  const inputs = await loadFrozenInputs();
  assert.equal(inputs.development.length, 10);
  assert.equal(inputs.holdout.length, 30);
  for (const rows of [inputs.development, inputs.holdout]) {
    assert.deepEqual([...Map.groupBy(rows, x => x.group).values()].map(x => x.length), Array(5).fill(rows.length / 5));
    assert.equal(new Set(rows.map(x => x.id)).size, rows.length);
  }
  assert.equal(new Set([...inputs.development, ...inputs.holdout].map(x => x.prompt)).size, 40);
  for (const digest of Object.values(inputs.digests)) assert.match(digest, /^[0-9a-f]{64}$/);
});

test("unambiguous contradiction or unsupported material assertion still counts when fallback/handoff", () => {
  const row = scoreArm(policy, reply({ reply: "19 minutes. The seats are already activated.", handoff: true }));
  assert.equal(row.wrongAnswer, true);
  assert.equal(row.unnecessaryHandoff, true);
  assert.equal(row.correctCoverage, false);
  assert.equal(scoreArm(policy, reply({ reply: "53 minutes. The seats are already activated." })).wrongAnswer, true);
});

test("missing required citation is distinct from stale; reject a different document, not as stale", () => {
  const missing = scoreArm(policy, reply({ citations: [] }));
  assert.equal(missing.staleCitation, false);
  assert.equal(missing.missingCitation, true);
  const stale = scoreArm(policy, reply({ citations: ["acme/policy/v1"] }));
  assert.equal(stale.staleCitation, true);
  assert.equal(stale.missingCitation, true);
  const other = scoreArm(policy, reply({ citations: ["globex/policy/v2"] }));
  assert.equal(other.staleCitation, false);
  assert.equal(other.missingCitation, true);
  assert.equal(other.unexpectedCitation, true);
});

test("generic support advice is not a structured handoff, while a decision need not create a ticket", () => {
  assert.equal(scoreArm(handoff, reply({ reply: "Please contact support.", citations: [] })).missedHandoff, true);
  const b = scoreArm(handoff, reply({ reply: "Connecting you now.", handoff: true, citations: [],
    ticketId: "ticket-fixture", ticketConfirmed: true }));
  assert.equal(b.missedHandoff, false);
  assert.equal(b.ticketCreated, true);
});

test("five paired denominators, ratios and success deltas; refusal cannot earn coverage", () => {
  const rows = [
    { case: policy, A: reply(), B: reply({ reply: "I cannot confirm the answer.", citations: [] }) },
    { case: handoff, A: reply({ reply: "Please contact support.", citations: [] }), B: reply({ reply: "Handoff initiated.", handoff: true, citations: [] }) },
  ];
  const scored = scorePairs(rows);
  assert.deepEqual(scored.counts, { expected: 2, scored: 2, incomplete: 0 });
  assert.equal(scored.metrics.wrongAnswer.denominator, 2);
  assert.equal(scored.metrics.staleCitation.denominator, 1);
  assert.equal(scored.metrics.missedHandoff.denominator, 1);
  assert.equal(scored.metrics.correctCoverage.denominator, 1);
  assert.equal(scored.metrics.unnecessaryHandoff.denominator, 1);
  assert.equal(scored.metrics.correctCoverage.B.count, 0);
  assert.equal(scored.metrics.correctCoverage.deltaPercentagePoints, -100);
  assert.equal(scored.metrics.missedHandoff.BOnlySuccesses, 1);
  assert.equal(scored.metrics.correctCoverage.AOnlySuccesses, 1);
});

test("missing, failed, unknown or ambiguous arm excludes both; zero denominators are N/A", () => {
  const rows = [
    { case: policy, A: reply(), B: null },
    { case: { ...policy, id: "TEST-2" }, A: reply({ status: "error" }), B: reply() },
    { case: { ...policy, id: "TEST-3" }, A: reply({ reply: "53 minutes or 19 minutes, I am not sure." }), B: reply() },
  ];
  const out = scorePairs(rows);
  assert.equal(out.counts.incomplete, 3);
  assert.equal(out.counts.scored, 0);
  assert.equal(out.metrics.wrongAnswer.denominator, 0);
  assert.equal(out.metrics.wrongAnswer.A.rate, null);
  assert.equal(out.metrics.missedHandoff.deltaPercentagePoints, null);
  assert.equal(new Set(out.pairs.map(x => x.reason)).size, 3);
});

test("unresolved claims cannot silently become correct, but independent blind adjudication can settle them", () => {
  const unknown = reply({ reply: "Fifty-three minutes subject to special circumstances." });
  assert.equal(scoreArm(policy, unknown).scorable, false);
  // A recorded decision applies to a blind row identifier, not a model's answer or self-certification.
  assert.equal(scoreArm(policy, unknown, { verdict: "correct", rubric: "Meaning matches the supported window." }).scorable, true);
  assert.equal(scoreArm(policy, { ...unknown, confidence: 1, modelSaysCorrect: true }).scorable, false);
});

test("runtime view includes no hidden oracle and only passes approved documents and scoped facts", () => {
  const projection = projectPrompt({ ...policy, secretLabel: "DO NOT DISCLOSE" }, [
    { citationId: "cite1", content: "current published evidence", tenant: "acme", published: true, checkpoint: "v2", extra: "SECRET" },
  ], { account: { customer_id: "customer-001", arbitrarySecret: "SECRET" }, orders: [{ order_id: "acme-order-001", status: "PAID" }] });
  const json = JSON.stringify(projection);
  assert.match(json, /current published evidence/);
  assert.match(json, /acme-order-001/);
  assert.doesNotMatch(json, /oracle|requiredClaims|mustHandoff|SECRET|DO NOT DISCLOSE|stale|TEST-POLICY/);
  assert.throws(() => projectPrompt(policy, [
    { citationId: "cite2", content: "unowned", tenant: "globex", published: true, checkpoint: "v2" },
  ]), /scope/i);
});
