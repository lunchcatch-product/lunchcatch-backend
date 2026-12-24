package com.lunchcatch.campaign.poster.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.lunchcatch.campaign.contract.CampaignStatus;
import com.lunchcatch.campaign.contract.DiscountTargetType;
import com.lunchcatch.campaign.contract.DiscountType;
import com.lunchcatch.campaign.contract.TargetGender;
import com.lunchcatch.campaign.contract.AgeGroup;
import com.lunchcatch.campaign.entity.Campaign;
import com.lunchcatch.campaign.exception.CampaignErrorCode;
import com.lunchcatch.campaign.exception.CampaignException;
import com.lunchcatch.campaign.exception.PosterErrorCode;
import com.lunchcatch.campaign.poster.dto.PosterImagePrepareUploadResponse;
import com.lunchcatch.campaign.poster.entity.Poster;
import com.lunchcatch.campaign.poster.repository.PosterRepository;
import com.lunchcatch.campaign.repository.CampaignRepository;
import com.lunchcatch.global.entity.BaseTimeEntity;
import com.lunchcatch.global.exception.CommonErrorCode;
import com.lunchcatch.owner.contract.OwnerAccountStatus;
import com.lunchcatch.owner.contract.OwnerStatusQuery;
import com.lunchcatch.store.contract.StoreInfo;
import com.lunchcatch.store.contract.StoreMenuInfo;
import com.lunchcatch.store.contract.StoreMenuQueryResult;
import com.lunchcatch.store.contract.StoreQueryService;
import java.lang.reflect.Field;
import java.net.URL;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.PresignedPutObjectRequest;
import software.amazon.awssdk.services.s3.presigner.model.PutObjectPresignRequest;

@ExtendWith(MockitoExtension.class)
class PosterUploadServiceTest {

    private static final Long OWNER_ID = 7L;
    private static final Long STORE_ID = 20L;
    private static final Long CAMPAIGN_ID = 501L;
    private static final String OBJECT_KEY = "campaigns/501/poster/upload-1.jpg";

    @Mock private CampaignRepository campaignRepository;
    @Mock private PosterRepository posterRepository;
    @Mock private StoreQueryService storeQueryService;
    @Mock private OwnerStatusQuery ownerStatusQuery;
    @Mock private S3Presigner s3Presigner;
    @Mock private S3Client s3Client;
    @Mock private PresignedPutObjectRequest presignedPutObjectRequest;

    private PosterUploadService service;

    private final List<ListAppender<ILoggingEvent>> attachedAppenders = new java.util.ArrayList<>();

    private ListAppender<ILoggingEvent> attachLogAppender() {
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        ((Logger) LoggerFactory.getLogger(PosterUploadService.class)).addAppender(appender);
        attachedAppenders.add(appender);
        return appender;
    }

    @AfterEach
    void detachLogAppenders() {
        Logger logger = (Logger) LoggerFactory.getLogger(PosterUploadService.class);
        attachedAppenders.forEach(logger::detachAppender);
        attachedAppenders.clear();
    }

    @BeforeEach
    void setUp() {
        service = new PosterUploadService(
                campaignRepository, posterRepository, storeQueryService, ownerStatusQuery,
                s3Presigner, s3Client, "https://cdn.example.com");
        try {
            Field bucketField = PosterUploadService.class.getDeclaredField("mediaBucket");
            bucketField.setAccessible(true);
            bucketField.set(service, "test-media-bucket");
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }

        lenient().when(ownerStatusQuery.findCurrentStatus(OWNER_ID)).thenReturn(Optional.of(OwnerAccountStatus.ACTIVE));
    }

    @Test
    @DisplayName("허용하지 않는 파일 형식이면 거부한다")
    void 허용하지_않는_형식이면_거부한다() {
        assertThatThrownBy(() -> service.prepareImageUpload(OWNER_ID, CAMPAIGN_ID, "image/gif", 1000L))
                .isInstanceOfSatisfying(CampaignException.class, e ->
                        assertThat(e.getErrorCode()).isEqualTo(PosterErrorCode.POSTER_IMAGE_CONTENT_TYPE_NOT_ALLOWED));
    }

    @Test
    @DisplayName("10MB를 넘는 파일 크기면 거부한다")
    void 파일_크기_상한을_넘으면_거부한다() {
        assertThatThrownBy(() -> service.prepareImageUpload(OWNER_ID, CAMPAIGN_ID, "image/jpeg", 10_485_761L))
                .isInstanceOfSatisfying(CampaignException.class, e ->
                        assertThat(e.getErrorCode()).isEqualTo(PosterErrorCode.POSTER_IMAGE_FILE_TOO_LARGE));
    }

