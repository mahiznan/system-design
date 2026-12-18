#!/usr/bin/env bash
# Chaos 3: Redis restarts (no persistence configured). Expected (NFR4, accepted tradeoff): all counters
# reset; the key->tier mapping is gone until the seed step runs again. This script SHOWS what the gateways
# do with the empty mapping and how they recover after the reseed.
#   usage: chaos/redis-restart.sh [algorithm=token-bucket]
source "$(dirname "$0")/lib.sh"
bring_up "${1:-token-bucket}" 3 1000
code() { http --ignore-stdin -h :8080/hello "X-API-Key:$1" 2>&1 | head -1 | cut -d' ' -f2; }
for i in $(seq 1 5); do code load-free-1 >/dev/null; done
echo "before restart: load-free-1 -> $(code load-free-1), counter keys in redis: $(docker compose exec -T redis redis-cli DBSIZE | tr -d '\r')"
docker compose restart redis >/dev/null 2>&1; sleep 6
echo "after restart (mapping empty, counters gone): redis keys: $(docker compose exec -T redis redis-cli DBSIZE | tr -d '\r'); load-free-1 -> $(code load-free-1)"
docker compose run --rm redis-seed >/dev/null 2>&1; sleep 3
echo "after reseed + pub/sub:                        load-free-1 -> $(code load-free-1)"
