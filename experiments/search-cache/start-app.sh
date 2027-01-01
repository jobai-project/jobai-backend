#!/usr/bin/env bash
# 측정용 앱을 띄운다.  bash start-app.sh dry  |  bash start-app.sh real
# DB 와 Redis 는 127.0.0.1 로 고정한다. real 에서만 이 폴더 .env(git 제외)의 팀 AI 서버 주소를 쓴다.
set -eu
cd "$(dirname "$0")"
case "${1:-}" in
  dry)  export ANTHROPIC_API_KEY=dummy SPRING_AI_ANTHROPIC_BASE_URL=http://127.0.0.1:18099 AI_SERVER_BASE_URL=http://127.0.0.1:18099 ;;
  real) : "${ANTHROPIC_API_KEY:?ANTHROPIC_API_KEY 를 먼저 넣으세요}"
        export ANTHROPIC_API_KEY SPRING_AI_ANTHROPIC_BASE_URL=https://api.anthropic.com AI_SERVER_BASE_URL="$(grep '^AI_SERVER_BASE_URL=' .env | tail -1 | cut -d= -f2- | tr -d '\r')"
        : "${AI_SERVER_BASE_URL:?.env 에 AI 서버 주소가 없습니다}" ;;
  *) echo "dry 또는 real"; exit 1 ;;
esac
export JWT_SECRET=measure-only-secret-0123456789abcdef
export SPRING_PROFILES_ACTIVE=local,measure SERVER_ADDRESS=127.0.0.1 SERVER_PORT=18080
export POSTGRES_HOST=127.0.0.1 POSTGRES_PORT=55434 POSTGRES_DB=jobai POSTGRES_USER=postgres POSTGRES_PASSWORD=measure-only
export REDIS_HOST=127.0.0.1 REDIS_PORT=56379 REDIS_PASSWORD=
# 예약 수집·채점·알림을 끈다
export DAILY_SCHEDULER_CRON=- TECHCARD_SCHEDULER_CRON=- PUBLIC_JOB_SYNC_CRON=- PUBLIC_JOB_SYNC_ENABLED=false SES_FROM_EMAIL=
export SPRING_JPA_PROPERTIES_HIBERNATE_GENERATE_STATISTICS=false LOGGING_LEVEL_ORG_HIBERNATE_STAT=info
JAVA="${JAVA21:-java}"
exec "$JAVA" -Xms1g -Xmx1g -jar ../../build/libs/backend-0.0.1-SNAPSHOT.jar
