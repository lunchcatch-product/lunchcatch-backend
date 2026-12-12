package com.lunchcatch.campaign.poster.service;

import com.lunchcatch.campaign.contract.CampaignStatus;
import com.lunchcatch.campaign.contract.DiscountTargetType;
import com.lunchcatch.campaign.contract.DiscountType;
import com.lunchcatch.campaign.entity.Campaign;
import com.lunchcatch.campaign.exception.CampaignErrorCode;
import com.lunchcatch.campaign.exception.CampaignException;
import com.lunchcatch.campaign.exception.PosterErrorCode;
import com.lunchcatch.campaign.poster.PosterImageUrlResolver;
import com.lunchcatch.campaign.poster.PosterLayout;
import com.lunchcatch.campaign.poster.PosterSlotValue;
import com.lunchcatch.campaign.poster.PosterSlots;
import com.lunchcatch.campaign.poster.dto.PosterCreateResponse;
import com.lunchcatch.campaign.poster.dto.PosterImagePrepareUploadResponse;
import com.lunchcatch.campaign.poster.entity.Poster;
import com.lunchcatch.campaign.poster.repository.PosterRepository;
import com.lunchcatch.campaign.repository.CampaignRepository;
import com.lunchcatch.campaign.template.TemplateSlotValidator;
import com.lunchcatch.campaign.template.entity.Template;
import com.lunchcatch.campaign.template.entity.TemplateStatus;
import com.lunchcatch.campaign.template.repository.TemplateRepository;
import com.lunchcatch.global.exception.CommonErrorCode;
import com.lunchcatch.owner.contract.OwnerAccountStatus;
import com.lunchcatch.owner.contract.OwnerStatusQuery;
import com.lunchcatch.store.contract.StoreInfo;
import com.lunchcatch.store.contract.StoreMenuInfo;
import com.lunchcatch.store.contract.StoreMenuQueryResult;
import com.lunchcatch.store.contract.StoreQueryService;
import java.time.Duration;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.PresignedPutObjectRequest;
import software.amazon.awssdk.services.s3.presigner.model.PutObjectPresignRequest;

/*
 * 점주의 포스터 이미지 업로드와 포스터 생성(#376). store의 가게 이미지 업로드(#375, #389)와
 * 같은 presigned PUT 패턴을 쓰지만, 업로드 확인을 위한 별도 confirm 엔드포인트를 두지 않는다.
 * 이슈가 "업로드 presign API"와 "templateId+objectKey로 생성하는 API" 둘만 요구해서,
 * headObject 확인을 생성 시점에 한 번만 한다. 그래서 PENDING 상태를 들고 있는 엔티티도 없다.
 */
@Service
@Slf4j
public class PosterUploadService {

    private static final long MAX_FILE_SIZE = 10 * 1024 * 1024;
    private static final Set<String> ALLOWED_CONTENT_TYPES = Set.of("image/jpeg", "image/png");
    private static final Duration PRESIGN_DURATION = Duration.ofMinutes(10);
    private static final DateTimeFormatter PERIOD_TIME_FORMAT = DateTimeFormatter.ofPattern("HH:mm");

    private final CampaignRepository campaignRepository;
    private final TemplateRepository templateRepository;
    private final PosterRepository posterRepository;
    private final StoreQueryService storeQueryService;
    private final OwnerStatusQuery ownerStatusQuery;
    private final S3Presigner s3Presigner;
    private final S3Client s3Client;
    private final TransactionTemplate transactionTemplate;
    private final PosterImageUrlResolver imageUrlResolver;

    @Value("${s3.media-bucket}")
    private String mediaBucket;

    public PosterUploadService(
            CampaignRepository campaignRepository, TemplateRepository templateRepository,
            PosterRepository posterRepository, StoreQueryService storeQueryService,
            OwnerStatusQuery ownerStatusQuery, S3Presigner s3Presigner, S3Client s3Client,
            TransactionTemplate transactionTemplate,
            @Value("${cdn.base-url:}") String cdnBaseUrl) {
        this.campaignRepository = campaignRepository;
        this.templateRepository = templateRepository;
        this.posterRepository = posterRepository;
        this.storeQueryService = storeQueryService;
        this.ownerStatusQuery = ownerStatusQuery;
        this.s3Presigner = s3Presigner;
        this.s3Client = s3Client;
        this.transactionTemplate = transactionTemplate;
        this.imageUrlResolver = new PosterImageUrlResolver(cdnBaseUrl);
    }

