-- 로그인 시도 한 번을 센다. 허용하면 0 을, 막으면 다시 시도할 수 있을 때까지 남은 밀리초를 돌려준다.
-- KEYS[1] 계정의 카운터, ARGV[1] 허용 횟수, ARGV[2] 창과 잠금의 길이(밀리초)
local limit = tonumber(ARGV[1])
local count = tonumber(redis.call('GET', KEYS[1]) or '0')

if count >= limit then
    return math.max(redis.call('PTTL', KEYS[1]), 1)
end

count = redis.call('INCR', KEYS[1])

-- 첫 시도에서 창을 열고, 마지막 허용 시도에서 잠금 시간을 처음부터 다시 잰다.
if count == 1 or count == limit then
    redis.call('PEXPIRE', KEYS[1], ARGV[2])
end

return 0
