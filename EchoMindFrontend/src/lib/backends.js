import { authorizedFetch } from './auth.js'
import { normalizeChatRagFields } from './rag.js'
import {
  buildGoldenRagEvaluationRequest,
  DEFAULT_GOLDEN_DATASET,
} from './goldenEvaluation.js'

export class BackendRequestError extends Error {
  constructor(response, data) {
    super(`${response.status} ${response.statusText}: ${
      typeof data === 'string' ? data : JSON.stringify(data)
    }`)
    this.name = 'BackendRequestError'
    this.status = response.status
    this.statusText = response.statusText
    this.code = data?.code || ''
    this.data = data
  }
}

const DEFAULT_BACKENDS = {
  java: {
    id: 'java',
    label: 'DeskVerify',
    baseUrl: runtimeConfig().javaApiUrl || import.meta.env?.VITE_JAVA_API_URL || '/api/java',
    port: '8080'
  }
}

export function createInitialSettings() {
  const saved = readSettings()
  return {
    backend: 'java',
    userId: saved.userId || 'u1001',
    conversationId: saved.conversationId || '',
    endpoints: {
      java: saved.endpoints?.java || DEFAULT_BACKENDS.java.baseUrl
    }
  }
}

export function saveSettings(settings) {
  localStorage.setItem('echomind.frontend.settings', JSON.stringify(settings))
}

export function backendMeta(type, settings) {
  const meta = DEFAULT_BACKENDS.java
  return {
    ...meta,
    baseUrl: normalizeBaseUrl(settings.endpoints.java || meta.baseUrl)
  }
}

export async function requestHealth(type, settings) {
  return requestJson(type, backendMeta(type, settings).baseUrl, '/health')
}

export async function requestMe(type, settings) {
  return requestJson(type, backendMeta(type, settings).baseUrl, '/api/v1/auth/me')
}

export async function requestConversations(type, settings, { limit = 20, cursor = '' } = {}) {
  const params = new URLSearchParams({ limit: String(limit) })
  if (cursor) params.set('cursor', cursor)
  return requestJson(
    type,
    backendMeta(type, settings).baseUrl,
    `/api/v1/conversations?${params}`
  )
}

export async function requestConversationMessages(
  type,
  settings,
  conversationId,
  { limit = 50, cursor = '' } = {}
) {
  const params = new URLSearchParams({ limit: String(limit) })
  if (cursor) params.set('cursor', cursor)
  return requestJson(
    type,
    backendMeta(type, settings).baseUrl,
    `/api/v1/conversations/${encodeURIComponent(conversationId)}/messages?${params}`
  )
}

export async function deleteConversation(type, settings, conversationId) {
  return requestJson(
    type,
    backendMeta(type, settings).baseUrl,
    `/api/v1/conversations/${encodeURIComponent(conversationId)}`,
    { method: 'DELETE' }
  )
}

export async function requestMonitor(type, settings) {
  return requestJson(type, backendMeta(type, settings).baseUrl, '/monitor')
}

export async function requestSkills(type, settings) {
  return requestJson(type, backendMeta(type, settings).baseUrl, '/skills')
}

export async function reloadSkills(type, settings) {
  return requestJson(type, backendMeta(type, settings).baseUrl, '/skills/reload', { method: 'POST' })
}

export async function requestKnowledgeStats(type, settings) {
  return requestJson(type, backendMeta(type, settings).baseUrl, '/knowledge/stats')
}

export async function startEvaluation(type, settings, body = null) {
  return requestJson(type, backendMeta(type, settings).baseUrl, '/eval/jobs', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: body ? JSON.stringify(body) : undefined
  })
}

export async function requestEvaluationJob(type, settings, jobId) {
  return requestJson(type, backendMeta(type, settings).baseUrl, `/eval/jobs/${encodeURIComponent(jobId)}`)
}

export async function requestEvaluationJobs(type, settings, limit = 1) {
  return requestJson(type, backendMeta(type, settings).baseUrl, `/eval/jobs?limit=${encodeURIComponent(limit)}`)
}

export async function startGoldenRagEvaluation(
  type,
  settings,
  datasetVersion = DEFAULT_GOLDEN_DATASET,
) {
  return requestJson(
    type,
    backendMeta(type, settings).baseUrl,
    '/eval/golden-rag/jobs',
    {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(buildGoldenRagEvaluationRequest(datasetVersion)),
    },
  )
}

