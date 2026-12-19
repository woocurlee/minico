import { api } from './client'
import type { BackupOverview, BuildInfo, MetricsSummary, SystemStats } from '../types'

export const metricsApi = {
  summary: (serviceName: string, period: '1h' | '24h' | '7d' = '1h') =>
    api.get<MetricsSummary>(`/metrics/${serviceName}?period=${period}`),
}

export const systemApi = {
  version: () => api.get<BuildInfo>('/system/version'),
  stats: () => api.get<SystemStats>('/system/stats'),
  ports: () => api.get<{ ports: string[] }>('/system/ports'),
  backups: () => api.get<BackupOverview>('/system/backups'),
  restart: () => api.post<{ status: string }>('/system/restart'),
  redeploy: () => api.post<{ deploymentId: string }>('/system/redeploy'),
  redeployStreamUrl: (deploymentId: string) => `/api/system/redeploy/${deploymentId}/stream`,
}
