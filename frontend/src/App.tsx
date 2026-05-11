import { BrowserRouter, Routes, Route, Navigate } from 'react-router-dom'
import Layout from './components/Layout'
import Dashboard from './pages/Dashboard'
import ServicesPage from './pages/ServicesPage'
import LogsPage from './pages/LogsPage'
import DeploymentsPage from './pages/DeploymentsPage'
import MetricsPage from './pages/MetricsPage'
import SystemPage from './pages/SystemPage'

export default function App() {
  return (
    <BrowserRouter>
      <Routes>
        <Route path="/" element={<Layout />}>
          <Route index element={<Navigate to="/dashboard" replace />} />
          <Route path="dashboard"   element={<Dashboard />} />
          <Route path="services"    element={<ServicesPage />} />
          <Route path="logs"        element={<LogsPage />} />
          <Route path="deployments" element={<DeploymentsPage />} />
          <Route path="metrics"     element={<MetricsPage />} />
          <Route path="system"      element={<SystemPage />} />
        </Route>
      </Routes>
    </BrowserRouter>
  )
}
