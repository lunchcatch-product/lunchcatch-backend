package com.lunchcatch.adserving.engine.job;

import com.lunchcatch.adserving.engine.service.CandidateBudgetService;
import java.time.Clock;
import java.time.LocalDate;
import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/*
 * 1시간마다 당일 광고 후보의 예약액과 단가를 정산에서 다시 읽는다(#837).
 * 충전 재예약은 정산의 이벤트로 바로 반영되고(#1540), 이 작업은 DB 를 직접 고친 것처럼 이벤트 없이 바뀐 값을 메운다.
 * 10분마다 후보 전부를 다시 쓰던 때는 그 쓰기가 노출 릴레이와 DB 를 다퉈 발행 지연이 튀었다(#1502).
 * batch_execution_log 로 점유하지 않는다. 같은 값을 덮어쓰기만 해서 배치 서버 두 대가 함께 돌아도 결과가 같다.
 * 그 표는 영업일마다 한 행이라 1시간마다의 실행을 남길 수도 없다.
 * 시간대를 값으로 적는다. 서버 기본 시간대로 두면 컨테이너가 UTC 로 뜨는 순간 영업일이 어긋난다.
 */
@Component
@RequiredArgsConstructor
public class CandidateBudgetRefreshJob {

    private final CandidateBudgetService candidateBudgetService;
    private final Clock clock;

    @Scheduled(cron = "0 0 * * * *", zone = "Asia/Seoul")
    public void refresh() {
        candidateBudgetService.refresh(LocalDate.now(clock));
    }
}
