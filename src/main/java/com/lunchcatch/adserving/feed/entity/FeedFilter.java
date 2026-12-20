package com.lunchcatch.adserving.feed.entity;

import com.lunchcatch.adserving.engine.FeedSort;
import com.lunchcatch.global.entity.BaseTimeEntity;
import jakarta.persistence.AttributeOverride;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/*
 * 사용자의 피드 필터다. 행이 없으면 거리순이다.
 * 저장은 피드 필터 API 가 맡고 피드는 읽기만 해서 생성 경로를 두지 않았다. 회원마다 하나라는 규칙은 uk_feed_filter_member 가 갖는다(#156).
 */
@Entity
@Table(name = "feed_filter")
@AttributeOverride(name = "id", column = @Column(name = "feed_filter_id"))
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class FeedFilter extends BaseTimeEntity {

    @Column(name = "member_id", nullable = false, updatable = false)
    private Long memberId;

    @Enumerated(EnumType.STRING)
    @Column(name = "sort_type", nullable = false)
    private FeedSort sortType;
}
