import { lazy, Suspense, useCallback, useEffect, useState } from 'react'
import LoginPage from './LoginPage'
import { loadSession, setExpiredHandler } from './session'

// A separate chunk under /app/, which the server only delivers after login.
const App = lazy(() => import('../App'))

type State = 'loading' | 'app' | 'login' | 'expired' | 'offline'

export default function AuthGate() {
  const [state, setState] = useState<State>('loading')

  const check = useCallback(() => {
    setState('loading')
    loadSession().then(ok => setState(ok ? 'app' : 'login'), () => setState('offline'))
  }, [])

  useEffect(() => {
    setExpiredHandler(() => setState(s => (s === 'app' ? 'expired' : s)))
    check()
  }, [check])

  if (state === 'loading') return null
  if (state === 'offline') {
    return (
      <main className="min-h-dvh flex flex-col items-center justify-center gap-4 p-4 text-sm">
        <p>minico에 연결할 수 없습니다.</p>
        <button onClick={check} className="btn-ghost min-h-11">다시 시도</button>
      </main>
    )
  }
  if (state !== 'app') return <LoginPage expired={state === 'expired'} />
  return <Suspense fallback={null}><App /></Suspense>
}
