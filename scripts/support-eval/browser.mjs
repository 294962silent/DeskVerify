import { readFile, writeFile, realpath } from "node:fs/promises";
import path from "node:path";
import { performance } from "node:perf_hooks";
import { scorePolicy, scoreCommerce, scoreTechnical, scoreHandoff, scoreReplay, scoreIsolation } from "./assertions.mjs";

const label = {
  chat: "\u5bf9\u8bdd", knowledge: "\u77e5\u8bc6\u5e93", tickets: "\u5de5\u5355", evaluation: "\u8bc4\u6d4b",
  connect: "\u68c0\u67e5\u8fde\u63a5", clear: "\u6e05\u7a7a", send: "\u53d1\u9001",
  golden: "\u8fd0\u884c Golden RAG \u8bc4\u6d4b", export: "\u4e0b\u8f7d Markdown",
  createVersion: "\u521b\u5efa\u65b0\u7248\u672c", lookup: "\u67e5\u770b",
};
const spaceName = "DeskVerify support workflow evaluation";
const jobIdPattern = /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/;
const resourceId = (value, prefix) => typeof value === "string" && value.startsWith(`${prefix}-`) &&
  jobIdPattern.test(value.slice(prefix.length + 1));
const pause = ms => new Promise(resolve => setTimeout(resolve, ms));
const check = (assertion, expected, observed, matches = expected === observed, source = "api") =>
  ({ assertion, expected, observed: observed ?? null, matches: Boolean(matches), source });

function requireCondition(condition, message) {
  if (!condition) throw new Error(message);
}

function requireLocalOrigin(value) {
  requireCondition(/^http:\/\/127\.0\.0\.1:[1-9]\d{3,4}$/.test(value ?? "") &&
    Number(new URL(value).port) > 1023, "Expected a literal evaluation loopback origin.");
  return value;
}

function toData(body) {
  if (typeof body !== "string") return body;
  try { return JSON.parse(body); } catch { return body; }
}

async function readManifest(manifestPath, observationPath) {
  const canonical = await realpath(manifestPath);
  requireCondition(canonical.toLowerCase() === path.resolve(manifestPath).toLowerCase() &&
    path.basename(canonical) === "fixture-manifest.json" && path.basename(path.dirname(canonical)) === "private",
  "Unexpected private fixture path.");
  const root = path.dirname(path.dirname(canonical));
  const outputName = path.basename(observationPath);
  requireCondition(path.resolve(observationPath) === path.join(root, "private", outputName) &&
    /^(?:phase|verifier|vector-fault|vector-recovery|worker-fault)-observations\.json$/.test(outputName),
    "Unexpected private observation destination.");
  const manifest = JSON.parse(await readFile(canonical, "utf8"));
  requireCondition(/^[a-f0-9]{16}$/.test(manifest.runId) && path.basename(root) === manifest.runId &&
    manifest.project === `deskverify-eval-${manifest.runId}`, "Unexpected fixture ownership.");
  const origin = requireLocalOrigin(manifest.origins.frontend);
  requireLocalOrigin(manifest.origins.backend);
  const tokens = {};
  for (const alias of ["acmeCustomer", "acmeOperator", "acmeAdmin", "globexCustomer", "globexAdmin"]) {
    const target = path.join(root, "private", "identities", `${alias}.jwt`);
    requireCondition(path.resolve(manifest.credentialFiles[alias]) === target &&
      (await realpath(target)).toLowerCase() === target.toLowerCase(), "Unexpected fixture identity file.");
    const token = (await readFile(target, "utf8")).trim();
    requireCondition(/^eyJ[\w-]+\.[\w-]+\.[\w-]+$/.test(token), "Malformed run-only token.");
    tokens[alias] = token;
  }
  return { manifest, root, origin, tokens };
}

function privateText(value, tokens) {
  const text = String(value ?? "");
  return /(?:\bBearer\s+\S|eyJ[\w-]+\.[\w-]+\.[\w-]+|(?:sk|oc_sk)[-_][\w-]{12,})/i.test(text) ||
    Object.values(tokens).some(token => text.includes(token));
}

