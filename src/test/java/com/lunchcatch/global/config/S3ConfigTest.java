package com.lunchcatch.global.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.presigner.model.PutObjectPresignRequest;

class S3ConfigTest {

    private static final String MOCK_ENDPOINT = "http://127.0.0.1:9090";
    private static final String ACCESS_KEY = "aws.accessKeyId";
    private static final String SECRET_KEY = "aws.secretAccessKey";

    private String accessKeyBefore;
    private String secretKeyBefore;

    // 서명하려면 자격이 있어야 하므로 시험 동안만 시스템 속성으로 준다. 코드는 자격을 두지 않는다
    @BeforeEach
    void 시험용_자격을_준다() {
        accessKeyBefore = System.getProperty(ACCESS_KEY);
        secretKeyBefore = System.getProperty(SECRET_KEY);
        System.setProperty(ACCESS_KEY, "test");
        System.setProperty(SECRET_KEY, "test");
    }

    @AfterEach
    void 시스템_속성을_되돌린다() {
        restore(ACCESS_KEY, accessKeyBefore);
        restore(SECRET_KEY, secretKeyBefore);
    }

    private static void restore(String key, String before) {
        if (before == null) {
            System.clearProperty(key);
            return;
        }
        System.setProperty(key, before);
    }

    @Test
    void 주소를_주면_사전_서명_주소가_그_서버의_경로_방식으로_나온다() {
        var presigner = new S3Config().s3Presigner("ap-northeast-2", MOCK_ENDPOINT);

        var presigned = presigner.presignPutObject(PutObjectPresignRequest.builder()
                .signatureDuration(Duration.ofMinutes(1))
                .putObjectRequest(PutObjectRequest.builder()
                        .bucket("lunchcatch-local-media")
                        .key("campaigns/1/poster/a.png")
                        .build())
                .build());

        assertThat(presigned.url().toString())
                .startsWith("http://127.0.0.1:9090/lunchcatch-local-media/campaigns/1/poster/a.png?");
    }

    @Test
    void 주소를_주면_경로_방식_클라이언트가_만들어진다() {
        var client = new S3Config().s3Client("ap-northeast-2", MOCK_ENDPOINT);

        assertThat(client).isNotNull();
        client.close();
    }
}
