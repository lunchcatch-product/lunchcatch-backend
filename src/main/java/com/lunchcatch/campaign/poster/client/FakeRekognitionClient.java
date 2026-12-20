package com.lunchcatch.campaign.poster.client;

import java.util.List;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import software.amazon.awssdk.services.rekognition.RekognitionClient;
import software.amazon.awssdk.services.rekognition.model.DetectTextRequest;
import software.amazon.awssdk.services.rekognition.model.DetectTextResponse;

/*
 * 로컬에서 포스터 활성화의 자동 검수가 AWS 없이 끝나게 하는 Rekognition 대역이다.
 * 로컬의 이미지는 S3 모의 서버에 있어 Rekognition 이 읽지 못하므로, 글자를 찾지 못한 이미지로 답한다.
 * local 프로필에서만 뜬다. 그 밖의 프로필은 RekognitionConfig 의 실제 클라이언트를 쓴다.
 */
@Configuration
@Profile("local")
public class FakeRekognitionClient {

    @Bean
    public RekognitionClient rekognitionClient() {
        return new NoTextRekognitionClient();
    }

    static final class NoTextRekognitionClient implements RekognitionClient {

        @Override
        public DetectTextResponse detectText(DetectTextRequest request) {
            return DetectTextResponse.builder().textDetections(List.of()).build();
        }

        @Override
        public String serviceName() {
            return "rekognition";
        }

        @Override
        public void close() {
        }
    }
}
