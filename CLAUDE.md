# minico

Mac Mini 위에서 실행되는 서비스들을 관리하는 자체 호스팅 대시보드. Kotlin/Spring Boot 백엔드 + React/TypeScript 프론트엔드로 구성되며, 서비스 생명주기 관리, 배포 자동화, 실시간 로그 뷰어, 헬스체크, 메트릭 수집 기능을 제공한다.

---

## 스택

| 영역 | 기술 |
|---|---|
| Backend | Kotlin 1.9, Spring Boot 3.2, SQLite (WAL) |
| Frontend | React 18, TypeScript 5, Vite, Tailwind CSS, Recharts |
| 프로세스 관리 | nohup + launchd reparenting (macOS) |
| 실시간 통신 | SSE (Server-Sent Events) |
| 배포 방식 | git pull → gradlew build → JAR 교체 |

---

## 디렉토리 구조

```
minico/
├── src/main/kotlin/com/minico/
│   ├── config/          # DataSource, CORS, SPA fallback, Properties 바인딩
│   ├── controller/      # REST + SSE 엔드포인트
│   ├── domain/          # ManagedService, DeploymentHistory, RequestMetric
│   ├── filter/          # RequestMetricsFilter (API 요청 자동 계측)
│   ├── repository/      # JDBC 기반 데이터 접근
│   └── service/         # 비즈니스 로직
├── src/main/resources/
│   ├── application.yml          # 기본 설정
│   ├── application-prod.yml     # 프로덕션 오버라이드
│   ├── schema.sql               # SQLite 스키마 초기화
│   └── logback-spring.xml       # 로그 설정
├── frontend/src/
│   ├── api/             # 타입 안전 API 클라이언트
│   ├── components/      # Layout, ServiceCard, LogViewer, MetricsChart, StatusBadge
│   ├── context/         # ThemeContext (다크/라이트 모드)
│   ├── pages/           # Dashboard, Services, Logs, Deployments, Metrics, System
│   └── types/           # TypeScript 인터페이스
├── data/                # minico.db (SQLite), nginx 로그 오프셋
├── logs/                # 서비스별 로그 디렉토리
└── releases/            # 롤백용 이전 JAR 백업
```

---

## 빌드 & 실행

```bash
# 백엔드 빌드 및 실행
./gradlew bootRun                  # http://localhost:9090

# 프론트엔드 개발 서버 (별도 터미널)
cd frontend && npm install && npm run dev   # http://localhost:5173 → :9090 프록시

# 배포 JAR 빌드
./gradlew build                    # build/libs/ 에 JAR 생성
cd frontend && npm run build       # src/main/resources/static/ 에 번들 출력
```

---

## 주요 API 엔드포인트

```
# 서비스 관리
GET    /api/services
POST   /api/services
PUT    /api/services/{id}
DELETE /api/services/{id}
POST   /api/services/{id}/start
POST   /api/services/{id}/stop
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
POST   /api/system/restart
```

---

## 설정 (application.yml)

```yaml
minico:
  data-dir: ./data                        # SQLite 및 오프셋 파일 위치
  log-dir: ./logs                         # 서비스별 로그 디렉토리
  releasesDir: ./releases                 # 롤백용 JAR 백업
  service-whitelist-enabled: true         # true면 whitelisted=false 서비스는 배포 불가
  health-check:
    interval-seconds: 30                  # 헬스체크 주기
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
  nginx-logs:                             # 서비스명 → nginx access log 경로
    # 서비스 추가 시 여기에 항목 추가 (아래 '서비스 추가 방법' 참고)
```

---

## 관리 중인 서비스

### bookview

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

---

## 새 서비스 추가 방법

서비스를 추가할 때는 아래 항목을 모두 검토하고, CLAUDE.md의 '관리 중인 서비스' 섹션에 동일한 형식으로 문서를 추가한다.

### 1. 대시보드에서 서비스 등록

`/services` 페이지 → "서비스 추가" 버튼에서 아래 필드를 입력한다.

| 필드 | 설명 |
|---|---|
| `name` | 영문 slug (API 경로, 로그 디렉토리명으로 사용됨) |
| `displayName` | UI에 표시할 이름 |
| `port` | 서비스 리스닝 포트 (stop 시 lsof로 포트 킬에 사용) |
| `workingDir` | 서비스 작업 디렉토리 절대 경로 |
| `startCommand` | 실행 명령어 (`{jar_path}` 변수 사용 가능) |
| `buildTool` | `GRADLE`(기본) 또는 `NPM` — 배포 시 빌드 파이프라인 분기 (아래 참고) |
| `jarPath` | JAR 파일 경로 (Spring Boot 서비스의 경우) |
| `gitRepo` | Git 저장소 URL (배포 시 git pull 대상) |
| `branch` | 배포 브랜치 (기본 main) |
| `healthCheckUrl` | HTTP 헬스체크 URL (없으면 PID 기반 체크) |
| `envFile` | `.env` 파일 경로 (KEY=VALUE 형식, 선택) |
| `enabled` | true면 minico 시작 시 서비스 자동 시작, false면 헬스체크 스킵 및 시작 차단 |
| `whitelisted` | false면 배포 버튼 비활성화 |

