# minico — Mac Mini Service Dashboard

Self-hosted management dashboard for services running on a Mac Mini.

## Stack

| Layer | Tech |
|---|---|
| Backend | Kotlin 1.9 + Spring Boot 3.2 |
| Database | SQLite (WAL mode) |
| Logging | Logback (date-rolling per service) |
| Real-time | SSE (Server-Sent Events) |
| Frontend | React 18 + TypeScript + Tailwind CSS |
| Charts | Recharts |

## Features

- **Service management** — start/stop/monitor processes, PID tracking
- **Log viewer** — per-service log files with level filter, keyword search, live tail (SSE)
- **CI/CD deployment** — git pull → gradle build → restart with real-time output stream
- **Rollback** — one-click revert to any previous successful JAR
- **Request metrics** — per-minute aggregation, time-series charts (1h/24h/7d)
- **Health checks** — HTTP or PID-based, Slack and email outage and recovery alerts
- **System stats** — CPU, memory, JVM heap, disk, active TCP ports

## Quick start

### 1. Build frontend

```bash
cd frontend
npm install
npm run build   # → outputs to src/main/resources/static/
```

### 2. Run backend

```bash
./gradlew bootRun
# → http://localhost:8080
```

### 3. Dev mode (hot reload)

```bash
# Terminal 1
./gradlew bootRun

# Terminal 2
cd frontend && npm run dev   # → http://localhost:5173 (proxied to :8080)
```

## Configuration

`src/main/resources/application.yml`:

```yaml
minico:
  data-dir: ./data          # SQLite location
  log-dir: ./logs           # per-service log files
  log-retention-days: 30    # auto-delete old rolled logs
  service-whitelist-enabled: true
  health-check:
    interval-seconds: 600
    public-urls: {}         # service name to verified HTTPS health URL
  slack:
    enabled: true
    webhook-url: https://hooks.slack.com/services/XXX/YYY/ZZZ
  email:
    enabled: true
    host: smtp.example.com
    port: 465
    ssl: true               # false: STARTTLS, usually port 587
    username: admin@example.com
    password-file: /path/outside/repo/smtp-password
    from: alerts@example.com
    to: me@example.com
```

## Project structure

```
minico/
├── src/main/kotlin/com/minico/
│   ├── MinicoApplication.kt
│   ├── config/              # DataSource (WAL), Web CORS, Properties
│   ├── domain/              # ManagedService, DeploymentHistory, RequestMetric
│   ├── repository/          # JDBC repositories
│   ├── service/             # Business logic (Deploy, Log, Health, Metrics)
│   ├── controller/          # REST + SSE endpoints
│   └── filter/              # RequestMetricsFilter
├── src/main/resources/
│   ├── application.yml
│   ├── schema.sql
│   └── logback-spring.xml
└── frontend/                # React SPA (Vite)
    └── src/
        ├── pages/           # Dashboard, Services, Logs, Deployments, Metrics, System
        ├── components/      # Layout, ServiceCard, LogViewer, MetricsChart, StatusBadge
        └── api/             # Type-safe fetch wrappers
```

## API reference

| Method | Path | Description |
|---|---|---|
| GET | `/api/services` | List all services |
| POST | `/api/services` | Register service |
| PUT | `/api/services/{id}` | Update service |
| POST | `/api/services/{id}/start` | Start process |
| POST | `/api/services/{id}/stop` | Stop process |
| GET | `/api/logs/{name}` | Read logs (level/keyword/lines filters) |
| GET | `/api/logs/{name}/tail` | SSE live tail |
| POST | `/api/deployments/{id}/trigger` | Trigger deployment |
| GET | `/api/deployments/{id}/stream/{deployId}` | SSE deployment output |
| POST | `/api/deployments/{id}/rollback/{deployId}` | Rollback |
| GET | `/api/metrics/{name}?period=1h\|24h\|7d` | Request metrics |
| POST | `/api/metrics/ingest` | Ingest metrics from external service |
| GET | `/api/system/stats` | CPU / memory / disk |
| GET | `/api/system/ports` | Active TCP ports |

## Metrics ingest (for managed services)

To collect metrics from a managed Spring Boot service, add the provided filter or call the ingest API:

```
POST /api/metrics/ingest?service=my-service&status=200&latency=45
```

Or include `RequestMetricsFilter` in your service pointing at minico's URL.

## Security notes

- Only services with `whitelisted=true` can be deployed via the CI/CD button
- Deployment commands run in the service's configured `workingDir`
- No authentication by default — run behind a VPN or add Spring Security

## Monitoring

Local probes use the registered health URL or fall back to the PID.
Routes ending in `/health` require HTTP 200 and JSON status UP. Redirects fail.
The dashboard reads `GET /api/services/monitoring`. Each endpoint has independent
SQLite state. The first failure triggers a retry after 30 seconds. A confirmed
outage and its recovery each trigger one notification attempt. Duration starts
at the first failure.

Set `MINICO_SLACK_ENABLED=true` and `MINICO_SLACK_WEBHOOKFILE` in the service
environment and restart Minico. The file should be owner-readable only (0600).
Minico reads it at send time, taking precedence over `MINICO_SLACK_WEBHOOKURL`. Keep webhook values outside the repository
and packaged resources. Acceptance requires HTTP 200 and an `ok` body.

Email alerts cover the same events as Slack. Set `minico.email.*` as shown above,
or `MINICO_EMAIL_ENABLED`, `MINICO_EMAIL_HOST`, `MINICO_EMAIL_PASSWORDFILE` and so on, then
restart Minico. The password file should be 0600 and outside the repository.
Minico reads it at send time and strips surrounding whitespace. TLS and
certificate verification are always on. `from` must be the login or an alias
that the SMTP server lets it send as.

Slack and email each have their own delivery thread and make one attempt per
event, so a failure or timeout in one delays neither the other nor the probes.