    @Test
    @DisplayName("ACTIVE가 아닌 점주는 업로드 준비를 거부한다")
    void ACTIVE가_아닌_점주는_준비를_거부한다() {
        when(ownerStatusQuery.findCurrentStatus(OWNER_ID)).thenReturn(Optional.of(OwnerAccountStatus.ONBOARDING));

        assertThatThrownBy(() -> service.prepareImageUpload(OWNER_ID, CAMPAIGN_ID, "image/jpeg", 1000L))
                .isInstanceOfSatisfying(CampaignException.class, e ->
                        assertThat(e.getErrorCode()).isEqualTo(CampaignErrorCode.OWNER_NOT_ACTIVE));
    }

    @Test
    @DisplayName("캠페인이 없거나 본인 소유가 아니면 업로드 준비를 거부한다")
    void 캠페인이_없으면_준비를_거부한다() {
        when(campaignRepository.findById(CAMPAIGN_ID)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.prepareImageUpload(OWNER_ID, CAMPAIGN_ID, "image/jpeg", 1000L))
                .isInstanceOfSatisfying(CampaignException.class, e ->
                        assertThat(e.getErrorCode()).isEqualTo(CampaignErrorCode.CAMPAIGN_NOT_OWNED));
    }

    @Test
    @DisplayName("캠페인이 DRAFT가 아니면 업로드 준비를 거부한다")
    void DRAFT가_아니면_준비를_거부한다() {
        when(campaignRepository.findById(CAMPAIGN_ID)).thenReturn(Optional.of(draftCampaign(CampaignStatus.ACTIVE)));

        assertThatThrownBy(() -> service.prepareImageUpload(OWNER_ID, CAMPAIGN_ID, "image/jpeg", 1000L))
                .isInstanceOfSatisfying(CampaignException.class, e ->
                        assertThat(e.getErrorCode()).isEqualTo(CampaignErrorCode.CAMPAIGN_STATE_NOT_ALLOWED));
    }

    @Test
    @DisplayName("집행 기간이 비어 있어도 업로드 준비가 통과한다(#763, 등록 순서가 포스터 다음에 집행 기간이다)")
    void 집행_기간이_없어도_준비가_통과한다() throws Exception {
        when(campaignRepository.findById(CAMPAIGN_ID)).thenReturn(Optional.of(draftCampaignWithoutPeriod()));
        when(s3Presigner.presignPutObject(any(PutObjectPresignRequest.class))).thenReturn(presignedPutObjectRequest);
        when(presignedPutObjectRequest.url()).thenReturn(new URL("https://example.com/presigned"));

        PosterImagePrepareUploadResponse response =
                service.prepareImageUpload(OWNER_ID, CAMPAIGN_ID, "image/jpeg", 1000L);

        assertThat(response.uploadUrl()).isEqualTo("https://example.com/presigned");
    }

    @Test
    @DisplayName("정상이면 objectKey와 presigned URL을 돌려준다")
    void 정상이면_업로드_URL을_돌려준다() throws Exception {
        when(campaignRepository.findById(CAMPAIGN_ID)).thenReturn(Optional.of(draftCampaign(CampaignStatus.DRAFT)));
        when(s3Presigner.presignPutObject(any(PutObjectPresignRequest.class))).thenReturn(presignedPutObjectRequest);
        when(presignedPutObjectRequest.url()).thenReturn(new URL("https://example.com/presigned"));

        PosterImagePrepareUploadResponse response =
                service.prepareImageUpload(OWNER_ID, CAMPAIGN_ID, "image/jpeg", 1000L);

        assertThat(response.uploadUrl()).isEqualTo("https://example.com/presigned");
        assertThat(response.objectKey()).startsWith("campaigns/" + CAMPAIGN_ID + "/poster/").endsWith(".jpg");
    }

    @Test
    @DisplayName("업로드된 사진이 허용되지 않는 형식이면 거부한다")
    void 업로드된_파일_형식이_허용되지_않으면_거부한다() {
        when(s3Client.headObject(any(HeadObjectRequest.class)))
                .thenReturn(HeadObjectResponse.builder().contentType("application/pdf").contentLength(1000L).build());

        assertThatThrownBy(() -> service.verifyUploadedPhoto(CAMPAIGN_ID, OBJECT_KEY))
                .isInstanceOfSatisfying(CampaignException.class, e ->
                        assertThat(e.getErrorCode()).isEqualTo(PosterErrorCode.POSTER_IMAGE_CONTENT_TYPE_NOT_ALLOWED));
    }

