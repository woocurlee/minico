import { currentCsrfToken, loadSession, sessionExpired } from '../auth/session'

const BASE = '/api'

function messageOf(body: string): string | undefined {
  try { return JSON.parse(body).message } catch { return undefined }
}

async function request<T>(path: string, init?: RequestInit): Promise<T> {
  const send = () => fetch(`${BASE}${path}`, {
    ...init,
    headers: { 'Content-Type': 'application/json', 'X-CSRF-TOKEN': currentCsrfToken(), ...init?.headers },
  })
  let res = await send()
  // A new login in another tab replaces the CSRF token. A 403 means nothing was executed.
  if (res.status === 403 && await loadSession()) res = await send()
  if (res.status === 401) sessionExpired()
  if (!res.ok) {
    const text = await res.text().catch(() => res.statusText)
    throw new Error(messageOf(text) ?? `${res.status}: ${text}`)
  }
  if (res.status === 204) return undefined as T
  return res.json()
}

export const api = {
  get:    <T>(path: string) => request<T>(path),
  post:   <T>(path: string, body?: unknown) => request<T>(path, { method: 'POST', body: body ? JSON.stringify(body) : undefined }),
  put:    <T>(path: string, body?: unknown) => request<T>(path, { method: 'PUT',  body: body ? JSON.stringify(body) : undefined }),
  delete: <T>(path: string) => request<T>(path, { method: 'DELETE' }),
}
