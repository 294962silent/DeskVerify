import test from 'node:test'
import assert from 'node:assert/strict'
import {
  authorizedFetch,
  configureAuth,
  getAccessToken,
  getRefreshToken,
  javaAuthHeaders,
  login,
  logoutSession,
  saveAccessToken,
  saveRefreshToken
} from './auth.js'

configureAuth({ baseUrl: '/api/java', onExpired: null, onRefreshed: null })

function storage(initial = {}) {
  const values = new Map(Object.entries(initial))
  return {
    getItem: key => values.get(key) ?? null,
    setItem: (key, value) => values.set(key, String(value)),
    removeItem: key => values.delete(key)
  }
}

function jsonResponse(body, status = 200) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' }
  })
}

test('Java requests receive the session Bearer token', () => {
  const session = storage({ echomind_access_token: 'test-token' })
  assert.deepEqual(javaAuthHeaders('java', session), {
    Authorization: 'Bearer test-token'
  })
})

test('missing Java token fails before a request can be made', () => {
  assert.throws(
    () => javaAuthHeaders('java', storage()),
    /Java backend requires an access token/
  )
})

test('operator token is stored only in session storage', () => {
  const session = storage()
  saveAccessToken('operator-token', session)
  saveRefreshToken('refresh-token', session)
  assert.equal(session.getItem('echomind_access_token'), 'operator-token')
  assert.equal(session.getItem('echomind_refresh_token'), 'refresh-token')
  assert.equal(getAccessToken(session), 'operator-token')
  assert.equal(getRefreshToken(session), 'refresh-token')
})

test('login stores both tokens and sends tenant selection', async () => {
  const session = storage()
  const calls = []
  const fetchImpl = async (url, options) => {
    calls.push({ url, options })
    return jsonResponse({
      access_token: 'access-1',
      refresh_token: 'refresh-1',
      token_type: 'Bearer'
    })
  }

  const result = await login('customer@acme.test', 'Demo123!', 'acme', fetchImpl, session)

  assert.equal(result.access_token, 'access-1')
  assert.equal(calls[0].url, '/api/java/api/v1/auth/login')
  assert.deepEqual(JSON.parse(calls[0].options.body), {
    email: 'customer@acme.test',
    password: 'Demo123!',
    tenant_id: 'acme'
  })
  assert.equal(session.getItem('echomind_access_token'), 'access-1')
  assert.equal(session.getItem('echomind_refresh_token'), 'refresh-1')
})

test('Java transport sends the bearer header to mocked fetch', async () => {
  const calls = []
  const fetchImpl = async (...args) => {
    calls.push(args)
    return new Response('{}', { status: 200 })
  }
  const session = storage({ echomind_access_token: 'test-token' })

  await authorizedFetch('/api/java/health', 'java', {}, session, fetchImpl)

  assert.equal(calls.length, 1)
  assert.equal(calls[0][1].headers.Authorization, 'Bearer test-token')
})

test('missing Java token rejects before mocked fetch is called', async () => {
  let fetchCalls = 0
  const fetchImpl = async () => {
    fetchCalls++
    return new Response('{}', { status: 200 })
  }

  await assert.rejects(
    authorizedFetch('/api/java/health', 'java', {}, storage(), fetchImpl),
    /Java backend requires an access token/
  )
  assert.equal(fetchCalls, 0)
})

test('all DeskVerify transports require the session token', async () => {
  let fetchCalls = 0
  const fetchImpl = async (...args) => {
    fetchCalls++
    return new Response('{}', { status: 200 })
  }

  await assert.rejects(
    authorizedFetch('/api/java/health', 'legacy', {}, storage(), fetchImpl),
    /access token/
  )
  assert.equal(fetchCalls, 0)
})

test('authorized request refreshes an expired access token and retries once', async () => {
  const session = storage({
    echomind_access_token: 'old-access',
    echomind_refresh_token: 'refresh-1'
  })
  const calls = []
  const fetchImpl = async (url, options = {}) => {
    calls.push({ url, options })
    if (url.endsWith('/api/v1/auth/refresh')) {
      return jsonResponse({ access_token: 'new-access', refresh_token: 'refresh-2' })
    }
    if (calls.length === 1) {
      return new Response('{}', { status: 401 })
    }
    return new Response('{}', { status: 200 })
  }

  const response = await authorizedFetch('/api/java/health', 'java', {}, session, fetchImpl)

  assert.equal(response.status, 200)
  assert.equal(calls[0].options.headers.Authorization, 'Bearer old-access')
  assert.equal(calls[1].url, '/api/java/api/v1/auth/refresh')
  assert.equal(calls[2].options.headers.Authorization, 'Bearer new-access')
  assert.equal(session.getItem('echomind_refresh_token'), 'refresh-2')
})

test('refresh failure clears the session and notifies expiry', async () => {
  let expired = 0
  configureAuth({
    baseUrl: '/api/java',
    onExpired: () => { expired++ },
    onRefreshed: null
  })
  const session = storage({
    echomind_access_token: 'old-access',
    echomind_refresh_token: 'refresh-1'
  })
  const fetchImpl = async (url) => {
    if (url.endsWith('/api/v1/auth/refresh')) {
      return jsonResponse({ code: 'INVALID_REFRESH_TOKEN' }, 401)
    }
    return new Response('{}', { status: 401 })
  }

  await assert.rejects(
    authorizedFetch('/api/java/health', 'java', {}, session, fetchImpl),
    /invalid|INVALID|会话/
  )
  assert.equal(session.getItem('echomind_access_token'), null)
  assert.equal(session.getItem('echomind_refresh_token'), null)
  assert.equal(expired, 1)
  configureAuth({ onExpired: null })
})

test('concurrent unauthorized requests share one refresh call', async () => {
  const session = storage({
    echomind_access_token: 'old-access',
    echomind_refresh_token: 'refresh-1'
  })
  let refreshCalls = 0
  const fetchImpl = async (url, options = {}) => {
    if (url.endsWith('/api/v1/auth/refresh')) {
      refreshCalls++
      await new Promise(resolve => setTimeout(resolve, 5))
      return jsonResponse({ access_token: 'new-access', refresh_token: 'refresh-2' })
    }
    if (options.headers.Authorization === 'Bearer old-access') {
      return new Response('{}', { status: 401 })
    }
    return new Response('{}', { status: 200 })
  }

  const responses = await Promise.all([
    authorizedFetch('/api/java/a', 'java', {}, session, fetchImpl),
    authorizedFetch('/api/java/b', 'java', {}, session, fetchImpl)
  ])

  assert.deepEqual(responses.map(response => response.status), [200, 200])
  assert.equal(refreshCalls, 1)
})

test('logout revokes the refresh token and clears local state', async () => {
  const session = storage({
    echomind_access_token: 'access-1',
    echomind_refresh_token: 'refresh-1'
  })
  const calls = []
  const fetchImpl = async (url, options) => {
    calls.push({ url, options })
    return new Response('', { status: 204 })
  }

  await logoutSession(fetchImpl, session)

  assert.equal(calls[0].url, '/api/java/api/v1/auth/logout')
  assert.equal(JSON.parse(calls[0].options.body).refresh_token, 'refresh-1')
  assert.equal(session.getItem('echomind_access_token'), null)
  assert.equal(session.getItem('echomind_refresh_token'), null)
})
