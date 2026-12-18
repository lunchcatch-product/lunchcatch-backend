package com.lunchcatch.adserving.impression.service;

import com.lunchcatch.adserving.engine.repository.AdCandidateRepository;
import com.lunchcatch.adserving.feed.repository.ImpressionCountRepository;
import com.lunchcatch.adserving.feed.repository.ServeRecord;
import com.lunchcatch.adserving.feed.repository.ServeRecordRepository;
import com.lunchcatch.adserving.impression.dto.ImpressionRequest;
import com.lunchcatch.adserving.impression.dto.ImpressionResponse;
import com.lunchcatch.adserving.impression.entity.ImpressionLog;
import com.lunchcatch.adserving.impression.entity.ImpressionLog.Placement;
import com.lunchcatch.adserving.impression.entity.ImpressionLog.Sighting;
import com.lunchcatch.adserving.impression.entity.ImpressionLogId;
import com.lunchcatch.adserving.impression.entity.InvalidReason;
import com.lunchcatch.adserving.impression.repository.ImpressionLogRepository;
import com.lunchcatch.billing.contract.PointDeductor;
import com.lunchcatch.global.config.ClockConfig;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/*
 * 카드가 보인 순간 1건을 받아 유효와 무효를 가르고 저장한다(FR-066, FR-097).
 * 유효 노출의 저장, 정산의 판정, 원장은 한 트랜잭션이다. 함께 커밋되고 함께 롤백된다(FR-100).
 */
@Service
@RequiredArgsConstructor
public class ImpressionService {

    // 요청의 캠페인이 serve 기록과 달랐던 횟수다. 판정은 serve 기록으로 한다(#323).
    static final String CAMPAIGN_MISMATCH_METRIC = "adserving_impression_campaign_mismatch_total";
    // 새로 저장한 무효 노출의 사유(reason)별 수다(-obs3 #1546)
    static final String INVALID_METRIC = "adserving_impression_invalid_total";

    private final ServeRecordRepository serveRecordRepository;
    private final ImpressionLogRepository impressionLogRepository;
    private final AdCandidateRepository adCandidateRepository;
    private final ImpressionCountRepository impressionCountRepository;
    private final PointDeductor pointDeductor;
    private final MeterRegistry meterRegistry;
    private final Clock clock;

    // 사건이 없어도 0 으로 보이게 기동 때 만든다
    @PostConstruct
    void registerCounters() {
        for (InvalidReason reason : InvalidReason.values()) {
            meterRegistry.counter(INVALID_METRIC, "reason", reason.name());
        }
    }

    /*
     * 같은 사용자가 같은 카드를 다시 보내면 새로 기록하지 않고 처음 판정을 돌려준다.
     * 동시에 두 건이 와도 INSERT IGNORE 가 한 건만 넣는다. 늦은 쪽은 먼저 넣은 쪽의 판정을 돌려주고 차감하지 않는다.
     */
    @Transactional
    public ImpressionResponse record(Long memberId, ImpressionRequest request) {
        UUID serveId = UUID.fromString(request.serveId());
        ImpressionLogId id = ImpressionLogId.of(serveId, memberId);
        Optional<ImpressionLog> existing = impressionLogRepository.findById(id);
        if (existing.isPresent()) {
            return ImpressionResponse.of(existing.get());
        }

        /*
         * 판정, 차감, 소진 확인, 카운터가 같은 날을 보게 받은 시각을 한 번만 읽는다. 정산도 받은 날로 차감한다(PointDeductor 계약).
         * 저장 시각(created_at)도 이 값이다. 따로 읽으면 자정 직전 노출이 전날의 0시 구간으로 집계된다(#783).
         */
        LocalDateTime receivedAt = LocalDateTime.now(clock);
        LocalDate receivedDate = receivedAt.toLocalDate();
        Optional<ServeRecord> found = serveRecordRepository.findById(serveId);
        ImpressionLog log = judge(memberId, serveId, receivedDate, request, found);
        if (!impressionLogRepository.insertIgnore(log, receivedAt)) {
            /*
             * 먼저 넣은 쪽이 위 중복 확인 뒤에 커밋했다. 그 확인이 이 트랜잭션의 스냅샷을 잡아 같은 조회로는 보이지 않는다.
             * 잠금 읽기로 최신 커밋을 읽어 그 판정을 돌려준다(#781).
             */
            return ImpressionResponse.of(impressionLogRepository.findByIdForShare(id).orElseThrow());
        }
        if (log.isValid()) {
            ServeRecord record = found.orElseThrow();
            if (!log.isSoldOut()) {
                pointDeductor.deduct(serveId, record.campaignId(), receivedDate);
            }
            countAfterCommit(receivedDate, record.campaignId(), !record.campaignId().equals(request.campaignId()));
        } else {
            countInvalidAfterCommit(log.getInvalidReason());
        }
        return ImpressionResponse.of(log);
    }

    private ImpressionLog judge(Long memberId, UUID serveId, LocalDate receivedDate, ImpressionRequest request,
                                Optional<ServeRecord> found) {
        Sighting sighting = new Sighting(
                request.displayedAt().atZoneSameInstant(ClockConfig.ZONE).toLocalDateTime(),
                request.latitude(), request.longitude(), request.viewedMs());
        if (found.isEmpty()) {
            return ImpressionLog.unknown(serveId, memberId, receivedDate, request.campaignId(), sighting);
        }
        ServeRecord record = found.get();
        Placement placement = new Placement(record.campaignId(), record.storeId(), record.slotType(), record.slotPosition());
        if (!record.memberId().equals(memberId)) {
            return ImpressionLog.notOwner(serveId, memberId, receivedDate, placement, sighting);
        }
        boolean soldOut = adCandidateRepository.existsByIdBusinessDateAndIdCampaignIdAndSoldOutAtIsNotNull(
                receivedDate, record.campaignId());
        return ImpressionLog.valid(serveId, memberId, receivedDate, placement, sighting, soldOut);
    }

    /*
     * 피드의 노출 상한이 읽는 카운터는 트랜잭션이 되돌릴 수 없어 커밋된 뒤에 올린다(장애 처리 가이드 "롤백 안 되는 효과").
     * 커밋 전에 올리면 롤백된 노출까지 세어 상한이 이르게 걸린다.
     * 캠페인 불일치 지표도 여기서 센다. 다시 온 요청과 롤백된 요청은 세지 않는다(#783).
     */
    private void countAfterCommit(LocalDate receivedDate, Long campaignId, boolean campaignMismatch) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                impressionCountRepository.increment(receivedDate, campaignId);
                if (campaignMismatch) {
                    meterRegistry.counter(CAMPAIGN_MISMATCH_METRIC).increment();
                }
            }
        });
    }

    // 롤백된 노출을 세지 않게 커밋된 뒤에 센다
    private void countInvalidAfterCommit(InvalidReason reason) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                meterRegistry.counter(INVALID_METRIC, "reason", reason.name()).increment();
            }
        });
    }
}
