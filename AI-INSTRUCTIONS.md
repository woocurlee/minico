# Service AI Instructions

These instructions apply regardless of the AI client used for this service repository.

## Shared conventions

- Read and follow the `personal-development` skill for development work in this repository.
- This is a Kotlin Spring Boot service, so also read and follow the `spring-development` skill.
- Repository-specific technical rules in this file take precedence over generic technical defaults in those skills.
- Commit, push, PR creation, merge, deployment, and production mutations each require an explicit user request. Exception: second-brain service documents may be updated up to a PR without a separate request, within the scope the `personal-development` skill defines.
- Before changing files, read the second-brain service document named below. After the work, keep it current as the `personal-development` skill describes.
- Commit messages follow the shared format from `personal-development` (gitmoji, Jira ticket, Korean description), e.g. `:sparkles: MNCO-12 : 헬스 체크 주기 설정 추가`. Earlier commits in English such as `MNCO-9 ...` are history, not the convention to copy.

## Service context

- Purpose: Mac Mini 위에서 실행되는 서비스들을 관리하는 자체 호스팅 대시보드. 서비스 생명주기 관리, 배포 자동화, 실시간 로그 뷰어, 헬스체크, 메트릭 수집 기능을 제공한다.
- Primary stack: Kotlin/Spring Boot 백엔드 + React/TypeScript 프론트엔드, SQLite. 자세한 버전은 아래 스택 표 참고.
- Related Jira project: MNCO
- Related second-brain service document (required): second-brain `services/minico/README.md`

## Architecture

### 스택

| 영역 | 기술 |
|---|---|
| Backend | Kotlin 1.9, Spring Boot 3.2, SQLite (WAL) |
| Frontend | React 18, TypeScript 5, Vite, Tailwind CSS, Recharts |
| 프로세스 관리 | 서비스별 launchd 작업 또는 nohup (macOS) |
| 실시간 통신 | SSE (Server-Sent Events) |
| 배포 방식 | git pull → gradlew build → JAR 교체 |

### 디렉토리 구조

```
minico/
├── src/main/kotlin/com/minico/
│   ├── config/          # DataSource, SPA fallback, Properties 바인딩
│   ├── controller/      # REST + SSE 엔드포인트
│   ├── domain/          # ManagedService, DeploymentHistory, RequestMetric
│   ├── filter/          # RequestMetricsFilter (API 요청 자동 계측)
│   ├── repository/      # JDBC 기반 데이터 접근
│   ├── security/        # 접속 주소 제한, 로그인·세션, 봇 토큰
│   └── service/         # 비즈니스 로직
├── src/main/resources/
│   ├── application.yml          # 기본 설정
│   ├── application-prod.yml     # 프로덕션 오버라이드
│   ├── schema.sql               # SQLite 스키마 초기화
│   └── logback-spring.xml       # 로그 설정
├── frontend/src/
│   ├── api/             # 타입 안전 API 클라이언트
│   ├── auth/            # 로그인 화면, 세션·CSRF 처리 (유일한 공개 번들)
│   ├── components/      # Layout, ServiceCard, LogViewer, MetricsChart, StatusBadge
│   ├── context/         # ThemeContext (다크/라이트 모드)
│   ├── pages/           # Dashboard, Services, Logs, Deployments, Metrics, System
│   └── types/           # TypeScript 인터페이스
├── data/                # minico.db (SQLite), nginx 로그 오프셋
├── logs/                # 서비스별 로그 디렉토리
└── releases/            # 롤백용 이전 JAR 백업
```

### 주요 API 엔드포인트

```
# 인증
GET    /api/auth/session                                    # 공개: 로그인 여부 + CSRF 토큰
POST   /api/auth/login                                      # 공개
POST   /api/auth/logout

# 서비스 관리
GET    /api/services
POST   /api/services
PUT    /api/services/{id}
DELETE /api/services/{id}
POST   /api/services/{id}/start
POST   /api/services/{id}/stop
POST   /api/services/{id}/process-manager?target=LAUNCHD     # 실행 방식 전환 (NOHUP으로 되돌리기 가능)
GET    /api/services/{id}/health

# 배포
POST   /api/deployments/{serviceId}/trigger
GET    /api/deployments/{serviceId}/stream/{deploymentId}   # SSE
POST   /api/deployments/{serviceId}/rollout
GET    /api/deployments/{serviceId}/rollout-stream/{id}     # SSE
POST   /api/deployments/{serviceId}/rollback
GET    /api/deployments/{serviceId}/rollback-stream/{id}    # SSE
GET    /api/deployments/{serviceId}/history

# 로그
GET    /api/logs/{serviceName}/files
GET    /api/logs/{serviceName}?level=ERROR&keyword=&lines=200
GET    /api/logs/{serviceName}/tail                         # SSE

# 메트릭
GET    /api/metrics/{serviceName}?period=1h|24h|7d
POST   /api/metrics/ingest?service=X&status=200&latency=45

# 시스템
GET    /api/system/stats
GET    /api/system/ports
GET    /api/system/backups                                  # 마지막 백업 시각·크기·상태
POST   /api/system/restart
```

