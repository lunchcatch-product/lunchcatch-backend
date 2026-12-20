package com.lunchcatch.campaign.exception;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class PosterErrorCodeTest {

    @Test
    @DisplayName("포스터 오류 코드는 명세의 번호와 상태를 사용한다")
    void 포스터_오류_코드는_명세를_따른다() {
        assertThat(PosterErrorCode.SLOT_CONTRACT_VIOLATION.getCode()).isEqualTo("POSTER-001");
        assertThat(PosterErrorCode.SLOT_CONTRACT_VIOLATION.getHttpStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(PosterErrorCode.POSTER_NOT_SAVED.getCode()).isEqualTo("POSTER-020");
        assertThat(PosterErrorCode.POSTER_NOT_SAVED.getHttpStatus()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(PosterErrorCode.POSTER_UNAVAILABLE.getCode()).isEqualTo("POSTER-021");
        assertThat(PosterErrorCode.POSTER_UNAVAILABLE.getHttpStatus()).isEqualTo(HttpStatus.NOT_FOUND);
    }
}
