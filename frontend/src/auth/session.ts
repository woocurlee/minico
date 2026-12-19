let csrfToken = ''
let onExpired: () => void = () => {}

export const setExpiredHandler = (handler: () => void) => { onExpired = handler }
export const sessionExpired = () => onExpired()
export const currentCsrfToken = () => csrfToken

/** Asks the server whether this browser is logged in and stores the matching CSRF token. */
export async function loadSession(): Promise<boolean> {
  const res = await fetch('/api/auth/session', { cache: 'no-store' })
  if (!res.ok) throw new Error(`${res.status}`)
  const body = await res.json() as { authenticated: boolean; csrfToken: string }
  csrfToken = body.csrfToken
  return body.authenticated
}

/** Works without a login, because a minico restart ends every session. */
export const serverResponds = () => loadSession().then(() => true, () => false)

/** Returns the HTTP status: 200 is success. */
export async function login(password: string): Promise<number> {
  await loadSession() // the login page may have been open longer than its token is valid
  const res = await fetch('/api/auth/login', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', 'X-CSRF-TOKEN': csrfToken },
    body: JSON.stringify({ password }),
  })
  return res.status
}

/** EventSource cannot send headers, so the CSRF token goes into the query string. */
export function openEventSource(url: string): EventSource {
  const source = new EventSource(`${url}?_csrf=${encodeURIComponent(csrfToken)}`)
  source.addEventListener('error', event => {
    // Servers also send events named "error"; those carry data.
    if ((event as MessageEvent).data) return
    loadSession().then(ok => { if (!ok) sessionExpired() }, () => undefined)
  })
  return source
}
