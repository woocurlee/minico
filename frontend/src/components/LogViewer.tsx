import { useEffect, useRef, useState } from 'react'
import { logsApi } from '../api/logs'
import { openEventSource } from '../auth/session'
import type { LogEntry } from '../types'
import clsx from 'clsx'

interface Props {
  serviceName: string
  initialLevel?: string
  initialKeyword?: string
}

export default function LogViewer({ serviceName, initialLevel, initialKeyword }: Props) {
  const [logs, setLogs] = useState<LogEntry[]>([])
  const [level, setLevel] = useState(initialLevel ?? '')
  const [keyword, setKeyword] = useState(initialKeyword ?? '')
  const [tailing, setTailing] = useState(false)
  const [loading, setLoading] = useState(false)
  const bottomRef = useRef<HTMLDivElement>(null)
  const esRef = useRef<EventSource | null>(null)

  const fetchLogs = async () => {
    setLoading(true)
    try {
      const data = await logsApi.read(serviceName, { level: level || undefined, keyword: keyword || undefined, lines: 300 })
      setLogs(data)
    } finally {
      setLoading(false)
    }
  }

  useEffect(() => { fetchLogs() }, [serviceName, level])

  useEffect(() => {
    if (tailing) {
      bottomRef.current?.scrollIntoView({ behavior: 'smooth' })
    }
  }, [logs, tailing])

  const startTail = () => {
    esRef.current?.close()
    setLogs([])
    const es = openEventSource(logsApi.tailUrl(serviceName))
    es.addEventListener('log', (e) => {
      const line = e.data as string
      const lvl = extractLevel(line)
      if (!level || lvl === level) {
        if (!keyword || line.toLowerCase().includes(keyword.toLowerCase())) {
          setLogs(prev => [...prev.slice(-1000), { line, level: lvl, timestamp: undefined }])
        }
      }
    })
    es.onerror = () => { es.close(); setTailing(false) }
    esRef.current = es
    setTailing(true)
  }

  const stopTail = () => {
    esRef.current?.close()
    esRef.current = null
    setTailing(false)
  }

  useEffect(() => () => esRef.current?.close(), [])

  const extractLevel = (line: string) => {
    if (line.includes(' ERROR ')) return 'ERROR'
    if (line.includes(' WARN '))  return 'WARN'
    if (line.includes(' DEBUG ')) return 'DEBUG'
    if (line.includes(' TRACE ')) return 'TRACE'
    return 'INFO'
  }

  return (
    <div className="flex flex-col gap-3 h-full">
      {/* Toolbar */}
      <div className="flex items-center gap-2 flex-wrap">
        <select
          value={level}
          onChange={e => setLevel(e.target.value)}
          className="input text-sm w-28"
        >
          <option value="">All levels</option>
          {['ERROR', 'WARN', 'INFO', 'DEBUG', 'TRACE'].map(l => (
            <option key={l} value={l}>{l}</option>
          ))}
        </select>
        <input
          type="text"
          placeholder="Keyword filter…"
          value={keyword}
          onChange={e => setKeyword(e.target.value)}
          onKeyDown={e => e.key === 'Enter' && fetchLogs()}
          className="input text-sm flex-1 min-w-32"
        />
        <button onClick={fetchLogs} className="btn-ghost text-sm" disabled={loading}>
          {loading ? 'Loading…' : 'Search'}
        </button>
        {tailing ? (
          <button onClick={stopTail} className="btn-danger text-sm">Stop tail</button>
        ) : (
          <button onClick={startTail} className="btn-primary text-sm">Live tail</button>
        )}
      </div>

      {/* Log area */}
      <div className="flex-1 overflow-auto bg-white dark:bg-gray-950 rounded-lg border border-gray-200 dark:border-gray-800 p-3 log-container min-h-0">
        {logs.map((entry, i) => (
          <div key={i} className={clsx('whitespace-pre-wrap break-all', `log-${entry.level}`)}>
            {entry.line}
          </div>
        ))}
        <div ref={bottomRef} />
      </div>

      <div className="text-xs text-gray-400 dark:text-gray-600">{logs.length} lines {tailing && '· live'}</div>
    </div>
  )
}
