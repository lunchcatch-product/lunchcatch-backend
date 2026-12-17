package com.lunchcatch.campaign;

import com.lunchcatch.IntegrationTestSupport;
import com.lunchcatch.campaign.poster.client.PosterImageInspector;
import com.lunchcatch.campaign.repository.CampaignRepository;
import com.lunchcatch.campaign.service.CampaignCouponConditionService;
import java.time.Clock;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.annotation.Transactional;
import software.amazon.awssdk.services.s3.S3Client;

/*
 * campaign 통합 테스트가 공유하는 컨텍스트다.
 *
 * @SpringBootTest 선언을 이 도메인에서 하나만 둔다. 컨텍스트 캐시 키는 빈 오버라이드와 설정의
 * 집합으로 갈리므로 그 집합을 여기 모은다. 컨텍스트 하나가 힙 20~25MB 를 상주로 쓴다(#277).
 *
 * 스파이 빈은 전부 스파이다. 목으로 두면 스텁하지 않은 테스트가 null 을 받아 깨진다. 스파이는 기본적으로
 * 실제 구현에 위임하고, 경쟁이나 장애를 만들어야 하는 테스트만 그 호출을 스텁한다.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
public abstract class AbstractCampaignIntegrationTest extends IntegrationTestSupport {

    @MockitoSpyBean
    protected Clock clock;

    @MockitoSpyBean
    protected CampaignRepository campaignRepository;

    @MockitoSpyBean
    protected CampaignCouponConditionService campaignCouponConditionService;

    /*
     * 실제 구현은 S3 와 Rekognition 을 부른다.
     * 검수 통합 테스트는 이 호출을 스텁한다(#535).
     */
    @MockitoSpyBean
    protected PosterImageInspector posterImageInspector;

    /*
     * 이미지 정리 통합 테스트가 S3 삭제 호출을 확인하려고 목으로 둔다.
     * 그 테스트만 목으로 두면 컨텍스트가 따로 뜨므로 이 도메인이 함께 쓴다. 다른 테스트는 S3 를 부르기 전에 끝난다.
     */
    @MockitoBean
    protected S3Client s3Client;
}
