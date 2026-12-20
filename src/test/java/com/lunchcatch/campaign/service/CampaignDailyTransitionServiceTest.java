package com.lunchcatch.campaign.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.lunchcatch.campaign.entity.ActorType;
import com.lunchcatch.campaign.entity.Campaign;
import com.lunchcatch.campaign.repository.CampaignRepository;
import com.lunchcatch.ops.scheduler.PartialStepFailureException;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.transaction.CannotCreateTransactionException;

@ExtendWith(MockitoExtension.class)
class CampaignDailyTransitionServiceTest {

    private static final LocalDate BUSINESS_DATE = LocalDate.of(2026, 11, 1);

    @Mock
    private CampaignRepository campaignRepository;
    @Mock
    private CampaignStatusService campaignStatusService;

    private CampaignDailyTransitionService service;

    @BeforeEach
    void setUp() {
        service = new CampaignDailyTransitionService(campaignRepository, campaignStatusService);
    }

    private Campaign campaign(Long id, Long storeId) {
        Campaign campaign = mock(Campaign.class);
        lenient().when(campaign.getId()).thenReturn(id);
        lenient().when(campaign.getStoreId()).thenReturn(storeId);
        return campaign;
    }

    private StoreSummaryRejectedException rejected() {
        return new StoreSummaryRejectedException(new IllegalArgumentException("할인 대상 메뉴가 해당 가게에 속하지 않습니다."));
    }

    @Test
    @DisplayName("예약된 하루 예산이 있는 캠페인마다 적용하고 적용한 개수를 돌려준다(#840)")
    void 예약된_하루_예산을_캠페인마다_적용한다() {
        when(campaignRepository.findIdsWithPendingDailyBudget()).thenReturn(List.of(1L, 2L, 3L));
        when(campaignStatusService.applyPendingDailyBudget(1L)).thenReturn(true);
        when(campaignStatusService.applyPendingDailyBudget(2L)).thenReturn(false);
        when(campaignStatusService.applyPendingDailyBudget(3L)).thenReturn(true);

        assertThat(service.applyPendingDailyBudgets(BUSINESS_DATE)).isEqualTo(2);
    }

    @Test
    @DisplayName("예약된 하루 예산이 있는 캠페인이 없으면 아무것도 하지 않는다(#840)")
    void 예약된_하루_예산이_없으면_아무것도_하지_않는다() {
        when(campaignRepository.findIdsWithPendingDailyBudget()).thenReturn(List.of());

        assertThat(service.applyPendingDailyBudgets(BUSINESS_DATE)).isZero();

        verify(campaignStatusService, never()).applyPendingDailyBudget(anyLong());
    }

    @Test
    @DisplayName("한 캠페인의 적용이 실패해도 나머지는 처리하고 마지막에 예외로 단계를 실패시킨다(#840)")
    void 예산_적용이_하나_실패해도_나머지는_처리하고_단계를_실패시킨다() {
        when(campaignRepository.findIdsWithPendingDailyBudget()).thenReturn(List.of(1L, 2L));
        when(campaignStatusService.applyPendingDailyBudget(1L)).thenThrow(new IllegalArgumentException("campaign not found"));

        assertThatThrownBy(() -> service.applyPendingDailyBudgets(BUSINESS_DATE))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("APPLY_PENDING_BUDGET").hasMessageContaining("failedCount=1");

        verify(campaignStatusService).applyPendingDailyBudget(2L);
    }

    /*
     * 예산 변경은 일부만 실패해도 묶음을 멈춘다(#1544).
     * 이어가면 점주가 낮춘 예산이 적용되지 않은 채 예전의 큰 예산으로 예약되고 과금된다.
     */
    @Test
    @DisplayName("예산 적용의 실패는 묶음을 멈추되, 일시적 오류면 자동으로 다시 돌도록 원인을 남긴다(#1544)")
    void 예산_적용의_실패는_묶음을_멈추고_원인을_남긴다() {
        when(campaignRepository.findIdsWithPendingDailyBudget()).thenReturn(List.of(1L));
        when(campaignStatusService.applyPendingDailyBudget(1L)).thenThrow(new CannotAcquireLockException("lock wait"));

        assertThatThrownBy(() -> service.applyPendingDailyBudgets(BUSINESS_DATE))
                .isExactlyInstanceOf(IllegalStateException.class)
                .hasCauseInstanceOf(CannotAcquireLockException.class);
    }

