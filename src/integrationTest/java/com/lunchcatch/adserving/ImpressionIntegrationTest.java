package com.lunchcatch.adserving;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.lunchcatch.adserving.config.ImpressionWriteBufferProperties;
import com.lunchcatch.adserving.engine.SlotLabels;
import com.lunchcatch.adserving.feed.repository.ImpressionCountRepository;
import com.lunchcatch.adserving.feed.repository.ServeRecord;
import com.lunchcatch.adserving.feed.repository.ServeRecordRepository;
import com.lunchcatch.adserving.impression.entity.ImpressionLog;
import com.lunchcatch.adserving.impression.repository.ImpressionLogRepository;
import com.lunchcatch.adserving.impression.service.ImpressionDispatchService;
import com.lunchcatch.adserving.impression.service.ImpressionWriteBuffer;
import com.lunchcatch.adserving.impression.service.QueuedImpression;
import com.lunchcatch.auth.CustomUserDetails;
import com.lunchcatch.auth.Role;
import com.lunchcatch.billing.contract.DeductionOutcome;
import com.lunchcatch.billing.contract.DeductionRequest;
import com.lunchcatch.billing.contract.DeductionStatus;
import com.lunchcatch.global.config.BacklogMetrics;
import com.lunchcatch.global.config.ClockConfig;
import com.lunchcatch.member.contract.AgeGroup;
import com.lunchcatch.member.contract.Gender;
import com.lunchcatch.member.contract.MemberInfo;
import com.lunchcatch.member.contract.MemberStatus;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.MediaType;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/*
 * POST /v1/impressions 를 HTTP 입구부터 MySQL 의 impression_log 와 Valkey 의 카운터까지 본다.
 * 돈이 걸린 경로라 통합 테스트로 둔다. 노출 요청은 정산을 부르지 않고, 릴레이가 커밋된 유효 노출을 트랜잭션 밖에서 넘기는지 본다(#1010).
 * 노출은 응답 뒤에 큐에서 묶어 저장한다(#1038). 저장을 보는 테스트는 큐를 비운 뒤 본다.
 * 작업자 스레드는 멈춰 둔다. 작업자가 실패한 묶음을 쥐고 다시 쓰면 비우기와 경합한다. 다시 쓰기는 ImpressionWriteBufferTest 가 본다.
 * 정산의 판정 자체는 정산의 테스트가 본다. 여기서는 contract 를 목으로 두고 무엇을 어떻게 넘겼는지만 본다.
 */
@DisplayName("노출 수집 통합")
class ImpressionIntegrationTest extends AbstractAdservingIntegrationTest {

    private static final long MEMBER_ID = 3001L;
    private static final LocalDate TODAY = LocalDate.of(2026, 10, 1);
    private static final Instant SERVED_AT = LocalDateTime.of(2026, 10, 1, 10, 15, 30).atZone(ClockConfig.ZONE).toInstant();
    private static final Instant NOW = SERVED_AT.plusSeconds(2);
    private static final String COUNTER_KEY = "adserving:validImpressions:" + TODAY;

    @Autowired ServeRecordRepository serveRecordRepository;
    @Autowired ImpressionDispatchService dispatch;
    @Autowired ImpressionWriteBuffer writeBuffer;
    @Autowired MeterRegistry meterRegistry;
    @Autowired ImpressionLogRepository impressions;
    @Autowired ImpressionCountRepository counts;
    @Autowired TransactionTemplate transactions;
    @Autowired ImpressionWriteBufferProperties properties;

    private final UUID serveId = UUID.randomUUID();
    private final AtomicBoolean dispatchedInTransaction = new AtomicBoolean(true);

