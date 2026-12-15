package com.lunchcatch.campaign.poster.client;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import javax.imageio.ImageIO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

/*
 * Codex 실행 설정이 없을 때(로컬 등) 쓰는 가짜 구현이다(#106).
 * 사진과 요청 문구와 상관없이 고정 PNG 를 작업 폴더에 써서 돌려준다.
 * 가로 세로가 검수의 최소 해상도(200px)보다 크고 글자가 없어 로컬에서 생성부터 활성화까지 돈다.
 */
@Slf4j
@Component
@Conditional(CodexCommandAbsentCondition.class)
public class FakePosterImageGenerator implements PosterImageGenerator {

    private static final int WIDTH = 400;
    private static final int HEIGHT = 600;
    private static final byte[] PNG = fixedPng();

    @Override
    public Optional<Path> generate(Path workDir, List<Path> foodPhotos, List<Path> venuePhotos, String prompt) {
        Path result = workDir.resolve(CodexPosterImageGenerator.RESULT_FILE);
        try {
            Files.write(result, PNG);
        } catch (IOException e) {
            log.warn("event=POSTER_FAKE_GENERATOR_FAILED reason=IO", e);
            return Optional.empty();
        }
        log.info("event=POSTER_FAKE_GENERATOR_USED reason=CODEX_COMMAND_ABSENT");
        return Optional.of(result);
    }

    // 위는 밝은 갈색, 아래 20%는 서버 레이아웃이 글자를 얹는 자리라 어둡게 칠한다
    private static byte[] fixedPng() {
        BufferedImage image = new BufferedImage(WIDTH, HEIGHT, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = image.createGraphics();
        try {
            graphics.setColor(new Color(0xC8A27A));
            graphics.fillRect(0, 0, WIDTH, HEIGHT);
            graphics.setColor(new Color(0x2B2018));
            graphics.fillRect(0, HEIGHT * 4 / 5, WIDTH, HEIGHT - HEIGHT * 4 / 5);
        } finally {
            graphics.dispose();
        }
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            ImageIO.write(image, "png", out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