### 설정 (application.yml)

```yaml
minico:
  data-dir: ./data                        # SQLite 및 오프셋 파일 위치
  log-dir: ./logs                         # 서비스별 로그 디렉토리
  releasesDir: ./releases                 # 롤백용 JAR 백업
  service-whitelist-enabled: true         # true면 whitelisted=false 서비스는 배포 불가
  health-check:
    interval-seconds: 60                  # 헬스체크 주기 (이전 점검이 끝난 뒤부터)
    confirm-after: 30s                    # 실패가 이 시간 뒤에도 계속되면 알림
    public-confirm-after: 180s            # 공개 주소(public-urls)는 연속 실패가 이만큼 이어져야 알림
  deployment:
    health-timeout: 2m                    # 새 버전(및 복원한 버전)이 헬스체크를 통과해야 하는 시간
    min-uptime: 10s                       # 헬스체크 URL이 없는 서비스의 성공 기준
  log-retention-days: 30                  # 오래된 로그 자동 삭제 주기
  slack:
    enabled: false                        # Slack 알림 on/off
    webhook-url: ""                       # Slack 수신 웹훅 URL
  email:
    enabled: false                        # 이메일 알림 on/off
    host: ""                              # SMTP 서버
    port: 465
    ssl: true                             # true: 465 TLS, false: 587 STARTTLS(필수)
    username: ""                          # SMTP 로그인 계정
    password-file: ""                     # 비밀번호 파일 경로 (0600, 저장소 밖)
    from: ""                              # 발신 주소 (로그인 계정 또는 별칭)
    to: ""                                # 수신 주소
  launchd:
    restart-throttle: 10s                 # 재시작 최소 간격
    crash-limit: 5                        # crash-window 안에 이만큼 죽으면 중지하고 알림
    crash-window: 10m
  auth:
    password-file: ~/.config/minico/ui-password.bcrypt   # bcrypt 해시 (0600)
    bot-token-file: ~/.config/minico/bot-token           # 봇 토큰 (0600)
    bot-service-ids: [1]                  # 봇 토큰으로 배포할 수 있는 서비스 ID
    session-idle: 2h
    session-max: 24h
  backup:
    enabled: false                        # 일일 DB 백업 on/off
    dir: ~/.local/share/minico/backups    # 저장소 밖, 0700
    timeout: 10m                          # 덤프 제한 시간
    mongo-container: ""                   # mongodump를 실행할 컨테이너 (계정은 컨테이너 환경 변수 사용)
    mongo-database: ""                    # 덤프에 반드시 있어야 하는 데이터베이스
    sqlite: {}                            # 백업 이름 → SQLite 파일 경로
  nginx-logs:                             # 서비스명 → nginx access log 경로
    # 서비스 추가 시 여기에 항목 추가 (아래 '서비스 추가 방법' 참고)
```

### 관리 중인 서비스

#### bookview

개인 독서 기록 및 책 관리 웹 서비스.

| 항목 | 내용 |
|---|---|
| 런타임 | JVM (Spring Boot JAR) |
| 포트 | (서비스 등록 시 설정) |
| Git 저장소 | (서비스 등록 시 설정) |
| 브랜치 | main |
| 헬스체크 | HTTP |

**nginx 로그 통합**

```yaml
# application-prod.yml
minico:
  nginx-logs:
    bookview: /opt/homebrew/var/log/nginx/bookview.access.log
```

nginx access log 형식은 파이프 구분자를 사용한다:
```
$time_iso8601|$server_name|$status|$request_time|$body_bytes_sent|$request_method|$uri|...
```

`NginxLogParserService`가 60초마다 파싱하여 `RequestMetricsService`에 집계한다.  
스캐너성 요청(wordpress, php, .env 등) 및 status 444는 자동으로 제외된다.

### 모니터링 기능 상세

#### 로그 (`/logs`)

- 서비스별 로그 디렉토리 (`logs/{serviceName}/`) 에서 파일 목록 제공
- 레벨 필터 (ERROR / WARN / INFO / DEBUG), 키워드 검색, 라인 수 지정
- **라이브 테일**: SSE로 실시간 스트리밍, 로그 로테이션 감지 지원
- ANSI 이스케이프 코드 자동 제거
- 30일 경과 로그 자동 삭제 (스케줄러)