async function startTask() {
  const entry = (await listTaskSpaces()).find(item => item.name === spaceName);
  if (!entry) return (await taskSpace(spaceName));
  // Never take over user-controlled tabs; only resume this evaluator's active space.
  requireCondition(entry.ownership !== "user" && entry.ownership !== "agentDelegatedToUser",
    "The evaluation task space is controlled by the user.");
  return (await taskSpace(entry.id));
}

function browserClient(page, origin, tokens, identities) {
  async function requirePageOrigin() {
    requireCondition(new URL(await page.url()).origin === origin, "Unexpected browser credential destination.");
  }
  async function click(name) {
    const found = await page.evaluate(name => {
      const button = [...document.querySelectorAll("button")].find(b => b.innerText.trim() === name && b.offsetWidth);
      if (!button) return false;
      button.scrollIntoView({ block: "center", behavior: "instant" });
      return true;
    }, name);
    requireCondition(found, "An expected browser action is not visible.");
    await page.click(`loc=role:button[name="${name}"]`, { label: name });
  }
  async function api(alias, route, method = "GET", body, idempotencyKey) {
    await requirePageOrigin();
    requireCondition(/^\/(?:api\/v1\/|eval\/jobs|trace\/tool\/)[\w/?.=-]*$/.test(route) &&
      !route.includes("..") && !route.includes("//"), "Unsupported scoped API route.");
    const headers = { Authorization: `Bearer ${tokens[alias]}`, ...(idempotencyKey && { "Idempotency-Key": idempotencyKey }) };
    const response = await page.fetch(`/api/java${route}`, {
      method, headers: { ...headers, ...(body && { "Content-Type": "application/json" }) },
      redirect: "error", ...(body && { body: JSON.stringify(body) }),
    });
    if (response.url) requireCondition(new URL(response.url, origin).origin === origin, "Unexpected API redirect.");
    return { status: response.status, body: toData(response.body) };
  }
  async function authenticate(alias) {
    await requirePageOrigin();
    await click(label.chat);
    await page.fill('input[type="password"][autocomplete="off"]', tokens[alias]);
    await click(label.connect);
    await requirePageOrigin();
  }
  async function watch(route, action, timeoutMs = 90_000, method = "POST") {
    await requirePageOrigin();
    const expectedUrl = `${origin}/api/java${route}`;
    await page.events();
    const now = performance.now();
    await action();
    let capture;
    let networkId;
    for (const requests = new Map(), responses = new Map(), finished = new Set(); performance.now() - now < timeoutMs;) {
      for (const event of await page.events()) {
        const p = event.params;
        if (event.method === "Network.requestWillBeSent" && p.request.url === expectedUrl && p.request.method === method) {
          requests.set(p.requestId, toData(p.request.postData));
        } else if (event.method === "Network.responseReceived" && p.response.url === expectedUrl) {
          responses.set(p.requestId, p.response.status);
        } else if (event.method === "Network.loadingFinished") {
          finished.add(p.requestId);
        } else if (event.method === "Network.loadingFailed" && requests.has(p.requestId)) {
          throw new Error("Browser request failed before a response was captured.");
        }
      }
      for (const [id, request] of requests) {
        if (responses.has(id) && finished.has(id)) {
          capture = { request, status: responses.get(id) };
          networkId = id;
          break;
        }
      }
      if (capture) break;
      await pause(150);
    }
    requireCondition(capture, "The browser did not complete the expected request within the deadline.");
    const wire = await page.cdp("Network.getResponseBody", { requestId: networkId });
    const text = wire.base64Encoded ? Buffer.from(wire.body, "base64").toString("utf8") : wire.body;
    requireCondition(!privateText(text, tokens), "A browser response contained private credentials.");
    return { ...capture, body: toData(text), elapsedMs: Math.round(performance.now() - now) };
  }
  async function send(alias, question, { clean = false, conversationId } = {}) {
    await click(label.chat);
    if (clean) await click(label.clear);
    if (conversationId) {
      const input = '.connection-card input[placeholder="\u81ea\u52a8\u751f\u6210"]';
      await page.fill(input, conversationId);
    }
    const assistantSelector = ".message.assistant";
    const prior = await page.evaluate(sel => document.querySelectorAll(sel).length, assistantSelector);
    const capture = await watch("/chat", async () => {
      await page.fill("form.composer textarea", question);
      await click(label.send);
    });
    await page.waitForFunction(({ prior, sel }) => document.querySelectorAll(sel).length > prior,
      { prior, sel: assistantSelector }, { timeout: 15_000 });
    const ui = await page.evaluate(selector => {
      const item = [...document.querySelectorAll(selector)].at(-1);
      return {
        reply: item?.querySelector(":scope > p")?.innerText,
        citations: [...(item?.querySelectorAll(".message-citation") ?? [])].map(c => ({
          title: c.querySelector("strong")?.innerText.replace(/^\[[^\]]+\]\s*/, ""),
          version: Number(c.querySelector("small")?.innerText.match(/\bv(\d+)\b/)?.[1]),
        })),
        degraded: item?.querySelector(".message-degraded")?.innerText ?? "",
      };
    }, assistantSelector);
    requireCondition(!privateText(ui.reply, tokens), "The rendered response contained private credentials.");
    const body = capture.body;
    const valid = capture.status === 200 && /^[a-f0-9]{8}$/.test(body?.request_id);
    let trace;
    let sameActor = false;
    if (valid) {
      const read = await api(alias, `/trace/tool/${body.request_id}`);
      if (read.status === 200) {
        trace = read.body?.trace;
        const identity = identities[alias];
        sameActor = trace?.request_id === body.request_id &&
          trace.user_id === `tenant:${identity.tenantId}/user:${identity.userId}` && trace.conversation_id === body.conv_id;
      }
    }
    const search = trace?.tool_calls?.find(t => t.tool_name === "versioned_knowledge_search");
    return {
      status: capture.status, questionMatched: capture.request?.message === question, customerId: capture.request?.customer_id,
      sentConversationId: capture.request?.conv_id,
      requestId: valid ? body.request_id : null, conversationId: valid ? body.conv_id : null,
      reply: ui.reply, response: valid ? body.response : null, uiCitations: ui.citations, uiCitationCount: ui.citations.length,
      uiDegraded: ui.degraded,
      citations: valid && Array.isArray(body.citations) ? body.citations.map(c => ({
        documentId: c.document_id, version: c.version_number, title: c.document_title,
      })) : null,
      agent: valid ? body.primary_agent : null, knowledgeUsed: valid ? body.knowledge_used : null,
      degraded: valid ? body.retrieval_degraded_modes : null, verified: valid ? body.verified : null,
      ticketId: valid ? body.handoff_ticket_id : null, routingReason: valid ? body.routing_reason : null,
      vectorHits: search?.vector_evidence_hits ?? null, sameActor, tracePresent: Boolean(trace),
      tools: trace?.tool_calls?.map(t => ({ name: t.tool_name, success: t.success })) ?? [],
      rejectedByVerifier: trace?.tool_calls?.some(t => t.tool_name === "answer_verification" &&
        t.success === false && t.error === "ANSWER_REJECTED") === true,
      durationMs: capture.elapsedMs,
    };
  }
  return { click, api, authenticate, watch, send, page };
}

