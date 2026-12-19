# Releases: when they succeed and what happens when they fail

Deploy, rollout and rollback share these rules, with both run methods (`NOHUP` and `LAUNCHD`).

## Success

A release succeeds when the process it has just started passes the service's health check within
`minico.deployment.health-timeout` (2 minutes):

- The health check URL answers as in the monitoring: 2xx, and for a path ending in `/health` 200 with `status: UP`.
- The service's port, and the port of the URL if it is on this Mac, belong to the new process or its children.
  An answer from an old or foreign process does not count.
- If the process exits, the release fails at once.

**Without a health check URL**, the process must stay up for `min-uptime` (10 seconds) and listen on its port, if
one is configured. This does not show that the service works, and the Deploy page says so. Set a URL if there is one.

## Failure

minico puts the previous version back, starts it and checks it by the same rules, with its own 2 minutes.
The history shows the reason and the result:

| History (`status`, `stage`) | Meaning |
|---|---|
| 실패 · 기존 버전 유지 (`FAILED`, `KEPT`) | It failed before the switch, usually in the build. The old process was not touched. |
| 실패 · 이전 버전 복원됨 (`FAILED`, `RESTORED`) | The previous version runs again and is healthy. |
| 실패 · 중지 상태 (`FAILED`, `STOPPED`) | The service was not running before. Its files are back and it was not started. |
| 실패 · 복원 실패 (`FAILED`, `DOWN`) | The restored version is not healthy either. One alert is sent, and one when it recovers. After a rollout it reads 실패 · 서비스 이상. |
| 실패 (`FAILED`, empty) | Nothing was changed, or the row is from an older minico. |

In state `DOWN`, a restored process that is still alive keeps running, because it may only be waiting for a
database. After a failed rollout there is nothing to restore, since it starts the same files again: it ends in
`DOWN`, too. Use Rollback if the version itself is the problem.

## What "previous version" means

minico keeps one: the version before the last successful deployment that changed something, in `releases/<name>/`.

| | Restored | Not restored |
|---|---|---|
| `GRADLE` (Bookview, Bookview Admin) | The JAR, which is complete by itself | Database, env file, Git checkout (stays on the new commit) |
| `NPM` (Tasky) | `.next`, `node_modules` and the Git checkout, so also `package.json`, `next.config` and `public` | Database, env file, other untracked files |

- **A database migration of the new version is not undone.** If the old version cannot work with it, the restore
  fails its health check or, worse, passes it. Keep migrations backward compatible.
- For `NPM`, the branch moves back with `git reset --keep`, so the next deployment pulls forward normally. Local changes
  are never overwritten. If one is in the way, the source stays on the new commit and the history says so.
- A `previous_build` saved by an older minico holds only `.next`. Rolling back to it uses the current `node_modules` and
  source, and the output says so. The first deployment after the update replaces it with a complete copy.
- Copies of `node_modules` are APFS clones. They take little space until the files differ.
- An `npm` build still works inside the live directory, so the running service may misbehave during the build, as before.

## If minico dies during a release

At its next start minico puts the previous files back before it starts anything, then checks the service and records
the result. A service that runs separately and had not been stopped yet keeps running. If the new version had
already been confirmed, it stays.

## Alerts and crash loops

Probes do not alert during a release. Exits during the health wait or the restore do not count as a crash loop.
If a restored service keeps crashing afterwards, the crash loop rule stops it as usual, with its own alert.