#### 배포 (`/deployments`)

전체 파이프라인은 SSE로 실시간 출력된다.

| 동작 | GRADLE | NPM |
|---|---|---|
| **Deploy** | git pull → gradlew build -x test → 재시작 | git pull → npm install → npm run build → 재시작 |
| **Rollout** | 빌드 없이 현재 JAR로 재시작 | 빌드 없이 현재 코드로 재시작 |
| **Rollback** | `releases/{serviceName}/previous.jar` 복원 후 재시작 | `releases/{serviceName}/previous_build`(`.next` 백업) 복원 후 재시작 |

- `buildTool` 필드로 서비스별 파이프라인 분기 (`ManagedService.buildTool`, `DeploymentService`)
- 배포·롤아웃·롤백·시작·중지는 서비스별로 동시에 하나만 실행된다
- 배포 전 이전 산출물(JAR 또는 `.next` 빌드 디렉토리)을 `releases/` 에 자동 백업
- 배포·롤아웃·롤백은 **방금 시작한 프로세스가** 헬스체크를 통과해야 성공이다 (`StartVerification`). 실패하면 이전 버전으로 자동 복원한다
- 실패의 결과는 `deployment_history.stage`에 남는다 (`KEPT` 중단 없음, `RESTORED` 복원됨, `STOPPED` 원래 중지 상태, `DOWN` 복원 실패·알림)
- 배포 중 minico가 죽으면 다음 시작 때 이전 파일을 되돌리고 결과를 기록한다 (`DeploymentService.restoreInterrupted`)
- NPM 서비스의 "이전 버전"은 `.next`, `node_modules`, Git 커밋이다. DB와 env 파일은 되돌리지 않는다. 자세한 내용은 `docs/deployments.md`
- 배포 이력 최근 20건 조회 (`/deployments/{serviceId}/history`). 롤백은 보관된 직전 버전 하나만 가능하다

#### 헬스체크

- 60초 주기로 모든 enabled 서비스 체크 (스케줄러, 점검끼리 겹치지 않음)
- HTTP 헬스체크 URL이 있으면 GET 요청 후 2xx 확인 (`/health`로 끝나면 200과 `status: UP`)
- URL이 없으면 PID 생존 여부(`ProcessHandle.isAlive`) 확인
- 첫 실패 30초 뒤에 다시 확인해 계속 실패할 때만 알린다 (감지까지 최대 약 95초)
- 공개 주소(`public-urls`) 점검은 연속 실패가 `public-confirm-after`(기본 180초) 이어질 때만 알린다. 그 전에 회복하면 로그만 남긴다
- 중지한 서비스는 검사하지 않고, 배포·전환 중과 시작 후 2분 동안의 실패는 알리지 않는다
- RUNNING → 비정상 전환 및 복구 시 Slack 웹훅·이메일 알림 (각각 설정 시, 채널별 독립 전송)

#### 메트릭 (`/metrics`)

- **자동 수집**: `RequestMetricsFilter`가 minico API 요청을 계측
- **nginx 파싱**: `NginxLogParserService`가 60초마다 nginx access log 파싱
- **수동 인제스트**: 외부 서비스에서 직접 POST 가능
- 1분 버킷으로 SQLite에 upsert 집계 (success/4xx/5xx/latency)
- 1h / 24h / 7d 기간별 차트 (Recharts 라인·바 차트)

#### 데이터베이스 백업

- 매일 03:30(Asia/Seoul), 놓쳤으면 시작 2분 뒤 실행. 실패 시 1시간마다 재시도 (`BackupService`)
- 전용 스레드에서 실행되어 헬스체크와 스케줄러를 막지 않으며, 동시에 두 번 실행되지 않음
- `.part` 파일에 덤프 → 검증 → 원자적 이름 변경. 최종 이름을 가진 파일은 모두 검증된 백업
- 30일 보관. 새 백업 성공 직후에만 삭제하고 최신 백업은 삭제하지 않음
- 실패 또는 26시간 이상 정상 백업이 없으면 Slack·이메일 알림 1회, 복구 시 1회
- 마지막 성공 시각·크기·상태는 `/system`에 표시. 다운로드·복원 API는 없음
- 복원 절차: `docs/backup-restore.md`

#### 시스템 통계 (`/system`)

