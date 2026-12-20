package com.lunchcatch.analytics.batch;

/*
 * 하루 회원 지표다. 신규, 누적, 탈퇴, 정지는 회원 집계 조회가 주고 활성 회원은 광고 서빙의 유효 노출 회원과
 * event_log 의 노출이 아닌 이벤트 회원을 합쳐 센다.
 * 정지 회원은 그날 말에 정지 상태인 회원 수다.
 */
public record MemberMetrics(
        long newMemberCount,
        long cumulativeMemberCount,
        long withdrawnCount,
        long activeMemberCount,
        long suspendedCount
) {
}
