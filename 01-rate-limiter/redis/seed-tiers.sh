#!/bin/sh
# Loads the key -> tier file into the Redis hash rl:tiers (replacing it atomically), then
# announces the change so running instances refresh immediately instead of at the next resync.
#   KEYS_FILE   path to a YAML file of "key: TIER" lines (blank lines and # comments are skipped)
#   REDIS_HOST  default "redis"
set -eu
: "${KEYS_FILE:?KEYS_FILE must point at the key file}"
HOST="${REDIS_HOST:-redis}"

{
  echo "MULTI"
  echo "DEL rl:tiers"
  awk -F': *' '
    /^[[:space:]]*(#|$)/ { next }
    { gsub(/[[:space:]]+$/, "", $2); printf "HSET rl:tiers \"%s\" \"%s\"\n", $1, $2 }
  ' "$KEYS_FILE"
  echo "EXEC"
  echo "PUBLISH rl:tiers:changed seeded"
} | redis-cli -h "$HOST" > /dev/null

echo "Seeded $(redis-cli -h "$HOST" HLEN rl:tiers) API keys from $KEYS_FILE into rl:tiers"
