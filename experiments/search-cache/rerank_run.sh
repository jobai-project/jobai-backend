#!/usr/bin/env bash
# 중계와 앱을 띄우고 한 단계를 실행한 뒤 모두 끈다.  bash rerank_run.sh <단계> <before|both>
# 앱은 중계(127.0.0.1)만 부른다. API 키는 중계에만 있고, record20 에서만 넣는다.
set -u
cd "$(dirname "$0")"; LOG="${LOG_DIR:?LOG_DIR 필요}"
docker start jobai-cache-measure-db jobai-cache-measure-redis >/dev/null
until docker exec jobai-cache-measure-db pg_isready -q -U postgres -d jobai; do sleep 1; done
PIDS=""; trap 'kill $PIDS 2>/dev/null; wait 2>/dev/null' EXIT
python -X utf8 rerank_proxy.py > "$LOG/proxy.log" 2>&1 & PIDS="$!"
unset ANTHROPIC_API_KEY
app() {
  env JWT_SECRET=measure-only-secret-0123456789abcdef SPRING_PROFILES_ACTIVE=local SERVER_ADDRESS=127.0.0.1 SERVER_PORT=$2 \
    ANTHROPIC_API_KEY=dummy SPRING_AI_ANTHROPIC_BASE_URL=http://127.0.0.1:18098 AI_SERVER_BASE_URL=http://127.0.0.1:18098 \
    POSTGRES_HOST=127.0.0.1 POSTGRES_PORT=55434 POSTGRES_DB=jobai POSTGRES_USER=postgres POSTGRES_PASSWORD=measure-only \
    REDIS_HOST=127.0.0.1 REDIS_PORT=56379 REDIS_PASSWORD= \
    DAILY_SCHEDULER_CRON=- TECHCARD_SCHEDULER_CRON=- PUBLIC_JOB_SYNC_CRON=- PUBLIC_JOB_SYNC_ENABLED=false SES_FROM_EMAIL= \
    SPRING_JPA_PROPERTIES_HIBERNATE_GENERATE_STATISTICS=false LOGGING_LEVEL_ORG_HIBERNATE_STAT=info \
    "${JAVA21:-java}" -Xms1g -Xmx1g -jar "../../build/ab/$1.jar" > "$LOG/app-$1.log" 2>&1 &
  PIDS="$PIDS $!"
  for i in $(seq 90); do grep -qE "Started .*Application|Application run failed" "$LOG/app-$1.log" && break; sleep 1; done
  grep -q "Started .*Application" "$LOG/app-$1.log" || { echo "$1 앱 시작 실패"; exit 1; }
}
app before 18080
[ "$2" = both ] && app after 18081
python -X utf8 rerank_measure.py "$1"
