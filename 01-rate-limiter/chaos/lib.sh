# Shared helpers for the chaos scripts. Source it; do not run it.
# Brings up N gateways + nginx + Redis in redis mode, seeds the 1,000-key mapping, starts k6 in the
# background (RATE req/s for 120 s: 15s ramp, 45s warm-up, 60s steady) and gives a Prometheus helper.
cd "$(dirname "${BASH_SOURCE[0]}")/.."
OUT=${OUT:-/tmp/chaos}; mkdir -p "$OUT"

bring_up() {   # bring_up <algorithm> <instances> <rate>
  ALGO=$1; N=$2; RATE=$3
  export RATELIMITER_STORE=redis RATELIMITER_ALGORITHM=$ALGO REPLICAS=$N API_KEYS_FILE=api-keys-load.yaml
  docker compose up -d --force-recreate -V --scale rate-limiter-service=$N rate-limiter-service nginx redis >/dev/null 2>&1
  for i in $(seq 1 120); do
    up=$(docker compose ps rate-limiter-service --format '{{.Status}}' | grep -c '^Up')
    [ "$up" = "$N" ] && http --ignore-stdin --check-status -h :8080/actuator/health >/dev/null 2>&1 && break; sleep 1; done
  sleep 12
  docker compose exec -T redis redis-cli FLUSHALL >/dev/null
  docker compose run --rm redis-seed >/dev/null 2>&1
  sleep 8
}

start_load() {  # start_load <name>   -> sets K6 pid and T_START (epoch seconds)
  T_START=$(date +%s)
  BASE_URL=http://localhost:8080 RATE=$RATE k6 run --quiet --summary-export "$OUT/$1-k6.json" load-test/capacity.js >"$OUT/$1-k6.txt" 2>&1 &
  K6=$!
}

q() { http --ignore-stdin -b :9090/api/v1/query query=="$1" | python3 -c 'import sys,json; r=json.load(sys.stdin)["data"]["result"]; print(r[0]["value"][1] if r else "n/a")'; }

timeline() {   # timeline <from_epoch> <to_epoch>: per-10s decisions/s, redis errors/s, p99 ms
  python3 - "$1" "$2" <<'PY'
import json,subprocess,sys,time
a,b=sys.argv[1],sys.argv[2]
def rng(expr):
    out=subprocess.run(['http','--ignore-stdin','-b',':9090/api/v1/query_range',f'query=={expr}',f'start=={a}',f'end=={b}','step==10'],capture_output=True,text=True).stdout
    r=json.loads(out)['data']['result']
    return {int(float(t)):v for t,v in r[0]['values']} if r else {}
d=rng('sum(rate(ratelimiter_decision_latency_seconds_count[10s]))')
e=rng('sum(rate(ratelimiter_redis_errors_total[10s]))')
p=rng('histogram_quantile(0.99, sum by (le) (rate(ratelimiter_decision_latency_seconds_bucket[10s])))')
print(f'{"time":>8} {"decisions/s":>12} {"redis err/s":>12} {"p99 ms":>9}')
for t in sorted(d):
    pv=p.get(t,'NaN'); pv=float(pv)*1000 if pv!='NaN' else float('nan')
    print(f'{time.strftime("%H:%M:%S",time.localtime(t)):>8} {float(d[t]):>12.0f} {float(e.get(t,0)):>12.1f} {pv:>9.1f}')
PY
}

k6_summary() { python3 - "$OUT/$1-k6.json" <<'PY'
import json,sys
m=json.load(open(sys.argv[1]))["metrics"]
print("k6: requests", m["http_reqs"]["count"], "| failed rate", round(m["http_req_failed"]["value"],4), "| dropped", m.get("dropped_iterations",{}).get("count",0))
PY
}
