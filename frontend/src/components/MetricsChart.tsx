import {
  BarChart, Bar, XAxis, YAxis, Tooltip,
  ResponsiveContainer, PieChart, Pie, Cell, Legend,
} from 'recharts'
import type { MetricsSummary } from '../types'

interface Props {
  summary: MetricsSummary
}

const COLORS = ['#22c55e', '#facc15', '#ef4444']

const INTERVAL: Record<string, number> = { '1h': 1, '24h': 10, '7d': 60 }

function aggregatePoints(summary: MetricsSummary) {
  const intervalMin = INTERVAL[summary.period] ?? 1
  const buckets = new Map<string, { ok: number; warn: number; err: number; latencyMs: number; count: number }>()

  for (const p of summary.dataPoints) {
    const [date, time] = p.bucketTime.split(' ')
    const [h, m] = time.split(':').map(Number)
    const roundedMin = Math.floor(m / intervalMin) * intervalMin
    const key = `${date} ${String(h).padStart(2, '0')}:${String(roundedMin).padStart(2, '0')}`

    const cur = buckets.get(key) ?? { ok: 0, warn: 0, err: 0, latencyMs: 0, count: 0 }
    buckets.set(key, {
      ok:        cur.ok        + p.successCount,
      warn:      cur.warn      + p.clientErrorCount,
      err:       cur.err       + p.serverErrorCount,
      latencyMs: cur.latencyMs + p.totalLatencyMs,
      count:     cur.count     + p.totalCount,
    })
  }

  return Array.from(buckets.entries())
    .sort(([a], [b]) => a.localeCompare(b))
    .map(([key, v]) => ({
      time: summary.period === '1h' ? key.slice(11, 16) : key.slice(5, 16),
      ok:      v.ok,
      warn:    v.warn,
      err:     v.err,
      latency: v.count > 0 ? Math.round(v.latencyMs / v.count) : 0,
    }))
}

export default function MetricsChart({ summary }: Props) {
  const isLongLabel = summary.period !== '1h'
  const chartData = aggregatePoints(summary)

  const pieData = [
    { name: '2xx', value: summary.successRequests },
    { name: '4xx', value: summary.clientErrors },
    { name: '5xx', value: summary.serverErrors },
  ].filter(d => d.value > 0)

  return (
    <div className="space-y-6">
      {/* Stats row */}
      <div className="grid grid-cols-2 sm:grid-cols-4 gap-3">
        {[
          { label: 'Total', value: summary.totalRequests.toLocaleString() },
          { label: '2xx', value: summary.successRequests.toLocaleString(), color: 'text-green-400' },
          { label: '4xx/5xx', value: (summary.clientErrors + summary.serverErrors).toLocaleString(), color: 'text-red-400' },
          { label: 'Avg Latency', value: `${Math.round(summary.avgLatencyMs)}ms` },
        ].map(s => (
          <div key={s.label} className="card text-center">
            <div className={`text-2xl font-bold ${s.color ?? 'text-gray-900 dark:text-white'}`}>{s.value}</div>
            <div className="text-xs text-gray-500 mt-1">{s.label}</div>
          </div>
        ))}
      </div>

      {/* Request volume */}
      <div className="card">
        <h3 className="text-sm font-medium text-gray-500 dark:text-gray-400 mb-4">Request Volume</h3>
        <ResponsiveContainer width="100%" height={200}>
          <BarChart data={chartData}>
            <XAxis dataKey="time" tick={{ fontSize: 11, fill: 'var(--chart-tick)' }} angle={isLongLabel ? -35 : 0} textAnchor={isLongLabel ? 'end' : 'middle'} height={isLongLabel ? 48 : 30} />
            <YAxis tick={{ fontSize: 11, fill: 'var(--chart-tick)' }} />
            <Tooltip contentStyle={{ background: 'var(--tooltip-bg)', border: '1px solid var(--tooltip-border)', color: 'var(--tooltip-text)' }} cursor={{ fill: 'transparent' }} />
            <Bar dataKey="ok"   stackId="1" fill="#22c55e" name="2xx" />
            <Bar dataKey="warn" stackId="1" fill="#facc15" name="4xx" />
            <Bar dataKey="err"  stackId="1" fill="#ef4444" name="5xx" radius={[3, 3, 0, 0]} />
          </BarChart>
        </ResponsiveContainer>
      </div>

      <div className="grid grid-cols-1 md:grid-cols-2 gap-4">
        {/* Latency */}
        <div className="card">
          <h3 className="text-sm font-medium text-gray-500 dark:text-gray-400 mb-4">Avg Latency (ms)</h3>
          <ResponsiveContainer width="100%" height={160}>
            <BarChart data={chartData}>
              <XAxis dataKey="time" tick={{ fontSize: 10, fill: 'var(--chart-tick)' }} angle={isLongLabel ? -35 : 0} textAnchor={isLongLabel ? 'end' : 'middle'} height={isLongLabel ? 48 : 30} />
              <YAxis tick={{ fontSize: 10, fill: 'var(--chart-tick)' }} />
              <Tooltip contentStyle={{ background: 'var(--tooltip-bg)', border: '1px solid var(--tooltip-border)', color: 'var(--tooltip-text)' }} cursor={{ fill: 'transparent' }} />
              <Bar dataKey="latency" fill="#0ea5e9" name="latency ms" />
            </BarChart>
          </ResponsiveContainer>
        </div>

        {/* Status distribution */}
        {pieData.length > 0 && (
          <div className="card">
            <h3 className="text-sm font-medium text-gray-500 dark:text-gray-400 mb-4">Status Distribution</h3>
            <ResponsiveContainer width="100%" height={160}>
              <PieChart>
                <Pie data={pieData} cx="50%" cy="50%" outerRadius={60} dataKey="value" label={({ name, percent }) => `${name} ${(percent * 100).toFixed(0)}%`}>
                  {pieData.map((_, i) => <Cell key={i} fill={COLORS[i]} />)}
                </Pie>
                <Legend />
              </PieChart>
            </ResponsiveContainer>
          </div>
        )}
      </div>
    </div>
  )
}