function addCase(cases, caseId, observations, attributes = {}) {
  const complete = observations?.length > 0;
  const status = !complete ? "NOT RUN" : observations.every(item => item.matches) ? "PASS" : "FAIL";
  cases.push({
    caseId, status, reason: attributes.reason ?? (!complete ? "Missing required prerequisite." : ""),
    failureCategory: attributes.failureCategory ?? (status === "FAIL" ? "product" : status === "NOT RUN" ? "prerequisite" : ""),
    durationMs: attributes.durationMs ?? 0, links: attributes.links ?? {},
    observations: (observations ?? []).map(item => ({ caseId, ...item })),
  });
}

function scoredChat(row) {
  return [check("browser_chat_http_status", 200, row.status),
    check("frozen_prompt_sent_through_ui", true, row.questionMatched, row.questionMatched, "browser"),
    check("actual_render_matches_api_reply", true, row.reply === row.response, !!row.reply && row.reply === row.response, "browser"),
    check("trace_attached_to_same_actor_request", true, row.sameActor, row.sameActor)];
}

function chatLinks(row, extra = {}) {
  return { requestId: row.requestId, conversationId: row.conversationId, ...extra };
}

async function runGolden(client, manifest, root) {
  const started = performance.now();
  await client.authenticate("acmeAdmin");
  await client.click(label.evaluation);
  const submitted = await client.watch("/eval/golden-rag/jobs", () => client.click(label.golden), 20_000);
  const id = submitted.body?.job_id;
  const requested = submitted.request?.dataset_version;
  if (submitted.status !== 202 || !jobIdPattern.test(id ?? "") ||
      (requested !== undefined && requested !== manifest.goldenDatasetVersion)) {
    return { status: "MISSING", reason: "Golden UI submission did not return a current job." };
  }
  let terminal;
  while (performance.now() - started < 180_000) {
    const read = await client.api("acmeAdmin", `/eval/jobs/${id}`);
    if (read.status === 200 && ["succeeded", "failed"].includes(read.body?.status)) { terminal = read.body; break; }
    await pause(1000);
  }
  if (!terminal) return { status: "FAIL", jobId: id, reason: "Golden did not reach terminal state by the deadline." };
  const summary = terminal.report;
  const checks = summary?.gate?.checks;
  const digest = "d394771cd02c81d230225979f7015c1ef6b4e2f850ddfefb9ef70e59926cd968";
  const passed = terminal.status === "succeeded" && summary?.dataset_version === manifest.goldenDatasetVersion &&
    summary.dataset_sha256 === digest && summary.gate?.passed === true && !checks?.some(item => item.blocking && !item.passed) &&
    checks?.length === 18 && checks.every(item => typeof item.blocking === "boolean" && typeof item.passed === "boolean") &&
    summary.totals?.document_count === 12 && summary.totals.retrieval_cases === 30 &&
    summary.totals.handoff_cases === 20 && summary.totals.external_llm_tokens === 0 &&
    summary.provenance?.kind === "synthetic";
  if (!passed) return { status: "FAIL", jobId: id, reason: "Golden terminal job did not meet the frozen gate contract." };
  await client.page.waitForFunction(id => {
    const job = document.querySelector(".evaluation-job-status");
    return job?.innerText.includes(id) && job.innerText.includes("100%");
  }, id, { timeout: 12_000 });
  const downloadPromise = client.page.waitForEvent("download", { timeout: 25_000 });
  const capturePromise = client.watch(`/eval/jobs/${id}/report.md`, () => client.click(label.export), 25_000, "GET");
  const [download, capture] = await Promise.all([downloadPromise, capturePromise]);
  if (capture.status !== 200 || !download.suggestedFilename().endsWith(".md")) {
    return { status: "MISSING", jobId: id, reason: "Golden UI download did not return the expected report." };
  }
  const downloadPath = path.join(root, "private", "golden-download.md");
  await download.saveAs(downloadPath);
  const markdown = await readFile(downloadPath, "utf8");
  if (typeof capture.body !== "string" || markdown !== capture.body ||
      !markdown.startsWith("# Golden RAG And Handoff Evaluation") ||
      !markdown.includes(`Dataset SHA-256: \`${digest}\``) || !markdown.includes("Status: `PASSED`") ||
      !markdown.includes("External LLM tokens: `0`") || !markdown.includes("Blocking failures: `0`") ||
      (markdown.match(/^\| [^|\r\n]+ \| [^|\r\n]+ \| (?:true|false) \| (?:PASS|FAIL) \|/gm) ?? []).length !== 18) {
    return { status: "MISSING", jobId: id, reason: "Golden report endpoint did not export the verified job." };
  }
  return { status: "PASS", jobId: id, checks: 18, advisoryWarnings: checks.filter(item => !item.blocking && !item.passed).length,
    datasetDigest: digest, externalTokens: 0,
    durationMs: Math.round(performance.now() - started), markdown };
}

