#!/usr/bin/env bash
# Uses a fresh schema and a disposable Redis instance. No writes to the application database.
set -euo pipefail
cd "$(dirname "$0")/.."
schema="day1_$(date +%s)_$$"
mysql_cli() {
  docker exec ticket-mysql sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot -e "$1"' sh "$1"
}
cid=$(docker run --rm -d -p 127.0.0.1::6379 redis:7.2-alpine)
trap 'docker stop "$cid" >/dev/null' EXIT
mysql_cli "CREATE DATABASE $schema"
echo "Day 1 results schema: $schema"
export SPRING_DATA_REDIS_PORT=$(docker port "$cid" 6379/tcp | cut -d: -f2)
test -n "$SPRING_DATA_REDIS_PORT"
export SPRING_DATASOURCE_URL="jdbc:mysql://127.0.0.1:3306/$schema?allowPublicKeyRetrieval=true"
export SPRING_DATASOURCE_USERNAME=root
export SPRING_DATASOURCE_PASSWORD=$(docker exec ticket-mysql sh -c 'printf %s "$MYSQL_ROOT_PASSWORD"')
if [[ ${1:-} == http || ${1:-} == control || ${1:-} == paced ]]; then
    export DAY1_RATE=400
    if [[ $1 == paced ]]; then export DAY1_RATE=150; fi
    if [[ $1 != http ]]; then
        export DAY1_CONTROL=true SPRING_THREADS_VIRTUAL_ENABLED=false
    else
        unset DAY1_CONTROL
        export SPRING_THREADS_VIRTUAL_ENABLED=true
    fi
    shift
    export DAY1_HTTP=true
    mkdir -p build/http
    export DAY1_CSV="$PWD/build/http/$schema.csv"
    echo "HTTP results: $DAY1_CSV"
    suite='*DayOneHttpTest'
else
    export DAY1_RUN=true
    suite='*DayOneTest'
fi
bash gradlew --max-workers=4 :ticketing-api:test --rerun --tests "$suite" "$@"
