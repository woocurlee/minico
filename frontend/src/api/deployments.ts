import { api } from './client'
import type { DeploymentHistory } from '../types'

export const deploymentsApi = {
  history: (serviceId: number, limit = 20) =>
    api.get<DeploymentHistory[]>(`/deployments/${serviceId}/history?limit=${limit}`),

  trigger: (serviceId: number) =>
    api.post<{ deploymentId: number }>(`/deployments/${serviceId}/trigger`),

  rollout: (serviceId: number) =>
    api.post<{ deploymentId: number }>(`/deployments/${serviceId}/rollout`),

  rollback: (serviceId: number) =>
    api.post<{ deploymentId: number }>(`/deployments/${serviceId}/rollback`),

  streamUrl: (serviceId: number, deploymentId: number) =>
    `/api/deployments/${serviceId}/stream/${deploymentId}`,

  rolloutStreamUrl: (serviceId: number, deploymentId: number) =>
    `/api/deployments/${serviceId}/rollout-stream/${deploymentId}`,

  rollbackStreamUrl: (serviceId: number, deploymentId: number) =>
    `/api/deployments/${serviceId}/rollback-stream/${deploymentId}`,
}
