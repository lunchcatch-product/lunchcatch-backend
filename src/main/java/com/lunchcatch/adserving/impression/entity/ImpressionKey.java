package com.lunchcatch.adserving.impression.entity;

import java.util.Objects;
import java.util.UUID;

/*
 * 노출의 중복 키 (serveId, 요청 사용자)다. 다른 사용자가 먼저 보낸 무효 노출이 원래 사용자의 유효 노출을 막지 못한다(FR-097).
 * 테이블의 PK 는 impression_log_id 이고 이 키는 uk_impression_log_serve_member 가 갖는다(#156).
 * INSERT IGNORE 가 새 PK 를 돌려주지 않아 묶음 저장은 새로 들어간 노출을 이 키로 가린다.
 */
public record ImpressionKey(UUID serveId, Long memberId) {

    public ImpressionKey {
        Objects.requireNonNull(serveId);
        Objects.requireNonNull(memberId);
    }
}