    @Test
    @DisplayName("DB 연결을 잃으면 남은 캠페인을 시도하지 않고 그 예외로 단계를 실패시킨다(#1544)")
    void 연결을_잃으면_남은_캠페인을_시도하지_않는다() {
        when(campaignRepository.findIdsToEnd(BUSINESS_DATE)).thenReturn(List.of(1L, 2L));
        CannotCreateTransactionException disconnected = new CannotCreateTransactionException("연결이 끊겼다");
        doThrow(disconnected).when(campaignStatusService).end(1L, ActorType.SYSTEM, BUSINESS_DATE);

        assertThatThrownBy(() -> service.endExpired(BUSINESS_DATE)).isSameAs(disconnected);

        verify(campaignStatusService, never()).end(2L, ActorType.SYSTEM, BUSINESS_DATE);
    }

    @Test
    @DisplayName("집행 기간이 끝난 캠페인을 SYSTEM 행위자로 하나씩 종료한다")
    void 집행_기간이_끝난_캠페인을_종료한다() {
        when(campaignRepository.findIdsToEnd(BUSINESS_DATE)).thenReturn(List.of(1L, 2L));

        int ended = service.endExpired(BUSINESS_DATE);

        assertThat(ended).isEqualTo(2);
        verify(campaignStatusService).end(1L, ActorType.SYSTEM, BUSINESS_DATE);
        verify(campaignStatusService).end(2L, ActorType.SYSTEM, BUSINESS_DATE);
    }

    @Test
    @DisplayName("시작 전에 기간이 지난 SCHEDULED 도 같은 단계에서 하나씩 종료하고 개수에 센다(#902)")
    void 기간이_지난_SCHEDULED도_종료한다() {
        when(campaignRepository.findIdsToEnd(BUSINESS_DATE)).thenReturn(List.of(1L));
        when(campaignRepository.findScheduledIdsToEnd(BUSINESS_DATE)).thenReturn(List.of(5L, 6L, 7L));
        when(campaignStatusService.endExpiredScheduled(5L, BUSINESS_DATE)).thenReturn(true);
        when(campaignStatusService.endExpiredScheduled(6L, BUSINESS_DATE)).thenReturn(true);
        // 목록을 읽은 뒤 점주가 취소해 실제로는 바뀌지 않은 캠페인이다.
        when(campaignStatusService.endExpiredScheduled(7L, BUSINESS_DATE)).thenReturn(false);

        int ended = service.endExpired(BUSINESS_DATE);

        assertThat(ended).isEqualTo(3);
        verify(campaignStatusService).end(1L, ActorType.SYSTEM, BUSINESS_DATE);
        verify(campaignStatusService).endExpiredScheduled(5L, BUSINESS_DATE);
        verify(campaignStatusService).endExpiredScheduled(6L, BUSINESS_DATE);
        verify(campaignStatusService).endExpiredScheduled(7L, BUSINESS_DATE);
    }

    @Test
    @DisplayName("기간이 지난 SCHEDULED 하나가 실패해도 나머지는 처리하고 데이터 오류는 건너뛰며 마지막에 단계를 실패시킨다(#902)")
    void 기간이_지난_SCHEDULED가_실패해도_나머지는_처리한다() {
        when(campaignRepository.findScheduledIdsToEnd(BUSINESS_DATE)).thenReturn(List.of(5L, 6L, 7L));
        doThrow(rejected())
                .when(campaignStatusService).endExpiredScheduled(5L, BUSINESS_DATE);
        doThrow(new IllegalStateException("db down"))
                .when(campaignStatusService).endExpiredScheduled(6L, BUSINESS_DATE);

        assertThatThrownBy(() -> service.endExpired(BUSINESS_DATE))
                .isInstanceOf(PartialStepFailureException.class)
                .hasMessageContaining("END_EXPIRED").hasMessageContaining("failedCount=1");

        verify(campaignStatusService).endExpiredScheduled(7L, BUSINESS_DATE);
    }