    @BeforeEach
    void setUp() {
        writeBuffer.stop();
        doReturn(NOW).when(clock).instant();
        doReturn(ClockConfig.ZONE).when(clock).getZone();
        doAnswer(invocation -> {
            dispatchedInTransaction.set(TransactionSynchronizationManager.isActualTransactionActive());
            List<DeductionRequest> requests = invocation.getArgument(0);
            return requests.stream().map(request -> DeductionOutcome.judged(request.serveId(), DeductionStatus.BILLED)).toList();
        }).when(pointDeductor).deductAll(anyList());
        serveRecordRepository.saveAll(List.of(new ServeRecord(serveId, MEMBER_ID, 101L, 55L, SlotLabels.ALLOCATION, 1, SERVED_AT)));
    }

    @AfterEach
    void tearDown() {
        writeBuffer.flush();
        jdbcTemplate.update("DELETE FROM impression_log");
        jdbcTemplate.update("DELETE FROM ad_candidate");
        jdbcTemplate.update("DELETE FROM serve_log");
        jdbcTemplate.update("DELETE FROM feed_visit_daily");
        redisTemplate.delete(List.of(COUNTER_KEY, "adserving:serve:" + serveId, "adserving:feedRequests:" + MEMBER_ID,
                "adserving:servedDaily:" + TODAY + ":" + MEMBER_ID, "adserving:servedSession:" + MEMBER_ID));
        writeBuffer.start();
    }

    private String body(UUID id, long campaignId) {
        return """
                {"serveId": "%s", "campaignId": %d, "displayedAt": "2026-10-01T10:15:31.880+09:00",
                 "latitude": 37.4979, "longitude": 127.0276, "viewedMs": 2140}
                """.formatted(id, campaignId);
    }

    private org.springframework.test.web.servlet.ResultActions send(String json, Role role) throws Exception {
        return mockMvc.perform(post("/v1/impressions").contentType(MediaType.APPLICATION_JSON).content(json)
                .with(user(new CustomUserDetails(MEMBER_ID, role))));
    }

    /*
     * 다시 보낸 요청은 저장된 노출을 확인하지 않고 묶음 저장이 created_at 으로 처음 저장을 가린다(#1044).
     * 실제로는 두 요청의 받은 시각이 다르다. 테스트는 시계를 멈춰 두므로 다시 보내기 전에 1ms 옮긴다.
     */
    private void resendLater() {
        doReturn(NOW.plusMillis(1)).when(clock).instant();
    }

    private long rows() {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM impression_log", Long.class);
    }

    private Object counter() {
        return redisTemplate.opsForHash().get(COUNTER_KEY, "101");
    }

    private Map<String, Object> dispatchState() {
        return jdbcTemplate.queryForMap("SELECT dispatched_at, dispatch_attempts FROM impression_log");
    }

    @Test
    void 유효_노출은_202_로_받고_정산을_부르지_않으며_묶음_커밋_뒤_카운터를_올린다() throws Exception {
        send(body(serveId, 101L), Role.MEMBER)
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.code").value("SUCCESS"))
                .andExpect(jsonPath("$.data.validity").value("VALID"))
                .andExpect(jsonPath("$.data.invalidReason").isEmpty());
        writeBuffer.flush();

        assertThat(jdbcTemplate.queryForMap("""
                SELECT BIN_TO_UUID(serve_id) AS serve_id, member_id, business_date, campaign_id, store_id, slot_type,
                       slot_position, validity, invalid_reason, sold_out, lat_rounded, lng_rounded, viewed_ms
                FROM impression_log
                """)).containsEntry("serve_id", serveId.toString()).containsEntry("member_id", MEMBER_ID)
                .containsEntry("campaign_id", 101L).containsEntry("store_id", 55L)
                .containsEntry("slot_type", "ALLOCATION").containsEntry("validity", "VALID")
                .containsEntry("invalid_reason", null).containsEntry("lat_rounded", new BigDecimal("37.498"))
                .containsEntry("viewed_ms", 2140);
        verifyNoInteractions(pointDeductor);
        assertThat(dispatchState()).containsEntry("dispatched_at", null).containsEntry("dispatch_attempts", 0);
        assertThat(counter()).isEqualTo("1");
    }

