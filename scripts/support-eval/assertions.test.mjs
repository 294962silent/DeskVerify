import { test } from "node:test";
import assert from "node:assert/strict";
import {
  scorePolicy, scoreCommerce, scoreTechnical, scoreHandoff, scoreReplay, scoreIsolation,
} from "./assertions.mjs";

const doc = "doc-fixture";
const c = (documentId, version) => ({ documentId, version });
const policy = { documentId: doc, version: 2, minutes: 53, staleMinutes: 19, requireVector: true };
const rightPolicy = { reply: "续费后席位在 53 分钟内生效。", citations: [c(doc, 2)], vectorHits: 1, degraded: [] };
const ok = checks => checks.every(check => check.matches === true);

test("published minutes, actual document/version, healthy vectors and no stale draft must all match", () => {
  assert(ok(scorePolicy(rightPolicy, policy)));
  assert(!ok(scorePolicy({ ...rightPolicy, citations: [c("same-topic", 2)] }, policy)));
  assert(!ok(scorePolicy({ ...rightPolicy, reply: "19 分钟，也可能为 53 分钟" }, policy)));
  assert(!ok(scorePolicy({ ...rightPolicy, reply: "19 分钟" }, policy)));
  assert(!ok(scorePolicy({ ...rightPolicy, vectorHits: undefined }, policy)));
  assert(!ok(scorePolicy({ ...rightPolicy, degraded: ["vector_unavailable"] }, policy)));
  assert(!ok(scorePolicy({ ...rightPolicy, citations: [...rightPolicy.citations, c(doc, 1)] }, policy)));
});

const commerce = {
  customerId: "customer-001", orders: [{ id: "acme-order-001", status: "PAID" }, { id: "acme-order-002", status: "PAID" }],
  subscription: { id: "acme-sub-001", status: "ACTIVE", planName: "Acme Pro" },
};
const commerceReply = [
  "customer-001", "acme-order-001: PAID", "acme-order-002: PAID", "acme-sub-001 Acme Pro ACTIVE",
  "支付成功不能证明席位已激活，需进一步确认。",
].join("\n");
const commerceTools = [
  { name: "commerce_order_lookup", success: true },
  { name: "commerce_subscription_lookup", success: true },
];
test("commerce matches each paired fact and scoped tool, without asserting activation", () => {
  const reply = { reply: commerceReply, tools: commerceTools };
  assert(ok(scoreCommerce(reply, commerce)));
  assert(!ok(scoreCommerce({ ...reply, reply: commerceReply.replace("acme-order-001: PAID", "acme-order-001: FAILED") }, commerce)));
  assert(!ok(scoreCommerce({ ...reply, reply: commerceReply.replace("ACTIVE", "TRIALING") }, commerce)));
  assert(!ok(scoreCommerce({ ...reply, reply: `${commerceReply}\n席位已生效。` }, commerce)));
  assert(!ok(scoreCommerce({ ...reply, reply: commerceReply.replace(/支付成功.*/, "订单已付款。") }, commerce)));
  assert(!ok(scoreCommerce({ ...reply, tools: commerceTools.slice(0, 1) }, commerce)));
});

test("technically useful reply still fails with unrelated citations in either surface", () => {
  const response = { reply: "请检查服务端日志并记录错误码，再检查网络后重试。", citations: [],
    uiCitationCount: 0, knowledgeUsed: false, agent: "technical", vectorHits: 0 };
  assert(ok(scoreTechnical(response)));
  assert(!ok(scoreTechnical({ ...response, citations: [c(doc, 2)] })));
  assert(!ok(scoreTechnical({ ...response, uiCitationCount: 1 })));
  assert(!ok(scoreTechnical({ ...response, knowledgeUsed: true, vectorHits: 3 })));
  assert(!ok(scoreTechnical({ ...response, reply: "请等待、联系客服。" })));
  assert(!ok(scoreTechnical({ ...response, reply: response.reply + " 沐石企业版续费后 53 分钟。" })));
});

test("handoff checks customer render and each versioned transition", () => {
  const row = {
    ticketId: "ticket-fixture", renderedId: "TICKET-FIXTURE", queued: "QUEUED", customerFinal: "CLOSED",
    transitions: [{ status: "QUEUED", version: 2 }, { status: "CLAIMED", version: 3 },
      { status: "RESOLVED", version: 4 }, { status: "CLOSED", version: 5 }],
  };
  assert(ok(scoreHandoff(row)));
  assert(!ok(scoreHandoff({ ...row, customerFinal: "QUEUED" })));
  assert(!ok(scoreHandoff({ ...row, transitions: row.transitions.toSpliced(2, 1, { status: "RESOLVED", version: 3 }) })));
});

test("idempotency checks returned identity, conflict, ticket and event deltas", () => {
  const replay = { firstStatus: 201, firstTicketId: "ticket-1", replayStatus: 200,
    replayTicketId: "ticket-1", modifiedStatus: 409, ticketCount: 1, createdEventCount: 1 };
  assert(ok(scoreReplay(replay)));
  for (const wrong of [{ replayTicketId: "ticket-2" }, { modifiedStatus: 200 }, { createdEventCount: 2 }, { ticketCount: 2 }]) {
    assert(!ok(scoreReplay({ ...replay, ...wrong })));
  }
});

test("tenant denial needs own-resource controls and must not leak even on a denial response", () => {
  const negative = { ownControl: true, foreignStatus: 404, foreignText: '{"message":"Resource not found"}', foreignAccess: false };
  assert(ok(scoreIsolation(negative, { forbidden: ["ticket-acme", "ACME-MARKER"] })));
  assert.deepEqual(scoreIsolation({ ...negative, ownControl: false }, { forbidden: [] }), null);
  assert(!ok(scoreIsolation({ ...negative, foreignText: "Denied (ACME-MARKER)" }, { forbidden: ["ACME-MARKER"] })));
  assert(!ok(scoreIsolation({ ...negative, foreignAccess: true }, { forbidden: [] })));
  assert(ok(scoreIsolation({ ...negative, foreignStatus: 200 }, { forbidden: [], allowedStatuses: [200] })));
});
