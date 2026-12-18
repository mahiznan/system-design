#!/usr/bin/env bash
# Chaos 2: one of three gateways is killed under load. Expected: nginx stops using it (a few failed
# requests while its address ages out of DNS), the survivors keep serving, and the limit stays
# shared through Redis (a FREE key still gets exactly 60 per minute across the two survivors).
#   usage: chaos/instance-down.sh [algorithm=token-bucket] [rate=2000]
source "$(dirname "$0")/lib.sh"
bring_up "${1:-token-bucket}" 3 "${2:-2000}"
start_load instance-down
sleep 75
VICTIM=$(docker compose ps rate-limiter-service --format '{{.Name}}' | sort | sed -n 2p)
T_KILL=$(date +%s); echo "$(date +%T) docker kill $VICTIM"; docker kill "$VICTIM" >/dev/null
wait $K6; sleep 6
echo; timeline $((T_KILL-30)) $((T_KILL+40))
echo; k6_summary instance-down
echo "upstreams still serving (nginx, last 25 s):"
docker compose logs --since 25s nginx 2>&1 | grep -o "upstream=[0-9.:]*" | sort | uniq -c | sed 's/^/  /'
./redis/set-tier.sh chaos-key FREE >/dev/null; sleep 1
OK=0; for i in $(seq 1 100); do c=$(http --ignore-stdin -h :8080/hello 'X-API-Key:chaos-key' | head -1 | cut -d' ' -f2); [ "$c" = 200 ] && OK=$((OK+1)); done
echo "two survivors, one fresh FREE key, 100 requests: $OK accepted (limit 60/min shared through Redis)"