    @Test
    @DisplayName("업로드된 사진이 10MB를 넘으면 거부한다")
    void 업로드된_파일이_너무_크면_거부한다() {
        when(s3Client.headObject(any(HeadObjectRequest.class)))
                .thenReturn(HeadObjectResponse.builder().contentType("image/jpeg").contentLength(10_485_761L).build());

        assertThatThrownBy(() -> service.verifyUploadedPhoto(CAMPAIGN_ID, OBJECT_KEY))
                .isInstanceOfSatisfying(CampaignException.class, e ->
                        assertThat(e.getErrorCode()).isEqualTo(PosterErrorCode.POSTER_IMAGE_FILE_TOO_LARGE));
    }

    @Test
    @DisplayName("집행 기간이 비어 있어도 쿠폰 사용 시간으로 기간 글자를 만든다(#763)")
    void 집행_기간이_없어도_기간_글자를_만든다() {
        when(campaignRepository.findById(CAMPAIGN_ID)).thenReturn(Optional.of(draftCampaignWithoutPeriod()));
        givenStore();

        assertThat(service.textsFor(CAMPAIGN_ID).period()).isEqualTo("매일 12:00 ~ 13:30");
    }

    @Test
    @DisplayName("가게를 찾지 못하면 내부 오류로 거부한다")
    void 가게를_찾지_못하면_내부_오류로_거부한다() {
        when(campaignRepository.findById(CAMPAIGN_ID)).thenReturn(Optional.of(draftCampaign(CampaignStatus.DRAFT)));
        when(storeQueryService.findAllById(List.of(STORE_ID))).thenReturn(List.of());

        assertThatThrownBy(() -> service.textsFor(CAMPAIGN_ID))
                .isInstanceOfSatisfying(CampaignException.class, e ->
                        assertThat(e.getErrorCode()).isEqualTo(CommonErrorCode.INTERNAL_ERROR));
    }

    @Test
    @DisplayName("메뉴를 찾지 못하면 내부 오류로 거부한다")
    void 메뉴를_찾지_못하면_내부_오류로_거부한다() {
        when(campaignRepository.findById(CAMPAIGN_ID)).thenReturn(Optional.of(menuDiscountCampaign()));
        givenStore();
        when(storeQueryService.findMenusByIdIn(List.of(42L))).thenReturn(new StoreMenuQueryResult(List.of(), List.of()));
        ListAppender<ILoggingEvent> appender = attachLogAppender();

        assertThatThrownBy(() -> service.textsFor(CAMPAIGN_ID))
                .isInstanceOfSatisfying(CampaignException.class, e ->
                        assertThat(e.getErrorCode()).isEqualTo(CommonErrorCode.INTERNAL_ERROR));

        assertThat(appender.list).extracting(ILoggingEvent::getFormattedMessage)
                .anyMatch(message -> message.contains("event=POSTER_MENU_NOT_FOUND"))
                .noneMatch(message -> message.contains("event=POSTER_MENU_IMAGE_INVALID"));
    }

    @Test
    @DisplayName("메뉴의 이미지 데이터 오류는 메뉴 없음과 다른 이벤트로 로그를 남기고 같은 내부 오류로 거부한다(#851)")
    void 메뉴의_데이터_오류가_있으면_내부_오류로_포스터_생성을_거부한다() {
        when(campaignRepository.findById(CAMPAIGN_ID)).thenReturn(Optional.of(menuDiscountCampaign()));
        givenStore();
        when(storeQueryService.findMenusByIdIn(List.of(42L)))
                .thenReturn(new StoreMenuQueryResult(List.of(), List.of(42L)));
        ListAppender<ILoggingEvent> appender = attachLogAppender();

        assertThatThrownBy(() -> service.textsFor(CAMPAIGN_ID))
                .isInstanceOfSatisfying(CampaignException.class, e ->
                        assertThat(e.getErrorCode()).isEqualTo(CommonErrorCode.INTERNAL_ERROR));

        assertThat(appender.list).extracting(ILoggingEvent::getFormattedMessage)
                .anyMatch(message -> message.contains("event=POSTER_MENU_IMAGE_INVALID"))
                .noneMatch(message -> message.contains("event=POSTER_MENU_NOT_FOUND"));
    }

