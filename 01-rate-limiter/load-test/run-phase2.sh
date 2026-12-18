#!/usr/bin/env bash
# Phase 2 capacity run: N gateway instances behind nginx, one Redis, 1,000 keys, 5,000 req/s.
#   usage: load-test/run-phase2.sh <algorithm> [instances=3] [gateway_cpus=2.0] [rate=5000]
# k6 runs 15s ramp + 45s warm-up + 60s steady; every number is read over the LAST 45s of steady state.
set -uo pipefail
ALGO=${1:?algorithm}; N=${2:-3}; CPUS=${3:-2.0}; RATE=${4:-5000}
cd "$(dirname "$0")/.."
OUT=${OUT:-/tmp/phase2}; mkdir -p "$OUT"

export RATELIMITER_STORE=redis RATELIMITER_ALGORITHM=$ALGO REPLICAS=$N GATEWAY_CPUS=$CPUS API_KEYS_FILE=api-keys-load.yaml
docker compose up -d --force-recreate -V --scale rate-limiter-service=$N rate-limiter-service nginx >/dev/null 2>&1
for i in $(seq 1 120); do
  up=$(docker compose ps rate-limiter-service --format '{{.Status}}' | grep -c '^Up')
  [ "$up" = "$N" ] && http --ignore-stdin --check-status -h :8080/actuator/health >/dev/null 2>&1 && break; sleep 1; done
sleep 12                                              # nginx re-resolves the instance addresses
docker compose exec -T redis redis-cli FLUSHALL >/dev/null
docker compose run --rm redis-seed >/dev/null 2>&1
sleep 8                                               # every instance resyncs the 1,000-key mapping

BASE_URL=http://localhost:8080 RATE=$RATE k6 run --quiet --summary-export "$OUT/$ALGO-k6.json" load-test/capacity.js >"$OUT/$ALGO-k6.txt" 2>&1 &
K6=$!
sleep 75
docker compose exec -T redis redis-cli CONFIG RESETSTAT >/dev/null
sleep 25
docker stats --no-stream --format '{{.Name}} {{.CPUPerc}} {{.MemUsage}}' | sort > "$OUT/$ALGO-stats.txt"
wait $K6
sleep 3
q() { http --ignore-stdin -b :9090/api/v1/query query=="$1" | python3 -c 'import sys,json; r=json.load(sys.stdin)["data"]["result"]; print(r[0]["value"][1] if r else "n/a")'; }
echo "== $ALGO | $N instances x ${CPUS} CPU | target ${RATE}/s"
echo "decisions/s (all instances) : $(q 'sum(rate(ratelimiter_decision_latency_seconds_count[45s]))')"
echo "allowed/s                   : $(q 'sum(rate(ratelimiter_requests_total{result="allowed"}[45s]))')"
echo "decision p50 (s)            : $(q 'histogram_quantile(0.50, sum by (le) (rate(ratelimiter_decision_latency_seconds_bucket[45s])))')"
echo "decision p99 (s)            : $(q 'histogram_quantile(0.99, sum by (le) (rate(ratelimiter_decision_latency_seconds_bucket[45s])))')"
echo "decision mean (s)           : $(q 'sum(rate(ratelimiter_decision_latency_seconds_sum[45s])) / sum(rate(ratelimiter_decision_latency_seconds_count[45s]))')"
echo "redis errors, steady 45s    : $(q 'sum(increase(ratelimiter_redis_errors_total[45s]))')   (whole run: $(q 'sum(increase(ratelimiter_redis_errors_total[3m]))'))"
echo "worst GC pause, steady (s)  : $(q 'max(max_over_time(jvm_gc_pause_seconds_max[45s]))')"
echo "GC pause time per second    : $(q 'sum(rate(jvm_gc_pause_seconds_sum[45s]))')  (summed over instances)"
echo "evalsha: $(docker compose exec -T redis redis-cli INFO commandstats | tr -d '\r' | grep cmdstat_evalsha)"
python3 - "$OUT/$ALGO-k6.json" <<'PY'
import json,sys
m=json.load(open(sys.argv[1]))["metrics"]
d=m.get("dropped_iterations",{}); f=m.get("http_req_failed",{})
print("k6 dropped_iterations:", d.get("count",0), "| http_req_failed rate:", round(f.get("value",0),4))
PY
echo "docker stats (sampled in steady state):"; sed 's/^/  /' "$OUT/$ALGO-stats.txt" | grep -E "rate-limiter-service|redis|nginx|echo"