    public PosterImagePrepareUploadResponse prepareImageUpload(
            Long ownerId, Long campaignId, String contentType, Long fileSize) {
        validateActiveOwner(ownerId);
        validateContentType(contentType);
        validateFileSize(fileSize);

        Campaign campaign = findDraftCampaign(ownerId, campaignId);

        String objectKey = buildObjectKey(campaignId, contentType);
        String uploadUrl = presign(objectKey, contentType, fileSize);
        return new PosterImagePrepareUploadResponse(objectKey, uploadUrl);
    }

    public PosterCreateResponse createOrOverwritePoster(Long ownerId, Long campaignId, Long templateId, String objectKey) {
        validateActiveOwner(ownerId);
        validateObjectKey(campaignId, objectKey);

        Campaign campaign = findDraftCampaign(ownerId, campaignId);
        Template template = findUsableTemplate(templateId);

        // 캠페인 잠금과 상관없는 다른 도메인 조회라 잠금을 잡기 전에 끝낸다(셀프 리뷰로 찾음).
        String eventName = findStore(campaign.getId(), campaign.getStoreId()).storeName();
        String discount = formatDiscount(campaign);
        String period = formatPeriod(campaign);

        // headObject는 응답이 지연될 수 있어 DB 트랜잭션 밖에서 부른다(#389와 같은 근거).
        verifyUploaded(objectKey);

        return transactionTemplate.execute(
                status -> save(ownerId, campaignId, templateId, template, eventName, discount, period, objectKey));
    }

    // 포스터 생성 요청(#46)이 사진마다 트랜잭션 밖에서 부른다.
    public void verifyUploadedPhoto(Long campaignId, String objectKey) {
        validateObjectKey(campaignId, objectKey);
        verifyUploaded(objectKey);
    }

    // 생성한 포스터에 얹을 글자를 만들고, 다른 도메인을 읽으므로 캠페인 잠금을 잡기 전에 부른다.
    public PosterTexts textsFor(Long campaignId) {
        Campaign campaign = campaignRepository.findById(campaignId)
                .orElseThrow(() -> new CampaignException(CampaignErrorCode.CAMPAIGN_NOT_OWNED));
        String eventName = findStore(campaign.getId(), campaign.getStoreId()).storeName();
        return new PosterTexts(eventName, formatDiscount(campaign), formatPeriod(campaign),
                CouponCondition.of(campaign));
    }

    /*
     * 생성 이미지로 포스터를 만들거나 덮어쓴다(#46). 부르는 쪽이 트랜잭션 안에서 캠페인을 잠그고 DRAFT 를 확인한 뒤 부른다.
     * 서버 레이아웃이 하나라 앞 포스터도 생성으로 만든 것이면 점주가 고친 텍스트와 글자 크기를 이어받는다.
     * 템플릿으로 만든 옛 포스터는 글자 칸 크기가 달라 이어받지 않는다.
     */
    public void saveGeneratedPoster(Long campaignId, PosterTexts texts, String imageObjectKey) {
        Optional<Poster> existingPoster = posterRepository.findByCampaignId(campaignId);
        PosterSlots.Edits edits = existingPoster
                .filter(found -> found.getTemplateId() == null)
                .map(found -> PosterSlots.editsOf(found.getSlotValues()))
                .orElse(PosterSlots.Edits.NONE);
        RenderedPoster rendered = render(PosterLayout.HTML, texts.eventName(), texts.discount(), texts.period(),
                imageUrlResolver.resolve(imageObjectKey), edits);
        String title = truncateTitle(texts.eventName());
        existingPoster.ifPresentOrElse(
                existing -> existing.overwrite(null, title, rendered.slotValuesJson(), rendered.html(), imageObjectKey),
                () -> posterRepository.save(Poster.create(campaignId, null, title, rendered.slotValuesJson(),
                        rendered.html(), imageObjectKey)));
    }

    /*
     * 쿠폰 조건 저장(#49)이 DRAFT 캠페인을 잠근 트랜잭션 안에서 부른다. 생성 포스터의 할인과 시간 글자만 새 조건으로 채운다.
     * 이미지와 점주가 고친 글자, 글자 크기는 saveGeneratedPoster 가 이어받는다.
     * 메뉴 이름은 다른 도메인 조회라 부르는 쪽이 트랜잭션 전에 구해 넘긴다.
     * 템플릿으로 만든 옛 포스터는 글자 칸 크기가 달라 바꾸지 않는다.
     */
    public void refillCouponTexts(Campaign campaign, String targetMenuName) {
        posterRepository.findByCampaignId(campaign.getId())
                .filter(poster -> poster.getTemplateId() == null)
                .ifPresent(poster -> {
                    String storeName = PosterSlots.read(poster.getSlotValues())
                            .get(TemplateSlotValidator.EVENT_NAME_SLOT).baseText();
                    PosterTexts texts = new PosterTexts(storeName, formatDiscount(campaign, targetMenuName),
                            formatPeriod(campaign), CouponCondition.of(campaign));
                    saveGeneratedPoster(campaign.getId(), texts, poster.getImageObjectKey());
                });
    }