    @Test
    @DisplayName("종료 대상이 없으면 아무것도 하지 않는다(같은 영업일에 다시 돌아도 결과가 같다)")
    void 종료_대상이_없으면_아무것도_하지_않는다() {
        when(campaignRepository.findIdsToEnd(BUSINESS_DATE)).thenReturn(List.of());

        assertThat(service.endExpired(BUSINESS_DATE)).isZero();

        verify(campaignStatusService, never()).end(anyLong(), org.mockito.ArgumentMatchers.any(ActorType.class), org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("한 캠페인의 종료가 실패해도 나머지는 처리하고 마지막에 예외로 단계를 실패시킨다")
    void 종료가_하나_실패해도_나머지는_처리하고_단계를_실패시킨다() {
        when(campaignRepository.findIdsToEnd(BUSINESS_DATE)).thenReturn(List.of(1L, 2L));
        doThrow(new IllegalStateException("only ACTIVE or PAUSED campaign can end"))
                .when(campaignStatusService).end(1L, ActorType.SYSTEM, BUSINESS_DATE);

        assertThatThrownBy(() -> service.endExpired(BUSINESS_DATE))
                .isInstanceOf(PartialStepFailureException.class)
                .hasMessageContaining("END_EXPIRED").hasMessageContaining("failedCount=1");

        verify(campaignStatusService).end(2L, ActorType.SYSTEM, BUSINESS_DATE);
    }

    @Test
    @DisplayName("데이터 오류로 종료가 거부된 캠페인은 건너뛰고 나머지를 종료하며 단계는 실패시키지 않는다(#842)")
    void 종료가_데이터_오류면_건너뛰고_나머지를_종료한다() {
        when(campaignRepository.findIdsToEnd(BUSINESS_DATE)).thenReturn(List.of(1L, 2L));
        doThrow(rejected())
                .when(campaignStatusService).end(1L, ActorType.SYSTEM, BUSINESS_DATE);

        int ended = service.endExpired(BUSINESS_DATE);

        assertThat(ended).isEqualTo(1);
        verify(campaignStatusService).end(2L, ActorType.SYSTEM, BUSINESS_DATE);
    }

    @Test
    @DisplayName("집행 시작일이 된 캠페인은 같은 가게의 기존 ACTIVE 를 먼저 종료한 뒤 켠다")
    void 시작일이_된_캠페인은_기존_ACTIVE_를_종료한_뒤_켠다() {
        Campaign next = campaign(10L, 20L);
        when(campaignRepository.findToStart(BUSINESS_DATE)).thenReturn(List.of(next));
        when(campaignRepository.findOtherActiveIdsByStoreId(20L, 10L)).thenReturn(List.of(5L));

        int started = service.startScheduled(BUSINESS_DATE);

        assertThat(started).isEqualTo(1);
        InOrder inOrder = inOrder(campaignStatusService);
        inOrder.verify(campaignStatusService).end(5L, ActorType.SYSTEM, BUSINESS_DATE);
        inOrder.verify(campaignStatusService).activate(10L, BUSINESS_DATE);
    }

    /*
     * 시작 배치가 포스터와 검수 결과를 확인한다(#102). 확인은 CampaignStatusService 가 행 잠금 아래에서 하고, 이 서비스는
     * 그 결과가 되돌림이면 기존 ACTIVE 를 종료하지도 켜지도 않는다.
     */
    @Test
    @DisplayName("포스터나 검수 결과가 없어 DRAFT 로 되돌린 캠페인은 켜지 않고 같은 가게의 기존 ACTIVE 도 종료하지 않는다(#102)")
    void 되돌린_캠페인은_켜지_않고_기존_ACTIVE_도_종료하지_않는다() {
        Campaign next = campaign(10L, 20L);
        when(campaignRepository.findToStart(BUSINESS_DATE)).thenReturn(List.of(next));
        when(campaignStatusService.revertToDraftIfUnreviewed(10L)).thenReturn(true);

        int started = service.startScheduled(BUSINESS_DATE);

        assertThat(started).isZero();
        verify(campaignStatusService, never()).end(anyLong(), any(), any());
        verify(campaignStatusService, never()).activate(anyLong(), any());
        verify(campaignRepository, never()).findOtherActiveIdsByStoreId(anyLong(), anyLong());
    }

    /*
     * 되돌림 로그는 전이 트랜잭션이 커밋된 뒤에 남긴다. 커밋이 실패하면 캠페인이 SCHEDULED 로 남는데 되돌렸다는 로그만 찍히기
     * 때문이다. 상태 변경 서비스는 로그를 남기지 않고 true 만 돌려주며, 이 서비스가 정상 반환된 뒤에 남긴다.
     */
    @Test
    @DisplayName("되돌림 로그는 되돌림 전이가 정상 반환된 뒤에만 WARN 으로 남긴다(#102)")
    void 되돌림_로그는_전이가_정상_반환된_뒤에만_남긴다() {
        Campaign reverted = campaign(10L, 20L);
        Campaign failing = campaign(11L, 21L);
        when(campaignRepository.findToStart(BUSINESS_DATE)).thenReturn(List.of(reverted, failing));
        when(campaignStatusService.revertToDraftIfUnreviewed(10L)).thenReturn(true);
        doThrow(new IllegalStateException("commit failed"))
                .when(campaignStatusService).revertToDraftIfUnreviewed(11L);
        Logger logger = (Logger) LoggerFactory.getLogger(CampaignDailyTransitionService.class);
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);

        try {
            assertThatThrownBy(() -> service.startScheduled(BUSINESS_DATE)).isInstanceOf(PartialStepFailureException.class);
        } finally {
            logger.detachAppender(logs);
        }

        assertThat(logs.list)
                .filteredOn(event -> event.getFormattedMessage().contains("CAMPAIGN_DAILY_START_REVERTED"))
                .singleElement().satisfies(event -> {
                    assertThat(event.getLevel()).isEqualTo(Level.WARN);
                    assertThat(event.getFormattedMessage()).contains("campaignId=10");
                });
    }

    @Test
    @DisplayName("한 캠페인을 DRAFT 로 되돌려도 나머지 캠페인은 확인한 뒤 기존 ACTIVE 를 종료하고 켠다(#102)")
    void 하나를_되돌려도_나머지는_확인한_뒤_켠다() {
        Campaign unreviewed = campaign(10L, 20L);
        Campaign reviewed = campaign(11L, 21L);
        when(campaignRepository.findToStart(BUSINESS_DATE)).thenReturn(List.of(unreviewed, reviewed));
        when(campaignStatusService.revertToDraftIfUnreviewed(10L)).thenReturn(true);
        when(campaignStatusService.revertToDraftIfUnreviewed(11L)).thenReturn(false);
        when(campaignRepository.findOtherActiveIdsByStoreId(21L, 11L)).thenReturn(List.of(5L));

        int started = service.startScheduled(BUSINESS_DATE);

        assertThat(started).isEqualTo(1);
        InOrder inOrder = inOrder(campaignStatusService);
        inOrder.verify(campaignStatusService).revertToDraftIfUnreviewed(11L);
        inOrder.verify(campaignStatusService).end(5L, ActorType.SYSTEM, BUSINESS_DATE);
        inOrder.verify(campaignStatusService).activate(11L, BUSINESS_DATE);
        verify(campaignStatusService, never()).activate(eq(10L), any());
    }

    @Test
    @DisplayName("확인이 실패하면 그 캠페인의 기존 ACTIVE 를 종료하지 않고 나머지를 처리한 뒤 단계를 실패시킨다(#102)")
    void 확인이_실패하면_기존_ACTIVE_를_종료하지_않고_단계를_실패시킨다() {
        Campaign first = campaign(10L, 20L);
        Campaign second = campaign(11L, 21L);
        when(campaignRepository.findToStart(BUSINESS_DATE)).thenReturn(List.of(first, second));
        when(campaignRepository.findOtherActiveIdsByStoreId(anyLong(), anyLong())).thenReturn(List.of());
        doThrow(new IllegalArgumentException("campaign not found: 10"))
                .when(campaignStatusService).revertToDraftIfUnreviewed(10L);

        assertThatThrownBy(() -> service.startScheduled(BUSINESS_DATE))
                .isInstanceOf(PartialStepFailureException.class)
                .hasMessageContaining("START_SCHEDULED").hasMessageContaining("failedCount=1");

        verify(campaignStatusService, never()).activate(eq(10L), any());
        verify(campaignStatusService).activate(11L, BUSINESS_DATE);
    }

    @Test
    @DisplayName("같은 가게에 기존 ACTIVE 가 없으면 종료 없이 켜기만 한다")
    void 기존_ACTIVE_가_없으면_켜기만_한다() {
        Campaign next = campaign(10L, 20L);
        when(campaignRepository.findToStart(BUSINESS_DATE)).thenReturn(List.of(next));
        when(campaignRepository.findOtherActiveIdsByStoreId(20L, 10L)).thenReturn(List.of());

        service.startScheduled(BUSINESS_DATE);

        verify(campaignStatusService, never()).end(anyLong(), eq(ActorType.SYSTEM), eq(BUSINESS_DATE));
        verify(campaignStatusService).activate(10L, BUSINESS_DATE);
    }

    @Test
    @DisplayName("데이터 오류로 켜기가 거부된 캠페인은 건너뛰고 나머지를 켜며 단계는 실패시키지 않는다(#842)")
    void 켜기가_데이터_오류면_건너뛰고_나머지를_켠다() {
        Campaign first = campaign(10L, 20L);
        Campaign second = campaign(11L, 21L);
        when(campaignRepository.findToStart(BUSINESS_DATE)).thenReturn(List.of(first, second));
        when(campaignRepository.findOtherActiveIdsByStoreId(anyLong(), anyLong())).thenReturn(List.of());
        doThrow(rejected())
                .when(campaignStatusService).activate(10L, BUSINESS_DATE);

        int started = service.startScheduled(BUSINESS_DATE);

        assertThat(started).isEqualTo(1);
        verify(campaignStatusService).activate(11L, BUSINESS_DATE);
    }

    @Test
    @DisplayName("한 캠페인을 켜는 데 실패해도 나머지는 켜고 마지막에 예외로 단계를 실패시킨다")
    void 켜기가_하나_실패해도_나머지는_켜고_단계를_실패시킨다() {
        Campaign first = campaign(10L, 20L);
        Campaign second = campaign(11L, 21L);
        when(campaignRepository.findToStart(BUSINESS_DATE)).thenReturn(List.of(first, second));
        when(campaignRepository.findOtherActiveIdsByStoreId(anyLong(), anyLong())).thenReturn(List.of());
        doThrow(new IllegalStateException("only SCHEDULED campaign can be activated"))
                .when(campaignStatusService).activate(10L, BUSINESS_DATE);

        assertThatThrownBy(() -> service.startScheduled(BUSINESS_DATE))
                .isInstanceOf(PartialStepFailureException.class)
                .hasMessageContaining("START_SCHEDULED").hasMessageContaining("failedCount=1");

        verify(campaignStatusService).activate(11L, BUSINESS_DATE);
    }

    @Test
    @DisplayName("데이터 오류가 아닌 IllegalArgumentException 으로 종료가 실패하면 건너뛰지 않고 단계를 실패시킨다(#989)")
    void 종료가_일반_IllegalArgumentException이면_단계를_실패시킨다() {
        when(campaignRepository.findIdsToEnd(BUSINESS_DATE)).thenReturn(List.of(1L, 2L));
        doThrow(new IllegalArgumentException("campaign not found: 1"))
                .when(campaignStatusService).end(1L, ActorType.SYSTEM, BUSINESS_DATE);

        assertThatThrownBy(() -> service.endExpired(BUSINESS_DATE))
                .isInstanceOf(PartialStepFailureException.class)
                .hasMessageContaining("END_EXPIRED").hasMessageContaining("failedCount=1");

        verify(campaignStatusService).end(2L, ActorType.SYSTEM, BUSINESS_DATE);
    }

    @Test
    @DisplayName("데이터 오류가 아닌 IllegalArgumentException 으로 켜기가 실패하면 건너뛰지 않고 단계를 실패시킨다(#989)")
    void 켜기가_일반_IllegalArgumentException이면_단계를_실패시킨다() {
        Campaign first = campaign(10L, 20L);
        Campaign second = campaign(11L, 21L);
        when(campaignRepository.findToStart(BUSINESS_DATE)).thenReturn(List.of(first, second));
        when(campaignRepository.findOtherActiveIdsByStoreId(anyLong(), anyLong())).thenReturn(List.of());
        doThrow(new IllegalArgumentException("campaign not found: 10"))
                .when(campaignStatusService).activate(10L, BUSINESS_DATE);

        assertThatThrownBy(() -> service.startScheduled(BUSINESS_DATE))
                .isInstanceOf(PartialStepFailureException.class)
                .hasMessageContaining("START_SCHEDULED").hasMessageContaining("failedCount=1");

        verify(campaignStatusService).activate(11L, BUSINESS_DATE);
    }
}