    @Test
    void 릴레이가_커밋된_유효_노출을_트랜잭션_밖에서_정산에_넘기고_넘긴_시각을_적는다() throws Exception {
        send(body(serveId, 101L), Role.MEMBER).andExpect(status().isAccepted());
        writeBuffer.flush();

        dispatch.dispatchPending();
        dispatch.dispatchPending();

        verify(pointDeductor, times(1)).deductAll(List.of(new DeductionRequest(serveId, 101L, TODAY)));
        assertThat(dispatchedInTransaction).isFalse();
        assertThat(dispatchState().get("dispatched_at")).isNotNull();
    }

    @Test
    void 정산이_실패로_돌려준_노출은_넘긴_것으로_적지_않고_시도_횟수만_올린다() throws Exception {
        doAnswer(invocation -> {
            List<DeductionRequest> requests = invocation.getArgument(0);
            return requests.stream().map(request -> DeductionOutcome.failed(request.serveId())).toList();
        }).when(pointDeductor).deductAll(anyList());
        send(body(serveId, 101L), Role.MEMBER).andExpect(status().isAccepted());
        writeBuffer.flush();

        dispatch.dispatchPending();

        assertThat(dispatchState()).containsEntry("dispatched_at", null).containsEntry("dispatch_attempts", 1);
        // 첫 실패는 random(0, 1초) 뒤로 미룬다(Full Jitter)
        LocalDateTime now = LocalDateTime.ofInstant(NOW, ClockConfig.ZONE);
        LocalDateTime next = jdbcTemplate.queryForObject("SELECT next_dispatch_at FROM impression_log", LocalDateTime.class);
        assertThat(next).isBetween(now, now.plusSeconds(1));
    }

    // 상한(10)에 닿으면 포기한 시각을 적는다. 상한을 올려도 포기한 노출이 다시 넘겨지지 않게 시도 횟수가 아니라 이 칸으로 가른다(#1205)
    @Test
    void 상한만큼_실패한_노출은_포기한_시각을_적고_다시_넘기지_않는다() throws Exception {
        doAnswer(invocation -> {
            List<DeductionRequest> requests = invocation.getArgument(0);
            return requests.stream().map(request -> DeductionOutcome.failed(request.serveId())).toList();
        }).when(pointDeductor).deductAll(anyList());
        send(body(serveId, 101L), Role.MEMBER).andExpect(status().isAccepted());
        writeBuffer.flush();
        jdbcTemplate.update("UPDATE impression_log SET dispatch_attempts = 9");

        dispatch.dispatchPending();
        jdbcTemplate.update("UPDATE impression_log SET next_dispatch_at = NULL");
        clearInvocations(pointDeductor);
        dispatch.dispatchPending();

        assertThat(jdbcTemplate.queryForMap("SELECT dispatch_attempts, dispatch_abandoned_at FROM impression_log"))
                .containsEntry("dispatch_attempts", 10)
                .containsEntry("dispatch_abandoned_at", LocalDateTime.ofInstant(NOW, ClockConfig.ZONE));
        verifyNoInteractions(pointDeductor);
        assertThat(relayGauge("outbox.relay.abandoned")).isEqualTo(1);
        assertThat(relayGauge("outbox.relay.backlog")).isZero();
    }

