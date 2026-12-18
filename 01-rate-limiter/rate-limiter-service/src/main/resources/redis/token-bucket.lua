-- Token Bucket. KEYS[1] = state hash; ARGV[1] = limit/min, ARGV[2] = state TTL ms,
-- ARGV[3] = optional "now" ms (tests only; production never passes it and Redis TIME is used).
-- Reply: {allowed, limit, remaining, resetEpochSeconds, retryAfterSeconds}.
-- Units: 1 token = 60000 units; a millisecond refills `limit` units; capacity = limit * 60000.
-- Every value is an integer below 2^53, so Lua's doubles are exact.
local limit = tonumber(ARGV[1])
local ttl = tonumber(ARGV[2])
local now = tonumber(ARGV[3])
if now == nil then
  local t = redis.call('TIME')
  now = t[1] * 1000 + math.floor(t[2] / 1000)
end

local UNIT = 60000
local capacity = limit * UNIT

local state = redis.call('HMGET', KEYS[1], 'units', 'last')
local units = tonumber(state[1])
local last = tonumber(state[2])
if units == nil or last == nil then   -- a key we have never seen starts with a full bucket
  units = capacity
  last = now
end

-- Only move time forward: a clock stepping back must not mint tokens for time already paid out.
local elapsed = math.max(0, now - last)
last = math.max(last, now)

-- min() caps an idle bucket at capacity and trims one whose tier was downgraded.
units = math.min(capacity, units + elapsed * limit)

local allowed = units >= UNIT
if allowed then
  units = units - UNIT
end

redis.call('HSET', KEYS[1], 'units', units, 'last', last)
redis.call('PEXPIRE', KEYS[1], ttl)

local untilFull = math.ceil((capacity - units) / limit)
local retryAfter = 0
if not allowed then
  retryAfter = math.max(1, math.ceil(math.ceil((UNIT - units) / limit) / 1000))
end

return {allowed and 1 or 0, limit, math.floor(units / UNIT), math.ceil((now + untilFull) / 1000), retryAfter}
