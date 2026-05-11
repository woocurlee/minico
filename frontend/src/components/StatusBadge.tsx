import clsx from 'clsx'
import type { ServiceStatus, DeploymentStatus } from '../types'

const serviceColors: Record<ServiceStatus, string> = {
  RUNNING:  'bg-green-500/20 text-green-400 border-green-500/30',
  STOPPED:  'bg-gray-500/20 text-gray-400 border-gray-500/30',
  STARTING: 'bg-yellow-500/20 text-yellow-400 border-yellow-500/30',
  ERROR:    'bg-red-500/20 text-red-400 border-red-500/30',
  UNKNOWN:  'bg-gray-700/40 text-gray-500 border-gray-600/30',
}

const deployColors: Record<DeploymentStatus, string> = {
  PENDING:     'bg-gray-500/20 text-gray-400 border-gray-500/30',
  RUNNING:     'bg-yellow-500/20 text-yellow-400 border-yellow-500/30',
  SUCCESS:     'bg-green-500/20 text-green-400 border-green-500/30',
  FAILED:      'bg-red-500/20 text-red-400 border-red-500/30',
  ROLLED_BACK: 'bg-purple-500/20 text-purple-400 border-purple-500/30',
}

export function ServiceBadge({ status }: { status: ServiceStatus }) {
  return (
    <span className={clsx('text-xs font-medium px-2 py-0.5 rounded border', serviceColors[status])}>
      {status}
    </span>
  )
}

export function DeployBadge({ status }: { status: DeploymentStatus }) {
  return (
    <span className={clsx('text-xs font-medium px-2 py-0.5 rounded border', deployColors[status])}>
      {status}
    </span>
  )
}
