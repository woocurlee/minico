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

- **Service management** — start/stop/monitor processes, optionally as separate launchd jobs that survive a minico restart ([details](docs/service-jobs.md))
- **Log viewer** — per-service log files with level filter, keyword search, live tail (SSE)
- **CI/CD deployment** — git pull → gradle build → restart with real-time output stream
- **Verified releases** — a release succeeds only once the new process passes its health check, otherwise the previous version is restored ([details](docs/deployments.md))
- **Rollback** — one-click revert to the version before the last deployment
- **Request metrics** — per-minute aggregation, time-series charts (1h/24h/7d)
- **Health checks** — HTTP or PID-based, Slack and email outage and recovery alerts
- **Database backups** — daily validated local backups with alerts, kept for 30 days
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
    interval-seconds: 60
    confirm-after: 30s
    public-confirm-after: 180s  # the same for public-urls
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

## Access control

**Network.** Only connections from this Mac (loopback) and over Tailscale are accepted.
Everything else, including the LAN, is closed right after accept, before a byte is read or sent.
The check uses the two socket addresses and never `X-Forwarded-For` or similar headers. A
Tailscale peer must also arrive on Tailscale's own interface, because carriers and other VPNs use
100.64.0.0/10 too. minico listens on all addresses, so Tailscale may be down or start later.

A local proxy such as nginx, cloudflared or `tailscale serve` connects from loopback. Do not point
one at minico's port: it would carry its own clients past this check.

**Login.** Everything except the login page needs a login. Set the password on the Mac:

```bash
scripts/minico-auth.sh password
```

It asks for the password and stores a bcrypt hash in `~/.config/minico/ui-password.bcrypt` (0600).
It takes effect at once, signs out every session, and is also the way back in after forgetting
the password. Sessions end after 2 hours without activity, after 24 hours, or when minico restarts.
Five failed logins from one address lock that address for 15 minutes; restarting minico clears it.

**Bot token.** Scripts on this Mac can list services, and deploy the services in
`minico.auth.bot-service-ids`, with a token that only works over loopback:

```bash
scripts/minico-auth.sh bot-token    # writes ~/.config/minico/bot-token (0600)

# Reads the header from standard input, so the token is in neither the arguments nor the history.
minico() {
  printf 'Authorization: Bearer %s\n' "$(cat ~/.config/minico/bot-token)" | curl -sSN --fail-with-body -H @- "$@"
}
minico http://localhost:9090/api/services
minico -X POST 'http://localhost:9090/api/deployments/1/trigger?triggeredBy=bot'   # {"deploymentId":42}
minico http://localhost:9090/api/deployments/1/stream/42     # opening the stream starts the deployment
```

If either file is missing, malformed or accessible by others, the access that needs it is refused
and the log says why. Monitoring, alerts and service auto-start keep running.

**API clients.** A browser session also needs the `csrfToken` from `GET /api/auth/session`, sent as
`X-CSRF-TOKEN` with every POST, PUT and DELETE, and as `?_csrf=` on the streams that start a release.

The session cookie is not marked `Secure`, because browsers would drop it over plain HTTP.
Tailscale encrypts that traffic. If minico is ever served over HTTPS only, set
`SERVER_SERVLET_SESSION_COOKIE_SECURE=true`.

## Project structure

```
minico/
├── src/main/kotlin/com/minico/
│   ├── MinicoApplication.kt
│   ├── config/              # DataSource (WAL), SPA fallback, Properties
│   ├── security/            # Peer address guard, login, sessions, bot token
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
| GET | `/api/auth/session` | Login state and CSRF token (public) |
| POST | `/api/auth/login` | Log in (public) |
| POST | `/api/auth/logout` | Log out |
| GET | `/api/services` | List all services |
| POST | `/api/services` | Register service |
| PUT | `/api/services/{id}` | Update service |
| POST | `/api/services/{id}/start` | Start process |
| POST | `/api/services/{id}/stop` | Stop process, also across minico restarts |
| POST | `/api/services/{id}/process-manager?target=LAUNCHD\|NOHUP` | Change how the service runs |
| GET | `/api/logs/{name}` | Read logs (level/keyword/lines filters) |
| GET | `/api/logs/{name}/tail` | SSE live tail |
| POST | `/api/deployments/{id}/trigger` | Trigger deployment |
| GET | `/api/deployments/{id}/stream/{deployId}` | SSE deployment output |
| POST | `/api/deployments/{id}/rollback` | Roll back to the version before the last deployment |
| GET | `/api/metrics/{name}?period=1h\|24h\|7d` | Request metrics |
| POST | `/api/metrics/ingest` | Ingest metrics from external service |
| GET | `/api/system/stats` | CPU / memory / disk |
| GET | `/api/system/ports` | Active TCP ports |
| GET | `/api/system/backups` | Last successful backup, size and state |

## Metrics ingest (for managed services)

To collect metrics from a managed Spring Boot service, add the provided filter or call the ingest API:

```
POST /api/metrics/ingest?service=my-service&status=200&latency=45
```

This needs an owner session. The bot token does not cover it.

Or include `RequestMetricsFilter` in your service pointing at minico's URL.

## Security notes

- Only services with `whitelisted=true` can be deployed via the CI/CD button
- Deployment commands run in the service's configured `workingDir`
- Login and network restriction are always on, see [Access control](#access-control)
- Managed services run as the same user, so they can read minico's files, including the bot token

## Service processes

By default a service runs in minico's process group, so it goes down whenever minico restarts. Switched to
"독립 실행" on the Services page, it runs as its own launchd job: it keeps its PID when minico restarts, starts
at login, and is restarted after a crash. A crash loop is stopped after 5 exits within 10 minutes, with one
alert. minico never kills a foreign process to free a port. See [docs/service-jobs.md](docs/service-jobs.md)
for the behaviour, the switch procedure and how to go back.

## Monitoring

Local probes use the registered health URL or fall back to the PID.
Routes ending in `/health` require HTTP 200 and JSON status UP. Redirects fail.
The dashboard reads `GET /api/services/monitoring`. Each endpoint has independent
SQLite state. Services are probed every 60 seconds, counted from the end of the previous
sweep, so slow sweeps never overlap. The first failure triggers a retry after 30 seconds
(`confirm-after`), so an outage is reported within about 95 seconds. Public URLs
(`public-urls`) alert only after failing for 180 seconds without a success in between
(`public-confirm-after`), because they also fail whenever this Mac briefly loses its own
connection; a shorter drop only leaves log lines. A confirmed outage and its recovery
each trigger one notification attempt. Stopped services are
not probed, and failures during a release or within two minutes of a deliberate start do not
count. Duration starts at the first failure. The log gets a line per change, not per probe.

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

## Database backups

minico backs up a MongoDB container and SQLite files once a day at 03:30 Asia/Seoul, or shortly
after startup if that time was missed. It is off by default:

```yaml
minico:
  backup:
    enabled: true
    dir: /path/outside/repo          # default ~/.local/share/minico/backups
    mongo-container: mongodb-prod    # dumped with its own mongodump and its own credentials
    mongo-database: bookview         # must be present in every dump
    sqlite:
      tasky: /path/to/tasky/dev.db
```

The directory must have mode 0700; minico creates it. Only validated dumps get a final name, and
backups older than 30 days are removed only after a new one succeeded. A failure, or 26 hours
without a good backup, sends one alert through Slack and email, and the recovery sends another.
Failed backups are retried every hour. The System page shows the last success, size and state.

Backups stay on this Mac, so they do not protect against losing its disk.
Restore instructions (Korean): [docs/backup-restore.md](docs/backup-restore.md).
