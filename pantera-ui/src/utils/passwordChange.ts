/**
 * The API client's note that it sent the person to the password change
 * page because the API answered 403 `PASSWORD_CHANGE_REQUIRED`.
 *
 * The page reads it when `/auth/me` already says the password was changed.
 * A node of the server can still hold the old flag for a few seconds, and
 * sending the person on would bring them straight back, page load after page
 * load. With a recent note the page stays and says so instead.
 *
 * The note is a courtesy: where session storage is refused the client sends
 * the person to the page without it.
 */

/** What the page says while a node still refuses the changed password. */
export const PASSWORD_CHANGE_APPLYING_MESSAGE =
  'Your password change is still being applied; try again in a few seconds.'

const KEY = 'password_change_redirect'

/** How long a note counts: the page load it leads to, with room to spare. */
const RECENT_MS = 30_000

/** Called by the API client when it sends the person to the page. */
export function rememberPasswordChangeRedirect(now: number = Date.now()): void {
  try {
    sessionStorage.setItem(KEY, String(now))
  } catch {
    // No storage, no note.
  }
}

/**
 * Whether the API client sent the person to the page within the last
 * 30 seconds. Reading does not clear the note: the page may be mounted
 * twice on the way.
 */
export function sentToPasswordChange(now: number = Date.now()): boolean {
  let at: string | null = null
  try {
    at = sessionStorage.getItem(KEY)
  } catch {
    // No storage, no note.
  }
  const time = at === null ? Number.NaN : Number(at)
  return Number.isFinite(time) && now >= time && now - time <= RECENT_MS
}

/** Called when the person leaves the page on their own: the note is read. */
export function forgetPasswordChangeRedirect(): void {
  try {
    sessionStorage.removeItem(KEY)
  } catch {
    // Nothing was stored.
  }
}
