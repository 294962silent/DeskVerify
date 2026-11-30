const secretShape = /(?:\bBearer\s+\S|eyJ[\w-]+\.[\w-]+\.[\w-]+|(?:sk|oc_sk)[-_][\w-]{12,}|(?:api.key|password|authorization)\s*[:=]\s*\S)/i;
export const safeText = (text, privateValues = []) => typeof text === "string" && text.length <= 18000 &&
  !secretShape.test(text) && !privateValues.some(value => value && text.includes(value)) ? text : "[withheld unsafe text]";

export function selectObservation(observation, privateValues) {
  if (!observation) return null;
  const identifiers = (observation.citations ?? []).map(x => safeText(x, privateValues));
  return {
    status: observation.status === "ok" ? "ok" : "error",
    ...(observation.reason && { reason: safeText(observation.reason, privateValues) }),
    ...(typeof observation.reply === "string" && { reply: safeText(observation.reply, privateValues) }),
    citations: identifiers,
    ...(typeof observation.handoff === "boolean" && { handoff: observation.handoff }),
    ...(observation.ticketConfirmed === true && /^[a-z0-9-]{1,80}$/.test(observation.ticketId) &&
      { ticketId: observation.ticketId, ticketConfirmed: true }),
    ...(observation.requestId && /^[a-f0-9]{8}$/.test(observation.requestId) && { requestId: observation.requestId }),
    ...(observation.appEvidence && { appEvidence: observation.appEvidence.map(x => safeText(x, privateValues)) }),
    ...(observation.retrieval && { retrieval: {
      candidateIds: (observation.retrieval.candidateIds ?? []).map(x => safeText(x, privateValues)),
      actualCandidateIds: (observation.retrieval.actualCandidateIds ?? []).map(x => safeText(x, privateValues)),
      degradedModes: (observation.retrieval.degradedModes ?? []).map(x => safeText(x, privateValues)),
      topK: observation.retrieval.topK,
    } }),
    ...(Number.isInteger(observation.elapsedMs) && { elapsedMs: observation.elapsedMs }),
    ...(observation.providerCalls && { providerCalls: observation.providerCalls.map(call => ({
      operation: safeText(call.operation, privateValues), model: safeText(call.model, privateValues),
      ok: call.ok === true, inputTokens: call.inputTokens, outputTokens: call.outputTokens,
      temperature: call.temperature ?? null, maxTokens: call.maxTokens ?? null,
      ...(Number.isInteger(call.httpStatus) && { httpStatus: call.httpStatus }),
    })) }),
  };
}
