import { Outlet, NavLink } from 'react-router-dom'
import {
  LayoutDashboard, Server, ScrollText, Rocket, BarChart2, Cpu, RotateCw, Sun, Moon,
} from 'lucide-react'
import clsx from 'clsx'
import { useState } from 'react'
import { useTheme } from '../context/ThemeContext'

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
  const { theme, toggle } = useTheme()

  const restart = async () => {
    if (!confirm('minico를 재시작하시겠습니까?')) return
    setRestarting(true)
    try { await fetch('/api/system/restart', { method: 'POST' }) } catch (_) {}
    const poll = setInterval(async () => {
      try {
        const res = await fetch('/api/system/stats')
        if (res.ok) { clearInterval(poll); location.reload() }
      } catch (_) {}
    }, 1500)
  }

  return (
    <div className="flex h-screen overflow-hidden">
      {/* Sidebar */}
      <aside className="w-56 flex-shrink-0 bg-white dark:bg-gray-900 border-r border-gray-200 dark:border-gray-800 flex flex-col">
        <div className="h-14 flex items-center px-5 border-b border-gray-200 dark:border-gray-800">
          <span className="font-bold text-sky-500 dark:text-sky-400 tracking-tight text-lg">minico</span>
          <span className="ml-2 text-xs text-gray-400 dark:text-gray-500">dashboard</span>
        </div>
        <nav className="flex-1 p-3 space-y-1">
          {nav.map(({ to, icon: Icon, label }) => (
            <NavLink
              key={to}
              to={to}
              className={({ isActive }) =>
                clsx(
                  'flex items-center gap-3 px-3 py-2 rounded-lg text-sm transition-colors',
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
        <div className="p-4 border-t border-gray-200 dark:border-gray-800 flex items-center justify-between">
          <span className="text-xs text-gray-400 dark:text-gray-600">Mac Mini · Spring Boot</span>
          <div className="flex items-center gap-2">
            <button
              onClick={toggle}
              className="text-gray-400 hover:text-gray-600 dark:text-gray-500 dark:hover:text-gray-300 transition-colors"
              title={theme === 'dark' ? '라이트 모드' : '다크 모드'}
            >
              {theme === 'dark' ? <Sun size={14} /> : <Moon size={14} />}
            </button>
            <button
              onClick={restart}
              disabled={restarting}
              className="text-gray-400 hover:text-gray-600 dark:text-gray-500 dark:hover:text-gray-300 disabled:opacity-40 transition-colors"
              title="minico 재시작"
            >
              <RotateCw size={14} className={restarting ? 'animate-spin' : ''} />
            </button>
          </div>
        </div>
      </aside>

      {/* Main */}
      <main className="flex-1 overflow-auto bg-gray-50 dark:bg-gray-950">
        <Outlet />
      </main>
    </div>
  )
}