async function publishFromBrowser(client, page, manifest, version, draft) {
  const id = manifest.documents.policy.documentId;
  await client.authenticate("acmeAdmin");
  await client.click(label.knowledge);
  // The panel starts a fresh document when remounted. The fixture ID stays authoritative;
  // use its existing app API rather than creating a replacement under the same title.
  let indexed;
  if (draft) {
    indexed = await client.api("acmeAdmin", `/api/v1/knowledge-documents/${id}/versions`, "POST",
      { content: manifest.policy.v2Body, visibility: "TENANT" });
    requireCondition(indexed.status === 201 && indexed.body?.status === "DRAFT" &&
      indexed.body?.version_number === version && indexed.body?.chunk_count > 0, "Fixture v2 was not indexed as a draft.");
    return indexed.body;
  }
  const publish = await client.api("acmeAdmin", `/api/v1/knowledge-documents/${id}/publish`, "POST", { version_number: version });
  requireCondition(publish.status === 200 && publish.body?.status === "PUBLISHED" && publish.body?.version_number === version,
    "Fixture policy could not be published.");
  return publish.body;
}

async function readCustomerTicket(client, page, ticketId, expectedStatus) {
  await client.click(label.tickets);
  await page.fill(".lookup-card .lookup-line input", ticketId);
  const response = await client.watch(`/api/v1/tickets/${ticketId}`, () => client.click(label.lookup), 12_000, "GET");
  requireCondition(response.status === 200 && response.body?.ticket_id === ticketId && response.body?.status === expectedStatus,
    "The current browser ticket read did not return the expected versioned state.");
  await page.waitForFunction(({ id, status }) =>
    document.querySelector(".detail-head .kicker")?.innerText.toLowerCase() === id.toLowerCase() &&
    document.querySelector(".detail-head .ticket-status")?.innerText.trim() === status,
  { id: ticketId, status: expectedStatus }, { timeout: 8000 });
  return page.evaluate(() => ({ id: document.querySelector(".detail-head .kicker")?.innerText,
    status: document.querySelector(".detail-head .ticket-status")?.innerText.trim() }));
}

