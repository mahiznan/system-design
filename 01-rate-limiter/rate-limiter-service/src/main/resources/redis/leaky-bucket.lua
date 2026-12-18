-- Leaky Bucket (meter). KEYS[1] = state hash; ARGV[1] = limit/min, ARGV[2] = state TTL ms,
-- ARGV[3] = optional "now" ms (tests only; production never passes it and Redis TIME is used).
-- Reply: {allowed, limit, remaining, resetEpochSeconds, retryAfterSeconds}.
-- Units: 1 request = 60000 units; a millisecond leaks `limit` units; capacity = limit * 60000.
local limit = tonumber(ARGV[1])
local ttl = tonumber(ARGV[2])
local now = tonumber(ARGV[3])
if now == nil then
  local t = redis.call('TIME')
  now = t[1] * 1000 + math.floor(t[2] / 1000)
end

local UNIT = 60000
local capacity = limit * UNIT

local state = redis.call('HMGET', KEYS[1], 'level', 'last')
local level = tonumber(state[1])
local last = tonumber(state[2])
if level == nil or last == nil then   -- a key we have never seen starts with an empty bucket
  level = 0
  last = now
end

-- Only move time forward, so a clock stepping back cannot leak extra water.
local elapsed = math.max(0, now - last)
last = math.max(last, now)
level = math.max(0, level - elapsed * limit)

local allowed = level + UNIT <= capacity
if allowed then
  level = level + UNIT
end

redis.call('HSET', KEYS[1], 'level', level, 'last', last)
redis.call('PEXPIRE', KEYS[1], ttl)

local untilEmpty = math.ceil(level / limit)
local retryAfter = 0
if not allowed then
  local untilRoom = math.ceil((level + UNIT - capacity) / limit)
  retryAfter = math.max(1, math.ceil(untilRoom / 1000))
end

return {allowed and 1 or 0, limit, math.floor(math.max(0, capacity - level) / UNIT), math.ceil((now + untilEmpty) / 1000), retryAfter}