- CPU 코어 수, 로드 평균, 아키텍처, OS 버전
- 시스템 메모리 및 JVM 힙 사용량 (진행 바)
- 디스크 사용량 (루트 파티션)
- JVM 버전 및 업타임
- 현재 리스닝 중인 TCP 포트 목록 (`lsof` 기반)
- minico 자체 재시작 버튼 (사이드바 + `/api/system/restart`)
- minico 운영 재배포 (`/api/system/redeploy`): `git pull --ff-only` → `npm ci` → Vite 빌드 → staging 디렉터리에 `bootJar` 빌드 → JAR 검증·백업·원자적 교체 → LaunchAgent 재시작

### 프로세스 관리 (macOS)

서비스마다 실행 방식(`managed_services.process_manager`)이 있다. 자세한 내용과 전환 절차는 `docs/service-jobs.md` 참고.

**NOHUP (기본값, "minico 종속")**
- `nohup {command} >> {logFile} 2>&1 & echo $!` 패턴으로 PID 캡처
- PPID는 1이지만 minico의 프로세스 그룹에 남으므로, **minico가 종료되면 launchd가 서비스도 함께 종료한다**. minico가 다시 뜨면서 재시작한다

**LAUNCHD ("독립 실행")**
- 서비스별 LaunchAgent `com.woocurlee.minico.service.{name}` (`ServiceJobs`). minico가 재시작해도 같은 PID로 유지되고, 로그인 시 minico 없이도 시작된다
- plist는 서비스가 실행되어야 하는 동안에만 존재한다. 중지·비활성화·삭제·크래시 루프 시 제거된다
- 상태와 PID는 launchd에서 읽는다. env 파일 값은 시작 시 `service-loader.pl`이 읽으며 plist·인자·로그에 남기지 않는다
- 죽으면 launchd가 재시작한다(최소 10초 간격). 10분 안에 5회 비정상 종료하면 `CrashLoopMonitor`가 중지하고 알림을 한 번 보낸다
- minico가 꺼져 있는 동안에는 launchd가 횟수 제한 없이 재시작하며 헬스체크와 알림은 없다

**공통**
- 서비스별로 한 번에 하나의 작업만 실행한다 (`ServiceManagementService.exclusively`)
- 포트로 프로세스를 찾아 죽이지 않는다. 다른 프로세스가 포트를 쓰고 있으면 PID를 알려 주고 실패한다
- UI에서 중지한 서비스는 minico를 재시작해도 다시 시작되지 않는다 (`hold`)
- 전환은 `ServiceSwitch`가 처리한다. 실패하면 이전 방식으로 돌아가고, 중단되면 다음 시작 때 마무리한다
- launchd 테스트는 고유한 라벨 접두사와 임시 디렉터리만 사용한다 (`LaunchdFixture`). 실제 서비스의 라벨·포트를 쓰지 않는다

### 데이터베이스

SQLite WAL 모드, 외래 키 활성화, synchronous=NORMAL. 별도 DB 서버 불필요.

| 테이블 | 용도 |
|---|---|
| `managed_services` | 서비스 설정 및 현재 상태 |
| `deployment_history` | 배포 이력 (롤백 추적 포함) |
| `request_metrics` | 1분 버킷 요청 메트릭 |
| `backup_problems` | 알림을 보낸 뒤 아직 복구되지 않은 백업 |

### 보안 고려사항

- 루프백과 Tailscale 연결만 허용한다. 그 외(LAN 포함)는 accept 직후 소켓을 닫는다 (`PeerGuard`). 실제 소켓 주소만 사용하고 `X-Forwarded-For` 등은 신뢰하지 않는다
- nginx, cloudflared, `tailscale serve`를 minico 포트로 연결하지 않는다 (루프백으로 보여 주소 제한을 우회한다)
- 모든 API·SSE·actuator는 기본적으로 로그인이 필요하다 (`SecurityConfig`). 공개는 로그인 화면(`/assets/`), `/api/auth/session`, `/api/auth/login`뿐이며, 앱 번들은 `/app/`에 있어 로그인 후에만 제공된다
- 새 SPA 라우트를 추가하면 `SecurityConfig`의 공개 경로 목록에도 추가한다
- 봇 토큰은 루프백 전용이며 서비스 목록, `bot-service-ids`의 배포 트리거·스트림만 허용한다
- GET이라도 릴리스를 시작하는 SSE는 CSRF 토큰(`?_csrf=`)이 필요하다
- 비밀번호·토큰은 `scripts/minico-auth.sh password|bot-token`으로 설정한다 (재시작 불필요). 파일이 없거나 잘못되면 접근을 거부하고 모니터링·알림·자동 시작은 계속 동작한다
- `whitelisted=false` 서비스는 UI에서 배포 버튼 비활성화
- `service-whitelist-enabled=false`로 전체 화이트리스트 검사 비활성화 가능
- 세션 쿠키에 `Secure`가 없는 것은 의도적이다 (Tailscale 위 평문 HTTP 사용)