    private void verifyUploaded(String objectKey) {
        HeadObjectResponse headObject;
        try {
            headObject = s3Client.headObject(HeadObjectRequest.builder()
                    .bucket(mediaBucket)
                    .key(objectKey)
                    .build());
        } catch (S3Exception e) {
            if (e.statusCode() != 404) {
                throw e;
            }
            throw new CampaignException(PosterErrorCode.POSTER_IMAGE_NOT_UPLOADED);
        }
        // 접두어 검사로 이 캠페인 몫의 키임은 보장되지만, 실제로 올라간 파일 종류는 다시 확인한다(셀프 리뷰로 찾음).
        if (!ALLOWED_CONTENT_TYPES.contains(headObject.contentType())) {
            throw new CampaignException(PosterErrorCode.POSTER_IMAGE_CONTENT_TYPE_NOT_ALLOWED);
        }
        if (headObject.contentLength() == null || headObject.contentLength() > MAX_FILE_SIZE) {
            throw new CampaignException(PosterErrorCode.POSTER_IMAGE_FILE_TOO_LARGE);
        }
    }

    /*
     * 외부 호출(headObject) 뒤에 다시 잠금을 잡고 캠페인 상태를 재확인한다. 그 사이 다른
     * 요청이 캠페인 상태를 바꿨을 수 있어서다(#389 confirmMenuImageUpload와 같은 근거).
     * eventName/discount/period는 잠금을 잡기 전에 구한 값을 그대로 쓴다. 재확인 대상은
     * 캠페인이 여전히 이 점주의 DRAFT인지뿐이다.
     */
    private PosterCreateResponse save(Long ownerId, Long campaignId, Long templateId, Template template,
            String eventName, String discount, String period, String objectKey) {
        findDraftCampaignForUpdate(ownerId, campaignId);

        String imageUrl = imageUrlResolver.resolve(objectKey);
        String title = truncateTitle(eventName + " - " + template.getName());

        Optional<Poster> existingPoster = posterRepository.findByCampaignId(campaignId);
        /*
         * 같은 템플릿으로 다시 만들면 점주가 고친 가게명 텍스트, 할인 추가 텍스트, 글자 크기를 유지한다(#884). 다른
         * 템플릿으로 만들면 레이아웃이 달라 글자 크기가 맞지 않으므로 모두 초기화한다.
         */
        PosterSlots.Edits edits = existingPoster
                .filter(found -> templateId.equals(found.getTemplateId()))
                .map(found -> PosterSlots.editsOf(found.getSlotValues()))
                .orElse(PosterSlots.Edits.NONE);
        RenderedPoster rendered = render(template.getHtmlContent(), eventName, discount, period, imageUrl, edits);

        Poster poster = existingPoster
                .map(existing -> {
                    existing.overwrite(templateId, title, rendered.slotValuesJson(), rendered.html(), objectKey);
                    return existing;
                })
                .orElseGet(() -> posterRepository.save(
                        Poster.create(campaignId, templateId, title, rendered.slotValuesJson(),
                                rendered.html(), objectKey)));

        return new PosterCreateResponse(poster.getId(), campaignId, templateId, title, rendered.html(),
                PosterSlots.view(rendered.slotValuesJson(), rendered.html()));
    }

    private Campaign findDraftCampaign(Long ownerId, Long campaignId) {
        Campaign campaign = campaignRepository.findById(campaignId)
                .filter(found -> found.getOwnerId().equals(ownerId))
                .orElseThrow(() -> new CampaignException(CampaignErrorCode.CAMPAIGN_NOT_OWNED));
        requireDraft(campaign);
        return campaign;
    }

    private Campaign findDraftCampaignForUpdate(Long ownerId, Long campaignId) {
        Campaign campaign = campaignRepository.findByIdForUpdate(campaignId)
                .filter(found -> found.getOwnerId().equals(ownerId))
                .orElseThrow(() -> new CampaignException(CampaignErrorCode.CAMPAIGN_NOT_OWNED));
        requireDraft(campaign);
        return campaign;
    }

