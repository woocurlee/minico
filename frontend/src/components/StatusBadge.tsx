import clsx from 'clsx'
import type { ServiceStatus, DeploymentHistory, DeploymentStatus, ManagedService, ReleaseStage } from '../types'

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

const deployLabels: Record<DeploymentStatus, string> = {
  PENDING:     '대기',
  RUNNING:     '진행 중',
  SUCCESS:     '성공',
  FAILED:      '실패',
  ROLLED_BACK: '롤백 완료',
}

const DOWN = 'bg-red-600 text-white border-red-600'
const RESTORED = 'bg-amber-500/20 text-amber-600 dark:text-amber-400 border-amber-500/30'

/** A failed release differs by what it left behind. */
const failures: Partial<Record<ReleaseStage, { label: string; color: string }>> = {
  KEPT:     { label: '실패 · 기존 버전 유지', color: RESTORED },
  RESTORED: { label: '실패 · 이전 버전 복원됨', color: RESTORED },
  STOPPED:  { label: '실패 · 중지 상태', color: deployColors.FAILED },
  DOWN:     { label: '실패 · 복원 실패', color: DOWN },
}

export function DeployBadge({ deployment }: { deployment: DeploymentHistory }) {
  const { status, stage, triggeredBy } = deployment
  const failure = status === 'FAILED' && stage ? failures[stage] : undefined
  return (
    <span className={clsx('text-xs font-medium px-2 py-0.5 rounded border whitespace-nowrap', failure?.color ?? deployColors[status])}>
      {/* A rollout starts the same files again, so there was nothing to restore. */}
      {stage === 'DOWN' && triggeredBy === 'rollout' ? '실패 · 서비스 이상' : failure?.label ?? deployLabels[status]}
    </span>
  )
}
