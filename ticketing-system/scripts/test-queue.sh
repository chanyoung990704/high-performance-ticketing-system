#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
cid=$(docker run -d --rm -p 127.0.0.1::6379 redis:7.2-alpine)
trap 'docker stop "$cid" >/dev/null' EXIT
export SPRING_DATA_REDIS_PORT=$(docker port "$cid" 6379/tcp | cut -d: -f2)
test -n "$SPRING_DATA_REDIS_PORT"
export SPRING_PROFILES_ACTIVE=test SPRING_FLYWAY_ENABLED=false SPRING_KAFKA_LISTENER_AUTO_STARTUP=false
bash gradlew --max-workers=4 :ticketing-api:test --rerun \
    --tests '*QueueServiceTest' --tests '*RedisResilienceTest' --tests '*ApiIntegrationTest' "$@"
