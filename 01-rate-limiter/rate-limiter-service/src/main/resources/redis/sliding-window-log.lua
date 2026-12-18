-- Sliding Window Log. KEYS[1] = sorted set of accepted-request timestamps (score = ms);
-- ARGV[1] = limit/min, ARGV[2] = state TTL ms, ARGV[3] = optional "now" ms (tests only; production
-- never passes it and Redis TIME is used).
-- Reply: {allowed, limit, remaining, resetEpochSeconds, retryAfterSeconds}.
local limit = tonumber(ARGV[1])
local ttl = tonumber(ARGV[2])
local now = tonumber(ARGV[3])
if now == nil then
  local t = redis.call('TIME')
  now = t[1] * 1000 + math.floor(t[2] / 1000)
end

local WINDOW = 60000

-- The set must stay ordered, so time may not run backwards: never go behind the newest entry.
local newest = redis.call('ZRANGE', KEYS[1], -1, -1, 'WITHSCORES')
if newest[2] ~= nil then
  now = math.max(now, tonumber(newest[2]))
end

-- A request counts while timestamp > now - WINDOW, so drop everything at or before the cutoff.
redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', string.format('%.0f', now - WINDOW))

local size = redis.call('ZCARD', KEYS[1])
local allowed = size < limit            -- also false when a downgrade left size > limit
if allowed then
  -- Members must be unique. Within one millisecond no entry is ever pruned, so size strictly
  -- grows and "<ms>-<size>" cannot repeat.
  redis.call('ZADD', KEYS[1], now, string.format('%.0f-%d', now, size))
  size = size + 1
end
redis.call('PEXPIRE', KEYS[1], ttl)

local oldest = redis.call('ZRANGE', KEYS[1], 0, 0, 'WITHSCORES')
local expires = tonumber(oldest[2]) + WINDOW     -- when the oldest counted request leaves the window

local remaining = limit - size
if remaining < 0 then remaining = 0 end
local retryAfter = 0
if not allowed then
  retryAfter = math.max(1, math.ceil((expires - now) / 1000))
end

return {allowed and 1 or 0, limit, remaining, math.ceil(expires / 1000), retryAfter}
