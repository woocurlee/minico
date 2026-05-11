import { Outlet, NavLink } from 'react-router-dom'
import {
  LayoutDashboard, Server, ScrollText, Rocket, BarChart2, Cpu,
} from 'lucide-react'
import clsx from 'clsx'

const nav = [
  { to: '/dashboard',   icon: LayoutDashboard, label: 'Dashboard' },
  { to: '/services',    icon: Server,           label: 'Services' },
  { to: '/logs',        icon: ScrollText,       label: 'Logs' },
  { to: '/deployments', icon: Rocket,           label: 'Deploy' },
  { to: '/metrics',     icon: BarChart2,        label: 'Metrics' },
  { to: '/system',      icon: Cpu,              label: 'System' },
]

export default function Layout() {
  return (
    <div className="flex h-screen overflow-hidden">
      {/* Sidebar */}
      <aside className="w-56 flex-shrink-0 bg-gray-900 border-r border-gray-800 flex flex-col">
        <div className="h-14 flex items-center px-5 border-b border-gray-800">
          <span className="font-bold text-sky-400 tracking-tight text-lg">minico</span>
          <span className="ml-2 text-xs text-gray-500">dashboard</span>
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
                    ? 'bg-sky-600/20 text-sky-400'
                    : 'text-gray-400 hover:bg-gray-800 hover:text-gray-200',
                )
              }
            >
              <Icon size={16} />
              {label}
            </NavLink>
          ))}
        </nav>
        <div className="p-4 border-t border-gray-800 text-xs text-gray-600">
          Mac Mini · Spring Boot
        </div>
      </aside>

      {/* Main */}
      <main className="flex-1 overflow-auto">
        <Outlet />
      </main>
    </div>
  )
}