    private void requireDraft(Campaign campaign) {
        if (campaign.getStatus() != CampaignStatus.DRAFT) {
            throw new CampaignException(CampaignErrorCode.CAMPAIGN_STATE_NOT_ALLOWED);
        }
    }

    private Template findUsableTemplate(Long templateId) {
        Template template = templateRepository.findById(templateId)
                .orElseThrow(() -> new CampaignException(PosterErrorCode.TEMPLATE_NOT_FOUND));
        if (template.getStatus() != TemplateStatus.PUBLISHED || !template.isActive()) {
            throw new CampaignException(PosterErrorCode.TEMPLATE_NOT_USABLE_FOR_POSTER);
        }
        return template;
    }

    private StoreInfo findStore(Long campaignId, Long storeId) {
        return storeQueryService.findAllById(List.of(storeId)).stream()
                .findFirst()
                .orElseThrow(() -> {
                    log.error("event=POSTER_STORE_NOT_FOUND campaignId={} storeId={}", campaignId, storeId);
                    return new CampaignException(CommonErrorCode.INTERNAL_ERROR);
                });
    }

    private String formatDiscount(Campaign campaign) {
        String targetMenuName = campaign.getDiscountTargetType() == DiscountTargetType.ALL
                ? null
                : findMenuName(campaign.getId(), campaign.getTargetMenuId());
        return formatDiscount(campaign, targetMenuName);
    }

    private String formatDiscount(Campaign campaign, String targetMenuName) {
        String valueText = campaign.getDiscountType() == DiscountType.PERCENT
                ? campaign.getDiscountValue() + "%"
                : campaign.getDiscountValue() + "원";
        String targetText = campaign.getDiscountTargetType() == DiscountTargetType.ALL ? "전체 메뉴" : targetMenuName;
        return targetText + " " + valueText + " 할인";
    }

    /*
     * 메뉴는 있는데 검증된 이미지가 없으면 invalidMenuIds 에만 담겨 menus 가 비므로, 이것을 먼저 보고 메뉴가 아예 없는
     * 경우와 로그를 가른다(#851). 운영자가 이미지 오류를 없는 메뉴로 오해하지 않게 하려는 것이고 실패 응답은 같다.
     */
    private String findMenuName(Long campaignId, Long menuId) {
        StoreMenuQueryResult result = storeQueryService.findMenusByIdIn(List.of(menuId));
        if (!result.invalidMenuIds().isEmpty()) {
            log.error("event=POSTER_MENU_IMAGE_INVALID campaignId={} menuId={}", campaignId, menuId);
            throw new CampaignException(CommonErrorCode.INTERNAL_ERROR);
        }
        return result.menus().stream()
                .findFirst()
                .map(StoreMenuInfo::menuName)
                .orElseThrow(() -> {
                    log.error("event=POSTER_MENU_NOT_FOUND campaignId={} menuId={}", campaignId, menuId);
                    return new CampaignException(CommonErrorCode.INTERNAL_ERROR);
                });
    }

    /*
     * 포스터의 기간 문구는 집행 기간(날짜)이 아니라 쿠폰 사용 가능 시간이다(#763). 등록 순서가 쿠폰 조건, 포스터,
     * 노출 대상, 하루 예산과 집행 기간이라 포스터를 만들 때는 집행 기간이 아직 없을 수 있고, 쿠폰 사용 시간은
     * 1단계에서 이미 저장된다. 시드 포스터의 기간 문구(매일 11:00 ~ 14:00)와 같은 형식이다.
     */
    private String formatPeriod(Campaign campaign) {
        return "매일 " + campaign.getUsableStartTime().format(PERIOD_TIME_FORMAT)
                + " ~ " + campaign.getUsableEndTime().format(PERIOD_TIME_FORMAT);
    }

    private String truncateTitle(String title) {
        return title.length() > Poster.TITLE_MAX_LENGTH ? title.substring(0, Poster.TITLE_MAX_LENGTH) : title;
    }

    // 이미지 칸 크기 보정 속성이다(#731). withImageFit 주석 참고.
    private static final Map<String, String> IMAGE_FIT_STYLE = new LinkedHashMap<>();

    static {
        IMAGE_FIT_STYLE.put("width", "100%");
        IMAGE_FIT_STYLE.put("height", "100%");
        IMAGE_FIT_STYLE.put("min-height", "0");
        IMAGE_FIT_STYLE.put("object-fit", "cover");
    }

