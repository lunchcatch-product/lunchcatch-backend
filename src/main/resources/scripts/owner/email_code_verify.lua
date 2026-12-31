-- 인증코드를 확인한다. 맞으면 남은 밀리초, 틀리면 -1, 쓸 수 있는 코드가 없으면 -2 를 돌려준다.
-- KEYS[1] 이메일의 인증코드, ARGV[1] 코드의 해시, ARGV[2] 틀릴 수 있는 횟수, ARGV[3] 확인한 뒤의 유효 시간(밀리초)
local saved = redis.call('HGET', KEYS[1], 'code')
if not saved then
    return -2
end

if saved ~= ARGV[1] then
    if redis.call('HINCRBY', KEYS[1], 'failures', 1) >= tonumber(ARGV[2]) then
        redis.call('DEL', KEYS[1])
        return -2
    end
    return -1
end

-- 처음 맞았을 때만 늘린다. 반복해서 확인해 계속 늘리지 못하게 한다.
if redis.call('HSETNX', KEYS[1], 'verified', 1) == 1 then
    redis.call('PEXPIRE', KEYS[1], ARGV[3])
end
return math.max(redis.call('PTTL', KEYS[1]), 1)
