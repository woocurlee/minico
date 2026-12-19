import { useEffect, useState } from 'react'
import { servicesApi } from '../api/services'
import type { ManagedService } from '../types'
import { CrashLoopNotice, RunMethodBadge, ServiceBadge } from '../components/StatusBadge'
import { ArrowLeftRight, Plus, Pencil, Trash2, X, Save } from 'lucide-react'

const EMPTY: Partial<ManagedService> = {
  name: '', displayName: '', description: '', port: undefined,
  workingDir: '', startCommand: '', buildTool: 'GRADLE', gitRepo: '', branch: 'main',
  healthCheckUrl: '', envFile: '', enabled: true, whitelisted: true,
}

export default function ServicesPage() {
  const [services, setServices] = useState<ManagedService[]>([])
  const [editing, setEditing] = useState<Partial<ManagedService> | null>(null)
  const [isNew, setIsNew] = useState(false)
  const [saving, setSaving] = useState(false)
  const [switching, setSwitching] = useState<number | null>(null)
  const [error, setError] = useState('')

  const load = () => servicesApi.list().then(setServices)
  useEffect(() => { load() }, [])

  const openNew = () => { setEditing({ ...EMPTY }); setIsNew(true) }
  const openEdit = (svc: ManagedService) => { setEditing({ ...svc }); setIsNew(false) }
  const close = () => { setEditing(null); setIsNew(false) }

  const save = async () => {
    if (!editing) return
    setSaving(true)
    setError('')
    try {
      if (isNew) await servicesApi.create(editing)
      else await servicesApi.update(editing.id!, editing)
      close()
      load()
    } catch (e) {
      close()
      setError((e as Error).message)
    } finally {
      setSaving(false)
    }
  }

  const del = async (id: number) => {
    if (!confirm('이 서비스를 삭제하시겠습니까?')) return
    setError('')
    try { await servicesApi.delete(id) } catch (e) { setError((e as Error).message) }
    load()
  }

  const switchMethod = async (svc: ManagedService) => {
    // An interrupted change is repeated, otherwise the other method is the target.
    const target = svc.switchingTo ?? (svc.processManager === 'LAUNCHD' ? 'NOHUP' : 'LAUNCHD')
    const name = target === 'LAUNCHD' ? '독립 실행(launchd)' : 'minico 종속(기존 방식)'
    if (!confirm(`${svc.displayName}을(를) ${name}으로 전환하시겠습니까?\n서비스가 재시작되며, 실패하면 이전 방식으로 돌아갑니다.`)) return
    setSwitching(svc.id)
    setError('')
    try {
      await servicesApi.switchTo(svc.id, target)
    } catch (e) {
      setError(`${svc.displayName}: ${(e as Error).message}`)
    } finally {
      setSwitching(null)
      load()
    }
  }

  const field = (key: keyof ManagedService, label: string, type = 'text', required = false) => (
    <div key={key}>
      <label className="label block mb-1">{label}{required && ' *'}</label>
      <input
        type={type}
        value={(editing?.[key] as string | number | undefined) ?? ''}
        onChange={e => setEditing(prev => ({ ...prev, [key]: type === 'number' ? Number(e.target.value) || undefined : e.target.value }))}
        className="input w-full"
        required={required}
      />
    </div>
  )

  return (
    <div className="p-6 space-y-4">
      <div className="flex items-center justify-between">
        <h1 className="text-xl font-bold">서비스</h1>
        <button onClick={openNew} className="btn-primary flex items-center gap-2 text-sm">
          <Plus size={15} /> 서비스 추가
        </button>
      </div>

      {error && <p role="alert" className="card text-sm text-red-500 break-words">{error}</p>}

      {/* Table */}
      <div className="card overflow-x-auto p-0">
        <table className="w-full text-sm">
          <thead>
            <tr className="border-b border-gray-200 dark:border-gray-800 text-gray-500">
              {['이름', '포트', '상태', 'PID', '실행 방식', 'Git', ''].map(h => (
                <th key={h} className="px-4 py-3 text-left font-medium text-xs uppercase">{h}</th>
              ))}
            </tr>
          </thead>
          <tbody>
            {services.map(svc => (
              <tr key={svc.id} className="border-b border-gray-100 dark:border-gray-800/50 hover:bg-gray-50 dark:hover:bg-gray-800/30">
                <td className="px-4 py-3">
                  <div className="font-medium">{svc.displayName}</div>
                  <div className="text-xs text-gray-500">{svc.name}</div>
                </td>
                <td className="px-4 py-3 font-mono text-sky-500 dark:text-sky-400">{svc.port ?? '—'}</td>
                <td className="px-4 py-3"><ServiceBadge status={svc.status} /><CrashLoopNotice service={svc} /></td>
                <td className="px-4 py-3 font-mono text-xs text-gray-500">{svc.pid ?? '—'}</td>
                <td className="px-4 py-3">
                  <div className="flex items-center gap-1">
                    <RunMethodBadge service={svc} />
                    <button
                      onClick={() => switchMethod(svc)}
                      disabled={switching !== null}
                      className="btn-ghost p-1.5 whitespace-nowrap text-xs flex items-center gap-1"
                      title={svc.processManager === 'LAUNCHD' ? '기존 방식으로 되돌리기' : '독립 실행으로 전환'}
                    >
                      <ArrowLeftRight size={13} /> {switching === svc.id ? '전환 중…' : '전환'}
                    </button>
                  </div>
                </td>
                <td className="px-4 py-3 text-xs text-gray-500 truncate max-w-32">{svc.gitRepo ? '✓' : '—'}</td>
                <td className="px-4 py-3">
                  <div className="flex gap-2 justify-end">
                    <button onClick={() => openEdit(svc)} className="btn-ghost p-1.5"><Pencil size={13} /></button>
                    <button onClick={() => del(svc.id)} className="btn-danger p-1.5"><Trash2 size={13} /></button>
                  </div>
                </td>
              </tr>
            ))}
          </tbody>
        </table>
        {services.length === 0 && (
          <div className="p-8 text-center text-gray-400 dark:text-gray-600 text-sm">등록된 서비스가 없습니다.</div>
        )}
      </div>

      {/* Modal */}
      {editing && (
        <div className="fixed inset-0 bg-black/60 flex items-center justify-center z-50 p-4">
          <div className="bg-white dark:bg-gray-900 border border-gray-200 dark:border-gray-700 rounded-xl w-full max-w-lg max-h-[90vh] overflow-auto">
            <div className="flex items-center justify-between p-5 border-b border-gray-200 dark:border-gray-800">
              <h2 className="font-semibold">{isNew ? '서비스 추가' : '서비스 수정'}</h2>
              <button onClick={close} className="text-gray-400 hover:text-gray-600 dark:text-gray-500 dark:hover:text-gray-300"><X size={18} /></button>
            </div>
            <div className="p-5 space-y-3">
              <div className="grid grid-cols-2 gap-3">
                {field('name', '이름 (고유 키)', 'text', true)}
                {field('displayName', '표시 이름', 'text', true)}
              </div>
              {field('description', '설명')}
              <div className="grid grid-cols-2 gap-3">
                {field('workingDir', '작업 디렉터리', 'text', true)}
                {field('port', '포트', 'number')}
              </div>
              {field('startCommand', '시작 명령어', 'text', true)}
              <div>
                <label className="label block mb-1">빌드 시스템</label>
                <select
                  value={editing?.buildTool ?? 'GRADLE'}
                  onChange={e => setEditing(prev => ({ ...prev, buildTool: e.target.value as ManagedService['buildTool'] }))}
                  className="input w-full"
                >
                  <option value="GRADLE">Gradle (JAR)</option>
                  <option value="NPM">npm (Next.js 등)</option>
                </select>
              </div>
              {editing?.buildTool !== 'NPM' && field('jarPath', 'JAR 경로')}
              <div className="grid grid-cols-2 gap-3">
                {field('gitRepo', 'Git 저장소 URL')}
                {field('branch', '브랜치')}
              </div>
              {field('healthCheckUrl', '헬스체크 URL (비우면 배포 시 프로세스 유지 여부만 확인)')}
              {field('envFile', '.env 파일 경로')}
              <div className="flex gap-4">
                <label className="flex items-center gap-2 text-sm">
                  <input type="checkbox" checked={editing.enabled ?? true}
                    onChange={e => setEditing(p => ({ ...p, enabled: e.target.checked }))} />
                  활성화
                </label>
                <label className="flex items-center gap-2 text-sm">
                  <input type="checkbox" checked={editing.whitelisted ?? true}
                    onChange={e => setEditing(p => ({ ...p, whitelisted: e.target.checked }))} />
                  배포 허용 (화이트리스트)
                </label>
              </div>
            </div>
            <div className="flex justify-end gap-2 p-5 border-t border-gray-200 dark:border-gray-800">
              <button onClick={close} className="btn-ghost text-sm">취소</button>
              <button onClick={save} disabled={saving} className="btn-primary flex items-center gap-2 text-sm">
                <Save size={14} /> {saving ? '저장 중…' : '저장'}
              </button>
            </div>
          </div>
        </div>
      )}
    </div>
  )
}