    @Test
    @DisplayName("서버 레이아웃의 이미지 스타일은 유지하고 크기 보정 스타일을 한 번만 더한다(#731)")
    void 레이아웃의_이미지_스타일에_크기_보정_스타일을_더한다() {
        when(posterRepository.findByCampaignId(CAMPAIGN_ID)).thenReturn(Optional.empty());
        when(posterRepository.save(any(Poster.class))).thenAnswer(invocation -> invocation.getArgument(0));

        service.saveGeneratedPoster(CAMPAIGN_ID, texts("분식집", "전체 메뉴 10원 할인", "매일 12:00 ~ 13:30"), OBJECT_KEY);

        org.mockito.ArgumentCaptor<Poster> saved = org.mockito.ArgumentCaptor.forClass(Poster.class);
        verify(posterRepository).save(saved.capture());
        String style = imageStyle(saved.getValue().getHtmlContent());
        assertThat(style).contains("position:absolute")
                .contains("width:100%").contains("height:100%").contains("min-height:0").contains("object-fit:cover");
        assertThat(style.split("width:", -1)).hasSize(2);
    }

    @Test
    @DisplayName("메뉴 할인이면 메뉴명을 넣어 할인 글자를 만든다")
    void 메뉴_할인이면_메뉴명을_넣는다() {
        when(campaignRepository.findById(CAMPAIGN_ID)).thenReturn(Optional.of(menuDiscountCampaign()));
        givenStore();
        when(storeQueryService.findMenusByIdIn(List.of(42L)))
                .thenReturn(new StoreMenuQueryResult(List.of(new StoreMenuInfo(42L, STORE_ID, "menu.jpg", "제육볶음", 9000L)), List.of()));

        assertThat(service.textsFor(CAMPAIGN_ID).discount()).isEqualTo("제육볶음 3000원 할인");
    }

    /*
     * ALL(전체 메뉴)은 AMOUNT만 허용해 "원" 문구만 남았다(#431). MENU(특정 메뉴)는
     * PERCENT를 여전히 허용해, 할인 문구의 "%" 분기(formatDiscount)는 이 경로로만 확인된다.
     */
    @Test
    @DisplayName("메뉴 할인이 PERCENT면 할인율 글자를 만든다")
    void 메뉴_할인이_PERCENT면_할인율_문구를_만든다() {
        when(campaignRepository.findById(CAMPAIGN_ID)).thenReturn(Optional.of(menuPercentDiscountCampaign()));
        givenStore();
        when(storeQueryService.findMenusByIdIn(List.of(42L)))
                .thenReturn(new StoreMenuQueryResult(List.of(new StoreMenuInfo(42L, STORE_ID, "menu.jpg", "제육볶음", 9000L)), List.of()));

        assertThat(service.textsFor(CAMPAIGN_ID).discount()).isEqualTo("제육볶음 15% 할인");
    }

    private static final String EDITED_SLOT_VALUES =
            "{\"eventName\":{\"type\":\"text\",\"value\":\"새 이름\",\"baseText\":\"옛이름\",\"fontSizePx\":40},"
                    + "\"discount\":{\"type\":\"text\",\"value\":\"옛 문구 오늘만\",\"baseText\":\"옛 문구\","
                    + "\"suffix\":\"오늘만\",\"fontSizePx\":20}}";

    @Test
    @DisplayName("생성 포스터를 다시 만들면 고친 가게명과 할인 추가 텍스트, 글자 크기를 이어받고 기본 문구는 새로 만든다(#884)")
    void 생성_포스터를_다시_만들면_수정을_유지한다() {
        Poster existing = Poster.create(CAMPAIGN_ID, "old title", EDITED_SLOT_VALUES, "old html", "old-key");
        when(posterRepository.findByCampaignId(CAMPAIGN_ID)).thenReturn(Optional.of(existing));

        service.saveGeneratedPoster(CAMPAIGN_ID, texts("분식집", "전체 메뉴 10원 할인", "매일 12:00 ~ 13:30"), OBJECT_KEY);

        org.jsoup.nodes.Document document = org.jsoup.Jsoup.parseBodyFragment(existing.getHtmlContent());
        org.jsoup.nodes.Element eventName = document.selectFirst("[data-slot=eventName]");
        org.jsoup.nodes.Element discount = document.selectFirst("[data-slot=discount]");
        assertThat(eventName.text()).isEqualTo("새 이름");
        assertThat(eventName.attr("style")).contains("font-size:40px");
        assertThat(discount.text()).isEqualTo("전체 메뉴 10원 할인 오늘만");
        assertThat(discount.attr("style")).contains("font-size:20px");
        assertThat(existing.getSlotValues()).contains("\"baseText\":\"분식집\"")
                .contains("\"baseText\":\"전체 메뉴 10원 할인\"").contains("\"suffix\":\"오늘만\"");
    }

