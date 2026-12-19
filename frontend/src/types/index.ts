export type ServiceStatus = 'RUNNING' | 'STOPPED' | 'UNKNOWN' | 'STARTING' | 'ERROR'
export type DeploymentStatus = 'PENDING' | 'RUNNING' | 'SUCCESS' | 'FAILED' | 'ROLLED_BACK'
/** What became of the service after a failed release. Missing for older rows. */
export type ReleaseStage = 'PREPARING' | 'REPLACING' | 'KEPT' | 'RESTORED' | 'STOPPED' | 'DOWN'
export type BuildTool = 'GRADLE' | 'NPM'
export type ProcessManager = 'NOHUP' | 'LAUNCHD'

export interface ManagedService {
  id: number
  name: string
  displayName: string
  description?: string
  port?: number
  workingDir: string
  startCommand: string
  buildTool: BuildTool
  jarPath?: string
  gitRepo?: string
  branch: string
  healthCheckUrl?: string
  envFile?: string
  status: ServiceStatus
  pid?: number
  enabled: boolean
  whitelisted: boolean
  processManager: ProcessManager
  hold?: 'STOPPED' | 'CRASH_LOOP'
  switchingTo?: ProcessManager
  createdAt?: string
  updatedAt?: string
}

export interface DeploymentHistory {
  id: number
  serviceId: number
  commitHash?: string
  branch: string
  status: DeploymentStatus
  triggeredBy: string
  startedAt?: string
  finishedAt?: string
  errorMessage?: string
  previousJarPath?: string
  jarPath?: string
  stage?: ReleaseStage | null
}

export interface RequestMetric {
  id: number
  serviceName: string
  bucketTime: string
  totalCount: number
  successCount: number
  clientErrorCount: number
  serverErrorCount: number
  totalLatencyMs: number
  avgLatencyMs: number
}

export interface MetricsSummary {
  serviceName: string
  period: string
  totalRequests: number
  successRequests: number
  clientErrors: number
  serverErrors: number
  avgLatencyMs: number
  dataPoints: RequestMetric[]
}

export interface SystemStats {
  cpu: {
    availableProcessors: number
    systemLoadAverage: number
    osName: string
    osVersion: string
    arch: string
  }
  memory: {
    totalBytes: number
    usedBytes: number
    freeBytes: number
    heapUsedBytes: number
    heapMaxBytes: number
  }
  disk: Array<{
    path: string
    totalBytes: number
    freeBytes: number
    usableBytes: number
  }>
  jvm: {
    version: string
    uptime: number
    startTime: number
  }
}

export interface BuildInfo {
  version: string
  commitSha: string
  branch: string
  buildTime: string
  expectedCommitSha: string
  latest: boolean | null
}

export interface BackupOverview {
  enabled: boolean
  backups: Array<{
    name: string
    state: 'OK' | 'FAILED' | 'PENDING'
    lastSuccessAt: number | null
    sizeBytes: number | null
    reason: string | null
  }>
}

export interface LogEntry {
  line: string
  level: string
  timestamp?: string
}
