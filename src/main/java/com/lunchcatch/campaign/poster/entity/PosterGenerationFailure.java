package com.lunchcatch.campaign.poster.entity;

/*
 * 생성 처리가 실패한 사유다. 요청이 끝난 뒤에 생기는 실패라 HTTP 오류로 보내지 않고
 * 상태 조회 응답의 errorCode 로만 알린다. 코드 문자열은 명세서 오류 코드 표와 같다.
 */
public enum PosterGenerationFailure {
    GENERATION_FAILED("POSTER-032"),
    GENERATION_REJECTED("POSTER-033"),
    TEXT_NOT_REMOVED("POSTER-034"),
    IMAGE_UNSAFE("POSTER-035"),
    CAMPAIGN_NOT_DRAFT("CAMPAIGN-006");

    private final String code;

    PosterGenerationFailure(String code) {
        this.code = code;
    }

    public String code() {
        return code;
    }
}
