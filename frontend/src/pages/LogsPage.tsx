import { useEffect, useState } from 'react'
import { servicesApi } from '../api/services'
import type { ManagedService } from '../types'
import LogViewer from '../components/LogViewer'

export default function LogsPage() {
  const [services, setServices] = useState<ManagedService[]>([])
  const [selected, setSelected] = useState<string>('')

  useEffect(() => {
    servicesApi.list().then(list => {
      setServices(list)
      if (list.length > 0) setSelected(list[0].name)
    })
  }, [])

  return (
    <div className="p-6 flex flex-col h-full gap-4">
      <div className="flex items-center gap-4">
        <h1 className="text-xl font-bold">Logs</h1>
        <select
          value={selected}
          onChange={e => setSelected(e.target.value)}
          className="input text-sm"
        >
          {services.map(s => (
            <option key={s.name} value={s.name}>{s.displayName}</option>
          ))}
        </select>
      </div>

      <div className="flex-1 min-h-0">
        {selected && <LogViewer key={selected} serviceName={selected} />}
      </div>
    </div>
  )
}