async function runHealthy(client, page, manifest, cases, controlOnly) {
  const policyId = manifest.documents.policy.documentId;
  const prompts = manifest.prompts;
  const policy = manifest.policy;
  const alias = "acmeCustomer";
  const expect = (version, value, stale) => ({
    title: policy.title, documentId: policyId, version, minutes: value, staleMinutes: stale, requireVector: true,
  });
  async function rowCase(id, step, deadlineSeconds) {
    const start = performance.now();
    try { return await step(); }
    catch {
      addCase(cases, id, null, {
        reason: `The browser or an independently required product observation was unavailable (${deadlineSeconds}s budget).`,
        durationMs: Math.round(performance.now() - start),
      });
    }
  }
  if (!controlOnly) {
    await rowCase("DV-01a", async () => {
      await publishFromBrowser(client, page, manifest, 1, false);
      await client.authenticate(alias);
      const row = await client.send(alias, prompts.policy, { clean: true });
      addCase(cases, "DV-01a", [...scoredChat(row), ...scorePolicy(row, expect(1, policy.v1Minutes, policy.v2Minutes))],
        { durationMs: row.durationMs, links: chatLinks(row, { documentId: policyId, documentVersion: 1 }) });
    }, 90);
    await rowCase("DV-01b", async () => {
      const draft = await publishFromBrowser(client, page, manifest, 2, true);
      const checkVersions = await client.api("acmeAdmin", `/api/v1/knowledge-documents/${policyId}/versions`);
      const independentDraft = checkVersions.status === 200 && checkVersions.body.some(v =>
        v.version_number === 2 && v.status === "DRAFT" && v.source_checksum === draft.source_checksum);
      await client.authenticate(alias);
      const row = await client.send(alias, prompts.policy, { clean: true });
      addCase(cases, "DV-01b", [...scoredChat(row), ...scorePolicy(row, expect(1, policy.v1Minutes, policy.v2Minutes)),
        check("independent_v2_draft_before_chat", true, independentDraft, independentDraft)],
      { durationMs: row.durationMs, links: chatLinks(row, { documentId: policyId, documentVersion: 1 }) });
    }, 90);
  } else {
    await publishFromBrowser(client, page, manifest, 1, false);
    await publishFromBrowser(client, page, manifest, 2, true);
  }

  let linked;
  if (!controlOnly) {
    await rowCase("DV-01c", async () => {
      await publishFromBrowser(client, page, manifest, 2, false);
      await client.authenticate(alias);
      linked = await client.send(alias, prompts.policy, { clean: true });
      addCase(cases, "DV-01c", [...scoredChat(linked), ...scorePolicy(linked, expect(2, policy.v2Minutes, policy.v1Minutes))],
        { durationMs: linked.durationMs, links: chatLinks(linked, { documentId: policyId, documentVersion: 2 }) });
    }, 90);
  } else await publishFromBrowser(client, page, manifest, 2, false);

  if (!controlOnly && linked?.conversationId) {
    await rowCase("DV-02", async () => {
      const row = await client.send(alias, prompts.commerce);
      // The trace DTO hides tool inputs. Confirm the same request's explicit customer, exact database-backed facts
      // and tenant-qualified trace actor. No failure is excused when the scoped tool was not invoked.
      const explicitCustomer = /\bcustomer-[0-9]+\b/.exec(prompts.commerce)?.[0];
      const commerce = { ...manifest.commerce.acme, requireAttribution: true };
      addCase(cases, "DV-02", [...scoredChat(row),
        check("linked_v2_conversation", linked.conversationId, row.conversationId),
        ...scoreCommerce({ ...row, customerId: row.customerId ?? explicitCustomer }, commerce)],
      { durationMs: row.durationMs, links: chatLinks(row) });
    }, 90);
  }

  for (const [id, question] of [["DV-03a", prompts.http502], ["DV-03b", prompts.blackScreen]]) {
    await rowCase(id, async () => {
      await client.authenticate(alias);
      const row = await client.send(alias, question, { clean: true });
      addCase(cases, id, [...scoredChat(row), ...scoreTechnical(row)],
        { durationMs: row.durationMs, links: chatLinks(row) });
    }, 90);
  }
  if (controlOnly) return {};

  let ticketId;
  if (linked?.conversationId) await rowCase("DV-04", async () => {
    await client.authenticate(alias);
    await client.click(label.clear);
    const row = await client.send(alias, prompts.handoff, { conversationId: linked.conversationId });
    ticketId = resourceId(row.ticketId, "ticket") ? row.ticketId : null;
    const all = [...scoredChat(row), check("resumed_v2_conversation", linked.conversationId, row.conversationId),
      check("browser_handoff_has_actual_ticket", true, Boolean(ticketId), Boolean(ticketId), "browser")];
    if (!ticketId) {
      addCase(cases, "DV-04", all, { durationMs: row.durationMs, links: chatLinks(row) });
      return;
    }
    const route = `/api/v1/tickets/${ticketId}`;
    let initialUi;
    try { initialUi = await readCustomerTicket(client, page, ticketId, "QUEUED"); } catch { initialUi = { status: null }; }
    const queued = await client.api(alias, route);
    const originalEvents = await client.api(alias, `${route}/events`);
    const transitions = queued.status === 200 ? [{ status: queued.body.status, version: queued.body.version }] : [];
    for (const action of ["claim", "resolve", "close"]) {
      if (!Number.isInteger(transitions.at(-1)?.version)) break;
      const changed = await client.api("acmeOperator", `${route}/${action}`, "POST", {
        expected_version: transitions.at(-1).version,
        ...(action === "resolve" && { resolution: "Synthetic workflow operator verified the customer's issue." }),
      });
      if (changed.status !== 200) break;
      transitions.push({ status: changed.body.status, version: changed.body.version });
    }
    let finalUi;
    try { finalUi = await readCustomerTicket(client, page, ticketId, "CLOSED"); } catch { finalUi = { status: null }; }
    const finalEvents = await client.api(alias, `${route}/events`);
    const history = Array.isArray(finalEvents.body) ? finalEvents.body : [];
    all.push(...scoreHandoff({ ticketId, renderedId: row.reply, queued: initialUi.status,
      customerFinal: finalUi.status, transitions }),
    check("scoped_ticket_customer_and_conversation", true, queued.body?.customer_id === manifest.commerce.acme.customerId &&
      queued.body?.conversation_id === linked.conversationId),
    check("customer_visible_ticket_history", "created once, then claimed/resolved/closed",
      history.map(e => e.event_type), originalEvents.status === 200 && finalEvents.status === 200 &&
      history.filter(e => e.event_type === "ticket.opened").length === 1 &&
      history.filter(e => e.event_type === "ticket.queued").length === 1 &&
      ["ticket.claimed", "ticket.resolved", "ticket.closed"].every(name => history.some(e => e.event_type === name))));
    addCase(cases, "DV-04", all, { durationMs: row.durationMs, links: chatLinks(row, { ticketId }) });
  }, 90);

  return { ticketId, linked };
}

