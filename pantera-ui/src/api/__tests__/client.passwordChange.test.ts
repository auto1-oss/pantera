import { describe, it, expect, beforeEach, vi } from 'vitest'
import {
  AxiosError,
  type AxiosAdapter,
  type AxiosResponse,
  type InternalAxiosRequestConfig,
} from 'axios'
import { sentToPasswordChange } from '@/utils/passwordChange'

const HOME = 'http://localhost:3000/'
const CHANGE_PAGE = 'http://localhost:3000/auth/change-password'

const CHANGE_REQUIRED = {
  status: 403,
  data: {
    error: 'PASSWORD_CHANGE_REQUIRED',
    message: 'Change your password before using the API',
    status: 403,
  },
}
const FORBIDDEN = {
  status: 403,
  data: { error: 'FORBIDDEN', message: 'Access denied', status: 403 },
}
const EXPIRED = {
  status: 401,
  data: { error: 'UNAUTHORIZED', message: 'Invalid or expired token', status: 401 },
}

interface Answer { status: number; data?: unknown }

/** The requests the client sent, as "METHOD url". */
let sent: string[] = []

/**
 * A server for the client under test: answers each request with what
 * `route` returns for its URL and fails a non-2xx the way axios does.
 */
function serve(route: (url: string) => Answer): AxiosAdapter {
  return async (config: InternalAxiosRequestConfig) => {
    const url = config.url ?? ''
    sent.push(`${(config.method ?? 'get').toUpperCase()} ${url}`)
    const { status, data = {} } = route(url)
    const response = {
      data, status, statusText: String(status), headers: {}, config,
    } as AxiosResponse
    if (status >= 200 && status < 300) {
      return response
    }
    throw new AxiosError(
      `Request failed with status code ${status}`, 'ERR_BAD_RESPONSE', config, null, response,
    )
  }
}

/** A client of its own for each test: the module keeps refresh state. */
async function clientAnswering(route: (url: string) => Answer) {
  vi.resetModules()
  const { initApiClient } = await import('../client')
  const client = initApiClient('/api/v1')
  client.defaults.adapter = serve(route)
  return client
}

function signedIn() {
  localStorage.setItem('access_token', 'access-1')
  localStorage.setItem('refresh_token', 'refresh-1')
}

/**
 * How a call ended after the client had time to answer it: 'resolved',
 * 'rejected', or 'pending' when it was left unanswered.
 */
async function outcome(call: Promise<unknown>): Promise<string> {
  const settled = call.then(() => 'resolved', () => 'rejected')
  const later = new Promise<string>((resolve) => setTimeout(() => resolve('pending'), 50))
  return Promise.race([settled, later])
}

describe('API client: a user who must change the password', () => {
  beforeEach(() => {
    sent = []
    localStorage.clear()
    sessionStorage.clear()
    window.location.href = HOME
  })

  it('sends the user to the change-password page and keeps the session', async () => {
    signedIn()
    const client = await clientAnswering(() => CHANGE_REQUIRED)

    const result = await outcome(client.get('/repositories'))

    expect(window.location.href, 'the change-password page must be loaded').toBe(CHANGE_PAGE)
    expect(localStorage.getItem('access_token'), 'the session must be kept').toBe('access-1')
    expect(localStorage.getItem('refresh_token'), 'the refresh token must be kept').toBe('refresh-1')
    expect(sent, 'no refresh may be tried').toEqual(['GET /repositories'])
    expect(result, 'the caller must not fail, so no error is shown before the page changes')
      .toBe('pending')
    expect(sentToPasswordChange(), 'the page must learn why it was opened').toBe(true)
  })

  it('leaves a refusal on the change-password page to the view', async () => {
    signedIn()
    window.location.href = CHANGE_PAGE
    const client = await clientAnswering(() => CHANGE_REQUIRED)

    await expect(client.post('/users/admin/password', {})).rejects.toMatchObject({
      response: { status: 403, data: { error: 'PASSWORD_CHANGE_REQUIRED' } },
    })

    expect(window.location.href, 'the page must stay').toBe(CHANGE_PAGE)
    expect(localStorage.getItem('access_token'), 'the session must be kept').toBe('access-1')
    expect(sentToPasswordChange(), 'no page load, no note').toBe(false)
  })

  it('sends the user there when the call repeated after a refresh is refused', async () => {
    signedIn()
    let refreshed = false
    const client = await clientAnswering((url) => {
      if (url === '/auth/refresh') {
        refreshed = true
        return { status: 200, data: { token: 'access-2', refresh_token: 'refresh-2' } }
      }
      return refreshed ? CHANGE_REQUIRED : EXPIRED
    })

    const result = await outcome(client.get('/repositories'))

    expect(sent, 'one refresh, one repeat')
      .toEqual(['GET /repositories', 'POST /auth/refresh', 'GET /repositories'])
    expect(window.location.href, 'the change-password page must be loaded').toBe(CHANGE_PAGE)
    expect(localStorage.getItem('access_token'), 'the new session must be kept').toBe('access-2')
    expect(result, 'the caller must not fail').toBe('pending')
  })

  it('leaves an ordinary 403 to the caller', async () => {
    signedIn()
    const client = await clientAnswering(() => FORBIDDEN)

    await expect(client.get('/repositories')).rejects.toMatchObject({
      response: { status: 403, data: { error: 'FORBIDDEN' } },
    })

    expect(window.location.href, 'the page must stay').toBe(HOME)
  })

  it('does not take the code from another status', async () => {
    signedIn()
    const client = await clientAnswering(
      () => ({ status: 409, data: { error: 'PASSWORD_CHANGE_REQUIRED' } }),
    )

    await expect(client.get('/repositories')).rejects.toMatchObject({ response: { status: 409 } })

    expect(window.location.href, 'the page must stay').toBe(HOME)
  })
})

describe('API: the own password change', () => {
  beforeEach(() => {
    sent = []
    localStorage.clear()
    window.location.href = HOME
  })

  it.each([
    ['admin', '/users/admin/password'],
    ['jo@example.com', '/users/jo%40example.com/password'],
    ['team/ci', '/users/team%2Fci/password'],
  ])('reaches the password route of %s', async (name, url) => {
    signedIn()
    await clientAnswering(() => ({ status: 200 }))
    const { changePassword } = await import('../users')

    await changePassword(name, 'old-pass', 'New-Pass-2026!')

    expect(sent, 'one call to the route of that user').toEqual([`POST ${url}`])
  })
})
