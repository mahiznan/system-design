-- Fixed Window Counter. KEYS[1] = state hash; ARGV[1] = limit/min, ARGV[2] = state TTL ms,
-- ARGV[3] = optional "now" ms (tests only; production never passes it and Redis TIME is used).
-- Reply: {allowed, limit, remaining, resetEpochSeconds, retryAfterSeconds}.
local limit = tonumber(ARGV[1])
local ttl = tonumber(ARGV[2])
local now = tonumber(ARGV[3])
if now == nil then
  local t = redis.call('TIME')
  now = t[1] * 1000 + math.floor(t[2] / 1000)
end

local WINDOW = 60000
local currentStart = now - (now % WINDOW)

local state = redis.call('HMGET', KEYS[1], 'start', 'count')
local start = tonumber(state[1]) or 0
local count = tonumber(state[2]) or 0

-- ">" and not "~=": if the clock steps back we must not hand out a fresh quota.
if currentStart > start then
  start = currentStart
  count = 0
end

local allowed = count < limit
if allowed then
  count = count + 1
end

redis.call('HSET', KEYS[1], 'start', start, 'count', count)
redis.call('PEXPIRE', KEYS[1], ttl)

local windowEnd = start + WINDOW
local remaining = limit - count
if remaining < 0 then remaining = 0 end
local retryAfter = 0
if not allowed then
  retryAfter = math.ceil((windowEnd - now) / 1000)
end

return {allowed and 1 or 0, limit, remaining, math.floor(windowEnd / 1000), retryAfter}
