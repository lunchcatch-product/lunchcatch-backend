package com.lunchcatch.global;

import com.lunchcatch.IntegrationTestSupport;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;

/*
 * global 통합 테스트가 공유하는 컨텍스트다.
 * @SpringBootTest 선언을 이 패키지에서 하나만 둔다. 컨텍스트 캐시 키가 갈리지 않게 빈 오버라이드도 여기 모은다.
 */
@SpringBootTest
// Analytics, Auth 와 같은 컨텍스트를 쓰려고 둔다. 이 애너테이션이 빠지면 컨텍스트가 따로 생긴다.
@AutoConfigureMockMvc
public abstract class AbstractGlobalIntegrationTest extends IntegrationTestSupport {
}
