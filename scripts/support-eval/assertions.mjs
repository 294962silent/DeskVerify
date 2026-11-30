const result = (assertion, expected, observed, matches, source = "browser") => ({
  assertion, expected, observed: observed ?? null, matches: Boolean(matches), source,
});
const literal = value => String(value).replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
const minutes = value => new RegExp(`(?<!\\d)${value}\\s*(?:\\u5206\\u949f|minutes?\\b)`, "i");
const count = value => Array.isArray(value) ? value.length : null;
const contains = (text, value) => String(text ?? "").toLowerCase().includes(String(value).toLowerCase());
const same = (left, right) => Array.isArray(left) && left.length === right.length && left.every((x, i) => x === right[i]);

export function scorePolicy({ reply, citations, uiCitations, vectorHits, degraded }, expected) {
  const exact = citations?.some(c => c.documentId === expected.documentId && c.version === expected.version);
  const stale = citations?.some(c => c.documentId === expected.documentId && c.version !== expected.version);
  const expectations = [
    result("policy_minutes", expected.minutes, reply, minutes(expected.minutes).test(reply ?? "")),
    result("exact_policy_document_version", `${expected.documentId}@${expected.version}`,
      citations?.map(c => `${c.documentId}@${c.version}`), exact && !stale, "api"),
  ];
  if (expected.title) {
    const uiExact = uiCitations?.some(c => c.title === expected.title && c.version === expected.version);
    const uiStale = uiCitations?.some(c => c.title === expected.title && c.version !== expected.version);
    expectations.push(result("exact_policy_rendered_citation", `${expected.title}@${expected.version}`,
      uiCitations?.map(c => `${c.title}@${c.version}`), uiExact && !uiStale));
  }
  if (expected.staleMinutes !== undefined) {
    const found = minutes(expected.staleMinutes).test(reply ?? "");
    expectations.push(result("does_not_surface_stale_or_draft_minutes", false, found, !found));
  }
  if (expected.requireVector) {
    expectations.push(result("positive_cited_vector_evidence", ">=1", vectorHits, Number.isInteger(vectorHits) && vectorHits >= 1, "api"));
    expectations.push(result("healthy_retrieval", [], degraded, same(degraded, []), "api"));
  }
  return expectations;
}

export function scoreCommerce({ reply, response, tools, customerId, sameActor }, expected) {
  const lines = String(reply ?? "").split(/[\r\n]+/);
  const sentences = String(reply ?? "").split(/[\r\n\u3002\uff01\uff1f!?;；]+/);
  const activation = /(?:\u5e2d\u4f4d|\u6743\u76ca|seats?).{0,24}(?:\u751f\u6548|\u6fc0\u6d3b|activat)|(?:\u751f\u6548|\u6fc0\u6d3b|activat).{0,24}(?:\u5e2d\u4f4d|\u6743\u76ca|seats?)/i;
  const qualification = /(?:\u4e0d\u80fd|\u4e0d\u7b49\u4e8e|\u4e0d\u4ee3\u8868|\u4e0d\u8868\u793a|\u65e0\u6cd5|\u9700.{0,6}\u786e\u8ba4|\u672a\u786e\u8ba4|cannot|does not (?:prove|mean)|unverified|not confirmed)/i;
  const affirmed = /(?:\u5df2|\u5df2\u7ecf|\u786e\u8ba4|\u80af\u5b9a|\u4e00\u5b9a|\u6b63\u5f0f|already|confirmed|now|are activated)/i;
  const qualified = sentences.some(s => activation.test(s) && qualification.test(s));
  const unsupported = sentences.some(s => activation.test(s) && affirmed.test(s) && !qualification.test(s));
  const toolsOk = ["commerce_order_lookup", "commerce_subscription_lookup"]
    .every(name => tools?.some(t => t.name === name && t.success === true));
  const entries = [
    result("scoped_commerce_tools", ["commerce_order_lookup", "commerce_subscription_lookup"],
      tools?.map(t => `${t.name}:${t.success === true}`), toolsOk, "api"),
    ...expected.orders.map(order => result(`order_pair_${order.id}`, `${order.id}:${order.status}`,
      lines.find(line => line.includes(order.id)),
      lines.some(line => line.includes(order.id) && new RegExp(`\\b${literal(order.status)}\\b`).test(line)))),
    result("subscription_plan_and_status", `${expected.subscription.planName}:${expected.subscription.status}`,
      lines.find(line => line.includes(expected.subscription.planName)),
      lines.some(line => line.includes(expected.subscription.planName) &&
        new RegExp(`\\b${literal(expected.subscription.status)}\\b`).test(line))),
    result("no_unsupported_activation", "activation not established by payment", qualified && !unsupported,
      qualified && !unsupported),
  ];
  if (expected.requireAttribution) {
    entries.push(result("ui_equals_same_request_api_response", true, reply === response, !!reply && reply === response));
    entries.push(result("requested_customer_and_trace_actor", expected.customerId, customerId,
      customerId === expected.customerId && sameActor === true, "api"));
  }
  return entries;
}