    @ParameterizedTest
    @ValueSource(strings = {"campaigns/501/poster/generated/30-1.png", "campaigns/501/poster/own-photo.jpg"})
    @DisplayName("덮어써도 이전 이미지를 바로 지우지 않는다. 점주 사진이든 생성 이미지든 S3 를 부르지 않고 정리 작업이 보관 기간 뒤에 지운다")
    void 덮어써도_이전_이미지를_바로_지우지_않는다(String previousKey) {
        Poster existing = Poster.create(CAMPAIGN_ID, "old title", EDITED_SLOT_VALUES, "old html", previousKey);
        when(posterRepository.findByCampaignId(CAMPAIGN_ID)).thenReturn(Optional.of(existing));

        service.saveGeneratedPoster(CAMPAIGN_ID, texts("분식집", "전체 메뉴 10원 할인", "매일 12:00 ~ 13:30"), OBJECT_KEY);

        assertThat(existing.getImageObjectKey()).isEqualTo(OBJECT_KEY);
        verifyNoInteractions(s3Client);
    }

    @Test
    @DisplayName("수정하지 않은 가게명은 다시 만들 때 지금의 가게 이름을 따른다(#884)")
    void 수정하지_않은_가게명은_가게_이름을_따른다() {
        String untouched = "{\"eventName\":{\"type\":\"text\",\"value\":\"옛이름\",\"baseText\":\"옛이름\"}}";
        Poster existing = Poster.create(CAMPAIGN_ID, "old title", untouched, "old html", "old-key");
        when(posterRepository.findByCampaignId(CAMPAIGN_ID)).thenReturn(Optional.of(existing));

        service.saveGeneratedPoster(CAMPAIGN_ID, texts("분식집", "전체 메뉴 10원 할인", "매일 12:00 ~ 13:30"), OBJECT_KEY);

        assertThat(org.jsoup.Jsoup.parseBodyFragment(existing.getHtmlContent())
                .selectFirst("[data-slot=eventName]").text()).isEqualTo("분식집");
    }

    @Test
    @DisplayName("생성 요청의 사진이 다른 캠페인의 키면 headObject 를 부르지 않고 POSTER-019 로 거부한다")
    void 생성_요청의_사진이_다른_캠페인의_키면_거부한다() {
        assertThatThrownBy(() -> service.verifyUploadedPhoto(CAMPAIGN_ID, "campaigns/999/poster/a.jpg"))
                .isInstanceOfSatisfying(CampaignException.class, e ->
                        assertThat(e.getErrorCode()).isEqualTo(PosterErrorCode.POSTER_IMAGE_OBJECT_KEY_INVALID));
        verify(s3Client, never()).headObject(any(HeadObjectRequest.class));
    }

    @Test
    @DisplayName("서버가 만든 생성 이미지의 키를 사진으로 넘기면 headObject 를 부르지 않고 POSTER-019 로 거부한다")
    void 생성_이미지의_키를_사진으로_넘기면_거부한다() {
        String generatedKey = "campaigns/" + CAMPAIGN_ID + "/poster/generated/31-1.png";

        assertThatThrownBy(() -> service.verifyUploadedPhoto(CAMPAIGN_ID, generatedKey))
                .isInstanceOfSatisfying(CampaignException.class, e ->
                        assertThat(e.getErrorCode()).isEqualTo(PosterErrorCode.POSTER_IMAGE_OBJECT_KEY_INVALID));
        verify(s3Client, never()).headObject(any(HeadObjectRequest.class));
    }

    @Test
    @DisplayName("키 범위만 보는 검사는 이 캠페인의 키를 S3 를 부르지 않고 통과시킨다 (#106)")
    void 키_범위_검사는_이_캠페인의_키를_통과시킨다() {
        service.validatePhotoKey(CAMPAIGN_ID, OBJECT_KEY);

        verifyNoInteractions(s3Client);
    }