    /*
     * 정산이 예외를 던져 아무것도 넘기지 못한 회차에서 미발행을 넷으로 가르는지 본다.
     * 바로 넘길 노출(2초 전), 다시 넘길 시각을 기다리는 노출(10초 전), 포기한 노출, 읽는 범위보다 오래된 노출이다.
     * 대기 시간은 바로 넘길 노출만 봐 2초다. 기다리는 노출이 들어가면 10초가 된다.
     */
    @Test
    void 밀린_양은_지금_넘길_수_있는_노출로_재고_포기와_범위_밖을_따로_센다() throws Exception {
        doThrow(new QueryTimeoutException("정산이 늦다")).when(pointDeductor).deductAll(anyList());
        send(body(serveId, 101L), Role.MEMBER).andExpect(status().isAccepted());
        writeBuffer.flush();
        LocalDateTime now = LocalDateTime.ofInstant(NOW, ClockConfig.ZONE);
        jdbcTemplate.update("UPDATE impression_log SET created_at = ?", now.minusSeconds(2));
        copyRow(1, "next_dispatch_at = ?, created_at = ?", now.plusHours(1), now.minusSeconds(10));
        copyRow(2, "dispatch_abandoned_at = ?", now);
        copyRow(3, "created_at = ?", TODAY.minusDays(2).atTime(12, 0));

        dispatch.dispatchPending();

        assertThat(relayGauge("outbox.relay.backlog")).isEqualTo(2);
        assertThat(relayGauge("outbox.relay.oldest.age")).isEqualTo(2);
        assertThat(relayGauge("outbox.relay.abandoned")).isEqualTo(1);
        assertThat(meterRegistry.get("adserving_impression_dispatch_expired").gauge().value()).isEqualTo(1);
    }

    // 회원 번호만 바꿔 행을 복사하고 그 행의 칸을 고친다. PK 가 (serve_id, member_id) 다
    private void copyRow(long memberOffset, String set, Object... values) {
        jdbcTemplate.update("""
                INSERT INTO impression_log (serve_id, member_id, business_date, campaign_id, store_id, slot_type, slot_position,
                       displayed_at, lat_rounded, lng_rounded, validity, invalid_reason, sold_out, viewed_ms, created_at,
                       updated_at, dispatched_at, dispatch_attempts, next_dispatch_at, dispatch_abandoned_at)
                SELECT serve_id, member_id + ?, business_date, campaign_id, store_id, slot_type, slot_position,
                       displayed_at, lat_rounded, lng_rounded, validity, invalid_reason, sold_out, viewed_ms, created_at,
                       updated_at, dispatched_at, dispatch_attempts, next_dispatch_at, dispatch_abandoned_at
                  FROM impression_log WHERE member_id = ?
                """, memberOffset, MEMBER_ID);
        Object[] args = Arrays.copyOf(values, values.length + 1);
        args[values.length] = MEMBER_ID + memberOffset;
        jdbcTemplate.update("UPDATE impression_log SET " + set + " WHERE member_id = ?", args);
    }

    private double relayGauge(String name) {
        return meterRegistry.get(name).tag("relay", "adserving.impression").gauge().value();
    }

    /*
     * 청크가 점유 시간을 넘으면 두 배치 서버가 같은 노출을 함께 발행할 수 있다(#1213).
     * 정산을 부르는 동안 다른 서버가 먼저 발행 표시를 한 것을 흉내 낸다. 이 서버는 그 시각을 덮어쓰지 않고 발행 수에도 세지 않는다.
     */
    @Test
    void 다른_서버가_먼저_발행한_노출은_발행_시각을_덮어쓰지_않고_발행_수에_세지_않는다() throws Exception {
        LocalDateTime otherServerAt = LocalDateTime.ofInstant(NOW, ClockConfig.ZONE).minusSeconds(1);
        doAnswer(invocation -> {
            jdbcTemplate.update("UPDATE impression_log SET dispatched_at = ?", otherServerAt);
            List<DeductionRequest> requests = invocation.getArgument(0);
            return requests.stream().map(request -> DeductionOutcome.judged(request.serveId(), DeductionStatus.BILLED)).toList();
        }).when(pointDeductor).deductAll(anyList());
        send(body(serveId, 101L), Role.MEMBER).andExpect(status().isAccepted());
        writeBuffer.flush();
        double before = meterRegistry.counter("adserving_impression_dispatched_total").count();
        double billedBefore = billing("BILLED");

        dispatch.dispatchPending();

        assertThat(dispatchState()).containsEntry("dispatched_at", otherServerAt);
        assertThat(meterRegistry.counter("adserving_impression_dispatched_total").count()).isEqualTo(before);
        assertThat(billing("BILLED")).isEqualTo(billedBefore);
    }

    private double billing(String status) {
        return meterRegistry.get("adserving_impression_billing_total").tag("status", status).counter().count();
    }

