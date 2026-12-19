# Running services as separate launchd jobs

Each service has a run method, shown on the Services page:

| | `NOHUP` ("minico 종속", default) | `LAUNCHD` ("독립 실행") |
|---|---|---|
| Started by | minico, in its own process group | launchd, label `com.woocurlee.minico.service.<name>` |
| When minico restarts or dies | dies too, minico starts it again | keeps running with the same PID |
| At login | after minico has started | by launchd itself |
| After a crash | stays down until minico restarts | launchd restarts it, at most once every 10 seconds |

New and existing services use `NOHUP` until they are switched one by one. Until the last one is switched,
**restarting minico still interrupts the services that use `NOHUP`**.

## How it works

- `~/Library/LaunchAgents/com.woocurlee.minico.service.<name>.plist` (0600) exists exactly while the service
  should run. Stopping, disabling, deleting or a crash loop removes it, so a login does not start the service.
- The plist is written again at every start, with the current settings and minico's own `PATH` and `JAVA_HOME`.
  Changing a service's settings takes effect at its next start.
- The env file is read when the service starts (`service-loader.pl`). The plist holds only its path.
  Changed values need a restart of the service, for example a rollout.
- Output goes to `logs/<name>/<name>.log` as before.
- Stopping sends SIGTERM, then SIGKILL after 30 seconds, and waits until the process is gone. Deployments
  also wait for the port. minico never kills a process it did not start: if one holds the port, the
  operation fails and names it.
- Only one operation runs per service. During a deployment, start, stop and rollout are refused.

**Stopped stays stopped.** A service stopped in the UI starts again only through Start, a rollout or a
deployment, not when minico restarts. This applies to both run methods.

**Crash loops.** launchd restarts a dead job forever. Every 5 seconds minico compares launchd's start
counter. After 5 unexpected exits within 10 minutes it stops the job, marks it on the Services page and sends
one alert. Deliberate stops, releases (including their health wait and restore) and switches do not count, and failing health probes do not alert
during them or in the two minutes after a start. A probe may still send its usual DOWN alert if it confirms
the outage before the loop is detected. The settings are under `minico.launchd`.

**While minico is down**, launchd keeps the jobs running and restarts dead ones, without a limit. There are no
health checks and no alerts. When minico returns it leaves loaded jobs alone, and a loop that is still going
on is stopped after its next 5 exits.

## Switching a service

Use "전환" on the Services page, or `POST /api/services/{id}/process-manager?target=LAUNCHD|NOHUP`.

minico checks the settings and the port, stops the old process, waits for the port, starts the service the
other way and waits up to 2 minutes for its health check, with the same rules as a
[release](deployments.md). If any of that fails, it starts the service with the
previous method and shows the reason. Repeating a finished switch does nothing. If minico dies during a switch,
it finishes it at its next start: it stops the service under both methods first, so there is never a second
copy. Until then other operations on that service are refused.

Expected downtime is the time to stop and start, usually 5 to 15 seconds. A failed switch takes up to about
2.5 minutes. Switch while nothing is being deployed.

### Order: Tasky, Bookview Admin, Bookview

1. Deploy minico. This restart interrupts all three services one last time (about 10 to 30 seconds).
2. On the Services page check that all three run and show "minico 종속".
3. Switch Tasky and verify it as below. Continue with Bookview Admin, then Bookview.

Verify each one before the next (`tasky`, port 17342; `bookview-admin`, 8090; `bookview`, 8088):

```bash
name=tasky port=17342
launchctl print gui/$(id -u)/com.woocurlee.minico.service.$name | grep -E '^\s(state|pid|runs|last exit code) ='
lsof -nP -iTCP:$port -sTCP:LISTEN          # exactly one process, the same PID
ls -l ~/Library/LaunchAgents/com.woocurlee.minico.service.$name.plist   # -rw-------
tail -5 ~/workspace/minico/logs/$name/$name.log
```

Then open the service and check that the Services page shows RUNNING and "독립 실행". macOS may show a
notification about a new background item. Leave it allowed in System Settings → General → Login Items.

After all three: restart minico from the sidebar. The three PIDs must not change.

### Going back

- One service: "전환" again (or `target=NOHUP`). Same downtime, same checks, and the plist is gone afterwards.
- **Before installing a minico version without this feature, switch every service back to `NOHUP`.** An older
  minico does not know the jobs. It would fight launchd over the process.
- If minico itself is unusable, stop a job by hand and remove its plist:

  ```bash
  rm ~/Library/LaunchAgents/com.woocurlee.minico.service.$name.plist
  launchctl bootout gui/$(id -u)/com.woocurlee.minico.service.$name
  ```

After restoring an older minico database, minico takes over a job that is loaded even if the database still
says `NOHUP`.