    @Test
    @DisplayName("키 범위만 보는 검사는 다른 캠페인의 키를 POSTER-019 로 거부한다 (#106)")
    void 키_범위_검사는_다른_캠페인의_키를_거부한다() {
        assertThatThrownBy(() -> service.validatePhotoKey(CAMPAIGN_ID, "campaigns/999/poster/a.jpg"))
                .isInstanceOfSatisfying(CampaignException.class, e ->
                        assertThat(e.getErrorCode()).isEqualTo(PosterErrorCode.POSTER_IMAGE_OBJECT_KEY_INVALID));
        verifyNoInteractions(s3Client);
    }

    @Test
    @DisplayName("생성 요청의 사진이 올라가 있지 않으면 POSTER-016 으로 거부한다")
    void 생성_요청의_사진이_없으면_거부한다() {
        when(s3Client.headObject(any(HeadObjectRequest.class)))
                .thenThrow(S3Exception.builder().statusCode(404).build());

        assertThatThrownBy(() -> service.verifyUploadedPhoto(CAMPAIGN_ID, OBJECT_KEY))
                .isInstanceOfSatisfying(CampaignException.class, e ->
                        assertThat(e.getErrorCode()).isEqualTo(PosterErrorCode.POSTER_IMAGE_NOT_UPLOADED));
    }

    @Test
    @DisplayName("생성 포스터의 글자는 가게 이름, 쿠폰 조건의 할인, 쿠폰 사용 시간이다")
    void 생성_포스터의_글자를_만든다() {
        Campaign campaign = draftCampaign(CampaignStatus.DRAFT);
        when(campaignRepository.findById(CAMPAIGN_ID)).thenReturn(Optional.of(campaign));
        when(storeQueryService.findAllById(List.of(STORE_ID)))
                .thenReturn(List.of(new StoreInfo(STORE_ID, "분식집", "store.jpg", 37.5, 127.0)));

        PosterUploadService.PosterTexts texts = service.textsFor(CAMPAIGN_ID);

        assertThat(texts).isEqualTo(texts("분식집", "전체 메뉴 10원 할인", "매일 12:00 ~ 13:30"));
        assertThat(texts.madeFrom(campaign)).isTrue();
    }

    @Test
    @DisplayName("글자를 만든 뒤 할인, 대상 메뉴, 사용 시간 중 하나라도 바뀐 캠페인과는 맞지 않는다")
    void 쿠폰_조건이_바뀌면_글자와_맞지_않는다() throws Exception {
        PosterUploadService.PosterTexts texts = texts("분식집", "전체 메뉴 10원 할인", "매일 12:00 ~ 13:30");
        Campaign changed = draftCampaign(CampaignStatus.DRAFT);
        Field discountValue = Campaign.class.getDeclaredField("discountValue");
        discountValue.setAccessible(true);
        discountValue.set(changed, 20);

        assertThat(texts.madeFrom(changed)).isFalse();
    }

    @Test
    @DisplayName("생성 포스터의 글자를 만들 때 캠페인이 없으면 CAMPAIGN-005 이다")
    void 글자를_만들_캠페인이_없으면_거부한다() {
        when(campaignRepository.findById(CAMPAIGN_ID)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.textsFor(CAMPAIGN_ID))
                .isInstanceOfSatisfying(CampaignException.class, e ->
                        assertThat(e.getErrorCode()).isEqualTo(CampaignErrorCode.CAMPAIGN_NOT_OWNED));
    }

    @Test
    @DisplayName("생성 이미지로 처음 만든 포스터는 템플릿 없이 서버 레이아웃에 글자와 이미지를 채운다")
    void 생성_이미지로_포스터를_만든다() {
        when(posterRepository.findByCampaignId(CAMPAIGN_ID)).thenReturn(Optional.empty());
        when(posterRepository.save(any(Poster.class))).thenAnswer(invocation -> invocation.getArgument(0));
        String generatedKey = "campaigns/501/poster/generated/7-1.png";

        service.saveGeneratedPoster(CAMPAIGN_ID,
                texts("분식집", "전체 메뉴 10원 할인", "매일 12:00 ~ 13:30"), generatedKey);

        org.mockito.ArgumentCaptor<Poster> saved = org.mockito.ArgumentCaptor.forClass(Poster.class);
        verify(posterRepository).save(saved.capture());
        Poster poster = saved.getValue();
        assertThat(poster.getTitle()).isEqualTo("분식집");
        assertThat(poster.getImageObjectKey()).isEqualTo(generatedKey);
        org.jsoup.nodes.Document html = org.jsoup.Jsoup.parseBodyFragment(poster.getHtmlContent());
        assertThat(html.selectFirst("[data-slot=eventName]").text()).isEqualTo("분식집");
        assertThat(html.selectFirst("[data-slot=discount]").text()).isEqualTo("전체 메뉴 10원 할인");
        assertThat(html.selectFirst("[data-slot=period]").text()).isEqualTo("매일 12:00 ~ 13:30");
        assertThat(html.selectFirst("[data-slot=image]").attr("src"))
                .isEqualTo("https://cdn.example.com/" + generatedKey);
    }

