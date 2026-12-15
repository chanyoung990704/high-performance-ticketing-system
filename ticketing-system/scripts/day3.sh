#!/usr/bin/env bash
# Uses a fresh schema and a disposable Redis instance. No writes to the application database.
set -euo pipefail
cd "$(dirname "$0")/.."
schema="day3_$(date +%s)_$$"
mysql_cli() {
  docker exec ticket-mysql sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot -e "$1"' sh "$1"
}
cid=$(docker run --rm -d -p 127.0.0.1::6379 redis:7.2-alpine)
trap 'docker stop "$cid" >/dev/null' EXIT
mysql_cli "CREATE DATABASE $schema"
echo "Day 3 results schema: $schema"
export SPRING_DATA_REDIS_PORT=$(docker port "$cid" 6379/tcp | cut -d: -f2)
test -n "$SPRING_DATA_REDIS_PORT"
export SPRING_DATASOURCE_URL="jdbc:mysql://127.0.0.1:3306/$schema?allowPublicKeyRetrieval=true"
export SPRING_DATASOURCE_USERNAME=root
export SPRING_DATASOURCE_PASSWORD=$(docker exec ticket-mysql sh -c 'printf %s "$MYSQL_ROOT_PASSWORD"')
export DAY3_RUN=true
export DAY3_DIR="$PWD/build/$schema"
mkdir -p "$DAY3_DIR"
export DAY3_CLIENT="$PWD/scripts/day3-client.py"
python3 -c 'import aiohttp'
bash gradlew --max-workers=4 :ticketing-api:test --rerun --tests '*DayThreeTest' "$@"
python3 scripts/day3-report.py "$DAY3_DIR"
echo "HTTP comparison: $DAY3_DIR/summary.csv"
