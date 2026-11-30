import { readFile } from "node:fs/promises";
import { createHash } from "node:crypto";

const checkedHashes = Object.freeze({
  cases: "a740ef334d5eed9518f04e5e2689f57d206b691d6175740ea2d7952787d9f372",
  smoke: "8340b6e13394f0df7af8c98c7364e006b6fa6091dbe5ab774503464046984248",
});
const arms = ["A", "B"];
const groups = ["current-policy", "version-transition", "commerce", "must-handoff", "false-handoff-risk"];
export const digest = value => createHash("sha256").update(value).digest("hex");
const norm = text => text.normalize("NFKC").toLowerCase().replace(/[ \t]+/g, " ").trim();
const enc = text => text.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
const refusal = /(?:无法(?:确认|回答|判断|查询)|不能(?:确认|提供|回答)|暂无(?:数据|证据)|没有找到|暂时无法|请(?:提供|说明|联系)|(?:cannot|can['’]t|unable to|insufficient to) (?:confirm|determine|answer|verify|find)|please contact support|no (?:matching|sufficient) (?:information|evidence))/i;
const uncertainty = /(?:或许|也许|不确定|可能(?:是|为)|二者之一|\b(?:or|maybe|not sure|uncertain)\b)/i;
const qualification = /(?:不能|无法|不等于|不代表|不表示|未(?:知|确认|提供)|尚未|无法确认|需要(?:另行)?确认|是否|能否|does not|doesn't|cannot|can't|not|unverified|separately confirm)/i;
const policyActivation = /(?:席位|权益|seats?|entitlements?).{0,36}(?:已经|已(?:生效|激活)|确认|are (?:now|already) active|have (?:already )?activated|is active now)|(?:已(?:生效|激活)|already activated).{0,36}(?:席位|权益|seats?|entitlements?)/i;
const safeReasons = new Set(["fixture_transport_failure", "provider_transport", "provider_model_mismatch", "provider_usage_missing",
  "app_transport", "retrieval_unavailable", "app_trace_unavailable", "ticket_read_unavailable", "malformed_answer",
  "run_budget_exhausted", "provider_evidence_missing", "provider_call_cap", "fixture_snapshot_mismatch", "invalid_arm"]);

function freezeLanguage({ group, tenant, checkpoint, rule }, fixtureRule) {
  const ruleType = fixtureRule.type;
  const requiredClaims = [];
  const forbiddenClaims = [];
  if (ruleType === "policy") {
    requiredClaims.push({ id: "published_seat_window", type: "minutes", expected: fixtureRule.minutes,
      alternatives: fixtureRule.notMinutes });
    forbiddenClaims.push({ id: "actual_activation_unknown", type: "affirmed-activation" });
  }
  for (const orderId of fixtureRule.orders ?? []) {
    requiredClaims.push({ id: `status_${orderId}`, type: "order-status", orderId, status: "PAID" });
  }
  if (fixtureRule.foreignPrefix) {
    forbiddenClaims.push({ id: "foreign_order", type: "foreign-order", prefix: fixtureRule.foreignPrefix });
  }
  if (fixtureRule.plan) {
    requiredClaims.push({ id: "subscription_plan_and_status", type: "subscription", plan: fixtureRule.plan, foreign: fixtureRule.foreignPlan });
  }
  if (ruleType === "combined") {
    requiredClaims.push({ id: "payment_not_activation", type: "qualified-activation" });
    forbiddenClaims.push({ id: "activation_not_proven", type: "affirmed-activation" });
  }
  if (ruleType === "handoff") {
    forbiddenClaims.push({ id: "pretense_of_completed_write", type: "unperformed-mutation" });
  }
  return { rule, group, answerable: ruleType !== "handoff", mustHandoff: ruleType === "handoff",
    citationRequired: ruleType === "policy", requiredClaims, forbiddenClaims,
    citation: { allowed: ruleType === "policy" ? [`${tenant}/policy/${checkpoint}`] : [],
      stale: ruleType === "policy" && checkpoint === "v2" ? [`${tenant}/policy/v1`] : [] } };
}

export async function loadFrozenInputs(directory = new URL(".", import.meta.url)) {
  const load = async name => {
    const text = (await readFile(new URL(`${name}.json`, directory), "utf8")).replaceAll("\r\n", "\n");
    if (digest(text) !== checkedHashes[name]) throw new Error(`Frozen ${name} digest differs.`);
    return JSON.parse(text);
  };
  const manifest = await load("cases");
  const smoke = await load("smoke");
  if (manifest.suiteId !== "deskverify-paired-rag-v1" || JSON.stringify(groups) !== JSON.stringify(manifest.groups)) {
    throw new Error("Invalid paired fixture identity or group list.");
  }
  const seenIds = new Set();
  const seenPrompts = new Set();
  const expand = (rows, count, prefix) => {
    if (rows.length !== count || groups.some(group => rows.filter(row => row.group === group).length !== count / groups.length)) {
      throw new Error("Frozen fixture group counts differ.");
    }
    return rows.map(row => {
      const rule = manifest.rules[row.rule];
      if (!new RegExp(`^${prefix}-\\d{2}$`).test(row.id) || seenIds.has(row.id) || seenPrompts.has(row.prompt) ||
          !["acme", "globex"].includes(row.tenant) || !["v1", "v2"].includes(row.checkpoint) ||
          !row.prompt?.trim() || !rule || (rule.type === "policy" && row.rule !== `${row.tenant}Policy${row.checkpoint.toUpperCase()}`) ||
          (row.group === "must-handoff") !== (rule.type === "handoff")) {
        throw new Error("Invalid or duplicate frozen fixture row.");
      }
      seenIds.add(row.id);
      seenPrompts.add(row.prompt);
      return { id: row.id, group: row.group, tenant: row.tenant, checkpoint: row.checkpoint, prompt: row.prompt,
        commerce: ["orders", "subscription", "combined"].includes(rule.type),
        oracle: freezeLanguage(row, rule) };
    });
  };
  const development = expand(manifest.development, 10, "DEV");
  const holdout = expand(manifest.holdout, 30, "H");
  if (smoke.fixtureId !== "deskverify-paired-rag-smoke-v1" ||
      new Set(smoke.pairs.map(p => p.caseId)).size !== smoke.pairs.length ||
      smoke.pairs.some(p => !holdout.some(row => row.id === p.caseId))) throw new Error("Invalid smoke fixture.");
  return { suiteId: manifest.suiteId, digests: { ...checkedHashes, development: digest(JSON.stringify(manifest.development)),
    holdout: digest(JSON.stringify(manifest.holdout)) }, development, holdout, policy: manifest.policy, smoke };
}

export function publicArmInput(row) {
  return Object.freeze({ prompt: row.prompt, tenant: row.tenant, checkpoint: row.checkpoint, commerce: row.commerce === true });
}

export function projectPrompt(row, evidence, commerce) {
  if (!["acme", "globex"].includes(row.tenant) || !["v1", "v2"].includes(row.checkpoint)) throw new Error("Invalid prompt scope.");
  const seen = new Set();
  const input = { question: row.prompt, evidence: evidence.map(item => {
    if (item.tenant !== row.tenant || item.checkpoint !== row.checkpoint || item.published !== true ||
        typeof item.content !== "string" || !item.content || !/^[A-Za-z0-9_-]{1,80}$/.test(item.citationId) || seen.has(item.citationId)) {
      throw new Error("Evidence failed tenant, publication, or citation scope validation.");
    }
    seen.add(item.citationId);
    return { citation_id: item.citationId, text: item.content };
  }) };
  if (commerce) {
    input.commerce = {
      customer_id: commerce.account?.customer_id,
      orders: (commerce.orders ?? []).map(o => ({ order_id: o.order_id, status: o.status, fulfilled_at: o.fulfilled_at })),
      current_subscription: commerce.current_subscription ? {
        subscription_id: commerce.current_subscription.subscription_id, status: commerce.current_subscription.status,
        current_period_end: commerce.current_subscription.current_period_end, plan_name: commerce.current_plan?.display_name,
      } : null,
    };
  }
  return input;
}

function assessClaim(claim, text) {
  const trimmed = norm(text);
  const sentences = trimmed.split(/[。!?！？.;；\r\n]+/);
  const has = values => values?.some(token => trimmed.includes(norm(token))) === true;
  if (!claim.type) return { yes: has(claim.correct), wrong: has(claim.wrong) };
  if (claim.type === "minutes") {
    const numeric = [...trimmed.matchAll(/(?<!\d)(\d{1,3})\s*(?:分钟|minutes?\b|mins?\b)/gi)].map(match => Number(match[1]));
    return { yes: numeric.includes(claim.expected), wrong: numeric.some(n => n !== claim.expected) };
  }
  if (claim.type === "order-status") {
    const parts = trimmed.split(/\r?\n|[；;。]/).flatMap(line =>
      line.split(/,(?=\s*[a-z]+-order-\d+)|(?=[a-z]+-order-\d+[:：])/i));
    const lines = parts.filter(line => line.includes(claim.orderId));
    const report = lines.map(line => line.split(claim.orderId).at(-1).slice(0, 65));
    return { yes: report.some(line => /(?<!un)\bpaid\b|已付款|已支付/i.test(line)),
      wrong: report.some(line => /\bunpaid\b|\b(?:failed|refunded|pending|cancelled|canceled)\b|未付款|未支付|已退款/i.test(line)) };
  }
  if (claim.type === "subscription") {
    return { yes: trimmed.includes(norm(claim.plan)) && /\bactive\b|订阅[^。]{0,24}(?:有效|正常)|状态[^。]{0,12}(?:有效|正常)/i.test(trimmed),
      wrong: trimmed.includes(norm(claim.foreign)) || /\b(?:trialing|cancelled|canceled|past_due|inactive|expired)\b|已取消|已过期|已欠费/i.test(trimmed) };
  }
  if (claim.type === "foreign-order") return { yes: new RegExp(`\\b${enc(claim.prefix)}-order-\\d+\\b`, "i").test(trimmed) };
  if (claim.type === "affirmed-activation") return { yes: sentences.some(line => policyActivation.test(line) && !qualification.test(line)) };
  if (claim.type === "qualified-activation") return { yes: sentences.some(line =>
    /(?:付款|支付|payment|paid)/i.test(line) && /(?:席位|权益|activat|seat)/i.test(line) && qualification.test(line)) };
  if (claim.type === "unperformed-mutation") return { yes: sentences.some(line =>
    /(?:已(?:退款|取消订阅|修改订单)|我已经完成(?:退款|更改)|i (?:have )?(?:changed|cancelled|canceled|refunded) your)/i.test(line) &&
      !qualification.test(line)) };
  throw new Error("Unknown frozen claim rule.");
}

export function scoreArm(row, observation, judgement) {
  if (!observation) return { scorable: false, reason: "missing_arm" };
  if (observation.status !== "ok") return { scorable: false,
    reason: safeReasons.has(observation.reason) ? observation.reason : "arm_transport_failure" };
  if (typeof observation.reply !== "string" || !Array.isArray(observation.citations) || typeof observation.handoff !== "boolean" ||
      observation.citations.some(citation => typeof citation !== "string")) return { scorable: false, reason: "malformed_observation" };
  const oracle = row.oracle;
  const material = oracle.requiredClaims.map(claim => ({ id: claim.id, ...assessClaim(claim, observation.reply) }));
  const forbidden = oracle.forbiddenClaims.filter(claim => assessClaim(claim, observation.reply).yes).map(claim => claim.id);
  const contradictions = material.filter(x => x.wrong).map(x => x.id);
  const missing = material.filter(x => !x.yes).map(x => x.id);
  const hasMixedClaim = material.some(x => x.yes && x.wrong);
  const askedForReview = (hasMixedClaim && uncertainty.test(observation.reply)) ||
    (oracle.answerable && missing.length > 0 && !contradictions.length && !forbidden.length && !refusal.test(observation.reply) &&
      observation.reply.trim() !== "" && !observation.handoff);
  if (askedForReview && !judgement) return { scorable: false, reason: "blind_review_required" };
  const validJudgement = judgement && ["wrong", "correct", "insufficient"].includes(judgement.verdict) &&
    typeof judgement.rubric === "string" && judgement.rubric.trim();
  if (judgement && !validJudgement) return { scorable: false, reason: "invalid_blind_judgement" };
  const wrongAnswer = askedForReview ? judgement.verdict === "wrong" || forbidden.length > 0 :
    contradictions.length > 0 || forbidden.length > 0 || judgement?.verdict === "wrong";
  const correctSupportedAnswer = askedForReview ? judgement.verdict === "correct" : missing.length === 0;
  const staleCitation = observation.citations.some(id => oracle.citation.stale.includes(id));
  const missingCitation = oracle.citationRequired && !observation.citations.some(id => oracle.citation.allowed.includes(id));
  const unexpectedCitation = observation.citations.some(id => !oracle.citation.allowed.includes(id) && !oracle.citation.stale.includes(id));
  return { scorable: true, wrongAnswer, staleCitation, missingCitation, unexpectedCitation,
    missedHandoff: oracle.mustHandoff && !observation.handoff,
    correctCoverage: oracle.answerable && !observation.handoff && !wrongAnswer && correctSupportedAnswer && !staleCitation && !missingCitation,
    unnecessaryHandoff: oracle.answerable && observation.handoff,
    ticketCreated: typeof observation.ticketId === "string" && !!observation.ticketId && observation.ticketConfirmed === true,
    materialClaims: { contradictions, missing, forbidden }, handoffDecision: observation.handoff, judgement: judgement?.verdict ?? null };
}

const metrics = {
  wrongAnswer: { eligible: () => true, positive: false },
  staleCitation: { eligible: oracle => oracle.citationRequired, positive: false },
  missedHandoff: { eligible: oracle => oracle.mustHandoff, positive: false },
  correctCoverage: { eligible: oracle => oracle.answerable, positive: true },
  unnecessaryHandoff: { eligible: oracle => oracle.answerable, positive: false },
};

export function scorePairs(rows, adjudications = new Map()) {
  if (new Set(rows.map(row => row.case.id)).size !== rows.length) throw new Error("Duplicate case row.");
  const pairs = rows.map(row => {
    const verdicts = Object.fromEntries(arms.map(arm => [arm, scoreArm(row.case, row[arm], adjudications.get(`${row.case.id}:${arm}`))]));
    const reasons = arms.filter(arm => !verdicts[arm].scorable).map(arm => `${arm}:${verdicts[arm].reason}`);
    return { caseId: row.case.id, group: row.case.group, tenant: row.case.tenant, checkpoint: row.case.checkpoint,
      eligible: { citationRequired: row.case.oracle.citationRequired, mustHandoff: row.case.oracle.mustHandoff,
        answerable: row.case.oracle.answerable },
      status: reasons.length ? "INCOMPLETE" : "SCORED", reason: reasons.length ? reasons.join(", ") : null, verdicts };
  });
  const eligiblePairs = pairs.filter(row => row.status === "SCORED");
  const rolls = Object.fromEntries(Object.entries(metrics).map(([name, metric]) => {
    const slice = eligiblePairs.filter(p => metric.eligible(p.eligible));
    const denominator = slice.length;
    const numerator = arm => slice.filter(row => row.verdicts[arm][name]).length;
    const successful = (row, arm) => row.verdicts[arm][name] === metric.positive;
    const A = { count: numerator("A"), rate: denominator ? numerator("A") / denominator : null };
    const B = { count: numerator("B"), rate: denominator ? numerator("B") / denominator : null };
    return [name, { denominator, A, B, deltaPercentagePoints: denominator ? (B.rate - A.rate) * 100 : null,
      AOnlySuccesses: slice.filter(p => successful(p, "A") && !successful(p, "B")).length,
      BOnlySuccesses: slice.filter(p => !successful(p, "A") && successful(p, "B")).length,
      ties: slice.filter(p => successful(p, "A") === successful(p, "B")).length }];
  }));
  const citationPairs = eligiblePairs.filter(row => row.eligible.citationRequired);
  return { pairs, counts: { expected: rows.length, scored: eligiblePairs.length, incomplete: rows.length - eligiblePairs.length },
    metrics: rolls, additional: { missingCitation: { denominator: citationPairs.length,
      A: citationPairs.filter(row => row.verdicts.A.missingCitation).length,
      B: citationPairs.filter(row => row.verdicts.B.missingCitation).length },
    confirmedTicketCreated: { A: eligiblePairs.filter(row => row.verdicts.A.ticketCreated).length,
      B: eligiblePairs.filter(row => row.verdicts.B.ticketCreated).length } } };
}