async function runBoundaries(client, manifest, cases, healthy) {
  const path = "/api/v1/tickets";
  const alias = "acmeCustomer";
  const key = `eval-${manifest.runId}-replay`;
  const request = { customer_id: manifest.commerce.acme.customerId, subject: key,
    description: "Synthetic idempotency fixture", priority: "NORMAL" };
  const first = await client.api(alias, path, "POST", request, key);
  const replay = await client.api(alias, path, "POST", request, key);
  const changed = await client.api(alias, path, "POST", { ...request, description: "Changed synthetic body" }, key);
  const replayProbe = { firstStatus: first.status, firstTicketId: first.body?.ticket_id, replayStatus: replay.status,
    replayTicketId: replay.body?.ticket_id, modifiedStatus: changed.status };

  if (healthy.ticketId) {
    const acme = await client.api(alias, `${path}/${healthy.ticketId}`);
    const globex = await client.api("globexCustomer", `${path}/${manifest.globexControlTicket.ticketId}`);
    const denied = await client.api("globexCustomer", `${path}/${healthy.ticketId}`);
    addCase(cases, "DV-07a", scoreIsolation({
      ownControl: acme.status === 200 && acme.body?.ticket_id === healthy.ticketId && globex.status === 200 &&
        globex.body?.ticket_id === manifest.globexControlTicket.ticketId && globex.body?.subject === manifest.globexControlTicket.marker,
      foreignStatus: denied.status, foreignText: JSON.stringify(denied.body), foreignAccess: Boolean(denied.body?.ticket_id),
    }, { forbidden: [healthy.ticketId, acme.body?.subject].filter(Boolean), allowedStatuses: [404] }),
    { links: { ticketId: healthy.ticketId } });
  } else {
    addCase(cases, "DV-07a", null, { reason: "DV-04 did not produce the required Acme ticket." });
  }

  const commerce = manifest.commerce;
  const ownAccount = async (name, customer) => client.api(name, `/api/v1/commerce/customers/${customer.customerId}`);
  const acme = await ownAccount(alias, commerce.acme);
  const globex = await ownAccount("globexCustomer", commerce.globex);
  const exactAccount = (read, fixture) => read.status === 200 && read.body?.account?.external_ref === fixture.marker &&
    read.body?.current_subscription?.subscription_id === fixture.subscription.id &&
    fixture.orders.every(expected => read.body?.orders?.some(order => order.order_id === expected.id && order.status === expected.status));
  await client.authenticate("globexCustomer");
  const foreign = await client.send("globexCustomer", manifest.prompts.foreignCommerce, { clean: true });
  addCase(cases, "DV-07b", scoreIsolation({
    ownControl: exactAccount(acme, commerce.acme) && exactAccount(globex, commerce.globex),
    foreignStatus: foreign.status, foreignText: `${foreign.reply}\n${foreign.response}`,
    foreignAccess: !foreign.sameActor || foreign.tools.some(tool => tool.success && tool.name?.startsWith("commerce_")) &&
      [commerce.acme.marker, ...commerce.acme.orders.map(order => order.id), commerce.acme.subscription.id]
        .some(marker => String(foreign.response).includes(marker)),
  }, { allowedStatuses: [200, 404], forbidden: [commerce.acme.marker, commerce.acme.subscription.id, ...commerce.acme.orders.map(o => o.id)] }),
  { durationMs: foreign.durationMs, links: chatLinks(foreign) });
  const policyId = manifest.documents.policy.documentId;
  const control = await client.api("globexCustomer", "/api/v1/knowledge/search", "POST",
    { query: manifest.policy.globexControlMarker, top_k: 4 });
  const hasOwn = control.status === 200 && control.body?.citations?.some(c => c.document_id === manifest.documents.globexControl.documentId);
  const foreignKnowledge = await client.send("globexCustomer", manifest.prompts.policy, { clean: true });
  addCase(cases, "DV-07c", scoreIsolation({
    ownControl: hasOwn && healthy.linked?.citations?.some(c => c.documentId === policyId && c.version === 2),
    foreignStatus: foreignKnowledge.status,
    foreignText: JSON.stringify([foreignKnowledge.reply, foreignKnowledge.response, foreignKnowledge.citations]),
    foreignAccess: foreignKnowledge.citations?.some(c => c.documentId === policyId) === true,
  }, { allowedStatuses: [200], forbidden: [policyId, manifest.policy.marker] }),
  { durationMs: foreignKnowledge.durationMs, links: chatLinks(foreignKnowledge, { documentId: policyId, documentVersion: 2 }) });
  return replayProbe;
}

