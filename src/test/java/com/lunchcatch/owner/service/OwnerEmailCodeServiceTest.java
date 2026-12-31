package com.lunchcatch.owner.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.lunchcatch.auth.opaque.TokenHasher;
import com.lunchcatch.owner.client.OwnerMailSender;
import com.lunchcatch.owner.exception.OwnerErrorCode;
import com.lunchcatch.owner.exception.OwnerException;
import com.lunchcatch.owner.exception.OwnerLimitExceededException;
import com.lunchcatch.owner.repository.OwnerEmailCodeRepository;
import com.lunchcatch.owner.repository.OwnerRepository;
import java.time.Duration;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.RedisConnectionFailureException;

class OwnerEmailCodeServiceTest {
    private static final String EMAIL = "Owner@example.com";
    private static final String IP = "203.0.113.1";
    private static final String EMAIL_HASH = TokenHasher.sha256("owner@example.com");
    private static final RedisConnectionFailureException DOWN = new RedisConnectionFailureException("down");

    private final OwnerRepository owners = mock(OwnerRepository.class);
    private final OwnerEmailCodeRepository codes = mock(OwnerEmailCodeRepository.class);
    private final OwnerMailSender mailSender = mock(OwnerMailSender.class);
    private final OwnerEmailCodeService service = new OwnerEmailCodeService(owners, codes, mailSender, "secret");

    @Test
    void 메일로_보낸_코드의_해시를_5분_동안_저장한다() {
        assertThat(service.send(EMAIL, IP)).isEqualTo(300);

        ArgumentCaptor<String> saved = ArgumentCaptor.forClass(String.class);
        verify(codes).save(eq(EMAIL_HASH), saved.capture(), eq(Duration.ofMinutes(5)));
        String code = sentCode();
        assertThat(saved.getValue()).hasSize(64).isNotEqualTo(TokenHasher.sha256(code));

        // 저장한 해시가 확인할 때의 해시와 같다. 이메일의 대소문자는 구분하지 않는다.
        when(codes.verify(EMAIL_HASH, saved.getValue(), 5, Duration.ofMinutes(30))).thenReturn(1_799_001L);
        assertThat(service.verify("owner@EXAMPLE.com", code)).isEqualTo(1800);
    }

    @Test
    void 이미_가입한_이메일이면_횟수를_세지도_보내지도_않는다() {
        when(owners.existsByEmail(EMAIL)).thenReturn(true);

        assertCode("OWNER-001", () -> service.send(EMAIL, IP));

        verifyNoInteractions(codes, mailSender);
    }

    @Test
    void 이메일마다_1시간에_다섯_번까지_보내고_넘으면_남은_초와_함께_거절한다() {
        when(codes.countSend("email:" + EMAIL_HASH, Duration.ofHours(1))).thenReturn(5L, 6L);
        when(codes.sendWindowSeconds("email:" + EMAIL_HASH)).thenReturn(1234L);

        assertThatCode(() -> service.send(EMAIL, IP)).doesNotThrowAnyException();
        assertLimited(1234L);
    }

    @Test
    void IP마다_하루에_열_번까지_보내고_넘으면_이메일의_횟수를_쓰지_않고_거절한다() {
        when(codes.countSend("ip:" + IP, Duration.ofDays(1))).thenReturn(10L, 11L);
        when(codes.sendWindowSeconds("ip:" + IP)).thenReturn(80_000L);

        assertThatCode(() -> service.send(EMAIL, IP)).doesNotThrowAnyException();
        assertLimited(80_000L);

        verify(codes).refundSend("ip:" + IP);
        verify(codes, times(1)).countSend("email:" + EMAIL_HASH, Duration.ofHours(1));
        verify(mailSender, times(1)).send(anyString(), anyString(), anyString());
    }

