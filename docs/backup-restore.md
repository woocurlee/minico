# 데이터베이스 백업과 복원

minico가 매일 03:30(Asia/Seoul)에 운영 데이터베이스를 이 Mac에 백업한다. 그 시각에 minico나 Mac이 꺼져 있었다면
minico 시작 2분 뒤에 바로 백업한다. 백업 중에도 서비스는 계속 동작한다.

| 이름 | 대상 | 파일 |
|---|---|---|
| `bookview` | `mongodb-prod` 컨테이너의 모든 데이터베이스 (`mongodump --archive --gzip`) | `bookview-날짜-시각.archive.gz` |
| `tasky` | Tasky의 SQLite 파일 `dev.db` (SQLite 온라인 백업) | `tasky-날짜-시각.db` |

- 위치는 `~/.local/share/minico/backups`(0700), 파일 권한은 0600이다. 파일명의 시각은 한국 시간이다.
- 검증을 통과한 덤프만 위 이름을 갖는다. `.part`로 끝나는 파일은 미완성이므로 사용하지 않는다.
- 30일이 지난 백업은 새 백업이 성공한 직후에만 삭제하며, 가장 최근 백업은 삭제하지 않는다.
- 실패하거나 26시간 넘게 정상 백업이 없으면 Slack과 이메일로 한 번 알리고, 복구되면 한 번 더 알린다. 실패한 백업은
  1시간마다 다시 시도한다.
- 마지막 성공 시각, 크기, 상태는 minico의 System 페이지에서 확인한다.

> ⚠️ 백업에는 사용자 데이터가 들어 있다. 저장소, 메신저, 공유 폴더로 복사하지 않는다.
>
> ⚠️ 백업은 운영 데이터와 같은 디스크에 있다. 디스크 고장이나 Mac 분실에는 대비하지 못한다.

## 설정

`src/main/resources/application-prod.yml`(저장소에 포함되지 않음)에 추가하고 minico를 재배포한다.

```yaml
minico:
  backup:
    enabled: true
    mongo-container: mongodb-prod
    mongo-database: bookview
    sqlite:
      tasky: ${user.home}/workspace/tasky/dev.db
```

MongoDB 계정은 설정하지 않는다. 컨테이너 안에서 컨테이너 자신의 환경 변수를 읽어 사용한다.

## 1. 백업 목록 확인

```bash
ls -lhT ~/.local/share/minico/backups
```

아래 명령에서 사용할 파일을 고른다. 날짜는 실제 파일명으로 바꾼다.

```bash
BACKUP=~/.local/share/minico/backups/bookview-20261220-033000.archive.gz
gzip -t "$BACKUP" && echo 정상
```

## 2. 임시 컨테이너에 시험 복원

운영에 복원하기 전에 항상 먼저 한다. 네트워크와 공개 포트가 없는 별도 컨테이너를 쓰므로 운영에는 영향이 없다.

```bash
docker run -d --name minico-restore-test --network none mongo:7.0
until docker exec minico-restore-test mongosh --quiet --eval 'db.hello().ok' >/dev/null 2>&1; do sleep 1; done

docker exec -i minico-restore-test mongorestore --archive --gzip --stopOnError --nsInclude='bookview.*' < "$BACKUP"

# 컬렉션별 문서 수와 인덱스 (문서 내용은 출력하지 않는다)
docker exec minico-restore-test mongosh --quiet bookview --eval '
  db.getCollectionNames().sort().forEach(c =>
    print(c, db[c].countDocuments(), db[c].getIndexes().map(i => i.name).sort().join(",")))'
```

`0 document(s) failed to restore`가 출력되고 문서 수가 예상과 맞는지 확인한 뒤, 컨테이너와 익명 볼륨을 삭제한다.

```bash
docker rm -f -v minico-restore-test
```

Tasky 백업은 복사본으로 확인한다.

```bash
cp ~/.local/share/minico/backups/tasky-20261220-033000.db /tmp/tasky-check.db
sqlite3 /tmp/tasky-check.db 'PRAGMA integrity_check; SELECT count(*) FROM "Todo"; SELECT count(*) FROM "Transaction";'
rm /tmp/tasky-check.db
```

## 3. 운영 MongoDB 복원