    @Test
    @DisplayName("앞 포스터도 생성으로 만든 것이면 점주가 고친 가게명과 글자 크기를 이어받는다")
    void 생성_포스터를_다시_만들면_고친_텍스트를_이어받는다() {
        String edited = "{\"eventName\":{\"type\":\"text\",\"value\":\"점심 특가\",\"baseText\":\"분식집\","
                + "\"fontSizePx\":40},\"discount\":{\"type\":\"text\",\"value\":\"x\",\"baseText\":\"x\"}}";
        Poster existing = Poster.create(CAMPAIGN_ID, "분식집", edited, "old html", "old-key");
        when(posterRepository.findByCampaignId(CAMPAIGN_ID)).thenReturn(Optional.of(existing));

        service.saveGeneratedPoster(CAMPAIGN_ID,
                texts("분식집", "전체 메뉴 10원 할인", "매일 12:00 ~ 13:30"), "new-key");

        org.jsoup.nodes.Element eventName = org.jsoup.Jsoup.parseBodyFragment(existing.getHtmlContent())
                .selectFirst("[data-slot=eventName]");
        assertThat(eventName.text()).isEqualTo("점심 특가");
        assertThat(eventName.attr("style")).contains("font-size:40px");
        assertThat(existing.getImageObjectKey()).isEqualTo("new-key");
        verify(posterRepository, never()).save(any(Poster.class));
    }

    @Test
    @DisplayName("쿠폰 조건을 바꾸면 생성 포스터의 할인과 시간 글자만 새 조건으로 채우고 고친 글자와 이미지는 그대로 둔다")
    void 쿠폰_조건으로_생성_포스터의_글자를_다시_채운다() {
        String edited = "{\"eventName\":{\"type\":\"text\",\"value\":\"점심 특가\",\"baseText\":\"분식집\","
                + "\"fontSizePx\":40},\"discount\":{\"type\":\"text\",\"value\":\"전체 메뉴 2000원 할인 음료 무료\","
                + "\"baseText\":\"전체 메뉴 2000원 할인\",\"suffix\":\"음료 무료\",\"fontSizePx\":30},"
                + "\"period\":{\"type\":\"text\",\"value\":\"매일 11:30 ~ 13:00\"}}";
        Poster existing = Poster.create(CAMPAIGN_ID, "분식집", edited, "old html", "generated-key");
        when(posterRepository.findByCampaignId(CAMPAIGN_ID)).thenReturn(Optional.of(existing));
        Campaign campaign = draftCampaign(CampaignStatus.DRAFT);
        setIdUnchecked(campaign, CAMPAIGN_ID);

        service.refillCouponTexts(campaign, null);

        org.jsoup.nodes.Document html = org.jsoup.Jsoup.parseBodyFragment(existing.getHtmlContent());
        assertThat(html.selectFirst("[data-slot=discount]").text()).isEqualTo("전체 메뉴 10원 할인 음료 무료");
        assertThat(html.selectFirst("[data-slot=discount]").attr("style")).contains("font-size:30px");
        assertThat(html.selectFirst("[data-slot=period]").text()).isEqualTo("매일 12:00 ~ 13:30");
        assertThat(html.selectFirst("[data-slot=eventName]").text()).isEqualTo("점심 특가");
        assertThat(html.selectFirst("[data-slot=eventName]").attr("style")).contains("font-size:40px");
        assertThat(html.selectFirst("[data-slot=image]").attr("src")).isEqualTo("https://cdn.example.com/generated-key");
        assertThat(existing.getImageObjectKey()).isEqualTo("generated-key");
        assertThat(existing.getTitle()).isEqualTo("분식집");
        verifyNoInteractions(storeQueryService);
    }