    @Test
    void 메일을_보내지_못하면_이전에_저장한_코드를_건드리지_않는다() {
        doThrow(new OwnerException(OwnerErrorCode.EMAIL_CODE_UNAVAILABLE))
                .when(mailSender).send(anyString(), anyString(), anyString());

        assertCode("OWNER-008", () -> service.send(EMAIL, IP));

        verify(codes, never()).save(anyString(), anyString(), any());
        verify(codes, never()).delete(anyString(), anyString());
        verify(codes).refundSend("ip:" + IP);
    }

    @Test
    void 이메일_제한에_걸리면_IP의_횟수를_돌려준다() {
        when(codes.countSend("email:" + EMAIL_HASH, Duration.ofHours(1))).thenReturn(6L);
        when(codes.sendWindowSeconds("email:" + EMAIL_HASH)).thenReturn(1234L);

        assertLimited(1234L);

        verify(codes).refundSend("ip:" + IP);
    }

    @Test
    void 횟수를_돌려주지_못해도_원래_오류를_알린다() {
        doThrow(new OwnerException(OwnerErrorCode.EMAIL_CODE_UNAVAILABLE))
                .when(mailSender).send(anyString(), anyString(), anyString());
        doThrow(DOWN).when(codes).refundSend(anyString());

        assertCode("OWNER-008", () -> service.send(EMAIL, IP));
    }

    @Test
    void 코드를_지우지_못해도_실패시키지_않는다() {
        doThrow(DOWN).when(codes).delete(anyString(), anyString());

        assertThatCode(() -> service.discard(EMAIL, "012345")).doesNotThrowAnyException();
    }

    @Test
    void Redis_장애로_횟수를_세지_못하면_메일을_보내지_않는다() {
        when(codes.countSend(anyString(), any())).thenThrow(DOWN);

        assertCode("OWNER-008", () -> service.send(EMAIL, IP));

        verifyNoInteractions(mailSender);
    }

    @Test
    void 메일을_보낸_뒤_코드를_저장하지_못하면_실패로_알린다() {
        doThrow(DOWN).when(codes).save(anyString(), anyString(), any());

        assertCode("OWNER-008", () -> service.send(EMAIL, IP));

        // 메일은 나갔으므로 횟수를 돌려주지 않는다.
        verify(codes, never()).refundSend(anyString());
    }

    @Test
    void 틀린_코드와_쓸_수_없는_코드와_Redis_장애를_구분한다() {
        when(codes.verify(anyString(), anyString(), anyInt(), any()))
                .thenReturn(OwnerEmailCodeRepository.MISMATCHED, OwnerEmailCodeRepository.NOT_FOUND)
                .thenThrow(DOWN);

        assertCode("OWNER-005", () -> service.verify(EMAIL, "000000"));
        assertCode("OWNER-006", () -> service.verify(EMAIL, "000000"));
        assertCode("OWNER-008", () -> service.verify(EMAIL, "000000"));
    }

    @Test
    void 해시에_섞을_키가_비어_있으면_만들지_못한다() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new OwnerEmailCodeService(owners, codes, mailSender, ""));
    }

    private void assertLimited(long retryAfterSeconds) {
        assertThatThrownBy(() -> service.send(EMAIL, IP)).isInstanceOfSatisfying(OwnerLimitExceededException.class, e -> {
            assertThat(e.getErrorCode()).isEqualTo(OwnerErrorCode.EMAIL_CODE_SEND_LIMITED);
            assertThat(e.getRetryAfterSeconds()).isEqualTo(retryAfterSeconds);
        });
    }

    private String sentCode() {
        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(mailSender).send(eq(EMAIL), anyString(), text.capture());
        Matcher matcher = Pattern.compile("\\b\\d{6}\\b").matcher(text.getValue());
        assertThat(matcher.find()).isTrue();
        return matcher.group();
    }

    private static void assertCode(String code, ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(OwnerException.class,
                e -> assertThat(e.getErrorCode().getCode()).isEqualTo(code));
    }
}
