package com.lunchcatch.adserving.contract;

/*
 * 한 영업일에 회원 하나가 피드 카드에서 찜한 건수다.
 * 가게 상세에서 한 찜은 들어가지 않는다.
 */
public record MemberWishCount(
        Long memberId,
        long wishCount
) {
}
