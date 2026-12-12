-- ----------------------------------------------------------------------------
-- poster_generation  |  포스터 생성 요청 (#46)
--   점주의 생성 요청을 저장하고, 요청을 받은 API 서버가 커밋 뒤에 바로 처리한다. 상태는 PENDING 에서 RUNNING 을
--   거쳐 SUCCEEDED 나 FAILED 로만 간다. 캠페인당 끝나지 않은 요청이 하나뿐인 것은 캠페인 행 잠금 안에서 확인한다.
--   서버가 내려가 끝나지 않은 채 남은 요청은 배치 서버의 정리 작업이 created_at 으로 찾아 FAILED 로 끝낸다.
-- ----------------------------------------------------------------------------
CREATE TABLE poster_generation (
    poster_generation_id  BIGINT        NOT NULL AUTO_INCREMENT,
    campaign_id           BIGINT        NOT NULL                 COMMENT '캠페인 테이블 참조',
    request_id            VARCHAR(64)   NOT NULL                 COMMENT '클라이언트가 만든 요청 식별자',
    status                VARCHAR(20)   NOT NULL                 COMMENT 'PENDING/RUNNING/SUCCEEDED/FAILED',
    food_image_keys       JSON          NOT NULL                 COMMENT '음식 사진의 객체 키 배열',
    venue_image_keys      JSON          NOT NULL                 COMMENT '매장 사진의 객체 키 배열',
    prompt                TEXT                                   COMMENT '점주가 적은 분위기와 색',
    error_code            VARCHAR(20)                            COMMENT 'FAILED 일 때의 실패 사유 코드',
    started_at            DATETIME(6)                            COMMENT 'RUNNING 으로 바뀐 시각',
    finished_at           DATETIME(6)                            COMMENT '성공이나 실패로 끝난 시각',
    created_at            DATETIME(6)   NOT NULL,
    updated_at            DATETIME(6)   NOT NULL,

    PRIMARY KEY (poster_generation_id),
    UNIQUE KEY uk_poster_generation_request (campaign_id, request_id),
    KEY idx_poster_generation_status (status, created_at),
    KEY idx_poster_generation_campaign_status (campaign_id, status),

    CONSTRAINT fk_poster_generation_campaign FOREIGN KEY (campaign_id) REFERENCES campaign (campaign_id),

    CONSTRAINT chk_poster_generation_failed CHECK (status <> 'FAILED' OR error_code IS NOT NULL)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