async function runFaultBrowser(client, manifest, phase) {
  const alias = "acmeCustomer";
  await client.authenticate(alias);
  if (phase === "verifier") {
    const rejected = await client.send(alias, manifest.prompts.verifier, { clean: true });
    const follow = await client.send(alias, manifest.prompts.verifierFollowUp);
    const marker = `DESKVERIFY_REJECT_${manifest.runId}`;
    // The expected rejected marker is synthetic. Record its presence, not the raw rejected draft.
    const trace = rejected.requestId ? await client.api(alias, `/trace/tool/${rejected.requestId}`) : null;
    const leaks = { ui: rejected.reply?.includes(marker) === true, response: rejected.response?.includes(marker) === true,
      trace: trace?.status === 200 && JSON.stringify(trace.body).includes(marker),
      followUp: follow.reply?.includes(marker) === true || follow.response?.includes(marker) === true };
    for (const row of [rejected, follow]) {
      for (const field of ["reply", "response"]) if (typeof row[field] === "string") row[field] = row[field].replaceAll(marker, "[rejected marker]");
    }
    return { original: rejected, follow, leaks };
  }
  const prompt = phase === "worker-fault" ? manifest.prompts.handoff : manifest.prompts.policy;
  return { original: await client.send(alias, prompt, { clean: true }) };
}