    // 정산의 판정을 받은 자리에서 판정별로 센다. 같은 노출을 다시 넘겨도 이미 발행 표시한 노출이라 다시 세지 않는다(#1273)
    @Test
    void 릴레이가_정산의_판정을_판정별_과금_지표로_한_번만_센다() throws Exception {
        doAnswer(invocation -> {
            List<DeductionRequest> requests = invocation.getArgument(0);
            return requests.stream().map(request -> DeductionOutcome.judged(request.serveId(), DeductionStatus.NOT_BILLED_BUDGET)).toList();
        }).when(pointDeductor).deductAll(anyList());
        send(body(serveId, 101L), Role.MEMBER).andExpect(status().isAccepted());
        writeBuffer.flush();
        double before = billing("NOT_BILLED_BUDGET");

        dispatch.dispatchPending();
        dispatch.dispatchPending();

        assertThat(billing("NOT_BILLED_BUDGET")).isEqualTo(before + 1);
    }

    // 쿠폰 소진 뒤 도착한 유효 노출은 정산에 넘기지 않아 판정을 받지 않는다. 저장한 자리에서 그 판정으로 센다(#1273)
    @Test
    void 쿠폰_소진_뒤_노출은_정산에_넘기지_않고_NOT_BILLED_SOLD_OUT_으로_한_번만_센다() throws Exception {
        jdbcTemplate.update("""
                INSERT INTO ad_candidate (business_date, campaign_id, store_id, store_name, category_code,
                    latitude, longitude, target_radius, target_gender, target_age_groups,
                    discount_target_type, discount_type, discount_value, usable_start_time, usable_end_time,
                    issue_quantity, campaign_created_at, campaign_state, sold_out_at, created_at, updated_at)
                VALUES (?, 101, 55, '점심식당', 'KOREAN', 37.4979, 127.0276, 1000, 'ALL', 'AGE_20S,AGE_30S',
                    'ALL', 'PERCENT', 20, '12:00', '14:00', 30, NOW(6), 'SERVABLE', NOW(6), NOW(6), NOW(6))
                """, TODAY);
        double before = billing("NOT_BILLED_SOLD_OUT");

        send(body(serveId, 101L), Role.MEMBER).andExpect(status().isAccepted());
        writeBuffer.flush();
        resendLater();
        send(body(serveId, 101L), Role.MEMBER).andExpect(status().isAccepted());
        writeBuffer.flush();
        dispatch.dispatchPending();

        assertThat(billing("NOT_BILLED_SOLD_OUT")).isEqualTo(before + 1);
        verifyNoInteractions(pointDeductor);
    }

    // 정산이 실패로 돌려줘도 이미 다른 서버가 발행한 노출에는 실패를 적지 않는다. 적으면 발행한 노출의 시도 횟수가 오른다
    @Test
    void 다른_서버가_먼저_발행한_노출에는_실패를_적지_않는다() throws Exception {
        LocalDateTime otherServerAt = LocalDateTime.ofInstant(NOW, ClockConfig.ZONE).minusSeconds(1);
        doAnswer(invocation -> {
            jdbcTemplate.update("UPDATE impression_log SET dispatched_at = ?", otherServerAt);
            List<DeductionRequest> requests = invocation.getArgument(0);
            return requests.stream().map(request -> DeductionOutcome.failed(request.serveId())).toList();
        }).when(pointDeductor).deductAll(anyList());
        send(body(serveId, 101L), Role.MEMBER).andExpect(status().isAccepted());
        writeBuffer.flush();

        dispatch.dispatchPending();

        assertThat(dispatchState()).containsEntry("dispatched_at", otherServerAt).containsEntry("dispatch_attempts", 0);
        assertThat(jdbcTemplate.queryForObject("SELECT next_dispatch_at FROM impression_log", LocalDateTime.class)).isNull();
    }

