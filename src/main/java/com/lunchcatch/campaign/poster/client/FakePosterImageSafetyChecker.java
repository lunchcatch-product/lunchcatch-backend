package com.lunchcatch.campaign.poster.client;

import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/*
 * Rekognition 과 AWS 자격 증명이 없는 로컬에서 쓰는 대역이다(#104). 항상 SAFE 를 돌려준다.
 * 배포에서 이 대역이 뜨면 안전 검사가 사라지므로 local 과 test 프로필에서만 뜨게 한다.
 * 그 밖의 프로필은 RekognitionPosterImageSafetyChecker 가 뜨며, 설정으로 이 대역을 켜는 키는 두지 않는다.
 */
@Slf4j
@Component
@Profile({"local", "test"})
public class FakePosterImageSafetyChecker implements PosterImageSafetyChecker {

    @Override
    public PosterImageSafety check(String objectKey) {
        log.info("event=POSTER_FAKE_SAFETY_CHECKER_USED objectKey={}", objectKey);
        return PosterImageSafety.SAFE;
    }
}
