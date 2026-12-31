package com.lunchcatch.owner;

import static com.lunchcatch.owner.repository.OwnerEmailCodeRepository.MISMATCHED;
import static com.lunchcatch.owner.repository.OwnerEmailCodeRepository.NOT_FOUND;
import static org.assertj.core.api.Assertions.assertThat;

import com.lunchcatch.owner.repository.OwnerEmailCodeRepository;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class OwnerEmailCodeRepositoryIntegrationTest extends AbstractOwnerIntegrationTest {
    private static final Duration TTL = Duration.ofMinutes(5);
    private static final Duration VERIFIED_TTL = Duration.ofMinutes(30);

    @Autowired OwnerEmailCodeRepository codes;

    private final String email = UUID.randomUUID().toString();

    @Test
    void 처음_맞았을_때만_유효_시간을_늘린다() throws InterruptedException {
        codes.save(email, "right", TTL);

        long first = verify("right");
        Thread.sleep(20);

        assertThat(first).isBetween(VERIFIED_TTL.toMillis() - 5_000, VERIFIED_TTL.toMillis());
        assertThat(verify("right")).isLessThan(first).isPositive();
    }

    @Test
    void 다섯_번째로_틀리면_맞는_코드도_쓸_수_없다() {
        codes.save(email, "right", TTL);

        for (int i = 0; i < 4; i++) {
            assertThat(verify("wrong")).isEqualTo(MISMATCHED);
        }
        assertThat(verify("wrong")).isEqualTo(NOT_FOUND);
        assertThat(verify("right")).isEqualTo(NOT_FOUND);
    }

    @Test
    void 확인한_뒤에_틀린_횟수도_합친다() {
        codes.save(email, "right", TTL);
        verify("wrong");
        verify("wrong");
        assertThat(verify("right")).isPositive();
        verify("wrong");
        verify("wrong");

        assertThat(verify("wrong")).isEqualTo(NOT_FOUND);
    }

    @Test
    void 동시에_틀려도_다섯_번을_넘기지_못한다() {
        codes.save(email, "right", TTL);
        AtomicInteger mismatched = new AtomicInteger();

        IntStream.range(0, 50).parallel().forEach(i -> {
            if (verify("wrong") == MISMATCHED) {
                mismatched.incrementAndGet();
            }
        });

        assertThat(mismatched).hasValue(4);
        assertThat(verify("right")).isEqualTo(NOT_FOUND);
    }

    @Test
    void 새로_저장하면_이전_코드와_틀린_횟수와_확인_결과가_사라진다() {
        codes.save(email, "old", TTL);
        verify("old");
        verify("wrong");

        codes.save(email, "new", TTL);

        assertThat(verify("old")).isEqualTo(MISMATCHED);
        for (int i = 0; i < 3; i++) {
            assertThat(verify("wrong")).isEqualTo(MISMATCHED);
        }
        assertThat(verify("new")).isGreaterThan(TTL.toMillis());
    }

    @Test
    void 저장한_적이_없거나_만료된_코드는_쓸_수_없다() throws InterruptedException {
        assertThat(verify("right")).isEqualTo(NOT_FOUND);

        codes.save(email, "right", Duration.ofMillis(50));
        Thread.sleep(150);

        assertThat(verify("right")).isEqualTo(NOT_FOUND);
    }

    @Test
    void 지울_때_그사이_새로_저장한_코드는_남긴다() {
        codes.save(email, "new", TTL);

        codes.delete(email, "old");
        assertThat(verify("new")).isPositive();

        codes.delete(email, "new");
        assertThat(verify("new")).isEqualTo(NOT_FOUND);
    }

    @Test
    void 보낸_횟수를_첫_요청부터_잰_창에서_센다() {
        assertThat(codes.countSend(email, Duration.ofHours(1))).isEqualTo(1);
        assertThat(codes.countSend(email, Duration.ofHours(1))).isEqualTo(2);

        assertThat(codes.sendWindowSeconds(email)).isBetween(3_590L, 3_600L);
    }

    private long verify(String codeHash) {
        return codes.verify(email, codeHash, 5, VERIFIED_TTL);
    }
}
