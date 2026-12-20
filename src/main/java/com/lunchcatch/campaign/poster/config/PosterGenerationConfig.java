package com.lunchcatch.campaign.poster.config;

import com.lunchcatch.global.logging.LogContext;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties(PosterGenerationProperties.class)
public class PosterGenerationConfig {

    /*
     * Codex 실행에만 쓰는 실행기다. 요청 스레드는 생성을 여기에 넘기고 바로 응답한다.
     * 동시에 띄우는 Codex 수는 PosterGenerationProcessor 의 세마포어가 묶는다.
     * 서버가 내려갈 때는 끝나기를 기다리지 않고 끊는다. 끊긴 요청은 배치 서버의 정리 작업이 실패로 끝낸다.
     */
    @Bean(name = "posterGenerationExecutor", destroyMethod = "shutdownNow")
    public ExecutorService posterGenerationExecutor() {
        return LogContext.wrap(Executors.newVirtualThreadPerTaskExecutor());
    }
}
