import { api } from './client'
import type { ManagedService, ProcessManager } from '../types'

export interface HealthResult {
  serviceId: number
  scope: string
  state: string
  checkedAt: number
  reason: string
}

export const servicesApi = {
  monitoring: () => api.get<HealthResult[]>('/services/monitoring'),
  list: () => api.get<ManagedService[]>('/services'),
  get:  (id: number) => api.get<ManagedService>(`/services/${id}`),
  create: (body: Partial<ManagedService>) => api.post<ManagedService>('/services', body),
  update: (id: number, body: Partial<ManagedService>) => api.put<ManagedService>(`/services/${id}`, body),
  delete: (id: number) => api.delete<void>(`/services/${id}`),
  start:  (id: number) => api.post<ManagedService>(`/services/${id}/start`),
  stop:   (id: number) => api.post<ManagedService>(`/services/${id}/stop`),
  switchTo: (id: number, target: ProcessManager) =>
    api.post<ManagedService>(`/services/${id}/process-manager?target=${target}`),
  health: (id: number) => api.get<{ serviceId: number; status: string }>(`/services/${id}/health`),
}
