package com.lunchcatch.adserving.feed.entity;

import com.lunchcatch.global.entity.BaseTimeEntity;
import jakarta.persistence.AttributeOverride;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/*
 * 피드 필터에서 고른 업종 하나다. 0건이면 전체 업종이다.
 * 저장은 피드 필터 API 가 맡고 피드는 읽기만 해서 생성 경로를 두지 않았다. (회원, 업종)마다 하나라는 규칙은 uk_feed_filter_category_member_category 가 갖는다(#156).
 */
@Entity
@Table(name = "feed_filter_category")
@AttributeOverride(name = "id", column = @Column(name = "feed_filter_category_id"))
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class FeedFilterCategory extends BaseTimeEntity {

    @Column(name = "member_id", nullable = false, updatable = false)
    private Long memberId;

    @Column(name = "category_code", nullable = false, updatable = false)
    private String categoryCode;
}
