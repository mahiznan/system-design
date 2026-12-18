#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"

docker compose up -d

echo ""
echo "Rate limiter (hit this):  http://localhost:8080   (nginx -> gateway instance(s))"
echo "Echo backend (internal):  http://localhost:8081"
echo "Prometheus:                http://localhost:9090"
echo "Grafana:                   http://localhost:3000 (admin/admin)"
echo ""
echo "Try it:"
echo "  http -p hb :8080/hello 'X-API-Key:key-free-1'"
echo ""
echo "Edit rate-limiter-service/config/api-keys.yaml and save to see the"
echo "key->tier mapping hot-reload without a restart (FR7 phase 1)."
echo ""
echo "Phase 2 (shared counters across instances; needs a Redis algorithm built):"
echo "  RATELIMITER_STORE=redis REPLICAS=3 docker compose up -d"
echo "  docker compose run --rm redis-seed        # load the key->tier mapping into Redis"
echo "  ./redis/set-tier.sh key-free-1 PREMIUM    # change a tier on every instance at once"