## Commands

### 빌드 & 실행

```bash
# 백엔드 빌드 및 실행
./gradlew bootRun                  # http://localhost:9090

# 프론트엔드 개발 서버 (별도 터미널)
cd frontend && npm install && npm run dev   # http://localhost:5173 → :9090 프록시

# 배포 JAR 빌드
./gradlew build                    # build/libs/ 에 JAR 생성
cd frontend && npm run build       # src/main/resources/static/ 에 번들 출력
```

### 커밋 전 검사

- 백엔드: `./gradlew build` (컴파일, 전체 테스트, ktlint 검사). ktlint만 볼 때는 `./gradlew ktlintCheck`, 자동 수정은 `./gradlew ktlintFormat`이며 수정 후 diff를 다시 확인한다. launchd 통합 테스트가 있어 macOS에서 10분 안팎 걸리며, 시간에 민감하므로 다른 무거운 작업과 함께 실행하지 않는다.
- 프론트엔드: `cd frontend && npm ci && npm run build` (타입 검사와 번들 빌드). 별도 lint와 테스트 명령은 없다.

## Repository-specific rules

### 새 서비스 추가 방법

서비스를 추가할 때는 아래 항목을 모두 검토하고, `AI-INSTRUCTIONS.md`의 '관리 중인 서비스' 섹션에 동일한 형식으로 문서를 추가한다.

#### 1. 대시보드에서 서비스 등록

`/services` 페이지 → "서비스 추가" 버튼에서 아래 필드를 입력한다.

| 필드 | 설명 |
|---|---|
| `name` | 영문 slug (API 경로, 로그 디렉토리명으로 사용됨) |
| `displayName` | UI에 표시할 이름 |
| `port` | 서비스 리스닝 포트 (중지 후 포트가 비었는지, 다른 프로세스가 쓰는지 확인에 사용) |
| `workingDir` | 서비스 작업 디렉토리 절대 경로 |
| `startCommand` | 실행 명령어 (`{jar_path}` 변수 사용 가능) |
| `buildTool` | `GRADLE`(기본) 또는 `NPM` — 배포 시 빌드 파이프라인 분기 (아래 참고) |
| `jarPath` | JAR 파일 경로 (Spring Boot 서비스의 경우) |
| `gitRepo` | Git 저장소 URL (배포 시 git pull 대상) |
| `branch` | 배포 브랜치 (기본 main) |
| `healthCheckUrl` | HTTP 헬스체크 URL (없으면 PID 기반 체크) |
| `envFile` | `.env` 파일 경로 (KEY=VALUE 형식, 선택) |
| `enabled` | true면 minico 시작 시(독립 실행이면 로그인 시에도) 서비스 자동 시작, UI에서 중지한 서비스는 제외. false면 헬스체크 스킵 및 시작 차단 |
| `whitelisted` | false면 배포 버튼 비활성화 |

#### 2. nginx 로그 통합 (해당하는 경우)

nginx가 해당 서비스의 트래픽을 프록시하고 메트릭을 수집하려면 `application-prod.yml`에 추가한다:

```yaml
minico:
  nginx-logs:
    {서비스명}: /opt/homebrew/var/log/nginx/{서비스명}.access.log
```

nginx 설정에서 log_format을 아래와 같이 지정해야 파싱이 동작한다:

```nginx
log_format metrics '$time_iso8601|$server_name|$status|$request_time|$body_bytes_sent|$request_method|$uri|$query_string|$http_user_agent';
access_log /opt/homebrew/var/log/nginx/{서비스명}.access.log metrics;
```

#### 3. 메트릭 수동 인제스트 (nginx 없는 경우)

서비스 자체에서 아래 엔드포인트를 호출하면 메트릭이 수집된다:

```
POST /api/metrics/ingest?service={서비스명}&status={HTTP_STATUS}&latency={ms}
```

로그인 세션이 필요하며 봇 토큰으로는 호출할 수 없다.

#### 4. 이 문서 업데이트

`관리 중인 서비스` 섹션에 아래 템플릿을 복사해서 추가한다:

```markdown
#### {서비스명}

{서비스 설명}

| 항목 | 내용 |
|---|---|
| 런타임 | JVM / Node / Python 등 |
| 포트 | {포트} |
| Git 저장소 | {URL} |
| 브랜치 | main |
| 헬스체크 | HTTP / PID |

**nginx 로그 통합** (해당하는 경우)
...
```
