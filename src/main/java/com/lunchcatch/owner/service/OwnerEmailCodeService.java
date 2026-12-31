package com.lunchcatch.owner.service;

import com.lunchcatch.auth.opaque.TokenHasher;
import com.lunchcatch.auth.RedisFailureClassifier;
import com.lunchcatch.owner.client.OwnerMailSender;
import com.lunchcatch.owner.exception.OwnerErrorCode;
import com.lunchcatch.owner.exception.OwnerException;
import com.lunchcatch.owner.exception.OwnerLimitExceededException;
import com.lunchcatch.owner.repository.OwnerEmailCodeRepository;
import com.lunchcatch.owner.repository.OwnerRepository;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Locale;
import java.util.function.Supplier;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

/*
 * 가입할 이메일로 인증코드를 보내고 확인한다.
 * Redis 장애 때 통과시키면 인증 없이 가입되므로 횟수 제한과 달리 거절한다.
 */
@Slf4j
@Service
public class OwnerEmailCodeService {

    static final int SEND_LIMIT = 5;
    static final Duration SEND_WINDOW = Duration.ofHours(1);
    // 이메일을 바꿔 가며 요청해 메일 계정의 하루 발송 한도를 다 쓰지 못하게 IP 마다도 센다.
    static final int IP_SEND_LIMIT = 10;
    static final Duration IP_SEND_WINDOW = Duration.ofDays(1);
    static final int MAX_FAILURES = 5;
    static final Duration CODE_TTL = Duration.ofMinutes(5);
    static final Duration VERIFIED_TTL = Duration.ofMinutes(30);

    private static final String HMAC = "HmacSHA256";
    private static final SecureRandom RANDOM = new SecureRandom();

    private final OwnerRepository owners;
    private final OwnerEmailCodeRepository codes;
    private final OwnerMailSender mailSender;
    private final SecretKeySpec hashKey;

    public OwnerEmailCodeService(OwnerRepository owners, OwnerEmailCodeRepository codes, OwnerMailSender mailSender,
                                 @Value("${owner.email-code.secret}") String secret) {
        this.owners = owners;
        this.codes = codes;
        this.mailSender = mailSender;
        // 비어 있으면 여기서 예외가 나 앱이 뜨지 않는다.
        this.hashKey = new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), HMAC);
    }

    // 코드를 새로 보내고 확인할 수 있는 남은 초를 돌려준다. 이전 코드는 무효가 된다.
    public long send(String email, String clientIp) {
        if (owners.existsByEmail(email)) {
            throw new OwnerException(OwnerErrorCode.EMAIL_ALREADY_EXISTS);
        }
        // IP 를 먼저 세어 막힌 IP 가 남의 이메일 횟수를 쓰지 못하게 한다.
        String ipKey = "ip:" + clientIp;
        requireSendAllowed(ipKey, IP_SEND_LIMIT, IP_SEND_WINDOW);
        String emailHash = emailHash(email);
        String code = "%06d".formatted(RANDOM.nextInt(1_000_000));
        try {
            requireSendAllowed("email:" + emailHash, SEND_LIMIT, SEND_WINDOW);
            sendMail(email, code);
        } catch (OwnerException e) {
            // 메일 서버가 접수하지 않은 요청까지 세면 메일 장애 뒤에도 같은 IP 가 하루 동안 막힌다.
            refundSend(ipKey);
            throw e;
        }
        // 보낸 뒤에 저장해 발송이 실패해도 이전에 받은 코드를 계속 쓸 수 있게 한다.
        requireRedis(() -> {
            codes.save(emailHash, codeHash(email, code), CODE_TTL);
            return null;
        });
        return CODE_TTL.toSeconds();
    }

    // 코드를 확인하고 가입을 마칠 수 있는 남은 초를 돌려준다.
    public long verify(String email, String code) {
        long result = requireRedis(() ->
                codes.verify(emailHash(email), codeHash(email, code), MAX_FAILURES, VERIFIED_TTL));
        if (result == OwnerEmailCodeRepository.MISMATCHED) {
            throw new OwnerException(OwnerErrorCode.EMAIL_CODE_MISMATCHED);
        }
        if (result == OwnerEmailCodeRepository.NOT_FOUND) {
            throw new OwnerException(OwnerErrorCode.EMAIL_CODE_EXPIRED);
        }
        return Math.ceilDiv(result, 1000L);
    }

    // 다 쓴 코드를 지운다. 지우지 못해도 곧 만료되므로 하던 일을 실패시키지 않는다.
    public void discard(String email, String code) {
        try {
            codes.delete(emailHash(email), codeHash(email, code));
        } catch (DataAccessException e) {
            log.warn("event=OWNER_EMAIL_CODE_DELETE_FAILED reason={} fallback=EXPIRE",
                    RedisFailureClassifier.causeLabel(e), e);
        }
    }

    private void sendMail(String email, String code) {
        mailSender.send(email, "[런치캐치] 이메일 인증코드", """
                안녕하세요, 런치캐치입니다.

                런치캐치 점주 회원가입을 위해 이메일 주소를 확인하고 있습니다.
                아래 인증코드를 %2$d분 안에 가입 화면에 입력해 주세요.

                인증코드: %1$s

                직접 요청하지 않았다면 이 메일을 무시해 주세요. 코드를 입력하지 않으면 가입되지 않습니다.
                문의: lunchcatch@gmail.com
                """.formatted(code, CODE_TTL.toMinutes()));
    }

    // 돌려주지 못하면 센 채로 둔다. 원래 오류를 그대로 알려야 하므로 예외를 던지지 않는다.
    private void refundSend(String key) {
        try {
            codes.refundSend(key);
        } catch (DataAccessException e) {
            log.warn("event=OWNER_EMAIL_CODE_SEND_REFUND_FAILED reason={} fallback=KEEP_COUNT",
                    RedisFailureClassifier.causeLabel(e), e);
        }
    }

    private void requireSendAllowed(String key, int limit, Duration window) {
        long retryAfterSeconds = requireRedis(() ->
                codes.countSend(key, window) > limit ? codes.sendWindowSeconds(key) : 0L);
        if (retryAfterSeconds > 0) {
            // 거절한 요청이 남으면 앞선 요청이 실패해 횟수를 돌려줘도 계속 막힌다.
            refundSend(key);
            throw new OwnerLimitExceededException(OwnerErrorCode.EMAIL_CODE_SEND_LIMITED, retryAfterSeconds);
        }
    }

    private static <T> T requireRedis(Supplier<T> call) {
        try {
            return call.get();
        } catch (DataAccessException e) {
            log.warn("event=OWNER_EMAIL_CODE_STORE_FAILED reason={} fallback=REJECT",
                    RedisFailureClassifier.causeLabel(e), e);
            throw new OwnerException(OwnerErrorCode.EMAIL_CODE_UNAVAILABLE);
        }
    }

    // 대소문자만 바꿔 발송 횟수를 피하지 못하게 한다.
    private static String normalize(String email) {
        return email.toLowerCase(Locale.ROOT);
    }

    private static String emailHash(String email) {
        return TokenHasher.sha256(normalize(email));
    }

    // 6자리는 그냥 해시하면 모두 계산해 되돌릴 수 있어 서버만 아는 키를 섞는다.
    private String codeHash(String email, String code) {
        try {
            Mac mac = Mac.getInstance(HMAC);
            mac.init(hashKey);
            return HexFormat.of().formatHex(
                    mac.doFinal((normalize(email) + ":" + code).getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("인증코드를 해시하지 못했다", e);
        }
    }
}
