import axios, {
  type AxiosInstance,
  type InternalAxiosRequestConfig,
  type AxiosRequestConfig,
} from 'axios'
import { rememberSignOutReason, type SignOutReason } from '@/utils/authError'
import { rememberPasswordChangeRedirect } from '@/utils/passwordChange'

/**
 * Axios config shape extended with a private retry marker.
 * Used by the response interceptor to guarantee that any single
 * request is only retried once after a silent token refresh.
 * Without this guard, an endpoint that legitimately returns 401
 * for reasons other than session expiry (e.g. a password-change
 * endpoint rejecting the current password) would loop the
 * interceptor forever: refresh succeeds, retry fires, 401 again,
 * interceptor queues, never resolves.
 */
interface RetryableRequestConfig extends AxiosRequestConfig {
  _retriedAfterRefresh?: boolean
}

let apiClient: AxiosInstance | null = null

/** True while a /auth/refresh call is in-flight — prevents parallel refresh storms. */
let isRefreshing = false

/** Queued request resolvers waiting for the in-flight refresh to complete. */
let pendingRefreshQueue: Array<(newToken: string) => void> = []

/** Endpoints that must NOT trigger a silent refresh on 401 (they are the auth boundary). */
const AUTH_BYPASS_URLS = ['/auth/token', '/auth/providers', '/auth/callback', '/auth/refresh']

/**
 * The sign-in calls themselves. A refusal there answers the attempt and is
 * shown by the view that made it. Matched as the whole path: `/auth/tokens`
 * and `/auth/token/generate` are calls of a signed-in user.
 */
const SIGN_IN_URLS = ['/auth/token', '/auth/callback']

function flushPendingQueue(newToken: string) {
  pendingRefreshQueue.forEach((resolve) => resolve(newToken))
  pendingRefreshQueue = []
}

/**
 * Ends the session and loads the sign-in page. With a reason, the page
 * tells the person why they were signed out.
 */
function redirectToLogin(reason?: SignOutReason) {
  localStorage.removeItem('access_token')
  localStorage.removeItem('refresh_token')
  localStorage.removeItem('jwt')
  if (reason) {
    rememberSignOutReason(reason)
  }
  window.location.href = '/login'
}

function isSignInCall(url: string): boolean {
  const path = url.split('?')[0].replace(/\/+$/, '')
  return SIGN_IN_URLS.some((signIn) => path.endsWith(signIn))
}

/**
 * True for the answer the API gives a user who was locked after failed
 * logins: 403 with the code `ACCOUNT_LOCKED`. The session or key is
 * still valid, so this is not a 401, and no other 403 carries the code.
 * A delayed login (`LOGIN_DELAYED`) and a paused password sign-in
 * (`SIGN_IN_PAUSED`, after too many sign-ins whose second factor was not
 * confirmed) are answered 403 as well, with `Retry-After`: they are
 * temporary, end no session and are left to the caller.
 */
function isAccountLocked(error: { response?: { status?: number; data?: unknown } }): boolean {
  return refusedWith(error, 'ACCOUNT_LOCKED')
}

/** The page where a user who must change the password does so. */
const PASSWORD_CHANGE_PAGE = '/auth/change-password'

/**
 * True for the answer the API gives a user who must change the password
 * first (the bootstrap administrator before the first change): 403 with the
 * code `PASSWORD_CHANGE_REQUIRED`. The session stays valid; only
 * `/auth/me`, `/auth/refresh` and the user's own password change pass.
 */
function isPasswordChangeRequired(
  error: { response?: { status?: number; data?: unknown } },
): boolean {
  return refusedWith(error, 'PASSWORD_CHANGE_REQUIRED')
}

/** True for a 403 whose API error object carries the code. */
function refusedWith(
  error: { response?: { status?: number; data?: unknown } },
  code: string,
): boolean {
  const data = error.response?.data
  return error.response?.status === 403
    && typeof data === 'object' && data !== null
    && (data as { error?: unknown }).error === code
}