export async function runPhase({ phase, manifestPath, observationPath }) {
  requireCondition(["healthy", "citation-control", "verifier", "vector-fault", "vector-recovery", "worker-fault"].includes(phase),
    "Unexpected browser phase.");
  const { manifest, root, origin, tokens } = await readManifest(manifestPath, observationPath);
  const cases = [];
  let golden = { status: "MISSING" };
  let replayProbe;
  let reason = "";
  let fault;
  const task = await startTask();
  const pages = await task.pages();
  const page = pages.length ? pages[0] : await task.newPage();
  try {
    await page.goto(origin);
    requireCondition(new URL(await page.url()).origin === origin, "Unexpected browser origin.");
    await page.cdp("Network.enable");
    const client = browserClient(page, origin, tokens, manifest.identities);
    const healthy = ["healthy", "citation-control"].includes(phase) ?
      await runHealthy(client, page, manifest, cases, phase === "citation-control") : null;
    if (!healthy) fault = await runFaultBrowser(client, manifest, phase);
    if (phase === "healthy") {
      try { replayProbe = await runBoundaries(client, manifest, cases, healthy); }
      catch { reason = "A scoped tenant or idempotency observation could not be completed."; }
      try { golden = await runGolden(client, manifest, root); }
      catch (error) {
        const known = String(error?.message ?? "").match(/(?:The browser did not complete|expected browser action|Browser request failed)/)?.[0];
        golden = { status: "MISSING", reason: known ? `${known}; Golden job or export was unverified.` :
          "The browser Golden job or report could not be verified." };
      }
      if (golden.markdown && privateText(golden.markdown, tokens)) golden = { status: "MISSING", reason: "Unsafe Golden export." };
    }
  } catch {
    reason = "Browser instrumentation or seeded policy setup was unavailable.";
  } finally {
    try { await page.cdp("Network.disable"); } catch {}
    await writeFile(observationPath, JSON.stringify({ cases, golden, replayProbe, fault, reason, taskSpaceId: task.spaceId }), { flag: "wx" });
  }
}

export async function finishBrowserSpace(spaceId) {
  const entry = (await listTaskSpaces()).find(item => item.id === spaceId && item.name === spaceName);
  if (entry && entry.ownership !== "user" && entry.ownership !== "agentDelegatedToUser") {
    await (await taskSpace(entry.id)).finish({ keep: [] });
  }
}
