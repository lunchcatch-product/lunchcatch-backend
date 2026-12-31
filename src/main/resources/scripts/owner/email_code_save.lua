-- 새 인증코드로 덮어쓴다. 이전 코드의 틀린 횟수와 확인 여부도 함께 지운다.
-- KEYS[1] 이메일의 인증코드, ARGV[1] 코드의 해시, ARGV[2] 유효 시간(밀리초)
redis.call('DEL', KEYS[1])
redis.call('HSET', KEYS[1], 'code', ARGV[1])
redis.call('PEXPIRE', KEYS[1], ARGV[2])
return 1
