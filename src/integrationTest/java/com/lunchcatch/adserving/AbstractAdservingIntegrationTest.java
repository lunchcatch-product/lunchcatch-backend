package com.lunchcatch.adserving;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

import com.lunchcatch.IntegrationTestSupport;
import com.lunchcatch.adserving.impression.repository.ImpressionLogInsert;
import com.lunchcatch.billing.contract.BudgetQueryService;
import com.lunchcatch.billing.contract.PointDeductor;
import com.lunchcatch.campaign.contract.CampaignQueryService;
import com.lunchcatch.campaign.contract.StoreAudienceUpdater;
import com.lunchcatch.member.contract.MemberQueryService;
import com.lunchcatch.store.contract.StoreQueryService;
import java.time.Clock;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

/*
 * adserving 통합 테스트의 @SpringBootTest 와 빈 오버라이드를 한 곳에 모은다. 컨텍스트 캐시 키가 이 집합으로 갈려서 테스트마다 나눠 적으면 컨텍스트가 늘어난다.
 * 다른 도메인은 contract 를 목으로 둔다. 회원과 정산의 실제 동작은 그 도메인의 테스트가 본다.
 * 시계는 서빙 시간대(10:00~12:59)를 재현하려고 스파이로 둔다. 스텁은 doReturn 으로 건다.
 * when(clock.instant()) 는 instant() 를 실제로 불러 마지막 호출로 기억하는데, 그사이 다른 스레드가 getZone() 을 부르면 그 스텁이 getZone() 에 걸린다(#379).
 */
@SpringBootTest
@AutoConfigureMockMvc
abstract class AbstractAdservingIntegrationTest extends IntegrationTestSupport {

    @Autowired protected MockMvc mockMvc;
    @Autowired protected JdbcTemplate jdbcTemplate;
    @Autowired protected StringRedisTemplate redisTemplate;
    @MockitoSpyBean protected Clock clock;
    @MockitoBean protected MemberQueryService memberQueryService;
    @MockitoBean protected BudgetQueryService budgetQueryService;
    @MockitoBean protected PointDeductor pointDeductor;
    @MockitoBean protected CampaignQueryService campaignQueryService;
    @MockitoBean protected StoreQueryService storeQueryService;
    @MockitoBean protected StoreAudienceUpdater storeAudienceUpdater;
    @MockitoSpyBean(name = "impressionLogInsertImpl") protected ImpressionLogInsert impressionLogInsert;

    /*
     * 노출을 넣은 직후, 커밋하기 전에 action 을 돌린다. 같은 노출이 동시에 오는 경합(#781)과 저장이 롤백되는 경우를 재현하려는 것이다.
     * action 이 예외를 던지면 노출 저장 트랜잭션이 롤백된다. 스파이는 테스트가 끝나면 되돌아간다.
     */
    protected void afterImpressionInsert(Runnable action) {
        doAnswer(invocation -> {
            Object inserted = invocation.callRealMethod();
            action.run();
            return inserted;
        }).when(impressionLogInsert).insertIgnore(any(), any());
    }
}