    @Test
    void 무효_노출은_저장할_때_넘긴_것으로_적고_정산에_넘기지_않는다() throws Exception {
        send(body(UUID.randomUUID(), 101L), Role.MEMBER).andExpect(status().isAccepted());
        writeBuffer.flush();

        dispatch.dispatchPending();

        assertThat(dispatchState().get("dispatched_at")).isNotNull();
        verifyNoInteractions(pointDeductor);
    }

    // 정산이 받은 날로 차감하고 전날 예산은 00:00 에 해제가 끝난다(#497). 그래서 판정, 릴레이가 넘기는 날, 카운터가 모두 받은 날이다
    @Test
    void 자정을_넘겨_받은_노출은_받은_날로_저장하고_넘기며_그날_카운터를_올린다() throws Exception {
        LocalDate nextDay = TODAY.plusDays(1);
        String nextCounterKey = "adserving:validImpressions:" + nextDay;
        UUID lateServeId = UUID.randomUUID();
        serveRecordRepository.saveAll(List.of(new ServeRecord(lateServeId, MEMBER_ID, 101L, 55L, SlotLabels.ALLOCATION, 1,
                LocalDateTime.of(2026, 10, 1, 23, 50).atZone(ClockConfig.ZONE).toInstant())));
        doReturn(LocalDateTime.of(2026, 10, 2, 0, 10).atZone(ClockConfig.ZONE).toInstant()).when(clock).instant();
        try {
            send(body(lateServeId, 101L), Role.MEMBER).andExpect(status().isAccepted())
                    .andExpect(jsonPath("$.data.validity").value("VALID"));
            writeBuffer.flush();

            assertThat(jdbcTemplate.queryForObject("SELECT business_date FROM impression_log", LocalDate.class))
                    .isEqualTo(nextDay);
            dispatch.dispatchPending();
            verify(pointDeductor).deductAll(List.of(new DeductionRequest(lateServeId, 101L, nextDay)));
            assertThat(redisTemplate.opsForHash().get(nextCounterKey, "101")).isEqualTo("1");
            assertThat(counter()).isNull();
        } finally {
            redisTemplate.delete(List.of(nextCounterKey, "adserving:serve:" + lateServeId));
        }
    }

    @Test
    void 저장된_뒤_같은_사용자가_같은_카드를_다시_보내면_다시_판정하고_한_번만_넘기고_센다() throws Exception {
        send(body(serveId, 101L), Role.MEMBER).andExpect(status().isAccepted());
        writeBuffer.flush();
        resendLater();

        send(body(serveId, 101L), Role.MEMBER)
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.validity").value("VALID"));
        writeBuffer.flush();

        dispatch.dispatchPending();

        assertThat(rows()).isEqualTo(1);
        verify(pointDeductor, times(1)).deductAll(List.of(new DeductionRequest(serveId, 101L, TODAY)));
        assertThat(counter()).isEqualTo("1");
        // 올리기와 만료를 한 스크립트로 보내 카운터에 만료가 걸려 있다(#783)
        assertThat(redisTemplate.getExpire(COUNTER_KEY)).isPositive();
    }

    // 처음 것이 아직 큐에 있어 다시 판정한다. 같은 묶음에 둘이 들어가도 하나만 저장하고 한 번만 센다
    @Test
    void 저장되기_전에_다시_보내면_다시_판정하고_한_번만_저장하고_센다() throws Exception {
        send(body(serveId, 101L), Role.MEMBER).andExpect(status().isAccepted());
        send(body(serveId, 101L), Role.MEMBER)
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.validity").value("VALID"));
        writeBuffer.flush();

        assertThat(rows()).isEqualTo(1);
        assertThat(counter()).isEqualTo("1");
    }