> 🛑 **되돌릴 수 없는 작업이다.** `--drop`은 백업에 있는 컬렉션을 운영에서 삭제한 뒤 다시 만든다. 백업 시각 이후에
> 추가되거나 바뀐 데이터는 모두 사라진다.
>
> - 2번 시험 복원에 성공한 파일만 사용한다.
> - 컨테이너 이름이 `mongodb-prod`인지, `BACKUP`이 원하는 날짜인지 다시 확인한다.
> - 백업에 없는 컬렉션은 삭제되지 않고 그대로 남는다.
> - 중간에 실패하면 일부만 복원된 상태가 된다. 서비스를 시작하지 말고 원인을 해결한 뒤 다시 실행한다.

1. minico의 Services 페이지에서 `bookview`와 `bookview-admin`을 중지한다. 중지하는 동안 장애 알림이 올 수 있다.
   복원이 끝날 때까지 minico를 재시작하지 않는다. 재시작하면 서비스가 자동으로 시작된다.

2. 현재 상태를 따로 저장한다. 복원이 잘못되었을 때 돌아갈 유일한 방법이다.

   ```bash
   SAFETY=~/.local/share/minico/before-restore-$(date +%Y%m%d-%H%M%S).archive.gz
   (umask 077; docker exec -i mongodb-prod bash -s > "$SAFETY" <<'EOF'
   export LC_ALL=C
   encode() { local i n; for ((i = 0; i < ${#1}; i++)); do printf -v n %d "'${1:i:1}"; printf %%%02X $((n & 255)); done; }
   mongodump --archive --gzip --config=<(printf 'uri: "mongodb://%s:%s@127.0.0.1:27017/?authSource=admin"\n' \
     "$(encode "$MONGO_INITDB_ROOT_USERNAME")" "$(encode "$MONGO_INITDB_ROOT_PASSWORD")")
   EOF
   ) && gzip -t "$SAFETY" && ls -lh "$SAFETY"
   ```

   오류가 있거나 파일이 비어 있으면 여기서 멈춘다.

3. 복원한다. 계정은 컨테이너 안에서만 읽으므로 명령이나 기록에 남지 않는다.

   ```bash
   docker exec -i mongodb-prod bash -c '
   export LC_ALL=C
   encode() { local i n; for ((i = 0; i < ${#1}; i++)); do printf -v n %d "'\''${1:i:1}"; printf %%%02X $((n & 255)); done; }
   mongorestore --archive --gzip --drop --stopOnError --nsInclude="bookview.*" --config=<(
     printf "uri: \"mongodb://%s:%s@127.0.0.1:27017/?authSource=admin\"\n" \
       "$(encode "$MONGO_INITDB_ROOT_USERNAME")" "$(encode "$MONGO_INITDB_ROOT_PASSWORD")")
   ' < "$BACKUP"
   ```

   `--nsInclude`는 `bookview` 데이터베이스만 복원하게 한다. 이 옵션을 빼면 관리자 계정이 있는 `admin`까지 바뀐다.

4. `0 document(s) failed to restore`를 확인한 뒤 `bookview`와 `bookview-admin`을 시작하고, 로그인과 리뷰 목록이
   정상인지 확인한다.

5. 문제가 없으면 2번에서 만든 파일을 삭제한다. minico는 이 파일을 자동으로 삭제하지 않는다.

## 4. 운영 Tasky 복원

> 🛑 **되돌릴 수 없는 작업이다.** 현재 할 일과 가계부가 백업 시점으로 돌아간다. Tasky가 실행 중일 때 파일을 바꾸면
> 데이터가 손상될 수 있으므로 반드시 먼저 중지한다.

1. minico의 Services 페이지에서 `tasky`를 중지한다.

2. 중지되었는지 확인하고, 현재 파일을 옮겨 둔 다음 백업을 복사한다.

   ```bash
   cd ~/workspace/tasky
   lsof dev.db    # 아무것도 출력되지 않아야 한다
   SAFETY=~/.local/share/minico/tasky-before-restore-$(date +%Y%m%d-%H%M%S)
   mkdir -m 700 "$SAFETY" && mv dev.db* "$SAFETY"/
   cp ~/.local/share/minico/backups/tasky-20261220-033000.db dev.db
   sqlite3 dev.db 'PRAGMA integrity_check;'    # ok
   ```

   `dev.db-wal`이나 `dev.db-journal`이 남아 있으면 복원한 파일에 잘못 적용되므로 함께 옮긴다.

3. `tasky`를 시작해 확인하고, 문제가 없으면 옮겨 둔 폴더를 삭제한다.
