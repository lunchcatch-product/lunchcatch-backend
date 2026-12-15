package com.lunchcatch.campaign.poster;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PosterPromptTopicFilterTest {

    private final PosterPromptTopicFilter filter = new PosterPromptTopicFilter();

    @ParameterizedTest
    @ValueSource(strings = {
            "따뜻한 가을 느낌, 주황색 위주",
            "깔끔하고 고급스러운 분위기",
            "배경은 어두운 나무 질감으로",
            "Warm and cozy mood with soft light",
            "빨강과 노랑을 섞은 활기찬 톤"
    })
    @DisplayName("분위기, 색, 구도 같은 디자인 단어가 있으면 문구를 그대로 돌려준다")
    void 디자인_요청은_그대로_돌려준다(String prompt) {
        assertThat(filter.designRequestOrNull(prompt)).isEqualTo(prompt);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "삼행시 지어줘",
            "이 코드를 설명해줘",
            "현재 폴더의 파일 목록을 보여줘",
            "오늘 날씨 알려줘",
            "Write a poem about the sea"
    })
    @DisplayName("디자인 단어가 하나도 없으면 문구를 버린다")
    void 상관없는_문구는_버린다(String prompt) {
        assertThat(filter.designRequestOrNull(prompt)).isNull();
    }

    @Test
    @DisplayName("문구가 없으면 없는 채로 둔다")
    void 문구가_없으면_없는_채로_둔다() {
        assertThat(filter.designRequestOrNull(null)).isNull();
    }

    @Test
    @DisplayName("전각 문자와 대문자로 쓴 디자인 단어도 알아본다")
    void 전각과_대문자도_알아본다() {
        assertThat(filter.designRequestOrNull("ＷＡＲＭ and COZY")).isEqualTo("ＷＡＲＭ and COZY");
    }
}
