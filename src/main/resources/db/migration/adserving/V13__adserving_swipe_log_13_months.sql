/*
 * swipe_log  |  보관 기간을 31일에서 13개월로 늘린다 (#34)
 * 분석이 찜과 패스 수를 자기 사본 대신 이 표에서 받는다. 재집계 보존 범위(13개월) 동안 다시 셀 수 있게 서빙, 노출 기록과 같은 기간을 둔다.
 * 지우는 경계는 LogRetentionService 가 정하고 여기서는 표 설명만 고친다. V1 의 앞 주석은 이미 적용된 파일이라 고치지 않는다.
 */
ALTER TABLE swipe_log
    COMMENT = '(serve_id, 요청 사용자)당 최초 1건. 13개월 보관',
    ALGORITHM = INPLACE,
    LOCK = NONE;