    /*
     * 다른 서버의 묶음이 같은 노출을 먼저 저장했다. 이 묶음의 INSERT IGNORE 는 넘어가고 행의 받은 시각이 달라 새로 들어간 것으로 보지 않는다.
     * 카운터를 다시 올리지 않는지 본다.
     */
    @Test
    void 다른_묶음이_먼저_저장한_노출은_세지_않는다() {
        LocalDateTime first = LocalDateTime.ofInstant(NOW, ClockConfig.ZONE).minusNanos(1_000);
        jdbcTemplate.update("""
                INSERT INTO impression_log (serve_id, member_id, business_date, campaign_id, store_id, slot_type, slot_position,
                    displayed_at, lat_rounded, lng_rounded, validity, sold_out, created_at, updated_at)
                VALUES (UUID_TO_BIN(?), ?, ?, 101, 55, 'ALLOCATION', 1, ?, 37.498, 127.028, 'VALID', FALSE, ?, ?)
                """, serveId.toString(), MEMBER_ID, TODAY, first, first, first);
        ImpressionLog again = ImpressionLog.valid(serveId, MEMBER_ID, TODAY,
                new ImpressionLog.Placement(101L, 55L, SlotLabels.ALLOCATION, 1),
                new ImpressionLog.Sighting(first, 37.4979, 127.0276, null), false);

        writeBuffer.offer(new QueuedImpression(again, LocalDateTime.ofInstant(NOW, ClockConfig.ZONE), true));
        writeBuffer.flush();

        assertThat(rows()).isEqualTo(1);
        assertThat(counter()).isNull();
    }

    // 같은 카드를 다시 보내도 저장된 무효 노출은 하나라 한 번만 센다(#1512)
    @Test
    void 무효_노출은_저장된_것만_사유별_지표로_한_번_센다() throws Exception {
        UUID unknownServeId = UUID.randomUUID();
        double before = invalid("EXPIRED_OR_UNKNOWN");
        double notOwnerBefore = invalid("NOT_OWNER");
        send(body(unknownServeId, 101L), Role.MEMBER).andExpect(status().isAccepted());
        writeBuffer.flush();
        resendLater();
        send(body(unknownServeId, 101L), Role.MEMBER).andExpect(status().isAccepted());
        writeBuffer.flush();

        assertThat(rows()).isEqualTo(1);
        assertThat(invalid("EXPIRED_OR_UNKNOWN") - before).isEqualTo(1);
        assertThat(invalid("NOT_OWNER")).isEqualTo(notOwnerBefore);
    }

    private double invalid(String reason) {
        return meterRegistry.get("adserving_impression_invalid_total").tag("reason", reason).counter().count();
    }

    @Test
    void 기록이_없는_카드는_202_와_EXPIRED_OR_UNKNOWN_이고_차감도_카운터도_없다() throws Exception {
        send(body(UUID.randomUUID(), 101L), Role.MEMBER)
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.validity").value("INVALID"))
                .andExpect(jsonPath("$.data.invalidReason").value("EXPIRED_OR_UNKNOWN"));
        writeBuffer.flush();

        assertThat(rows()).isEqualTo(1);
        verifyNoInteractions(pointDeductor);
        assertThat(counter()).isNull();
    }

    // 행을 넣은 뒤 같은 트랜잭션에서 실패하게 저장소를 감싼 큐를 따로 만든다. 스파이 빈으로 바꾸면 컨텍스트가 하나 더 뜬다
    @Test
    void 묶음_저장이_롤백되면_행도_카운터도_남지_않는다() {
        AtomicLong rowsBeforeFailure = new AtomicLong();
        ImpressionLogRepository failing = mock(ImpressionLogRepository.class);
        when(failing.insertAllIgnore(anyList())).thenAnswer(invocation -> {
            impressions.insertAllIgnore(invocation.getArgument(0));
            rowsBeforeFailure.set(rows());
            throw new IllegalStateException("저장 중 실패");
        });
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ImpressionWriteBuffer failingBuffer = new ImpressionWriteBuffer(failing, counts, transactions, registry,
                new BacklogMetrics(registry, clock), properties);
        ImpressionLog valid = ImpressionLog.valid(serveId, MEMBER_ID, TODAY,
                new ImpressionLog.Placement(101L, 55L, SlotLabels.ALLOCATION, 1),
                new ImpressionLog.Sighting(LocalDateTime.ofInstant(NOW, ClockConfig.ZONE), 37.4979, 127.0276, null), false);

        failingBuffer.offer(new QueuedImpression(valid, LocalDateTime.ofInstant(NOW, ClockConfig.ZONE), false));
        failingBuffer.flush();

        assertThat(rowsBeforeFailure).hasValue(1);
        assertThat(rows()).isZero();
        assertThat(counter()).isNull();
    }