    private RenderedPoster render(String templateHtml, String eventName, String discount, String period,
            String imageUrl, PosterSlots.Edits edits) {
        Document document = Jsoup.parseBodyFragment(templateHtml);
        // 광고 표시를 넣지 않기로 했다(#628). 광고 표시가 들어 있는 옛 템플릿으로 만든 포스터에서도 뺀다.
        document.select("[data-slot=" + TemplateSlotValidator.AD_LABEL_SLOT + "]").remove();
        Map<String, PosterSlotValue> slotValues = new LinkedHashMap<>();
        slotValues.put(TemplateSlotValidator.EVENT_NAME_SLOT, fillEventName(document, eventName, edits));
        slotValues.put(TemplateSlotValidator.DISCOUNT_SLOT, fillDiscount(document, discount, edits));
        slotValues.put(TemplateSlotValidator.PERIOD_SLOT,
                fillText(document, TemplateSlotValidator.PERIOD_SLOT, period));
        slotValues.put(TemplateSlotValidator.IMAGE_SLOT, fillImage(document, imageUrl));
        return new RenderedPoster(document.body().html(), PosterSlots.write(slotValues));
    }

    /*
     * 가게명 슬롯이다. 점주가 고친 텍스트가 있으면 그것을, 없으면 가게 이름을 쓴다. baseText 에는 항상 지금의 가게
     * 이름을 남겨 다음 번 다시 만들 때 수정한 텍스트인지 가려낸다.
     */
    private PosterSlotValue fillEventName(Document document, String storeName, PosterSlots.Edits edits) {
        String text = edits.eventNameText() != null ? edits.eventNameText() : storeName;
        Element slot = requireSlot(document, TemplateSlotValidator.EVENT_NAME_SLOT);
        slot.text(text);
        applyFontSize(slot, edits.eventNameFontSizePx());
        return new PosterSlotValue("text", text, storeName, null, edits.eventNameFontSizePx());
    }

    // 할인 슬롯이다. 쿠폰 조건으로 만든 기본 문구 뒤에 점주의 추가 텍스트를 공백 하나로 잇는다.
    private PosterSlotValue fillDiscount(Document document, String baseText, PosterSlots.Edits edits) {
        String suffix = edits.discountSuffix() == null ? "" : edits.discountSuffix();
        String text = PosterSlots.joinDiscount(baseText, suffix);
        Element slot = requireSlot(document, TemplateSlotValidator.DISCOUNT_SLOT);
        slot.text(text);
        applyFontSize(slot, edits.discountFontSizePx());
        return new PosterSlotValue("text", text, baseText, suffix.isEmpty() ? null : suffix,
                edits.discountFontSizePx());
    }

    private void applyFontSize(Element slot, Integer fontSizePx) {
        if (fontSizePx != null) {
            slot.attr("style", PosterSlots.withFontSize(slot.attr("style"), fontSizePx));
        }
    }

    private PosterSlotValue fillText(Document document, String slot, String value) {
        requireSlot(document, slot).text(value);
        return PosterSlotValue.of("text", value);
    }

    private PosterSlotValue fillImage(Document document, String imageUrl) {
        Element image = requireSlot(document, TemplateSlotValidator.IMAGE_SLOT);
        image.attr("src", imageUrl);
        image.attr("style", withImageFit(image.attr("style")));
        return PosterSlotValue.of("image", imageUrl);
    }

    /*
     * 큰 이미지가 이미지 칸을 밀어내 포스터가 깨지지 않게 크기 스타일을 서버가 보정한다(#731). 칸의 크기는
     * 템플릿(LLM 이 만든 CSS)이 정하고 서버는 업로드 파일의 가로세로 크기를 제한하지 않으므로, 템플릿이
     * 이 속성을 빠뜨려도 안전하도록 항상 덧씌운다. cover 는 비율을 유지한 채 칸을 채우고 넘치는 부분을
     * 자른다(왜곡 없음).
     *
     * 템플릿이 이미 가진 이미지 스타일(border-radius, box-shadow 등)은 그대로 두고, 보정 속성이 이미
     * 있으면 서버 값으로 덮어쓴다. 같은 속성이 두 번 들어가지 않는다. 이 메서드는 템플릿 HTML 에서 매번
     * 새로 렌더링하므로 덮어쓰는 포스터에서도 중복되지 않는다.
     */
    private String withImageFit(String existingStyle) {
        Map<String, String> declarations = new LinkedHashMap<>();
        for (String declaration : existingStyle.split(";")) {
            int colon = declaration.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            declarations.put(declaration.substring(0, colon).trim().toLowerCase(Locale.ROOT), declaration.trim());
        }
        IMAGE_FIT_STYLE.forEach((property, value) -> declarations.put(property, property + ":" + value));
        return String.join(";", declarations.values());
    }

