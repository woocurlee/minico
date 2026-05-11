import { api } from './client'
import type { LogEntry } from '../types'

export const logsApi = {
  files: (serviceName: string) =>
    api.get<{ files: string[] }>(`/logs/${serviceName}/files`),

  read: (serviceName: string, params: { level?: string; keyword?: string; lines?: number; file?: string }) => {
    const qs = new URLSearchParams()
    if (params.level)   qs.set('level', params.level)
    if (params.keyword) qs.set('keyword', params.keyword)
    if (params.lines)   qs.set('lines', String(params.lines))
    if (params.file)    qs.set('file', params.file)
    return api.get<LogEntry[]>(`/logs/${serviceName}?${qs}`)
  },

  tailUrl: (serviceName: string) => `/api/logs/${serviceName}/tail`,
}
