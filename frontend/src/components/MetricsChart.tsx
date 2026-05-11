import {
  AreaChart, Area, BarChart, Bar, XAxis, YAxis, Tooltip,
  ResponsiveContainer, PieChart, Pie, Cell, Legend,
} from 'recharts'
import type { MetricsSummary } from '../types'

interface Props {
  summary: MetricsSummary
}

const COLORS = ['#22c55e', '#facc15', '#ef4444']

export default function MetricsChart({ summary }: Props) {
  const chartData = summary.dataPoints.map(p => ({
    time: p.bucketTime.slice(11, 16),
    total: p.totalCount,
    ok: p.successCount,
    warn: p.clientErrorCount,
    err: p.serverErrorCount,
    latency: p.totalCount > 0 ? Math.round(p.totalLatencyMs / p.totalCount) : 0,
  }))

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
            <div className={`text-2xl font-bold ${s.color ?? 'text-white'}`}>{s.value}</div>
            <div className="text-xs text-gray-500 mt-1">{s.label}</div>
          </div>
        ))}
      </div>

      {/* Request volume */}
      <div className="card">
        <h3 className="text-sm font-medium text-gray-400 mb-4">Request Volume</h3>
        <ResponsiveContainer width="100%" height={200}>
          <AreaChart data={chartData}>
            <XAxis dataKey="time" tick={{ fontSize: 11, fill: '#6b7280' }} />
            <YAxis tick={{ fontSize: 11, fill: '#6b7280' }} />
            <Tooltip contentStyle={{ background: '#111827', border: '1px solid #374151' }} />
            <Area type="monotone" dataKey="ok"   stackId="1" stroke="#22c55e" fill="#22c55e20" name="2xx" />
            <Area type="monotone" dataKey="warn" stackId="1" stroke="#facc15" fill="#facc1520" name="4xx" />
            <Area type="monotone" dataKey="err"  stackId="1" stroke="#ef4444" fill="#ef444420" name="5xx" />
          </AreaChart>
        </ResponsiveContainer>
      </div>

      <div className="grid grid-cols-1 md:grid-cols-2 gap-4">
        {/* Latency */}
        <div className="card">
          <h3 className="text-sm font-medium text-gray-400 mb-4">Avg Latency (ms)</h3>
          <ResponsiveContainer width="100%" height={160}>
            <BarChart data={chartData}>
              <XAxis dataKey="time" tick={{ fontSize: 10, fill: '#6b7280' }} />
              <YAxis tick={{ fontSize: 10, fill: '#6b7280' }} />
              <Tooltip contentStyle={{ background: '#111827', border: '1px solid #374151' }} />
              <Bar dataKey="latency" fill="#0ea5e9" name="latency ms" />
            </BarChart>
          </ResponsiveContainer>
        </div>

        {/* Status distribution */}
        {pieData.length > 0 && (
          <div className="card">
            <h3 className="text-sm font-medium text-gray-400 mb-4">Status Distribution</h3>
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
