package com.lunchcatch.campaign.poster;

import com.lunchcatch.campaign.exception.CampaignException;
import com.lunchcatch.campaign.exception.PosterErrorCode;
import java.util.Map;
import java.util.Set;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;

/*
 * 포스터 HTML 의 슬롯 규칙이다. 슬롯 4개(eventName, discount, period, image)가 각각 정확히 하나씩 있고 허용된 태그
 * 안에 있어야 한다. 점주가 텍스트와 글자 크기를 고치는 eventName 과 discount 는 자식 요소 없이 글자만 가져야 한다(#884).
 * 어긋나면 POSTER-001 이다. 서버 레이아웃(PosterLayout)이 이 규칙을 지키고, 포스터 수정이 같은 슬롯 이름과 기준을 쓴다.
 * 광고 표시(adLabel)는 포스터에 넣지 않아(#628) 요구하지 않고, 있어도 막지 않는다.
 */
public class PosterSlotValidator {

    private static final Set<String> TEXT_TAGS = Set.of("div", "span", "p", "h1", "h2", "h3", "strong", "em");

    public static final String EVENT_NAME_SLOT = "eventName";
    public static final String DISCOUNT_SLOT = "discount";
    public static final String PERIOD_SLOT = "period";
    public static final String IMAGE_SLOT = "image";

    private static final Map<String, Set<String>> SLOT_TAGS = Map.of(
            EVENT_NAME_SLOT, TEXT_TAGS,
            DISCOUNT_SLOT, TEXT_TAGS,
            PERIOD_SLOT, TEXT_TAGS,
            IMAGE_SLOT, Set.of("img"));

    /*
     * 점주가 텍스트와 글자 크기를 고치는 슬롯이다. 글자 크기를 슬롯 요소의 인라인 font-size 로 바꾸므로, 안에 자식
     * 요소가 있고 그 자식이 자기 크기를 가지면 값이 먹지 않고 텍스트를 바꿀 때 안쪽 꾸밈도 사라진다. period 는 수정하지
     * 않아서 걸지 않는다.
     */
    private static final Set<String> EDITABLE_TEXT_SLOTS = Set.of(EVENT_NAME_SLOT, DISCOUNT_SLOT);

    public void validate(String html) {
        validate(Jsoup.parseBodyFragment(html));
    }

    public void validate(Document document) {
        SLOT_TAGS.forEach((slot, allowedTags) -> {
            Elements found = document.select("[data-slot=" + slot + "]");
            if (found.size() != 1 || !allowedTags.contains(found.first().normalName())
                    || (EDITABLE_TEXT_SLOTS.contains(slot) && !isTextOnly(found.first()))) {
                throw new CampaignException(PosterErrorCode.SLOT_CONTRACT_VIOLATION);
            }
        });
    }

    // 슬롯 요소가 자식 요소 없이 글자만 갖는지 본다. 포스터 수정도 같은 기준으로 슬롯을 거른다.
    public static boolean isTextOnly(Element slot) {
        return slot.children().isEmpty();
    }
}
