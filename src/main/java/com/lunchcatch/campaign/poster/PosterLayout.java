package com.lunchcatch.campaign.poster;

/*
 * 이미지 생성으로 만든 포스터의 서버 레이아웃이다(#46).
 * 포스터는 점주 앱과 사용자 앱의 틀처럼 A4(210:297)이고, 2:3 으로 만든 생성 이미지를 위아래만 조금 잘라 배경으로 깐다.
 * 아래쪽에 가게명, 할인, 시간 글자 칸을 얹고, 생성 지시가 이미지의 맨 아래 20%만 비워 두게 한다.
 * 음식이 가게명 줄까지 내려와 밝은 음식 위에도 글자가 읽히도록, 그라데이션에 더해 글자에 그림자를 둔다.
 * 슬롯 이름과 규칙은 PosterSlotValidator 를 따라 텍스트 수정과 자동 검수가 그대로 동작한다. 가게명과 할인 칸에는 자식 요소를 두지 않는다.
 */
public final class PosterLayout {

    public static final String HTML = """
            <div style="position:relative;width:100%;aspect-ratio:210/297;overflow:hidden;background:#222;\
            font-family:'Pretendard','Apple SD Gothic Neo','Noto Sans KR',sans-serif;">
            <img data-slot="image" alt="" style="position:absolute;top:0;left:0;">
            <div style="position:absolute;left:0;right:0;bottom:0;padding:10% 7% 8%;color:#fff;\
            background:linear-gradient(to top,rgba(0,0,0,0.72),rgba(0,0,0,0.45) 65%,rgba(0,0,0,0));\
            text-shadow:0 1px 6px rgba(0,0,0,0.7);">
            <h1 data-slot="eventName" style="margin:0;font-size:32px;font-weight:800;line-height:1.25;"></h1>
            <p data-slot="discount" style="margin:10px 0 0;font-size:26px;font-weight:700;line-height:1.3;"></p>
            <p data-slot="period" style="margin:10px 0 0;font-size:16px;opacity:0.9;"></p>
            </div>
            </div>""";

    private PosterLayout() {
    }
}
