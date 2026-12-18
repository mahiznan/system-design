-- Sliding Window Counter. KEYS[1] = state hash; ARGV[1] = limit/min, ARGV[2] = state TTL ms,
-- ARGV[3] = optional "now" ms (tests only; production never passes it and Redis TIME is used).
-- Reply: {allowed, limit, remaining, resetEpochSeconds, retryAfterSeconds}.
-- "usage" counts requests * W so a fraction of a request is an exact integer (all values < 2^53).
local limit = tonumber(ARGV[1])
local ttl = tonumber(ARGV[2])
local now = tonumber(ARGV[3])
if now == nil then
  local t = redis.call('TIME')
  now = t[1] * 1000 + math.floor(t[2] / 1000)
end

local W = 60000

local state = redis.call('HMGET', KEYS[1], 'start', 'current', 'previous', 'last')
local start = tonumber(state[1]) or -1e18      -- "no window yet": never exactly one window old
local current = tonumber(state[2]) or 0
local previous = tonumber(state[3]) or 0
local last = tonumber(state[4]) or 0

now = math.max(now, last)                      -- time never runs backwards
last = now

local currentStart = now - (now % W)
if currentStart > start then
  -- Only the immediately preceding window can still overlap the trailing minute.
  if currentStart - start == W then
    previous = current
  else
    previous = 0
  end
  current = 0
  start = currentStart
end

local elapsed = now - start                    -- 0 .. W-1
local usage = previous * (W - elapsed) + current * W
local capacity = limit * W

local allowed = usage + W <= capacity          -- would the estimate with this request still fit?
local waitMillis = 0
if allowed then
  current = current + 1
  usage = usage + W
else
  -- How long, if no more requests arrive, until estimate + 1 <= limit.
  local room = (limit - current - 1) * W
  if room >= 0 then
    -- Blocked only by the previous window, whose weight shrinks as time passes.
    local maxWeight = math.floor(room / previous)
    waitMillis = (W - maxWeight) - elapsed
  else
    -- The current window alone is at or over the limit: wait for it to end, then for the decay.
    local maxWeight = math.floor((limit - 1) * W / current)
    waitMillis = (W - elapsed) + math.max(0, W - maxWeight)
  end
end

redis.call('HSET', KEYS[1], 'start', start, 'current', current, 'previous', previous, 'last', last)
redis.call('PEXPIRE', KEYS[1], ttl)

local resetAt = start + W
if current > 0 then resetAt = start + 2 * W end
local retryAfter = 0
if not allowed then
  retryAfter = math.max(1, math.ceil(waitMillis / 1000))
end

return {allowed and 1 or 0, limit, math.floor(math.max(0, capacity - usage) / W), math.ceil(resetAt / 1000), retryAfter}
