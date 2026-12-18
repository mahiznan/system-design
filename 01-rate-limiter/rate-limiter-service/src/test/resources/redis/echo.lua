-- Test-only script: stores a key with the requested TTL and answers a fixed, well-formed reply.
redis.call('SET', KEYS[1], 'x', 'PX', ARGV[2])
return {1, tonumber(ARGV[1]), tonumber(ARGV[1]) - 1, 1700000000, 0}
