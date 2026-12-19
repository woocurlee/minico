import clsx from 'clsx'
import type { ServiceStatus, DeploymentStatus, ManagedService } from '../types'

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

/** Whether a minico restart takes the service down with it. */
export function RunMethodBadge({ service }: { service: ManagedService }) {
  const separate = service.processManager === 'LAUNCHD'
  return (
    <span
      title={separate ? '별도 launchd 작업으로 실행되어 minico가 재시작해도 유지됩니다' : 'minico가 재시작하면 함께 종료되고 다시 시작됩니다'}
      className={clsx('text-xs font-medium px-2 py-0.5 rounded border whitespace-nowrap',
        separate ? 'bg-sky-500/10 text-sky-600 dark:text-sky-400 border-sky-500/30' : 'bg-gray-500/10 text-gray-500 border-gray-500/30')}
    >
      {service.switchingTo ? '전환 중' : separate ? '독립 실행' : 'minico 종속'}
    </span>
  )
}

export function CrashLoopNotice({ service }: { service: ManagedService }) {
  if (service.hold !== 'CRASH_LOOP') return null
  return <p className="text-xs text-red-500">반복 종료되어 자동으로 중지했습니다. 로그를 확인한 뒤 다시 시작하세요.</p>
}

export function DeployBadge({ status }: { status: DeploymentStatus }) {
  return (
    <span className={clsx('text-xs font-medium px-2 py-0.5 rounded border', deployColors[status])}>
      {status}
    </span>
  )
}
