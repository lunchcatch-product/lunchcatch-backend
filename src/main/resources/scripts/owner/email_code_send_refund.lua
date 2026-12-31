-- 센 횟수를 하나 돌려준다. 그사이 창이 끝났으면 만료되지 않는 키를 새로 만들지 않게 그대로 둔다.
-- KEYS[1] 보낸 횟수
if redis.call('EXISTS', KEYS[1]) == 1 then
    return redis.call('DECR', KEYS[1])
end
return 0
