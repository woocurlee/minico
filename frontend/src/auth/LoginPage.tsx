import { useState, type FormEvent } from 'react'
import { login } from './session'

const MESSAGES: Record<number, string> = {
  401: '비밀번호가 올바르지 않습니다.',
  429: '로그인 실패가 너무 많습니다. 15분 후 다시 시도하세요.',
  503: '비밀번호가 설정되지 않았거나 비밀번호 파일에 문제가 있습니다. Mac에서 scripts/minico-auth.sh password를 실행하세요.',
}

export default function LoginPage({ expired }: { expired: boolean }) {
  const [password, setPassword] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')

  const submit = async (event: FormEvent) => {
    event.preventDefault()
    setBusy(true)
    setError('')
    try {
      const status = await login(password)
      if (status === 200) {
        location.reload() // stays on the same page and loads the current build
        return
      }
      setPassword('')
      setError(MESSAGES[status] ?? `로그인하지 못했습니다. (${status})`)
    } catch {
      setError('minico에 연결할 수 없습니다.')
    }
    setBusy(false)
  }

  return (
    <main className="min-h-dvh flex items-center justify-center p-4 bg-gray-50 dark:bg-gray-950">
      <form onSubmit={submit} className="card w-full max-w-sm p-6 space-y-5">
        <h1 className="text-2xl font-bold text-sky-500 dark:text-sky-400 tracking-tight">minico</h1>
        {expired && !error && (
          <p role="status" className="text-sm text-gray-600 dark:text-gray-300">세션이 만료되었습니다. 다시 로그인하세요.</p>
        )}
        {/* Lets password managers store the entry. */}
        <input type="text" name="username" autoComplete="username" value="owner" readOnly hidden />
        <div>
          <label htmlFor="password" className="block mb-1.5 text-sm font-medium">비밀번호</label>
          <input
            id="password"
            type="password"
            autoComplete="current-password"
            autoFocus
            required
            value={password}
            onChange={e => setPassword(e.target.value)}
            className="input w-full !text-base"
          />
        </div>
        {error && <p role="alert" className="text-sm text-red-600 dark:text-red-400">{error}</p>}
        <button type="submit" disabled={busy} className="btn-primary w-full min-h-11">
          {busy ? '로그인 중…' : '로그인'}
        </button>
      </form>
    </main>
  )
}
