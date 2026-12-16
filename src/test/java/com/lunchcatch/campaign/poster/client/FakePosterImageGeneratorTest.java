package com.lunchcatch.campaign.poster.client;

import static org.assertj.core.api.Assertions.assertThat;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FakePosterImageGeneratorTest {

    @TempDir
    Path workDir;

    private final FakePosterImageGenerator generator = new FakePosterImageGenerator();

    @Test
    @DisplayName("작업 폴더에 result.png 를 쓰고 그 경로를 돌려준다")
    void 작업_폴더에_고정_PNG_를_쓴다() throws IOException {
        Optional<Path> result = generator.generate(workDir, List.of(), List.of(), "가을 느낌");

        assertThat(result).contains(workDir.resolve("result.png"));
        BufferedImage image = ImageIO.read(result.get().toFile());
        assertThat(image).isNotNull();
        // 검수의 최소 해상도(200px)보다 크게 두어 로컬에서 활성화까지 돌 수 있게 한다
        assertThat(image.getWidth()).isGreaterThanOrEqualTo(200);
        assertThat(image.getHeight()).isGreaterThanOrEqualTo(200);
    }

    @Test
    @DisplayName("요청 문구와 사진이 달라도 같은 바이트를 돌려주고, 앞 결과 파일이 있어도 덮어쓴다")
    void 입력과_상관없이_같은_바이트다() throws IOException {
        Files.writeString(workDir.resolve("result.png"), "old");

        Path first = generator.generate(workDir, List.of(), List.of(), null).orElseThrow();
        byte[] firstBytes = Files.readAllBytes(first);
        Path second = generator.generate(workDir, List.of(workDir.resolve("food-0.jpg")), List.of(), "다른 문구")
                .orElseThrow();

        assertThat(Files.readAllBytes(second)).isEqualTo(firstBytes);
        assertThat(firstBytes).startsWith((byte) 0x89, (byte) 'P', (byte) 'N', (byte) 'G');
    }
}
