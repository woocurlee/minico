import { useEffect, useState } from 'react'
import { servicesApi, type HealthResult } from '../api/services'
import { systemApi } from '../api/metrics'
import type { ManagedService, SystemStats } from '../types'
import ServiceCard from '../components/ServiceCard'
import { AlertCircle, CheckCircle, Server, Activity } from 'lucide-react'

function fmtBytes(b: number) {
  if (b > 1e9) return `${(b / 1e9).toFixed(1)} GB`
  if (b > 1e6) return `${(b / 1e6).toFixed(1)} MB`
  return `${(b / 1e3).toFixed(0)} KB`
}

export default function Dashboard() {
  const [services, setServices] = useState<ManagedService[]>([])
  const [checks, setChecks] = useState<HealthResult[]>([])
  const [stats, setStats] = useState<SystemStats | null>(null)

  const load = async () => {
    const [svcs, sys, health] = await Promise.allSettled([
      servicesApi.list(),
      systemApi.stats(),
      servicesApi.monitoring(),
    ])
    if (svcs.status === 'fulfilled') setServices(svcs.value)
    if (health.status === 'fulfilled') setChecks(health.value)
    if (sys.status === 'fulfilled') setStats(sys.value)
  }

  useEffect(() => {
    load()
    const timer = window.setInterval(load, 30000)
    return () => window.clearInterval(timer)
  }, [])

  const running = services.filter(s => s.status === 'RUNNING').length
  const errors  = services.filter(s => s.status === 'ERROR').length

  return (
    <div className="p-6 space-y-6">
      <h1 className="text-xl font-bold">Dashboard</h1>

      {/* Summary cards */}
      <div className="grid grid-cols-2 md:grid-cols-4 gap-3">
        <div className="card flex items-center gap-3">
          <Server size={20} className="text-sky-500 dark:text-sky-400" />
          <div>
            <div className="text-2xl font-bold">{services.length}</div>
            <div className="text-xs text-gray-500">Total services</div>
          </div>
        </div>
        <div className="card flex items-center gap-3">
          <CheckCircle size={20} className="text-green-500 dark:text-green-400" />
          <div>
            <div className="text-2xl font-bold text-green-500 dark:text-green-400">{running}</div>
            <div className="text-xs text-gray-500">Running</div>
          </div>
        </div>
        <div className="card flex items-center gap-3">
          <AlertCircle size={20} className="text-red-500 dark:text-red-400" />
          <div>
            <div className="text-2xl font-bold text-red-500 dark:text-red-400">{errors}</div>
            <div className="text-xs text-gray-500">Errors</div>
          </div>
        </div>
        {stats && (
          <div className="card flex items-center gap-3">
            <Activity size={20} className="text-yellow-500 dark:text-yellow-400" />
            <div>
              <div className="text-2xl font-bold">{stats.cpu.systemLoadAverage.toFixed(2)}</div>
              <div className="text-xs text-gray-500">Load avg</div>
            </div>
          </div>
        )}
      </div>

      {/* System stats */}
      {stats && (
        <div className="card space-y-3">
          <h2 className="text-sm font-semibold text-gray-500 dark:text-gray-400">System · {stats.cpu.osName} {stats.cpu.osVersion}</h2>
          <div className="grid grid-cols-2 md:grid-cols-3 gap-4 text-sm">
            <div>
              <div className="label">Memory</div>
              <div className="mt-1 font-mono">
                {fmtBytes(stats.memory.usedBytes)} / {fmtBytes(stats.memory.totalBytes)}
              </div>
              <div className="h-1.5 bg-gray-200 dark:bg-gray-800 rounded mt-1.5">
                <div
                  className="h-full bg-sky-500 rounded"
                  style={{ width: `${(stats.memory.usedBytes / stats.memory.totalBytes) * 100}%` }}
                />
              </div>
            </div>
            <div>
              <div className="label">JVM Heap</div>
              <div className="mt-1 font-mono">
                {fmtBytes(stats.memory.heapUsedBytes)} / {fmtBytes(stats.memory.heapMaxBytes)}
              </div>
              <div className="h-1.5 bg-gray-200 dark:bg-gray-800 rounded mt-1.5">
                <div
                  className="h-full bg-purple-500 rounded"
                  style={{ width: `${(stats.memory.heapUsedBytes / stats.memory.heapMaxBytes) * 100}%` }}
                />
              </div>
            </div>
            <div>
              <div className="label">CPU cores</div>
              <div className="mt-1 font-mono">{stats.cpu.availableProcessors} · {stats.cpu.arch}</div>
            </div>
          </div>
        </div>
      )}

      {/* Service cards */}
      <div>
        <h2 className="text-sm font-semibold text-gray-500 dark:text-gray-400 mb-3">Services</h2>
        {services.length === 0 ? (
          <p className="text-gray-400 dark:text-gray-600 text-sm">No services registered yet. Go to Services to add one.</p>
        ) : (
          <div className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-3 gap-3">
            {services.map(svc => (
              <ServiceCard key={svc.id} service={svc} checks={checks.filter(c => c.serviceId === svc.id)} onRefresh={load} />
            ))}
          </div>
        )}
      </div>
    </div>
  )
}
