package com.lunchcatch.campaign.poster.client;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.rekognition.model.DetectTextRequest;

class FakeRekognitionClientTest {

    @Test
    void 로컬_대역은_글자를_찾지_못한_결과로_답한다() {
        var client = new FakeRekognitionClient().rekognitionClient();

        var response = client.detectText(DetectTextRequest.builder().build());

        assertThat(response.textDetections()).isEmpty();
    }

    @Test
    void 서비스_이름을_답하고_닫아도_예외가_없다() {
        var client = new FakeRekognitionClient().rekognitionClient();

        assertThat(client.serviceName()).isEqualTo("rekognition");
        client.close();
    }
}
