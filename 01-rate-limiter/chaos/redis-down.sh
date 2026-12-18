#!/usr/bin/env bash
# Chaos 1: Redis hangs for 30 s under load (docker pause), then recovers WITHOUT restarting any gateway.
# Expected (spec section 7): requests keep flowing (fail open), ratelimiter_redis_errors_total rises,
# decision latency sits near the 50 ms Redis timeout, then everything returns to normal on unpause.
#   usage: chaos/redis-down.sh [algorithm=token-bucket] [rate=2000]
source "$(dirname "$0")/lib.sh"
bring_up "${1:-token-bucket}" 3 "${2:-2000}"
start_load redis-down
sleep 75                                   # ramp + warm-up + 15 s of steady state
T_PAUSE=$(date +%s); echo "$(date +%T) docker pause redis";   docker compose pause redis >/dev/null
sleep 30
T_RESUME=$(date +%s); echo "$(date +%T) docker unpause redis"; docker compose unpause redis >/dev/null
wait $K6; sleep 6
echo; timeline $((T_PAUSE-30)) $((T_RESUME+40))
echo; k6_summary redis-down
echo "errors during the outage window: $(q "sum(increase(ratelimiter_redis_errors_total[$((T_RESUME-T_PAUSE+5))s] offset $(( $(date +%s)-T_RESUME-5 ))s))")"