    // 템플릿은 게시 전에 이미 슬롯 검증을 거치므로, 여기서 못 찾으면 그 사이 데이터가 깨진 것이다.
    private Element requireSlot(Document document, String slot) {
        Elements found = document.select("[data-slot=" + slot + "]");
        if (found.isEmpty()) {
            throw new CampaignException(PosterErrorCode.SLOT_CONTRACT_VIOLATION);
        }
        return found.first();
    }

    private String buildObjectKey(Long campaignId, String contentType) {
        String extension = contentType.equals("image/png") ? "png" : "jpg";
        return objectKeyPrefix(campaignId) + UUID.randomUUID() + "." + extension;
    }

    // UUID 부분은 추측할 수 없어, 이 접두어 검사만으로 이 캠페인의 prepareUpload가 실제로
    // 발급한 키인지가 보장된다(셀프 리뷰로 찾음 — 다른 캠페인·다른 객체의 키를 그대로 가져다
    // 쓸 수 있는 문제였다).
    // prepareUpload 는 접두어 바로 아래에만 키를 만들어, 그 아래 폴더(서버가 만든 generated/ 등)의 키는 점주가 올린 사진이 아니라 거부한다(#57).
    private void validateObjectKey(Long campaignId, String objectKey) {
        String prefix = objectKeyPrefix(campaignId);
        if (!objectKey.startsWith(prefix) || objectKey.indexOf('/', prefix.length()) >= 0) {
            throw new CampaignException(PosterErrorCode.POSTER_IMAGE_OBJECT_KEY_INVALID);
        }
    }

    private String objectKeyPrefix(Long campaignId) {
        return "campaigns/" + campaignId + "/poster/";
    }

    private String presign(String objectKey, String contentType, Long fileSize) {
        PutObjectRequest objectRequest = PutObjectRequest.builder()
                .bucket(mediaBucket)
                .key(objectKey)
                .contentType(contentType)
                .contentLength(fileSize)
                .build();
        PutObjectPresignRequest presignRequest = PutObjectPresignRequest.builder()
                .signatureDuration(PRESIGN_DURATION)
                .putObjectRequest(objectRequest)
                .build();
        PresignedPutObjectRequest presigned = s3Presigner.presignPutObject(presignRequest);
        return presigned.url().toString();
    }

    private void validateContentType(String contentType) {
        if (!ALLOWED_CONTENT_TYPES.contains(contentType)) {
            throw new CampaignException(PosterErrorCode.POSTER_IMAGE_CONTENT_TYPE_NOT_ALLOWED);
        }
    }

    private void validateFileSize(Long fileSize) {
        if (fileSize == null || fileSize <= 0 || fileSize > MAX_FILE_SIZE) {
            throw new CampaignException(PosterErrorCode.POSTER_IMAGE_FILE_TOO_LARGE);
        }
    }

    private void validateActiveOwner(Long ownerId) {
        if (ownerStatusQuery.findCurrentStatus(ownerId).orElse(null) != OwnerAccountStatus.ACTIVE) {
            throw new CampaignException(CampaignErrorCode.OWNER_NOT_ACTIVE);
        }
    }

    private record RenderedPoster(String html, String slotValuesJson) {
    }

    public record PosterTexts(String eventName, String discount, String period, CouponCondition couponCondition) {

        // 잠근 캠페인의 쿠폰 조건이 이 글자를 만들 때와 같은지 본다.
        public boolean madeFrom(Campaign campaign) {
            return couponCondition.equals(CouponCondition.of(campaign));
        }
    }

    // 할인과 기간 문구를 정하는 쿠폰 조건이다.
    public record CouponCondition(DiscountTargetType discountTargetType, Long targetMenuId, DiscountType discountType,
            int discountValue, LocalTime usableStartTime, LocalTime usableEndTime) {

        static CouponCondition of(Campaign campaign) {
            return new CouponCondition(campaign.getDiscountTargetType(), campaign.getTargetMenuId(),
                    campaign.getDiscountType(), campaign.getDiscountValue(), campaign.getUsableStartTime(),
                    campaign.getUsableEndTime());
        }
    }
}
