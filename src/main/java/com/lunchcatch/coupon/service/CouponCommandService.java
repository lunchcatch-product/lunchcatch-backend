package com.lunchcatch.coupon.service;

import com.lunchcatch.campaign.contract.CampaignQueryService;
import com.lunchcatch.coupon.CouponQrImageEncoder;
import com.lunchcatch.coupon.config.CouponIssuanceMetrics;
import com.lunchcatch.coupon.config.CouponProperties;
import com.lunchcatch.coupon.dto.CouponIssueResponse;
import com.lunchcatch.coupon.dto.CouponQrResponse;
import com.lunchcatch.coupon.dto.CouponUseResponse;
import com.lunchcatch.coupon.entity.CouponEvent;
import com.lunchcatch.coupon.entity.MemberCoupon;
import com.lunchcatch.coupon.entity.MemberCouponStatus;
import com.lunchcatch.coupon.exception.CouponErrorCode;
import com.lunchcatch.coupon.exception.CouponException;
import com.lunchcatch.coupon.repository.CouponDailyLimitRepository;
import com.lunchcatch.coupon.repository.CouponEventRepository;
import com.lunchcatch.coupon.repository.MemberCouponRepository;
import com.lunchcatch.coupon.model.CouponIssuanceResult;
import com.lunchcatch.coupon.model.CouponIssuanceRequest;
import com.lunchcatch.global.config.BacklogMetrics;
import com.lunchcatch.global.config.ClockConfig;
import com.lunchcatch.global.exception.CommonErrorCode;
import com.lunchcatch.member.contract.MemberInfo;
import com.lunchcatch.member.contract.MemberQueryService;
import com.lunchcatch.member.contract.MemberStatus;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Slf4j
@Transactional
public class CouponCommandService {

    // 공통 지표의 워커 이름이다. 이름별 기준을 둘 때 application.yml 의 lunchcatch.observability.targets.worker 키로 쓴다
    static final String BACKLOG_NAME = "coupon.issue-recovery";

    private final CouponProperties properties;

    private final MemberCouponRepository memberCouponRepository;
    private final CouponDailyLimitRepository couponDailyLimitRepository;
    private final MemberQueryService memberQueryService;
    private final CouponQrImageEncoder imageEncoder;
    private final Clock clock;
    private final CouponSoldOutNotificationService soldOutNotifications;
    private final CouponSequenceService sequenceService;
    private final CouponSequenceRecoveryService sequenceRecoveryService;
    private final CouponIssueBatcher batcher;
    private final CouponIssuanceMetrics issuanceMetrics;
    private final CouponEventRepository couponEventRepository;
    private final CampaignQueryService campaignQueryService;
    private final CouponUsageRecorder couponUsageRecorder;

    private final AtomicInteger activeIssueRequests = new AtomicInteger();

    // 복구가 필요한 오류만 처리하며 정상 발급 결과를 기다리는 요청별 스레드는 만들지 않는다.
    private final ThreadPoolExecutor issuanceRecovery;

