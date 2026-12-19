import { useEffect, useRef, useState } from 'react'
import { systemApi } from '../api/metrics'
import { openEventSource, serverResponds } from '../auth/session'
import type { BackupOverview, BuildInfo, SystemStats } from '../types'
import { CheckCircle2, Clock, CloudUpload, RefreshCw, TriangleAlert } from 'lucide-react'
import clsx from 'clsx'

function fmtBytes(b: number) {
  if (b > 1e9) return `${(b / 1e9).toFixed(2)} GB`
  if (b > 1e6) return `${(b / 1e6).toFixed(1)} MB`
  return `${(b / 1e3).toFixed(0)} KB`
}

function fmtUptime(ms: number) {
  const s = Math.floor(ms / 1000)
  const h = Math.floor(s / 3600)
  const m = Math.floor((s % 3600) / 60)
  return `${h}h ${m}m`
}

function formatBuildTime(value: string) {
  if (value === 'unknown') return value
  const date = new Date(value)
  return Number.isNaN(date.getTime()) ? value : date.toLocaleString()
}

function VersionStatus({ buildInfo }: { buildInfo: BuildInfo }) {
  if (buildInfo.latest === true) {
    return (
      <span className="flex items-center gap-1.5 text-xs text-emerald-600 dark:text-emerald-400 whitespace-nowrap">
        <CheckCircle2 size={15} /> Latest
      </span>
    )
  }
  if (buildInfo.latest === false) {
    return (
      <span className="flex items-center gap-1.5 text-xs text-red-600 dark:text-red-400 whitespace-nowrap">
        <TriangleAlert size={15} /> Outdated
      </span>
    )
  }
  return <span className="text-xs text-gray-400 whitespace-nowrap">Status unknown</span>
}

const BACKUP_STATES = {
  OK: { label: 'OK', color: 'text-emerald-600 dark:text-emerald-400', Icon: CheckCircle2 },
  FAILED: { label: 'Failed', color: 'text-red-600 dark:text-red-400', Icon: TriangleAlert },
  PENDING: { label: 'No backup yet', color: 'text-gray-500 dark:text-gray-400', Icon: Clock },
}

function BackupCard({ overview }: { overview: BackupOverview }) {
  const failed = overview.backups.some(b => b.state === 'FAILED')
  return (
    <div className={clsx('card', failed && 'border-red-300 dark:border-red-900')}>
      <h2 className="text-sm font-semibold text-gray-500 dark:text-gray-400">Database backups</h2>
      {overview.backups.length === 0 && (
        <p className="mt-3 text-sm text-gray-500 dark:text-gray-400">
          {overview.enabled ? 'No databases are configured.' : 'Backups are turned off.'}
        </p>
      )}
      {overview.backups.map(backup => {
        const { label, color, Icon } = BACKUP_STATES[backup.state]
        return (
          <div key={backup.name} className="mt-3">
            <div className="grid grid-cols-2 md:grid-cols-4 gap-4 text-sm">
              <div><div className="label">Database</div><div className="mt-1 font-mono">{backup.name}</div></div>
              <div>
                <div className="label">Last success</div>
                <div className="mt-1">{backup.lastSuccessAt === null ? '—' : new Date(backup.lastSuccessAt).toLocaleString()}</div>
              </div>
              <div><div className="label">Size</div><div className="mt-1">{backup.sizeBytes === null ? '—' : fmtBytes(backup.sizeBytes)}</div></div>
              <div>
                <div className="label">State</div>
                <div className={clsx('mt-1 flex items-center gap-1.5', color)}><Icon size={15} /> {label}</div>
              </div>
            </div>
            {backup.reason && <p className="mt-1 text-xs text-red-600 dark:text-red-400">{backup.reason}</p>}
          </div>
        )
      })}
    </div>
  )
}

function ProgressBar({ value, max, color = 'bg-sky-500' }: { value: number; max: number; color?: string }) {
  const pct = Math.min(100, (value / max) * 100)
  return (
    <div className="h-2 bg-gray-200 dark:bg-gray-800 rounded-full overflow-hidden">
      <div className={`h-full ${color} rounded-full transition-all`} style={{ width: `${pct}%` }} />
    </div>
  )
}