### 2. nginx 로그 통합 (해당하는 경우)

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

### 3. 메트릭 수동 인제스트 (nginx 없는 경우)

서비스 자체에서 아래 엔드포인트를 호출하면 메트릭이 수집된다:

```
POST /api/metrics/ingest?service={서비스명}&status={HTTP_STATUS}&latency={ms}
```

### 4. 이 문서 업데이트

`관리 중인 서비스` 섹션에 아래 템플릿을 복사해서 추가한다:

```markdown
### {서비스명}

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

---

## 모니터링 기능 상세

### 로그 (`/logs`)

- 서비스별 로그 디렉토리 (`logs/{serviceName}/`) 에서 파일 목록 제공
- 레벨 필터 (ERROR / WARN / INFO / DEBUG), 키워드 검색, 라인 수 지정
- **라이브 테일**: SSE로 실시간 스트리밍, 로그 로테이션 감지 지원
- ANSI 이스케이프 코드 자동 제거
- 30일 경과 로그 자동 삭제 (스케줄러)

### 배포 (`/deployments`)

전체 파이프라인은 SSE로 실시간 출력된다.

| 동작 | GRADLE | NPM |
|---|---|---|
| **Deploy** | git pull → gradlew build -x test → 재시작 | git pull → npm install → npm run build → 재시작 |
| **Rollout** | 빌드 없이 현재 JAR로 재시작 | 빌드 없이 현재 코드로 재시작 |
| **Rollback** | `releases/{serviceName}/previous.jar` 복원 후 재시작 | `releases/{serviceName}/previous_build`(`.next` 백업) 복원 후 재시작 |

- `buildTool` 필드로 서비스별 파이프라인 분기 (`ManagedService.buildTool`, `DeploymentService`)
- 배포 전 이전 산출물(JAR 또는 `.next` 빌드 디렉토리)을 `releases/` 에 자동 백업
- 배포 이력 최근 20건 조회 (`/deployments/{serviceId}/history`)
- 이력 테이블에서 이전 배포 건에 대해 롤백 버튼 노출

### 헬스체크

- 30초 주기로 모든 enabled 서비스 체크 (스케줄러)
- HTTP 헬스체크 URL이 있으면 GET 요청 후 200-399 확인
- URL이 없으면 PID 생존 여부(`ProcessHandle.isAlive`) 확인
- RUNNING → 비정상 전환 및 복구 시 Slack 웹훅·이메일 알림 (각각 설정 시, 채널별 독립 전송)

### 메트릭 (`/metrics`)

- **자동 수집**: `RequestMetricsFilter`가 minico API 요청을 계측
- **nginx 파싱**: `NginxLogParserService`가 60초마다 nginx access log 파싱
- **수동 인제스트**: 외부 서비스에서 직접 POST 가능
- 1분 버킷으로 SQLite에 upsert 집계 (success/4xx/5xx/latency)
- 1h / 24h / 7d 기간별 차트 (Recharts 라인·바 차트)

### 시스템 통계 (`/system`)

- CPU 코어 수, 로드 평균, 아키텍처, OS 버전
- 시스템 메모리 및 JVM 힙 사용량 (진행 바)
- 디스크 사용량 (루트 파티션)
- JVM 버전 및 업타임
- 현재 리스닝 중인 TCP 포트 목록 (`lsof` 기반)
- minico 자체 재시작 버튼 (사이드바 + `/api/system/restart`)
- minico 운영 재배포 (`/api/system/redeploy`): `git pull --ff-only` → `npm ci` → Vite 빌드 → staging 디렉터리에 `bootJar` 빌드 → JAR 검증·백업·원자적 교체 → LaunchAgent 재시작

---

## 프로세스 관리 (macOS)

- `nohup {command} > {logFile} 2>&1 & echo $!` 패턴으로 PID 캡처
- launchd에 reparent되어 minico 재시작 후에도 서비스 유지
- 종료 시 `lsof -ti tcp:{port}` 로 포트 기반 킬 (PID stale 문제 방지)
- PID 킬 실패 시 `ProcessHandle.destroyForcibly()` 폴백

## 데이터베이스

SQLite WAL 모드, 외래 키 활성화, synchronous=NORMAL. 별도 DB 서버 불필요.

| 테이블 | 용도 |
|---|---|
| `managed_services` | 서비스 설정 및 현재 상태 |
| `deployment_history` | 배포 이력 (롤백 추적 포함) |
| `request_metrics` | 1분 버킷 요청 메트릭 |

## 보안 고려사항

- 현재 인증 없음 — VPN 내부망 또는 로컬 전용으로 운용 권장
- `whitelisted=false` 서비스는 UI에서 배포 버튼 비활성화
- `service-whitelist-enabled=false`로 전체 화이트리스트 검사 비활성화 가능
- Spring Security 추가 시 `WebConfig` CORS 설정 주의
