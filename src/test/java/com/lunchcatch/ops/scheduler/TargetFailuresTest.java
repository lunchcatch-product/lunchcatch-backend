package com.lunchcatch.ops.scheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.transaction.CannotCreateTransactionException;

class TargetFailuresTest {

    private final TargetFailures failures = new TargetFailures();

    @Test
    @DisplayName("실패한 대상을 겹치지 않게 모은다")
    void 실패한_대상을_모은다() {
        assertThat(failures.isEmpty()).isTrue();

        failures.add(7L, new IllegalStateException("해제 실패"));
        failures.add(7L, new IllegalStateException("해제 실패"));
        failures.add(9L, new IllegalStateException("예약 실패"));

        assertThat(failures.isEmpty()).isFalse();
        assertThat(failures.contains(7L)).isTrue();
        assertThat(failures.contains(8L)).isFalse();
        assertThat(failures.targetIds()).containsExactly(7L, 9L);
    }

    @Test
    @DisplayName("일시적 오류가 하나라도 있으면 그것을 원인으로 남긴다")
    void 일시적_오류를_원인으로_남긴다() {
        RuntimeException broken = new IllegalStateException("데이터가 어긋났다");
        RuntimeException lockWait = new CannotAcquireLockException("lock wait");

        failures.add(1L, broken);
        assertThat(failures.cause()).isSameAs(broken);
        failures.add(2L, lockWait);
        failures.add(3L, new IllegalStateException("데이터가 어긋났다"));

        assertThat(failures.cause()).isSameAs(lockWait);
    }

    @Test
    @DisplayName("DB 나 Valkey 에 닿지 못한 실패는 모으지 않고 그대로 던진다")
    void 닿지_못하면_던진다() {
        RuntimeException noTransaction = new CannotCreateTransactionException("연결하지 못했다");
        RuntimeException disconnected = new DataAccessResourceFailureException("연결이 끊겼다");
        RuntimeException noResponse = new QueryTimeoutException("응답이 없다");

        assertThatThrownBy(() -> failures.add(1L, noTransaction)).isSameAs(noTransaction);
        assertThatThrownBy(() -> failures.add(2L, disconnected)).isSameAs(disconnected);
        assertThatThrownBy(() -> failures.add(3L, noResponse)).isSameAs(noResponse);
        assertThat(failures.isEmpty()).isTrue();
    }
}
