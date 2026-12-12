package com.lunchcatch.global.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;

/*
 * 인터셉터는 SDK 가 클래스패스의 global/handlers/execution.interceptors 를 읽어 모든 클라이언트에 붙인다.
 * 그래서 클라이언트를 만들 때 인터셉터를 따로 넘기지 않는다. 가짜 서버로 실제 호출을 보내 그 경로를 본다.
 */
class AwsSdkCallMetricsInterceptorTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private HttpServer server;
    private URI endpoint;

    @BeforeEach
    void start() throws IOException {
        Metrics.addRegistry(registry);
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/", exchange -> {
            int status = exchange.getRequestURI().getPath().contains("missing") ? 500 : 200;
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
        server.start();
        endpoint = URI.create("http://localhost:" + server.getAddress().getPort());
    }

    @AfterEach
    void stop() {
        server.stop(0);
        Metrics.removeRegistry(registry);
        registry.close();
    }

    @Test
    @DisplayName("성공한 AWS SDK 호출은 서비스, 작업, 성공을 단 타이머를 남긴다")
    void 성공한_SDK_호출의_타이머를_남긴다() {
        try (S3Client s3 = s3()) {
            s3.headBucket(b -> b.bucket("posters"));
        }

        Timer success = registry.get(AwsSdkCallMetricsInterceptor.METRIC)
                .tags("service", "S3", "operation", "HeadBucket", "outcome", "success", "model", "none").timer();
        assertThat(success.count()).isEqualTo(1);
    }

    @Test
    @DisplayName("실패한 AWS SDK 호출은 서비스, 작업, 실패를 단 타이머를 남긴다")
    void 실패한_SDK_호출의_타이머를_남긴다() {
        try (S3Client s3 = s3()) {
            assertThatThrownBy(() -> s3.headBucket(b -> b.bucket("missing"))).isInstanceOf(SdkException.class);
        }

        Timer failure = registry.get(AwsSdkCallMetricsInterceptor.METRIC)
                .tags("service", "S3", "operation", "HeadBucket", "outcome", "failure", "model", "none").timer();
        assertThat(failure.count()).isEqualTo(1);
    }

    // 0 인 시점이 있어야 increase() 가 첫 실패를 센다
    @Test
    @DisplayName("서비스의 첫 호출 때 그 서비스의 실패 수를 0 으로 만들고 실패하면 1 을 더한다")
    void 첫_호출_때_실패_수를_0으로_만들고_실패에_1을_더한다() {
        try (S3Client s3 = s3()) {
            s3.headBucket(b -> b.bucket("posters"));
            double afterSuccess = s3Failures();
            assertThatThrownBy(() -> s3.headBucket(b -> b.bucket("missing"))).isInstanceOf(SdkException.class);

            assertThat(afterSuccess).isZero();
            assertThat(s3Failures()).isEqualTo(1);
        }
    }

    private double s3Failures() {
        return registry.get(AwsSdkCallMetricsInterceptor.FAILURES).tag("service", "S3").counter().count();
    }

    private S3Client s3() {
        return S3Client.builder().endpointOverride(endpoint).forcePathStyle(true)
                .region(Region.AP_NORTHEAST_2).credentialsProvider(credentials()).build();
    }

    private static StaticCredentialsProvider credentials() {
        return StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test"));
    }
}
