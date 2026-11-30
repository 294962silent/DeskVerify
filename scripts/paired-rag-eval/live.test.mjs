import { test } from "node:test";
import assert from "node:assert/strict";
import { inspectProviderResult, planExecution, assertLiveKey, sanitizeProviderRequest, providerEndpoint, providerModel, opencodeEndpoint, opencodeModel, resolveProviderProfile, validateDevEvidence } from "./live.mjs";
import { loadFrozenInputs, publicArmInput } from "./scoring.mjs";

test("phase can publish once while arm order still alternates by frozen index", async () => {
  const data = await loadFrozenInputs();
  const schedule = planExecution(data.holdout);
  assert.equal(schedule.length, 30);
  assert.deepEqual(schedule.slice(0, 3).map(task => [task.case.id, task.order.join("")]),
    [["H-07", "AB"], ["H-08", "BA"], ["H-09", "AB"]]);
  assert.equal(schedule.filter(task => task.order[0] === "A").length, 15);
  assert.equal(schedule.find(task => task.case.id === "H-10").order.join(""), "BA");
});

test("live uses fixed provider profiles; rejects absent or invalid keys before runtime", () => {
  assert.equal(providerEndpoint, "https://api.deepseek.com/chat/completions");
  assert.equal(providerModel, "deepseek-flash");
  assert.equal(opencodeEndpoint, "https://opencode.ai/zen/go/v1/chat/completions");
  assert.equal(opencodeModel, "deepseek-v4.1-flash");
  assert.throws(() => assertLiveKey({}), /key/i);
  assert.throws(() => assertLiveKey({ DEEPSEEK_API_KEY: "bad_prefix_not_allowed_123456" }), /key/i);
  assert.throws(() => assertLiveKey({ DEEPSEEK_API_KEY: "sk-fake-for-test-only", DEEPSEEK_BASE_URL: "https://unrelated.example" }), /override/i);
  assert.equal(assertLiveKey({ DEEPSEEK_API_KEY: "sk-fake-for-test-only" }), "sk-fake-for-test-only");
  assert.equal(assertLiveKey({ DEEPSEEK_API_KEY: "oc_sk_test_only_not_real" }), "oc_sk_test_only_not_real");
  assert.equal(resolveProviderProfile("sk-fake-for-test-only").id, "native-deepseek");
  assert.equal(resolveProviderProfile("oc_sk_test_only_not_real").id, "opencode-go");
});

test("forwarding is constrained to normal synthetic prompts and matched settings, never raw headers or tools", () => {
  const scope = publicArmInput({ prompt: "Synthetic frozen dev prompt" });
  const raw = { model: providerModel, temperature: 0.2, max_tokens: 1024, stream: false, store: true,
    messages: [{ role: "user", content: scope.prompt }], user: "secret-origin-id" };
  const sendable = sanitizeProviderRequest(raw, scope.prompt);
  assert.deepEqual(Object.keys(sendable).sort(), ["max_tokens", "messages", "model", "stream", "temperature", "thinking"]);
  assert.throws(() => sanitizeProviderRequest({ ...raw, model: "another-model" }, scope.prompt), /model/i);
  assert.throws(() => sanitizeProviderRequest({ ...raw, tools: [{ type: "function" }] }, scope.prompt), /tool/i);
  assert.throws(() => sanitizeProviderRequest(raw, "another synthetic case"), /scope/i);
  assert.throws(() => sanitizeProviderRequest({ ...raw, max_tokens: 3000 }, scope.prompt), /budget/i);
});

test("request is attributable only from matching returned provider model and bounded usage", () => {
  const result = { model: providerModel, choices: [{ message: { content: "reply" } }], usage: { prompt_tokens: 100, completion_tokens: 50 } };
  assert.deepEqual(inspectProviderResult(result), { model: providerModel, inputTokens: 100, outputTokens: 50, text: "reply" });
  assert.throws(() => inspectProviderResult({ ...result, model: "generic-alias" }), /model/i);
  assert.throws(() => inspectProviderResult({ ...result, usage: {} }), /usage/i);
  assert.throws(() => inspectProviderResult({ ...result, choices: [] }), /answer/i);
});

test("a successful local fixture cannot be presented as the live preflight barrier", async () => {
  const input = await loadFrozenInputs();
  assert.throws(() => validateDevEvidence({ mode: "local-runtime-fixture", suiteId: input.suiteId,
    digests: input.digests, providerEvidence: true, cleanup: { verified: true } }, input), /real-model paired --dev-preflight/);
});