export default function SystemPage() {
  const [stats, setStats] = useState<SystemStats | null>(null)
  const [ports, setPorts] = useState<string[]>([])
  const [buildInfo, setBuildInfo] = useState<BuildInfo | null>(null)
  const [backups, setBackups] = useState<BackupOverview | null>(null)
  const [loading, setLoading] = useState(false)
  const [redeploying, setRedeploying] = useState(false)
  const [deploymentLogs, setDeploymentLogs] = useState<string[]>([])
  const deploymentStream = useRef<EventSource | null>(null)

  const load = async () => {
    setLoading(true)
    try {
      const [s, p, v, b] = await Promise.allSettled([
        systemApi.stats(), systemApi.ports(), systemApi.version(), systemApi.backups(),
      ])
      if (s.status === 'fulfilled') setStats(s.value)
      if (p.status === 'fulfilled') setPorts(p.value.ports)
      if (v.status === 'fulfilled') setBuildInfo(v.value)
      if (b.status === 'fulfilled') setBackups(b.value)
    } finally {
      setLoading(false)
    }
  }

  useEffect(() => { load() }, [])

  useEffect(() => () => deploymentStream.current?.close(), [])

  const waitForRestart = () => {
    let sawShutdown = false
    const poll = window.setInterval(async () => {
      if (!await serverResponds()) {
        sawShutdown = true
      } else if (sawShutdown) {
        window.clearInterval(poll)
        location.reload()
      }
    }, 1000)
  }

  const redeploy = async () => {
    if (!confirm('운영 소스를 pull하고 프론트엔드와 백엔드를 빌드한 뒤 minico를 재시작하시겠습니까?')) return

    setRedeploying(true)
    setDeploymentLogs([])
    try {
      const { deploymentId } = await systemApi.redeploy()
      const stream = openEventSource(systemApi.redeployStreamUrl(deploymentId))
      deploymentStream.current = stream
      stream.addEventListener('step', event => {
        setDeploymentLogs(previous => [...previous, `\n▶ ${((event as MessageEvent).data as string).toUpperCase()}`])
      })
      stream.addEventListener('log', event => {
        setDeploymentLogs(previous => [...previous, (event as MessageEvent).data as string])
      })
      stream.addEventListener('info', event => {
        setDeploymentLogs(previous => [...previous, `ℹ️  ${(event as MessageEvent).data as string}`])
      })
      stream.addEventListener('failed', event => {
        setDeploymentLogs(previous => [...previous, `❌ ${(event as MessageEvent).data as string}`])
        setRedeploying(false)
        stream.close()
      })
      stream.addEventListener('restarting', event => {
        setDeploymentLogs(previous => [...previous, `✅ ${(event as MessageEvent).data as string}`])
        stream.close()
        waitForRestart()
      })
    } catch (error) {
      setDeploymentLogs([`❌ ${error instanceof Error ? error.message : 'Failed to start deployment'}`])
      setRedeploying(false)
    }
  }

  if (!stats) return <div className="p-6 text-gray-500 text-sm">{loading ? 'Loading…' : 'Failed to load stats.'}</div>

  return (
    <div className="p-6 space-y-5">
      <div className="flex items-center gap-3 flex-wrap">
        <h1 className="text-xl font-bold">System</h1>
        <button onClick={load} disabled={loading} className="btn-ghost p-2" title="Refresh">
          <RefreshCw size={14} className={loading ? 'animate-spin' : ''} />
        </button>
        <button
          onClick={redeploy}
          disabled={redeploying}
          className="btn-primary flex items-center gap-2 text-sm"
          title="git pull부터 프론트엔드·백엔드 빌드와 재시작까지 수행"
        >
          <CloudUpload size={14} className={redeploying ? 'animate-pulse' : ''} />
          {redeploying ? 'Redeploying…' : '운영 재배포'}
        </button>
      </div>

      {deploymentLogs.length > 0 && (
        <div className="card">
          <h2 className="text-sm font-medium text-gray-500 dark:text-gray-400 mb-2">Minico deployment output</h2>
          <div className="bg-gray-100 dark:bg-gray-950 rounded p-3 font-mono text-xs h-64 overflow-auto">
            {deploymentLogs.map((line, index) => (
              <div
                key={index}
                className={line.startsWith('❌') ? 'text-red-500 dark:text-red-400' : line.startsWith('▶') ? 'text-sky-500 dark:text-sky-400 font-semibold' : 'text-gray-700 dark:text-gray-300'}
              >
                {line}
              </div>
            ))}
          </div>
        </div>
      )}

      {buildInfo && (
        <div className={clsx(
          'card',
          buildInfo.latest === false && 'border-red-300 dark:border-red-900',
        )}>
          <div className="flex items-start justify-between gap-4">
            <div>
              <h2 className="text-sm font-semibold text-gray-500 dark:text-gray-400">Build</h2>
              <div className="mt-3 grid grid-cols-2 md:grid-cols-4 gap-4 text-sm">
                <div><div className="label">Version</div><div className="mt-1 font-mono">{buildInfo.version}</div></div>
                <div><div className="label">Commit</div><div className="mt-1 font-mono" title={buildInfo.commitSha}>{buildInfo.commitSha.slice(0, 12)}</div></div>
                <div><div className="label">Branch</div><div className="mt-1 font-mono">{buildInfo.branch}</div></div>
                <div><div className="label">Build time</div><div className="mt-1">{formatBuildTime(buildInfo.buildTime)}</div></div>
              </div>
            </div>
            <VersionStatus buildInfo={buildInfo} />
          </div>
          {buildInfo.latest === false && (
            <div className="mt-3 text-xs text-red-600 dark:text-red-400 font-mono">
              Expected {buildInfo.expectedCommitSha.slice(0, 12)} — the running build is not the latest deployment target.
            </div>
          )}
        </div>
      )}

      {backups && <BackupCard overview={backups} />}

      <div className="grid grid-cols-1 md:grid-cols-2 gap-4">
        {/* CPU */}
        <div className="card space-y-3">
          <h2 className="text-sm font-semibold text-gray-500 dark:text-gray-400">CPU</h2>
          <div className="grid grid-cols-2 gap-2 text-sm">
            <div><div className="label">OS</div><div className="mt-1">{stats.cpu.osName} {stats.cpu.osVersion}</div></div>
            <div><div className="label">Arch</div><div className="mt-1">{stats.cpu.arch}</div></div>
            <div><div className="label">Cores</div><div className="mt-1">{stats.cpu.availableProcessors}</div></div>
            <div><div className="label">Load avg</div><div className="mt-1">{stats.cpu.systemLoadAverage.toFixed(2)}</div></div>
          </div>
        </div>

        {/* JVM */}
        <div className="card space-y-3">
          <h2 className="text-sm font-semibold text-gray-500 dark:text-gray-400">JVM</h2>
          <div className="grid grid-cols-2 gap-2 text-sm">
            <div><div className="label">Java</div><div className="mt-1">{stats.jvm.version}</div></div>
            <div><div className="label">Uptime</div><div className="mt-1">{fmtUptime(stats.jvm.uptime)}</div></div>
            <div className="col-span-2">
              <div className="label mb-1">Heap: {fmtBytes(stats.memory.heapUsedBytes)} / {fmtBytes(stats.memory.heapMaxBytes)}</div>
              <ProgressBar value={stats.memory.heapUsedBytes} max={stats.memory.heapMaxBytes} color="bg-purple-500" />
            </div>
          </div>
        </div>

        {/* Memory */}
        <div className="card space-y-3">
          <h2 className="text-sm font-semibold text-gray-500 dark:text-gray-400">Memory</h2>
          <div className="space-y-2 text-sm">
            <div className="flex justify-between text-gray-500 dark:text-gray-400">
              <span>Used</span>
              <span>{fmtBytes(stats.memory.usedBytes)} / {fmtBytes(stats.memory.totalBytes)}</span>
            </div>
            <ProgressBar
              value={stats.memory.usedBytes}
              max={stats.memory.totalBytes}
              color={stats.memory.usedBytes / stats.memory.totalBytes > 0.85 ? 'bg-red-500' : 'bg-sky-500'}
            />
            <div className="text-xs text-gray-400 dark:text-gray-600">JVM heap max: {fmtBytes(stats.memory.heapMaxBytes)}</div>
          </div>
        </div>

        {/* Disk */}
        <div className="card space-y-3">
          <h2 className="text-sm font-semibold text-gray-500 dark:text-gray-400">Disk</h2>
          {stats.disk.map((d, i) => (
            <div key={i} className="space-y-1 text-sm">
              <div className="flex justify-between text-gray-500 dark:text-gray-400">
                <span className="font-mono text-xs">{d.path}</span>
                <span>{fmtBytes(d.totalBytes - d.freeBytes)} / {fmtBytes(d.totalBytes)}</span>
              </div>
              <ProgressBar
                value={d.totalBytes - d.freeBytes}
                max={d.totalBytes}
                color={(d.totalBytes - d.freeBytes) / d.totalBytes > 0.9 ? 'bg-red-500' : 'bg-emerald-500'}
              />
            </div>
          ))}
        </div>
      </div>

      {/* Ports */}
      {ports.length > 0 && (
        <div className="card">
          <h2 className="text-sm font-semibold text-gray-500 dark:text-gray-400 mb-3">Active TCP ports (LISTEN)</h2>
          <div className="font-mono text-xs text-gray-500 dark:text-gray-400 space-y-1 max-h-64 overflow-auto">
            {ports.map((line, i) => <div key={i}>{line}</div>)}
          </div>
        </div>
      )}
    </div>
  )
}