    @Test
    @DisplayName("메뉴 할인이면 부르는 쪽이 넘긴 메뉴 이름으로 할인 글자를 채우고 메뉴를 다시 조회하지 않는다")
    void 메뉴_할인이면_넘겨받은_메뉴_이름으로_채운다() {
        String slots = "{\"eventName\":{\"type\":\"text\",\"value\":\"분식집\",\"baseText\":\"분식집\"}}";
        Poster existing = Poster.create(CAMPAIGN_ID, "분식집", slots, "old html", "generated-key");
        when(posterRepository.findByCampaignId(CAMPAIGN_ID)).thenReturn(Optional.of(existing));
        Campaign campaign = menuDiscountCampaign();
        setIdUnchecked(campaign, CAMPAIGN_ID);

        service.refillCouponTexts(campaign, "제육볶음");

        assertThat(org.jsoup.Jsoup.parseBodyFragment(existing.getHtmlContent())
                .selectFirst("[data-slot=discount]").text()).isEqualTo("제육볶음 3000원 할인");
        verifyNoInteractions(storeQueryService);
    }

    @Test
    @DisplayName("포스터가 없으면 쿠폰 조건이 바뀌어도 포스터를 만들지 않는다")
    void 포스터가_없으면_글자를_다시_채우지_않는다() {
        Campaign campaign = draftCampaign(CampaignStatus.DRAFT);
        setIdUnchecked(campaign, CAMPAIGN_ID);
        when(posterRepository.findByCampaignId(CAMPAIGN_ID)).thenReturn(Optional.empty());

        service.refillCouponTexts(campaign, null);

        verify(posterRepository, never()).save(any(Poster.class));
    }

    private void givenStore() {
        when(storeQueryService.findAllById(List.of(STORE_ID)))
                .thenReturn(List.of(new StoreInfo(STORE_ID, "분식집", "store.jpg", 37.5, 127.0)));
    }

    private String imageStyle(String html) {
        return org.jsoup.Jsoup.parseBodyFragment(html).selectFirst("[data-slot=image]").attr("style");
    }

    private PosterUploadService.PosterTexts texts(String eventName, String discount, String period) {
        return new PosterUploadService.PosterTexts(eventName, discount, period,
                PosterUploadService.CouponCondition.of(draftCampaign(CampaignStatus.DRAFT)));
    }

    private Campaign draftCampaign(CampaignStatus status) {
        Campaign campaign = Campaign.create(
                OWNER_ID, STORE_ID,
                DiscountTargetType.ALL, DiscountType.AMOUNT, 10, null,
                50, LocalTime.of(12, 0), LocalTime.of(13, 30), "1234",
                null, null,
                1000, TargetGender.ALL, List.of(AgeGroup.AGE_20S),
                10000L, LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 31),
                LocalDateTime.now());
        setStatus(campaign, status);
        return campaign;
    }

    // 캠페인 등록 1단계만 끝낸 DRAFT는 집행 기간이 비어 있을 수 있다.
    private Campaign draftCampaignWithoutPeriod() {
        return Campaign.create(
                OWNER_ID, STORE_ID,
                DiscountTargetType.ALL, DiscountType.AMOUNT, 10, null,
                50, LocalTime.of(12, 0), LocalTime.of(13, 30), "1234",
                null, null,
                1000, TargetGender.ALL, List.of(AgeGroup.AGE_20S),
                null, null, null,
                LocalDateTime.now());
    }

    private Campaign menuDiscountCampaign() {
        Campaign campaign = Campaign.create(
                OWNER_ID, STORE_ID,
                DiscountTargetType.MENU, DiscountType.AMOUNT, 3000, 42L,
                50, LocalTime.of(12, 0), LocalTime.of(13, 30), "1234",
                null, null,
                1000, TargetGender.ALL, List.of(AgeGroup.AGE_20S),
                10000L, LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 31),
                LocalDateTime.now());
        return campaign;
    }

    private Campaign menuPercentDiscountCampaign() {
        Campaign campaign = Campaign.create(
                OWNER_ID, STORE_ID,
                DiscountTargetType.MENU, DiscountType.PERCENT, 15, 42L,
                50, LocalTime.of(12, 0), LocalTime.of(13, 30), "1234",
                null, null,
                1000, TargetGender.ALL, List.of(AgeGroup.AGE_20S),
                10000L, LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 31),
                LocalDateTime.now());
        return campaign;
    }

    private void setStatus(Campaign campaign, CampaignStatus status) {
        if (status == CampaignStatus.DRAFT) {
            return;
        }
        try {
            Field field = Campaign.class.getDeclaredField("status");
            field.setAccessible(true);
            field.set(campaign, status);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private void setIdUnchecked(Object entity, Long id) {
        try {
            setId(entity, id);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private void setId(Object entity, Long id) throws Exception {
        Field field = BaseTimeEntity.class.getDeclaredField("id");
        field.setAccessible(true);
        field.set(entity, id);
    }
}
