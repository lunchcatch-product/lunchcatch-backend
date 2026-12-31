-- 저장된 코드가 이 코드일 때만 지운다. 그사이 새로 받은 코드는 남긴다.
-- KEYS[1] 이메일의 인증코드, ARGV[1] 코드의 해시
if redis.call('HGET', KEYS[1], 'code') == ARGV[1] then
    return redis.call('DEL', KEYS[1])
end
return 0
