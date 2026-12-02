export const ACCESS_TOKEN_KEY = 'echomind_access_token'
export const REFRESH_TOKEN_KEY = 'echomind_refresh_token'

let authBaseUrl = '/api/java'
let expirationHandler = null
let refreshHandler = null
let refreshPromise = null

export function configureAuth({ baseUrl, onExpired, onRefreshed } = {}) {
  if (baseUrl) {
    authBaseUrl = String(baseUrl).replace(/\/+$/, '')
  }
  if (onExpired !== undefined) {
    expirationHandler = onExpired
  }
  if (onRefreshed !== undefined) {
    refreshHandler = onRefreshed
  }
}

export function getAccessToken(storage = globalThis.sessionStorage) {
  const token = storage?.getItem(ACCESS_TOKEN_KEY)?.trim()
  return token || ''
}

export function getRefreshToken(storage = globalThis.sessionStorage) {
  const token = storage?.getItem(REFRESH_TOKEN_KEY)?.trim()
  return token || ''
}

export function saveAccessToken(token, storage = globalThis.sessionStorage) {
  saveValue(ACCESS_TOKEN_KEY, token, storage)
}

export function saveRefreshToken(token, storage = globalThis.sessionStorage) {
  saveValue(REFRESH_TOKEN_KEY, token, storage)
}

export function clearSession(storage = globalThis.sessionStorage) {
  storage?.removeItem(ACCESS_TOKEN_KEY)
  storage?.removeItem(REFRESH_TOKEN_KEY)
}

export function javaAuthHeaders(type, storage = globalThis.sessionStorage) {
  const token = getAccessToken(storage)
  if (!token) {
    throw new Error('Java backend requires an access token for this session.')
  }
  return { Authorization: `Bearer ${token}` }
}

export function withAuthorization(type, options = {}, storage = globalThis.sessionStorage) {
  return {
    ...options,
    headers: {
      ...(options.headers || {}),
      ...javaAuthHeaders(type, storage)
    }
  }
}

export class AuthRequestError extends Error {
  constructor(response, data, fallbackMessage = 'authentication failed') {
    super(typeof data === 'string' && data ? data : (data?.message || fallbackMessage))
    this.name = 'AuthRequestError'
    this.status = response.status
    this.statusText = response.statusText
    this.code = data?.code || ''
    this.data = data
  }
}

export class AuthSessionExpiredError extends Error {
  constructor() {
    super('session expired')
    this.name = 'AuthSessionExpiredError'
  }
}

export async function login(
  email,
  password,
  tenantId = '',
  fetchImpl = globalThis.fetch,
  storage = globalThis.sessionStorage
) {
  const response = await fetchImpl(`${authBaseUrl}/api/v1/auth/login`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({
      email,
      password,
      ...(tenantId ? { tenant_id: tenantId } : {})
    })
  })
  const data = await readBody(response)
  if (!response.ok) {
    throw new AuthRequestError(response, data, '登录失败')
  }
  saveAccessToken(data.access_token, storage)
  saveRefreshToken(data.refresh_token, storage)
  return data
}

export async function refreshSession(
  fetchImpl = globalThis.fetch,
  storage = globalThis.sessionStorage
) {
  const refreshToken = getRefreshToken(storage)
  if (!refreshToken) {
    throw new AuthSessionExpiredError()
  }
  const response = await fetchImpl(`${authBaseUrl}/api/v1/auth/refresh`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ refresh_token: refreshToken })
  })
  const data = await readBody(response)
  if (!response.ok) {
    clearSession(storage)
    throw new AuthRequestError(response, data, '会话已过期')
  }
  saveAccessToken(data.access_token, storage)
  saveRefreshToken(data.refresh_token, storage)
  refreshHandler?.(data)
  return data
}

export function refreshAccessToken(
  fetchImpl = globalThis.fetch,
  storage = globalThis.sessionStorage
) {
  if (!refreshPromise) {
    refreshPromise = refreshSession(fetchImpl, storage).finally(() => {
      refreshPromise = null
    })
  }
  return refreshPromise
}

export async function logoutSession(
  fetchImpl = globalThis.fetch,
  storage = globalThis.sessionStorage
) {
  const refreshToken = getRefreshToken(storage)
  if (refreshToken) {
    try {
      await fetchImpl(`${authBaseUrl}/api/v1/auth/logout`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ refresh_token: refreshToken })
      })
    } catch {
      // Local session clearing must succeed even when the backend is unreachable.
    }
  }
  clearSession(storage)
}

export async function authorizedFetch(
  url,
  type,
  options = {},
  storage = globalThis.sessionStorage,
  fetchImpl = globalThis.fetch
) {
  if (!getAccessToken(storage) && getRefreshToken(storage)) {
    try {
      await refreshAccessToken(fetchImpl, storage)
    } catch (error) {
      clearSession(storage)
      notifyExpired()
      throw error
    }
  }
  let response = await fetchImpl(url, withAuthorization(type, options, storage))
  if (response.status !== 401 || !getRefreshToken(storage)) {
    return response
  }
  try {
    await refreshAccessToken(fetchImpl, storage)
  } catch (error) {
    clearSession(storage)
    notifyExpired()
    throw error
  }
  response = await fetchImpl(url, withAuthorization(type, options, storage))
  if (response.status === 401) {
    clearSession(storage)
    notifyExpired()
  }
  return response
}

function notifyExpired() {
  try {
    expirationHandler?.()
  } catch {
    // The expiry handler is a UI concern and must not mask the auth failure.
  }
}

function saveValue(key, value, storage) {
  const normalized = String(value || '').trim()
  if (normalized) {
    storage?.setItem(key, normalized)
  } else {
    storage?.removeItem(key)
  }
}

async function readBody(response) {
  const text = await response.text()
  if (!text) return null
  try {
    return JSON.parse(text)
  } catch {
    return text
  }
}
