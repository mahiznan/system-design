#!/usr/bin/env bash
# Change one API key's tier in Redis mode (FR7 phase 2). Every instance picks it up within
# milliseconds (pub/sub) or, if that message is lost, at the next periodic resync.
#   ./redis/set-tier.sh key-free-1 PREMIUM
set -euo pipefail
[ $# -eq 2 ] || { echo "usage: $0 <api-key> <FREE|STANDARD|PREMIUM>" >&2; exit 1; }
cd "$(dirname "$0")/.."
docker compose exec -T redis redis-cli HSET rl:tiers "$1" "$2"
docker compose exec -T redis redis-cli PUBLISH rl:tiers:changed "$1" > /dev/null
echo "Set $1 -> $2"
