-- 세션별 순번을 올려 지연 RT 게시를 막고 그 세션의 RT를 지운다. AT는 DB의 세션 폐기가 막는다.
local version = redis.call('GET', KEYS[2])
if not version or version <= ARGV[1] then
    local active = redis.call('GET', KEYS[1])
    if active then redis.call('DEL', ARGV[3] .. active) end
    redis.call('DEL', KEYS[1])
    redis.call('SET', KEYS[2], ARGV[1], 'PX', ARGV[4])
end
redis.call('DEL', ARGV[3] .. ARGV[2])
return 1
