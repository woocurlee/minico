import { useEffect, useRef, useState } from 'react'
import { servicesApi } from '../api/services'
import { deploymentsApi } from '../api/deployments'
import type { DeploymentHistory, ManagedService } from '../types'
import { DeployBadge } from '../components/StatusBadge'
import { Rocket, RotateCcw, RefreshCw } from 'lucide-react'

function toKst(utcStr: string): string {
  const d = new Date(utcStr.replace(' ', 'T') + 'Z')
  return d.toLocaleString('sv', { timeZone: 'Asia/Seoul' }).slice(0, 19)
}

export default function DeploymentsPage() {
  const [services, setServices]     = useState<ManagedService[]>([])
  const [selectedId, setSelectedId] = useState<number | null>(null)
  const [history, setHistory]       = useState<DeploymentHistory[]>([])
  const [deploying, setDeploying]   = useState(false)
  const [streamLogs, setStreamLogs] = useState<string[]>([])
  const esRef      = useRef<EventSource | null>(null)
  const bottomRef  = useRef<HTMLDivElement>(null)
  const logBoxRef  = useRef<HTMLDivElement>(null)
  const autoScroll = useRef(true)

  useEffect(() => {
    servicesApi.list().then(list => {
      setServices(list)
      if (list.length > 0) setSelectedId(list[0].id)
    })
  }, [])

  useEffect(() => {
    if (selectedId) deploymentsApi.history(selectedId).then(setHistory)
  }, [selectedId])

  useEffect(() => {
    if (autoScroll.current) {
      bottomRef.current?.scrollIntoView({ behavior: 'smooth' })
    }
  }, [streamLogs])

  const openStream = (url: string) => {
    esRef.current?.close()
    setStreamLogs([])
    setDeploying(true)
    autoScroll.current = true
    const es = new EventSource(url)
    es.addEventListener('log',   e => setStreamLogs(p => [...p, (e as MessageEvent).data as string]))
    es.addEventListener('info',  e => setStreamLogs(p => [...p, `ℹ️  ${(e as MessageEvent).data as string}`]))
    es.addEventListener('error', e => { const d = (e as MessageEvent).data; if (d) setStreamLogs(p => [...p, `❌ ${d}`]) })
    es.addEventListener('step',  e => setStreamLogs(p => [...p, `\n▶ ${((e as MessageEvent).data as string).toUpperCase()}`]))
    es.onerror = () => { es.close(); setDeploying(false); if (selectedId) deploymentsApi.history(selectedId).then(setHistory) }
    esRef.current = es
  }

  const deploy = async () => {
    if (!selectedId) return
    const { deploymentId } = await deploymentsApi.trigger(selectedId)
    openStream(deploymentsApi.streamUrl(selectedId, deploymentId))
  }

  const rollout = async () => {
    if (!selectedId) return
    if (!confirm('현재 버전으로 재시작하시겠습니까? (git pull / 빌드 없음)')) return
    const { deploymentId } = await deploymentsApi.rollout(selectedId)
    openStream(deploymentsApi.rolloutStreamUrl(selectedId, deploymentId))
  }

  const rollback = async (_dep: DeploymentHistory) => {
    if (!selectedId) return
    if (!confirm(`이전 버전으로 롤백하시겠습니까?`)) return
    const { deploymentId } = await deploymentsApi.rollback(selectedId)
    openStream(deploymentsApi.rollbackStreamUrl(selectedId, deploymentId))
  }

  const selected = services.find(s => s.id === selectedId)

  return (
    <div className="p-6 space-y-4">
      <div className="flex items-center gap-4 flex-wrap">
        <h1 className="text-xl font-bold">Deploy</h1>
        <select
          value={selectedId ?? ''}
          onChange={e => setSelectedId(Number(e.target.value))}
          className="input text-sm"
        >
          {services.map(s => <option key={s.id} value={s.id}>{s.displayName}</option>)}
        </select>
        <button
          onClick={deploy}
          disabled={deploying || !selected?.whitelisted}
          className="btn-primary flex items-center gap-2 text-sm"
          title={!selected?.whitelisted ? 'Service not whitelisted' : ''}
        >
          <Rocket size={14} /> {deploying ? 'Deploying…' : 'Deploy'}
        </button>
        <button
          onClick={rollout}
          disabled={deploying || !selected?.whitelisted}
          className="btn-ghost flex items-center gap-2 text-sm"
          title="git pull / 빌드 없이 현재 JAR로 재시작"
        >
          <RefreshCw size={14} /> Rollout
        </button>
      </div>

      {/* Stream output */}
      {streamLogs.length > 0 && (
        <div className="card">
          <h2 className="text-sm font-medium text-gray-500 dark:text-gray-400 mb-2">Deployment output</h2>
          <div
            ref={logBoxRef}
            onScroll={() => {
              const el = logBoxRef.current
              if (!el) return
              autoScroll.current = el.scrollHeight - el.scrollTop - el.clientHeight < 40
            }}
            className="bg-gray-100 dark:bg-gray-950 rounded p-3 font-mono text-xs h-64 overflow-auto"
          >
            {streamLogs.map((line, i) => (
              <div key={i} className={line.startsWith('❌') ? 'text-red-500 dark:text-red-400' : line.startsWith('▶') ? 'text-sky-500 dark:text-sky-400 font-semibold' : 'text-gray-700 dark:text-gray-300'}>
                {line}
              </div>
            ))}
            <div ref={bottomRef} />
          </div>
        </div>
      )}

      {/* History */}
      <div className="card overflow-hidden p-0">
        <div className="px-4 py-3 border-b border-gray-200 dark:border-gray-800">
          <h2 className="text-sm font-medium text-gray-500 dark:text-gray-400">Deployment history</h2>
        </div>
        <table className="w-full text-sm">
          <thead>
            <tr className="border-b border-gray-200 dark:border-gray-800 text-gray-500">
              {['#', 'Status', 'Commit', 'Started', 'Finished', 'Triggered by', ''].map(h => (
                <th key={h} className="px-4 py-2 text-left text-xs uppercase font-medium">{h}</th>
              ))}
            </tr>
          </thead>
          <tbody>
            {history.map(dep => (
              <tr key={dep.id} className="border-b border-gray-100 dark:border-gray-800/50 hover:bg-gray-50 dark:hover:bg-gray-800/30">
                <td className="px-4 py-2 font-mono text-gray-500">#{dep.id}</td>
                <td className="px-4 py-2"><DeployBadge status={dep.status} /></td>
                <td className="px-4 py-2 font-mono text-xs text-sky-500 dark:text-sky-400">{dep.commitHash ?? '—'}</td>
                <td className="px-4 py-2 text-xs text-gray-500">{dep.startedAt ? toKst(dep.startedAt) : '—'}</td>
                <td className="px-4 py-2 text-xs text-gray-500">{dep.finishedAt ? toKst(dep.finishedAt) : '—'}</td>
                <td className="px-4 py-2 text-xs text-gray-500">{dep.triggeredBy}</td>
                <td className="px-4 py-2">
                  {dep.status === 'SUCCESS' && dep.jarPath && (
                    <button
                      onClick={() => rollback(dep)}
                      className="btn-ghost p-1.5 text-xs flex items-center gap-1"
                      title="Rollback to this version"
                    >
                      <RotateCcw size={12} /> Rollback
                    </button>
                  )}
                  {dep.errorMessage && (
                    <span className="text-xs text-red-500 dark:text-red-400" title={dep.errorMessage}>⚠ error</span>
                  )}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
        {history.length === 0 && (
          <div className="p-8 text-center text-gray-400 dark:text-gray-600 text-sm">No deployments yet.</div>
        )}
      </div>
    </div>
  )
}
