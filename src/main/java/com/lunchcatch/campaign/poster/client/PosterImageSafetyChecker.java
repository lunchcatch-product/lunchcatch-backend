package com.lunchcatch.campaign.poster.client;

// 생성한 이미지의 안전 검사다. 실제 구현은 Rekognition 을 부르고 local 과 test 프로필에서는 항상 SAFE 인 대역이 뜬다(#104).
public interface PosterImageSafetyChecker {

    PosterImageSafety check(String objectKey);
}