    @ParameterizedTest
    @EnumSource(value = Role.class, names = "MEMBER", mode = EnumSource.Mode.EXCLUDE)
    void MEMBER_가_아니면_403_이고_저장하지_않는다(Role role) throws Exception {
        send(body(serveId, 101L), role).andExpect(status().isForbidden());
        writeBuffer.flush();

        assertThat(rows()).isZero();
    }

    @Test
    void serveId_형식이_틀리거나_필수_필드가_빠지면_COMMON_002_다() throws Exception {
        send(body(serveId, 101L).replace(serveId.toString(), "not-a-uuid"), Role.MEMBER)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("COMMON-002"));
        send("{\"serveId\": \"" + serveId + "\", \"campaignId\": 101}", Role.MEMBER)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("COMMON-002"));
    }

    @Test
    void 범위_밖의_좌표는_COMMON_002_이고_저장하지_않는다() throws Exception {
        send(body(serveId, 101L).replace("37.4979", "90.1"), Role.MEMBER)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("COMMON-002"));
        send(body(serveId, 101L).replace("127.0276", "180.1"), Role.MEMBER)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("COMMON-002"));
        writeBuffer.flush();

        assertThat(rows()).isZero();
    }

    @Test
    void 노출이_쌓여_노출_상한에_닿은_캠페인은_피드에서_빠진다() throws Exception {
        // 하루 끝 직전이라 진행률(약 1.05)이 아니라 노출 상한으로 가른다
        doReturn(LocalDateTime.of(2026, 10, 1, 23, 59).atZone(ClockConfig.ZONE).toInstant()).when(clock).instant();
        jdbcTemplate.update("""
                INSERT INTO ad_candidate (business_date, campaign_id, store_id, store_name, category_code,
                    latitude, longitude, target_radius, target_gender, target_age_groups,
                    discount_target_type, discount_type, discount_value, usable_start_time, usable_end_time,
                    issue_quantity, campaign_created_at, campaign_state, reserved_amount, unit_price, created_at, updated_at)
                VALUES (?, 101, 55, '점심식당', 'KOREAN', 37.4979, 127.0276, 1000, 'ALL', 'AGE_20S,AGE_30S',
                    'ALL', 'PERCENT', 20, '12:00', '14:00', 30, NOW(6), 'SERVABLE', 100000, 10, NOW(6), NOW(6))
                """, TODAY);
        when(memberQueryService.findById(MEMBER_ID)).thenReturn(Optional.of(new MemberInfo(MEMBER_ID, "점심러",
                MemberStatus.ACTIVE, true, true, true, BigDecimal.valueOf(37.4979), BigDecimal.valueOf(127.0276),
                Gender.FEMALE, AgeGroup.AGE_30S)));
        // 예약액 10만 원, 단가 10원이라 노출 상한은 10,500 회다. 한 건 모자란 데까지 채워 둔다
        redisTemplate.opsForHash().put(COUNTER_KEY, "101", "10499");
        mockMvc.perform(get("/v1/feed").with(user(new CustomUserDetails(MEMBER_ID, Role.MEMBER))))
                .andExpect(jsonPath("$.data.cards[0].campaignId").value(101));

        send(body(serveId, 101L), Role.MEMBER).andExpect(status().isAccepted());
        writeBuffer.flush();

        redisTemplate.delete("adserving:servedSession:" + MEMBER_ID);
        mockMvc.perform(get("/v1/feed").with(user(new CustomUserDetails(MEMBER_ID, Role.MEMBER))))
                .andExpect(jsonPath("$.data.status").value("NO_CANDIDATE"));
    }
}