export async function requestGoldenRagMarkdown(type, settings, jobId) {
  const url = `${normalizeBaseUrl(backendMeta(type, settings).baseUrl)}` +
    `/eval/jobs/${encodeURIComponent(jobId)}/report.md`
  const response = await authorizedFetch(url, type, {})
  const text = await response.text()
  if (!response.ok) {
    throw new BackendRequestError(response, text)
  }
  return text
}

export async function requestSearch(type, settings, query, topK = 5) {
  const params = new URLSearchParams({ query, top_k: String(topK) })
  return requestJson(type, backendMeta(type, settings).baseUrl, `/search?${params}`, { method: 'POST' })
}

export async function requestChat(type, settings, message, customerId) {
  const meta = backendMeta(type, settings)
  const payload = buildChatPayload(settings, message, customerId)
  const raw = await requestJson(type, meta.baseUrl, '/chat', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(payload)
  })
  return normalizeChatResponse(type, raw)
}

export async function requestToolTrace(type, settings, requestId) {
  if (!requestId) return null
  const raw = await requestJson(type, backendMeta(type, settings).baseUrl, `/trace/tool/${encodeURIComponent(requestId)}`)
  return normalizeToolTraceResponse(raw)
}

export async function addKnowledge(type, settings, documents) {
  return requestJson(type, backendMeta(type, settings).baseUrl, '/knowledge/add', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ documents })
  })
}

export async function uploadKnowledge(type, settings, file) {
  const form = new FormData()
  form.append('file', file)
  return requestJson(type, backendMeta(type, settings).baseUrl, '/knowledge/upload', {
    method: 'POST',
    body: form
  })
}

function buildChatPayload(settings, message, customerId) {
  return {
    message,
    conv_id: settings.conversationId || undefined,
    customer_id: customerId || undefined
  }
}

function normalizeChatResponse(type, raw) {
  const rag = normalizeChatRagFields(raw)
  return {
    backend: type,
    conversationId: raw.conv_id || raw.conversation_id || raw.conversationId || '',
    requestId: raw.request_id || raw.requestId || '',
    response: raw.response || '',
    intent: raw.intent || 'other',
    intentGroup: raw.intent_group || raw.intentGroup || 'other',
    agentType: raw.agent_type || raw.agentType || '',
    agentTypes: raw.agent_types || raw.agentTypes || [],
    primaryAgent: raw.primary_agent || raw.primaryAgent || '',
    supportingAgents: raw.supporting_agents || raw.supportingAgents || [],
    routingReason: raw.routing_reason || raw.routingReason || '',
    routingConfidence: Number(raw.routing_confidence ?? raw.routingConfidence ?? 0),
    entities: raw.entities || {},
    intentConfidence: Number(raw.intent_confidence ?? raw.intentConfidence ?? 0),
    intentSourceScores: raw.intent_source_scores || raw.intentSourceScores || {},
    escalated: Boolean(raw.escalated),
    handoffTicketId: raw.handoff_ticket_id || raw.handoffTicketId || '',
    latencyMs: Number(raw.latency_ms ?? raw.latencyMs ?? 0),
    knowledgeUsed: Boolean(raw.knowledge_used ?? raw.knowledgeUsed),
    citations: rag.citations,
    retrievalDegradedModes: rag.retrievalDegradedModes,
    verified: raw.verified,
    grounded: raw.grounded,
    raw
  }
}

function normalizeToolTraceResponse(raw) {
  const trace = raw?.trace || {}
  return {
    requestId: raw?.request_id || raw?.requestId || '',
    found: Boolean(raw?.found),
    trace: {
      ...trace,
      toolsUsed: trace.tools_used || trace.toolsUsed || [],
      toolCalls: trace.tool_calls || trace.toolCalls || []
    },
    raw
  }
}

export async function requestJson(
  type,
  baseUrl,
  path,
  options = {},
  authorizedFetchImpl = authorizedFetch
) {
  const url = `${normalizeBaseUrl(baseUrl)}${path}`
  const response = await authorizedFetchImpl(url, type, options)
  const text = await response.text()
  let data = null
  try {
    data = text ? JSON.parse(text) : null
  } catch {
    data = text
  }
  if (!response.ok) {
    throw new BackendRequestError(response, data)
  }
  return data
}

function normalizeBaseUrl(value) {
  return String(value || '').replace(/\/+$/, '')
}

function readSettings() {
  try {
    return JSON.parse(localStorage.getItem('echomind.frontend.settings') || '{}')
  } catch {
    return {}
  }
}

function runtimeConfig() {
  if (typeof window === 'undefined') return {}
  return window.__ECHOMIND_CONFIG__ || {}
}