    // Redis 를 읽는 접수를 톰캣 스레드 밖에서 하며 동시에 도는 접수 수는 접수 상한이 막는다.
    private final ExecutorService issuanceAcceptance =
            Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("coupon-accept-", 0).factory());

    public CouponCommandService(CouponProperties properties, MemberCouponRepository memberCouponRepository,
            CouponDailyLimitRepository couponDailyLimitRepository, MemberQueryService memberQueryService,
            CouponQrImageEncoder imageEncoder, Clock clock, CouponSoldOutNotificationService soldOutNotifications,
            CouponSequenceService sequenceService, CouponSequenceRecoveryService sequenceRecoveryService,
            CouponIssueBatcher batcher, CouponIssuanceMetrics issuanceMetrics, BacklogMetrics backlogMetrics,
            CouponEventRepository couponEventRepository, CampaignQueryService campaignQueryService,
            CouponUsageRecorder couponUsageRecorder) {
        this.properties = properties;
        this.memberCouponRepository = memberCouponRepository;
        this.couponDailyLimitRepository = couponDailyLimitRepository;
        this.memberQueryService = memberQueryService;
        this.imageEncoder = imageEncoder;
        this.clock = clock;
        this.soldOutNotifications = soldOutNotifications;
        this.sequenceService = sequenceService;
        this.sequenceRecoveryService = sequenceRecoveryService;
        this.batcher = batcher;
        this.issuanceMetrics = issuanceMetrics;
        this.couponEventRepository = couponEventRepository;
        this.campaignQueryService = campaignQueryService;
        this.couponUsageRecorder = couponUsageRecorder;
        issuanceRecovery = new ThreadPoolExecutor(properties.issue().recovery().workers(),
                properties.issue().recovery().workers(), 0, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(properties.issue().batch().queueCapacity()),
                Thread.ofPlatform().name("coupon-http-recovery-", 0).factory());
        backlogMetrics.worker(BACKLOG_NAME, this::recoveryQueueSize, this::oldestRecoveryQueuedAt);
    }

    /*
     * 소진 결과는 DB 재확인 없이 반환하며 누락 통보의 접수만 수행한다.
     * NEVER는 트랜잭션을 만들지 않으며 호출자가 연 트랜잭션 안에서 조정하는 것도 막는다.
     */
    @Transactional(propagation = Propagation.NEVER)
    public CouponIssueResponse issue(Long memberId, Long eventId) {
        return issue(new CouponIssuanceRequest(memberId, eventId,
                LocalDateTime.now(clock.withZone(ClockConfig.ZONE))), System.nanoTime() + properties.issue().batch().waitTimeout().toNanos());
    }

    @Transactional(propagation = Propagation.NEVER)
    public CouponIssueResponse issue(CouponIssuanceRequest request, long deadlineNanos) {
        if (activeIssueRequests.incrementAndGet() > properties.issue().batch().queueCapacity()) {
            activeIssueRequests.decrementAndGet();
            rejectIfConfirmedSoldOut(request.eventId());
            throw new CouponException(CouponErrorCode.ISSUANCE_BUSY);
        }
        try {
            return issueWithinDeadline(request, deadlineNanos);
        } finally {
            activeIssueRequests.decrementAndGet();
        }
    }

    @Transactional(propagation = Propagation.NEVER)
    public CompletableFuture<CouponIssueResponse> issueAsync(long memberId, long eventId) {
        long deadline = System.nanoTime() + properties.issue().batch().waitTimeout().toNanos();
        CouponIssuanceRequest request = new CouponIssuanceRequest(memberId, eventId,
                LocalDateTime.now(clock.withZone(ClockConfig.ZONE)));
        if (activeIssueRequests.incrementAndGet() > properties.issue().batch().queueCapacity()) {
            activeIssueRequests.decrementAndGet();
            try {
                rejectIfConfirmedSoldOut(eventId);
                throw new CouponException(CouponErrorCode.ISSUANCE_BUSY);
            } catch (RuntimeException error) {
                issuanceMetrics.record(error);
                throw error;
            }
        }
        CouponLogContext context = CouponLogContext.capture();
        CompletableFuture<CouponIssueResponse> issuance;
        try {
            issuance = CompletableFuture.supplyAsync(() -> {
                try (CouponLogContext.Scope ignored = context.open()) {
                    return attemptAsync(request, deadline, false, context);
                }
            }, issuanceAcceptance).thenCompose(Function.identity());
        } catch (RejectedExecutionException rejected) {
            issuance = CompletableFuture.failedFuture(new CouponException(CouponErrorCode.ISSUANCE_BUSY));
        }
        return issuance.whenComplete((response, error) -> {
            activeIssueRequests.decrementAndGet();
            issuanceMetrics.record(error);
        });
    }

    private CompletableFuture<CouponIssueResponse> attemptAsync(CouponIssuanceRequest request,
            long deadline, boolean resumed, CouponLogContext context) {
        CompletableFuture<CouponIssueResponse> issuance;
        try {
            sequenceService.checkAdmission(request.eventId());
            if (sequenceService.isConfirmedSoldOut(request.eventId())) {
                throw new CouponException(CouponErrorCode.INVENTORY_EXHAUSTED);
            }
            issuance = batcher.submit(request, deadline).thenApply(CouponIssuanceResult::response);
        } catch (RuntimeException error) {
            issuance = CompletableFuture.failedFuture(error);
        }
        return issuance.exceptionallyCompose(failure -> {
            try (var ignored = context.open()) {
                Throwable error = failure;
                while (error instanceof CompletionException && error.getCause() != null) {
                    error = error.getCause();
                }
                if (error instanceof CouponException couponError
                        && couponError.getErrorCode() == CouponErrorCode.INVENTORY_EXHAUSTED) {
                    soldOutNotifications.request(request.eventId());
                }
                if (!sequenceService.needsRecovery(request.eventId())) {
                    return CompletableFuture.failedFuture(error);
                }
                Throwable original = error;
                CompletableFuture<CouponIssueResponse> recovered = new CompletableFuture<>();
                try {
                    issuanceRecovery.execute(new RecoveryTask(() -> {
                        try (var recoveryScope = context.open()) {
                            // 앞에 줄 선 복구가 이미 차단을 풀었으면 큐를 다시 만들지 않고 발급만 다시 시도한다.
                            boolean restored = !sequenceService.needsRecovery(request.eventId())
                                    || sequenceRecoveryService.recover(request.eventId(), deadline);
                            if (!issuanceRecovery.isShutdown() && !resumed && original instanceof CouponException couponError
                                    && couponError.getErrorCode() == CouponErrorCode.ISSUANCE_BUSY
                                    && couponError.canResumeIssuance(request.eventId()) && restored
                                    && deadline - System.nanoTime() > 0 && !Thread.currentThread().isInterrupted()) {
                                attemptAsync(request, deadline, true, context).whenComplete((response, retryError) -> {
                                    if (retryError == null) recovered.complete(response);
                                    else recovered.completeExceptionally(retryError);
                                });
                            } else {
                                recovered.completeExceptionally(original);
                            }
                        } catch (Throwable recoveryError) {
                            recovered.completeExceptionally(recoveryError);
                        }
                    }, recovered, LocalDateTime.now(clock.withZone(ClockConfig.ZONE))));
                } catch (java.util.concurrent.RejectedExecutionException rejected) {
                    recovered.completeExceptionally(original);
                }
                return recovered;
            }
        });
    }

    @PreDestroy
    void stopIssuanceRecovery() {
        issuanceAcceptance.shutdown();
        issuanceRecovery.shutdown();
        try {
            if (issuanceRecovery.awaitTermination(properties.issue().batch().waitTimeout().plus(properties.issue().shutdown().grace()).toMillis(), TimeUnit.MILLISECONDS)) {
                return;
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
        // 남은 작업을 정리하는 동안만 중단 표시를 내리고 마지막에 복원한다.
        boolean interrupted = Thread.interrupted();
        try {
            cancelRecoveryRequests();
            if (!issuanceRecovery.awaitTermination(properties.issue().shutdown().cleanupTimeout().toNanos(), TimeUnit.NANOSECONDS)) {
                log.error("event=COUPON_ISSUANCE_RECOVERY_STOP_FAILED reason=TERMINATION_TIMEOUT");
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void cancelRecoveryRequests() {
        issuanceRecovery.shutdownNow().forEach(task -> ((RecoveryTask) task).result()
                .completeExceptionally(new CouponException(CouponErrorCode.ISSUANCE_BUSY)));
    }

    // 복구 작업자를 기다리는 작업 수를 돌려준다.
    int recoveryQueueSize() {
        return issuanceRecovery.getQueue().size();
    }

    // 복구 작업자를 가장 오래 기다린 작업이 대기열에 들어간 시각을 돌려주며 기다리는 작업이 없으면 null이다.
    LocalDateTime oldestRecoveryQueuedAt() {
        return issuanceRecovery.getQueue().peek() instanceof RecoveryTask task ? task.queuedAt() : null;
    }

    // queuedAt 은 복구 대기열에 넣은 시각이다.
    private record RecoveryTask(Runnable action, CompletableFuture<CouponIssueResponse> result, LocalDateTime queuedAt)
            implements Runnable {
        @Override
        public void run() {
            action.run();
        }
    }

    // 접수 상한에 닿아도 확정 소진은 혼잡 응답보다 먼저 반환하며 복구는 작업자에게 맡긴다.
    @Transactional(propagation = Propagation.NEVER)
    public void rejectIfConfirmedSoldOut(long eventId) {
        try {
            if (!sequenceService.isConfirmedSoldOut(eventId)) {
                return;
            }
        } catch (CouponException error) {
            if (error.getErrorCode() == CouponErrorCode.ISSUANCE_BUSY) {
                return;
            }
            throw error;
        }
        soldOutNotifications.request(eventId);
        throw new CouponException(CouponErrorCode.INVENTORY_EXHAUSTED);
    }

    private CouponIssueResponse issueWithinDeadline(CouponIssuanceRequest request, long deadlineNanos) {
        long eventId = request.eventId();
        boolean resumed = false;
        while (true) {
            try {
                sequenceService.checkAdmission(eventId);
                if (sequenceService.isConfirmedSoldOut(eventId)) {
                    throw new CouponException(CouponErrorCode.INVENTORY_EXHAUSTED);
                }
                CouponIssuanceResult result = batcher.submitAndAwait(request, deadlineNanos);
                return result.response();
            } catch (CouponException error) {
                if (error.getErrorCode() == CouponErrorCode.INVENTORY_EXHAUSTED) {
                    soldOutNotifications.request(eventId);
                }
                if (!resumed && error.getErrorCode() == CouponErrorCode.ISSUANCE_BUSY && sequenceService.needsRecovery(eventId)) {
                    boolean recovered = sequenceRecoveryService.recover(eventId, deadlineNanos);
                    if (error.canResumeIssuance(eventId) && recovered
                            && !Thread.currentThread().isInterrupted() && deadlineNanos - System.nanoTime() > 0) {
                        resumed = true;
                        continue;
                    }
                }
                throw error;
            } catch (RuntimeException error) {
                if (sequenceService.needsRecovery(eventId)) {
                    sequenceRecoveryService.recover(eventId, deadlineNanos);
                }
                throw error;
            }
        }
    }

    // 본인 쿠폰을 잠가 현재 회원 상태와 사용 조건을 확인하고 QR을 교체한다.
    public CouponQrResponse generateQr(Long memberId, Long memberCouponId) {
        try {
            MemberCoupon coupon = findOwnedCoupon(memberId, memberCouponId);
            checkMemberStatusActive(coupon);

            LocalDateTime now = LocalDateTime.now(clock.withZone(ClockConfig.ZONE));
            coupon.renewQr(UUID.randomUUID(), now);
            return new CouponQrResponse(imageEncoder.encode(coupon.getQrToken()),
                    coupon.getQrExpiresAt().atZone(ClockConfig.ZONE).toOffsetDateTime());
        } catch (CouponException e) {
            log.info("event=COUPON_QR_GENERATION_FAILED memberId={} memberCouponId={} errorCode={}",
                    memberId, memberCouponId, e.getErrorCode().getCode());
            throw e;
        }
    }

    /*
     * 본인 쿠폰을 잠그고 매장에서 입력한 핀이 맞으면 쿠폰 상태와 사용 이력을 함께 확정한다.
     * 이미 사용한 쿠폰을 가장 먼저 거절해야 응답을 받지 못한 회원의 재요청이 다른 오류로 바뀌지 않는다.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public CouponUseResponse redeem(Long memberId, Long memberCouponId, String couponPin) {
        try {
            MemberCoupon coupon = findOwnedCoupon(memberId, memberCouponId);
            if (coupon.getStatus() == MemberCouponStatus.USED) {
                throw new CouponException(CouponErrorCode.COUPON_ALREADY_USED);
            }
            checkMemberStatusActive(coupon);
            // 잠금을 기다린 뒤의 현재 시각으로 사용 시간을 판정한다.
            LocalDateTime now = LocalDateTime.now(clock.withZone(ClockConfig.ZONE));
            coupon.validateUsable(now);
            CouponEvent event = couponEventRepository.findById(coupon.getCouponEventId())
                    .orElseThrow(() -> new CouponException(CommonErrorCode.INTERNAL_ERROR));
            if (!campaignQueryService.matchesCouponPin(event.getCampaignId(), couponPin)) {
                throw new CouponException(CouponErrorCode.COUPON_PIN_MISMATCH);
            }
            int discount = event.calculateDiscount();
            coupon.redeem(now);
            return couponUsageRecorder.record(coupon, event, discount);
        } catch (CouponException e) {
            if (e.getErrorCode().getHttpStatus().is5xxServerError()) {
                log.error("event=COUPON_USAGE_FAILED reason=DATA_INVALID memberId={} memberCouponId={} errorCode={}",
                        memberId, memberCouponId, e.getErrorCode().getCode());
            } else {
                log.info("event=COUPON_USAGE_FAILED memberId={} memberCouponId={} errorCode={}",
                        memberId, memberCouponId, e.getErrorCode().getCode());
            }
            throw e;
        }
    }

    private void checkMemberStatusActive(MemberCoupon coupon) {
        MemberInfo memberInfo = memberQueryService.findById(coupon.getMemberId())
                .orElseThrow(() -> new CouponException(CouponErrorCode.MEMBER_ACCOUNT_NOT_ALLOWED));

        if (memberInfo.status() != MemberStatus.ACTIVE) {
            throw new CouponException(CouponErrorCode.MEMBER_ACCOUNT_NOT_ALLOWED);
        }
    }

    /**
     * 본인 쿠폰의 행 잠금을 확보하고 소프트 삭제하며 이미 삭제된 본인 쿠폰의 재요청은 허용한다.
     * 처음 삭제한 쿠폰은 발급받은 날짜의 일일 발급 횟수를 1 줄이며 발급 기록과 재고는 유지한다.
     *
     * @param memberId 인증된 회원의 ID
     * @param memberCouponId 삭제할 회원 쿠폰의 ID
     * @throws CouponException 본인 소유권을 확인할 수 없거나 사용 완료된 쿠폰인 경우
     */
    public void deleteCoupon(Long memberId, Long memberCouponId) {
        removeOwnedCoupon(memberId, memberCouponId);
    }

    // 본인 쿠폰을 처음 삭제했으면 발급받은 날짜의 발급 횟수를 차감한다.
    private void removeOwnedCoupon(Long memberId, Long memberCouponId) {
        MemberCoupon coupon;
        try {
            coupon = findOwnedCoupon(memberId, memberCouponId);
            if (!coupon.remove()) {
                return;
            }
        } catch (CouponException e) {
            log.info("event=COUPON_DELETE_FAILED memberId={} memberCouponId={} errorCode={}",
                    memberId, memberCouponId, e.getErrorCode().getCode());
            throw e;
        }
        LocalDate businessDate = coupon.getCreatedAt().toLocalDate();
        couponDailyLimitRepository.findByMemberIdAndBusinessDate(memberId, businessDate)
                .ifPresent(dailyLimit -> dailyLimit.decreaseIssuedCount());
    }

    // 본인 쿠폰의 행 잠금을 확보하고 소유권을 확인할 수 없으면 접근을 거절한다.
    private MemberCoupon findOwnedCoupon(Long memberId, Long memberCouponId) {
        return memberCouponRepository.findByIdAndMemberId(memberCouponId, memberId)
                .orElseThrow(() -> new CouponException(CouponErrorCode.COUPON_ACCESS_DENIED));
    }

}
