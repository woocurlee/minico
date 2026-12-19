import { Play, Square, RefreshCw, ExternalLink } from 'lucide-react'
import { useState } from 'react'
import type { ManagedService } from '../types'
import { servicesApi, type HealthResult } from '../api/services'
import { CrashLoopNotice, RunMethodBadge, ServiceBadge } from './StatusBadge'

interface Props {
  checks?: HealthResult[]
  service: ManagedService
  onRefresh: () => void
}

export default function ServiceCard({ service, checks, onRefresh }: Props) {
  const [loading, setLoading] = useState(false)
  const [error, setError] = useState('')

  const act = async (fn: () => Promise<unknown>) => {
    setLoading(true)
    setError('')
    try { await fn() } catch (e) { setError((e as Error).message) } finally { setLoading(false); onRefresh() }
  }

  return (
    <div className="card flex flex-col gap-3">
      <div className="flex items-start justify-between">
        <div>
          <div className="flex items-center gap-2 flex-wrap">
            <span className="font-semibold text-gray-900 dark:text-gray-100">{service.displayName}</span>
            <ServiceBadge status={service.status} />
            <RunMethodBadge service={service} />
          </div>
          <p className="text-xs text-gray-500 mt-0.5">{service.name}</p>
          {service.description && (
            <p className="text-sm text-gray-500 dark:text-gray-400 mt-1">{service.description}</p>
          )}
        </div>
        {service.port && (
          <span className="text-xs font-mono bg-gray-100 dark:bg-gray-800 px-2 py-1 rounded text-sky-500 dark:text-sky-400">
            :{service.port}
          </span>
        )}
      </div>

      <CrashLoopNotice service={service} />
      {error && <p role="alert" className="text-xs text-red-500 break-words">{error}</p>}

      {!service.hold && checks?.map(check => (
        <div key={check.scope} className="text-xs space-y-1">
          <strong>{check.scope} · <span className={
            check.state === 'UP' ? 'text-emerald-600' :
            check.state === 'DOWN' ? 'text-red-500' : 'text-amber-600'
          }>{check.state}</span></strong> · {check.reason}
          <p className="text-gray-500">Checked {new Date(check.checkedAt).toLocaleString()}</p>
        </div>
      ))}

      <div className="grid grid-cols-2 gap-2 text-xs text-gray-500">
        {service.pid && <span>PID: {service.pid}</span>}
        {service.gitRepo && (
          <a
            href={service.gitRepo}
            target="_blank"
            rel="noreferrer"
            className="flex items-center gap-1 text-sky-500 hover:text-sky-400"
          >
            <ExternalLink size={11} /> repo
          </a>
        )}
      </div>

      <div className="flex gap-2 pt-1 border-t border-gray-200 dark:border-gray-800">
        <button
          onClick={() => act(() => servicesApi.start(service.id))}
          disabled={loading || service.status === 'RUNNING'}
          className="btn-primary flex-1 flex items-center justify-center gap-1.5 text-sm"
        >
          <Play size={13} /> Start
        </button>
        <button
          onClick={() => act(() => servicesApi.stop(service.id))}
          disabled={loading || service.status === 'STOPPED'}
          className="btn-danger flex-1 flex items-center justify-center gap-1.5 text-sm"
        >
          <Square size={13} /> Stop
        </button>
        <button
          onClick={() => act(() => servicesApi.health(service.id))}
          disabled={loading}
          className="btn-ghost px-3"
          title="Check health"
        >
          <RefreshCw size={14} className={loading ? 'animate-spin' : ''} />
        </button>
      </div>
    </div>
  )
}