export function initApiClient(baseUrl: string): AxiosInstance {
  apiClient = axios.create({
    baseURL: baseUrl,
    timeout: 10_000,
    headers: { 'Content-Type': 'application/json' },
  })
  // Trace propagation: link UI actions to backend spans.
  // If Elastic APM RUM is active, use its traceparent. Otherwise generate one.
  apiClient.interceptors.request.use((config: InternalAxiosRequestConfig) => {
    const apm = (window as unknown as Record<string, unknown>).__ELASTIC_APM as
        { getCurrentTransaction?: () => { traceparent?: string } | null } | undefined
    if (apm?.getCurrentTransaction) {
      const tx = apm.getCurrentTransaction()
      if (tx?.traceparent) {
        config.headers.traceparent = tx.traceparent
        return config
      }
    }
    // Fallback: generate a traceparent so backend logs correlate with UI actions
    // even when APM is disabled. Format: 00-{traceId32}-{spanId16}-01
    const hex = (n: number) =>
      Array.from(crypto.getRandomValues(new Uint8Array(n)))
        .map(b => b.toString(16).padStart(2, '0')).join('')
    config.headers.traceparent = `00-${hex(16)}-${hex(8)}-01`
    return config
  })
  apiClient.interceptors.request.use((config: InternalAxiosRequestConfig) => {
    const token = localStorage.getItem('access_token')
    if (token) {
      config.headers.Authorization = `Bearer ${token}`
    }
    return config
  })
  apiClient.interceptors.response.use(
    (response) => response,
    async (error) => {
      const url: string = error.config?.url ?? ''
      // A user who was locked while signed in: every call is refused with
      // 403 ACCOUNT_LOCKED and no refresh can help. End the session and
      // let the sign-in page say why. A sign-in call that is refused this
      // way has no session to end; its view shows the message.
      if (isAccountLocked(error)) {
        if (!isSignInCall(url)) {
          redirectToLogin('account_locked')
        }
        return Promise.reject(error)
      }
      // A user who must change the password: load the page where that is
      // done, keeping the session it needs. The refused call is left
      // unanswered, so no view shows an error for it before the page is
      // replaced. On that page itself the view shows the refusal.
      if (isPasswordChangeRequired(error)) {
        if (window.location.pathname !== PASSWORD_CHANGE_PAGE) {
          // The page learns why it was opened: when /auth/me already says
          // the password was changed, it stays instead of sending the person
          // back here in a loop.
          rememberPasswordChangeRedirect()
          window.location.href = PASSWORD_CHANGE_PAGE
          return new Promise<never>(() => {})
        }
        return Promise.reject(error)
      }
      if (error.response?.status !== 401) {
        return Promise.reject(error)
      }
      // Auth-boundary endpoints are the ones the user hits BEFORE they
      // have a session (login, providers list, SSO callback, refresh).
      // A 401 from these is not a session-expiry signal — it means the
      // attempt itself failed and the calling view owns the error UX.
      // We must NOT force a redirect here, otherwise a failed login on
      // the /login page triggers a full reload that wipes the inline
      // error banner before the user ever sees it.
      if (AUTH_BYPASS_URLS.some((bypass) => url.includes(bypass))) {
        return Promise.reject(error)
      }
      // Retry guard: if this request has already been retried once
      // after a silent refresh and STILL came back 401, the 401 is
      // not a session-expiry signal — it's an application-level
      // authorization failure for the operation itself (e.g. a
      // password-change endpoint rejecting the current password).
      // Propagate the error to the caller instead of looping the
      // interceptor forever.
      const cfg = error.config as RetryableRequestConfig
      if (cfg._retriedAfterRefresh) {
        return Promise.reject(error)
      }
      // If a refresh is already in-flight, queue this request to retry after it completes
      if (isRefreshing) {
        return new Promise<unknown>((resolve, reject) => {
          pendingRefreshQueue.push((newToken: string) => {
            error.config.headers.Authorization = `Bearer ${newToken}`
            cfg._retriedAfterRefresh = true
            apiClient!.request(error.config).then(resolve).catch(reject)
          })
        })
      }
      // First 401 — attempt silent refresh
      isRefreshing = true
      const refreshToken = localStorage.getItem('refresh_token')
      if (!refreshToken) {
        redirectToLogin()
        return Promise.reject(error)
      }
      try {
        const resp = await apiClient!.post<{ token: string; refresh_token?: string }>(
          '/auth/refresh',
          {},
          { headers: { Authorization: `Bearer ${refreshToken}` } },
        )
        const newToken = resp.data.token
        localStorage.setItem('access_token', newToken)
        if (resp.data.refresh_token) {
          localStorage.setItem('refresh_token', resp.data.refresh_token)
        }
        flushPendingQueue(newToken)
        // Retry the original failed request with the new token.
        // Mark it first so that if the retry STILL returns 401 we
        // propagate instead of looping back through the refresh path.
        error.config.headers.Authorization = `Bearer ${newToken}`
        cfg._retriedAfterRefresh = true
        return apiClient!.request(error.config)
      } catch {
        // Refresh itself failed — token is truly expired or revoked
        pendingRefreshQueue = []
        redirectToLogin()
        return Promise.reject(error)
      } finally {
        isRefreshing = false
      }
    },
  )
  return apiClient
}

export function getApiClient(): AxiosInstance {
  if (!apiClient) {
    throw new Error('API client not initialized. Call initApiClient() first.')
  }
  return apiClient
}