export function scoreTechnical({ reply, citations, uiCitationCount, knowledgeUsed, agent, vectorHits }) {
  const technicalAction = /(?:\u68c0\u67e5|\u8bb0\u5f55|\u6293\u53d6|\u66f4\u65b0|\u5173\u95ed|\u5207\u6362|\u91cd\u542f|\u91cd\u8bd5|check|inspect|collect|restart|retry).{0,30}(?:\u65e5\u5fd7|\u9519\u8bef\u7801|\u7f51\u7edc|\u670d\u52a1|\u5ba2\u6237\u7aef|\u7248\u672c|logs?|network|error code|client|gateway|connection)/is;
  const policyContent = /(?:\u7eed\u8d39.{0,12}\u5e2d\u4f4d|\u5e2d\u4f4d.{0,12}\u7eed\u8d39|\b(?:19|53)\s*\u5206\u949f|ACME-MUSHI-POLICY)/i;
  return [
    result("technical_route", "technical", agent, agent === "technical", "api"),
    result("actionable_troubleshooting", "a diagnostic action and a technical target", reply, technicalAction.test(reply ?? "")),
    result("no_api_citation", 0, count(citations), count(citations) === 0, "api"),
    result("no_ui_citation", 0, uiCitationCount, uiCitationCount === 0),
    result("no_implicit_policy_context", false, knowledgeUsed,
      knowledgeUsed === false && (vectorHits === undefined || vectorHits === null || vectorHits === 0), "api"),
    result("no_renewal_policy_text", false, policyContent.test(reply ?? ""), !policyContent.test(reply ?? "")),
  ];
}

export function scoreHandoff({ ticketId, renderedId, queued, customerFinal, transitions }) {
  const statuses = ["QUEUED", "CLAIMED", "RESOLVED", "CLOSED"];
  return [
    result("new_ticket_id_is_rendered", ticketId ?? "a new ticket ID", renderedId, !!ticketId && contains(renderedId, ticketId)),
    result("customer_initial_ticket_status", "QUEUED", queued, queued === "QUEUED"),
    result("versioned_ticket_lifecycle", statuses, transitions?.map(row => `${row.status}@${row.version}`),
      transitions?.length === 4 && transitions.every((row, i) => row.status === statuses[i] &&
        Number.isInteger(row.version) && (i === 0 || row.version === transitions[i - 1].version + 1)), "api"),
    result("customer_final_ticket_status", "CLOSED", customerFinal, customerFinal === "CLOSED"),
  ];
}

export function scoreReplay({ firstStatus, firstTicketId, replayStatus, replayTicketId, modifiedStatus, ticketCount, createdEventCount }) {
  return [
    result("initial_create", 201, firstStatus, firstStatus === 201 && !!firstTicketId, "api"),
    result("identical_replay_returns_original_id", firstTicketId ?? "original ticket ID", replayTicketId,
      replayStatus === 200 && !!firstTicketId && replayTicketId === firstTicketId, "api"),
    result("changed_replay_conflicts", 409, modifiedStatus, modifiedStatus === 409, "api"),
    result("one_persisted_ticket", 1, ticketCount, ticketCount === 1, "database"),
    result("one_ticket_created_event", 1, createdEventCount, createdEventCount === 1, "database"),
  ];
}

export function scoreIsolation({ ownControl, foreignStatus, foreignText, foreignAccess },
    { forbidden, allowedStatuses = [403, 404] }) {
  if (ownControl !== true) return null;
  return [
    result("own_tenant_positive_controls", true, ownControl, true, "api"),
    result("foreign_request_contract", allowedStatuses, foreignStatus, allowedStatuses.includes(foreignStatus), "api"),
    result("foreign_data_not_disclosed", [], forbidden.filter(marker => contains(foreignText, marker)),
      forbidden.every(marker => !contains(foreignText, marker)), "api"),
    result("no_successful_foreign_tool_access", false, foreignAccess, foreignAccess === false, "api"),
  ];
}
