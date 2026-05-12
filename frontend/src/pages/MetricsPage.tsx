import { useEffect, useState } from 'react'
import { servicesApi } from '../api/services'
import { metricsApi } from '../api/metrics'
import type { ManagedService, MetricsSummary } from '../types'
import MetricsChart from '../components/MetricsChart'

type Period = '1h' | '24h' | '7d'

export default function MetricsPage() {
  const [services, setServices]   = useState<ManagedService[]>([])
  const [selected, setSelected]   = useState<string>('')
  const [period, setPeriod]       = useState<Period>('1h')
  const [summary, setSummary]     = useState<MetricsSummary | null>(null)
  const [loading, setLoading]     = useState(false)

  useEffect(() => {
    servicesApi.list().then(list => {
      setServices(list)
      if (list.length > 0) setSelected(list[0].name)
    })
  }, [])

  useEffect(() => {
    if (!selected) return
    setLoading(true)
    metricsApi.summary(selected, period)
      .then(setSummary)
      .finally(() => setLoading(false))
  }, [selected, period])

  return (
    <div className="p-6 space-y-4">
      <div className="flex items-center gap-4 flex-wrap">
        <h1 className="text-xl font-bold">Metrics</h1>
        <select
          value={selected}
          onChange={e => setSelected(e.target.value)}
          className="input text-sm"
        >
          {services.map(s => <option key={s.name} value={s.name}>{s.displayName}</option>)}
        </select>
        <div className="flex gap-1">
          {(['1h', '24h', '7d'] as Period[]).map(p => (
            <button
              key={p}
              onClick={() => setPeriod(p)}
              className={`btn text-sm px-3 py-1.5 ${period === p ? 'btn-primary' : 'btn-ghost'}`}
            >
              {p}
            </button>
          ))}
        </div>
      </div>

      {loading && <div className="text-gray-500 text-sm">Loading…</div>}
      {!loading && summary && <MetricsChart summary={summary} />}
      {!loading && summary && summary.totalRequests === 0 && (
        <div className="text-gray-500 dark:text-gray-600 text-sm text-center py-12">
          No metrics data for this period. Requests are collected as services are used.
        </div>
      )}
    </div>
  )
}
