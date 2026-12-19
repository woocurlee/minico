import { Outlet, NavLink } from 'react-router-dom'
import {
  LayoutDashboard, Server, ScrollText, Rocket, BarChart2, Cpu, RotateCw, Sun, Moon, LogOut,
} from 'lucide-react'
import clsx from 'clsx'
import { useEffect, useState } from 'react'
import { useTheme } from '../context/ThemeContext'
import { api } from '../api/client'
import { systemApi } from '../api/metrics'
import { serverResponds } from '../auth/session'
import type { BuildInfo } from '../types'

const nav = [
  { to: '/dashboard',   icon: LayoutDashboard, label: 'Dashboard' },
  { to: '/services',    icon: Server,           label: 'Services' },
  { to: '/logs',        icon: ScrollText,       label: 'Logs' },
  { to: '/deployments', icon: Rocket,           label: 'Deploy' },
  { to: '/metrics',     icon: BarChart2,        label: 'Metrics' },
  { to: '/system',      icon: Cpu,              label: 'System' },
]

export default function Layout() {
  const [restarting, setRestarting] = useState(false)
  const [buildInfo, setBuildInfo] = useState<BuildInfo | null>(null)
  const { theme, toggle } = useTheme()

  useEffect(() => {
    systemApi.version().then(setBuildInfo).catch(() => undefined)
  }, [])

  const restart = async () => {
    if (!confirm('minico를 재시작하시겠습니까?')) return
    setRestarting(true)
    try { await systemApi.restart() } catch (_) { setRestarting(false); return }
    const poll = setInterval(async () => {
      if (await serverResponds()) { clearInterval(poll); location.reload() }
    }, 1500)
  }

  const logout = async () => {
    try { await api.post('/auth/logout') } catch (_) { alert('로그아웃하지 못했습니다.'); return }
    location.reload()
  }

  return (
    <div className="flex flex-col md:flex-row h-dvh overflow-hidden">
      {/* Sidebar, or a top bar on phones */}
      <aside className="relative md:w-56 flex-shrink-0 bg-white dark:bg-gray-900 border-b md:border-b-0 md:border-r border-gray-200 dark:border-gray-800 flex flex-col">
        <div className="h-14 flex items-center px-5 md:border-b border-gray-200 dark:border-gray-800">
          <span className="font-bold text-sky-500 dark:text-sky-400 tracking-tight text-lg">minico</span>
          <span className="ml-2 text-xs text-gray-400 dark:text-gray-500">dashboard</span>
        </div>
        <nav className="md:flex-1 px-3 pb-2 md:p-3 flex md:block gap-1 overflow-x-auto md:space-y-1">
          {nav.map(({ to, icon: Icon, label }) => (
            <NavLink
              key={to}
              to={to}
              className={({ isActive }) =>
                clsx(
                  'flex flex-shrink-0 items-center gap-2 md:gap-3 px-3 py-2.5 md:py-2 rounded-lg text-sm transition-colors',
                  isActive
                    ? 'bg-sky-600/20 text-sky-500 dark:text-sky-400'
                    : 'text-gray-500 hover:bg-gray-100 hover:text-gray-900 dark:text-gray-400 dark:hover:bg-gray-800 dark:hover:text-gray-200',
                )
              }
            >
              <Icon size={16} />
              {label}
            </NavLink>
          ))}
        </nav>
        <div className="absolute right-2 top-0 h-14 flex items-center md:static md:block md:h-auto md:p-4 md:border-t border-gray-200 dark:border-gray-800 md:space-y-3">
          {buildInfo && (
            <div
              className="hidden md:flex items-center justify-between gap-2 font-mono text-[11px]"
              title={`Branch: ${buildInfo.branch}\nBuild time: ${buildInfo.buildTime}\nExpected: ${buildInfo.expectedCommitSha}`}
            >
              <span className="text-gray-400 dark:text-gray-500 truncate">
                v{buildInfo.version} · {buildInfo.commitSha.slice(0, 7)}
              </span>
              <span className={clsx(
                'h-2 w-2 rounded-full flex-shrink-0',
                buildInfo.latest === true && 'bg-emerald-500',
                buildInfo.latest === false && 'bg-red-500',
                buildInfo.latest === null && 'bg-gray-400',
              )} />
            </div>
          )}
          <div className="flex items-center justify-between">
            <span className="hidden md:inline text-xs text-gray-400 dark:text-gray-600">Mac Mini · Spring Boot</span>
            <div className="flex items-center md:gap-2">
              <button
                onClick={toggle}
                className="p-3 md:p-0 text-gray-400 hover:text-gray-600 dark:text-gray-500 dark:hover:text-gray-300 transition-colors"
                title={theme === 'dark' ? '라이트 모드' : '다크 모드'}
              >
                {theme === 'dark' ? <Sun size={14} /> : <Moon size={14} />}
              </button>
              <button
                onClick={restart}
                disabled={restarting}
                className="p-3 md:p-0 text-gray-400 hover:text-gray-600 dark:text-gray-500 dark:hover:text-gray-300 disabled:opacity-40 transition-colors"
                title="minico 재시작"
              >
                <RotateCw size={14} className={restarting ? 'animate-spin' : ''} />
              </button>
              <button
                onClick={logout}
                className="p-3 md:p-0 text-gray-400 hover:text-gray-600 dark:text-gray-500 dark:hover:text-gray-300 transition-colors"
                title="로그아웃"
                aria-label="로그아웃"
              >
                <LogOut size={14} />
              </button>
            </div>
          </div>
        </div>
      </aside>

      {/* Main */}
      <main className="flex-1 min-h-0 overflow-auto bg-gray-50 dark:bg-gray-950">
        <Outlet />
      </main>
    </div>
  )
}
