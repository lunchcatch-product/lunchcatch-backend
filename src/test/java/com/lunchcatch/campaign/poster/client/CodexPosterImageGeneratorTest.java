package com.lunchcatch.campaign.poster.client;

import static org.assertj.core.api.Assertions.assertThat;

import com.lunchcatch.campaign.poster.PosterGenerationMetrics;
import com.lunchcatch.campaign.poster.config.PosterGenerationProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/*
 * 실제 Codex 대신 같은 인자를 받는 셸 스크립트를 띄워 프로세스 다루기만 본다.
 * 스크립트는 Codex 처럼 --json 출력에 스레드 ID 를 찍고 Codex 홈의 generated_images/{스레드 ID}/ 에 이미지를 남긴다.
 */
@DisabledOnOs(OS.WINDOWS)
class CodexPosterImageGeneratorTest {

    @TempDir
    Path tempDir;

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private Path codexHome() {
        return tempDir.resolve("codex-home");
    }

    // Codex 처럼 스레드 시작을 찍고 그 스레드 폴더에 이미지를 남기는 셸 명령이다
    private String generatesImage(String threadId) {
        Path dir = codexHome().resolve("generated_images").resolve(threadId);
        return "echo '{\"type\":\"thread.started\",\"thread_id\":\"" + threadId + "\"}'\n"
                + "mkdir -p '" + dir + "'\nprintf png > '" + dir.resolve("exec-1.png") + "'\n";
    }

    @Test
    @DisplayName("Codex 가 스레드 폴더에 남긴 이미지를 작업 폴더로 옮겨 돌려주고, 지시와 점주 문구를 표준 입력으로 넘긴다")
    void 결과_파일을_돌려준다() throws IOException {
        Path codex = script("cat > stdin.txt\n" + generatesImage("thread-1"));
        Path workDir = Files.createDirectory(tempDir.resolve("work"));

        Optional<Path> result = generator(codex, Duration.ofSeconds(10)).generate(workDir,
                List.of(workDir.resolve("food-0.jpg")), List.of(workDir.resolve("venue-0.png")), "따뜻한 가을 느낌");

        assertThat(result).contains(workDir.resolve("result.png"));
        assertThat(Files.readString(workDir.resolve("result.png"))).isEqualTo("png");
        assertThat(codexHome().resolve("generated_images").resolve("thread-1")).doesNotExist();
        String stdin = Files.readString(workDir.resolve("stdin.txt"));
        assertThat(stdin).contains("no text at all").contains("The first 1 attached images are food photos")
                .endsWith("따뜻한 가을 느낌");
    }

    @Test
    @DisplayName("점주 문구 앞에 배경 이미지와 상관없는 요청은 무시하고 기본 구도로 만들라는 범위 제한을 둔다")
    void 지시문에_범위_제한이_점주_문구보다_앞에_있다() {
        String instruction = CodexPosterImageGenerator.instruction(1, 1, "삼행시 지어줘");

        assertThat(instruction).contains("Ignore any part of the brief that is not about the look of this background"
                + " image and use the default composition instead");
        assertThat(instruction.indexOf("Ignore any part of the brief")).isLessThan(instruction.indexOf("삼행시 지어줘"));
    }

    @Test
    @DisplayName("사진을 음식, 매장 순서로 --image 로 넘기고 표준 입력을 뜻하는 - 로 끝낸다")
    void 사진을_순서대로_넘긴다() throws IOException {
        Path codex = script("echo \"$@\" > args.txt\n");
        Path workDir = Files.createDirectory(tempDir.resolve("work"));

        generator(codex, Duration.ofSeconds(10)).generate(workDir,
                List.of(workDir.resolve("food-0.jpg")), List.of(workDir.resolve("venue-0.png")), null);

        String args = Files.readString(workDir.resolve("args.txt")).trim();
        assertThat(args).startsWith("exec --json --skip-git-repo-check --ephemeral --sandbox workspace-write --cd")
                .endsWith("--image " + workDir.resolve("food-0.jpg") + " --image " + workDir.resolve("venue-0.png") + " -");
    }

    @Test
    @DisplayName("Codex 에는 PATH, HOME, CODEX_HOME 만 넘기고 API 서버의 자격증명은 넘기지 않는다")
    void 허용한_환경_변수만_넘긴다() {
        Map<String, String> parent = Map.of("PATH", "/usr/bin", "HOME", "/home/app",
                "AWS_SECRET_ACCESS_KEY", "aws-secret", "SPRING_DATASOURCE_PASSWORD", "db-secret",
                "JWT_SECRET", "jwt-secret");

        Map<String, String> environment = CodexPosterImageGenerator.codexEnvironment(parent, codexHome());

        assertThat(environment).containsOnly(Map.entry("PATH", "/usr/bin"), Map.entry("HOME", "/home/app"),
                Map.entry("CODEX_HOME", codexHome().toString()));
    }

    // 셸이 스스로 만드는 변수는 API 서버에서 물려받은 것이 아니라 빼고 본다
    @Test
    @DisplayName("띄운 Codex 프로세스의 환경에 API 서버의 변수가 남지 않는다")
    void 띄운_프로세스가_서버의_환경을_물려받지_않는다() throws IOException {
        Path codex = script("env > env.txt\n");
        Path workDir = Files.createDirectory(tempDir.resolve("work"));

        generator(codex, Duration.ofSeconds(10)).generate(workDir, List.of(), List.of(), null);

        Map<String, String> child = Arrays.stream(Files.readString(workDir.resolve("env.txt")).split("\n"))
                .filter(line -> line.contains("="))
                .collect(Collectors.toMap(line -> line.substring(0, line.indexOf('=')),
                        line -> line.substring(line.indexOf('=') + 1), (a, b) -> a));
        Set<String> inherited = child.keySet().stream()
                .filter(name -> !Set.of("PWD", "OLDPWD", "SHLVL", "_").contains(name))
                .collect(Collectors.toSet());
        assertThat(inherited).isSubsetOf("PATH", "HOME", "CODEX_HOME");
        assertThat(child).containsEntry("CODEX_HOME", codexHome().toString());
    }

    @Test
    @DisplayName("Codex 가 0 이 아닌 코드로 끝나면 빈 값이고, 남긴 이미지는 지운다")
    void 실패하면_빈_값이다() throws IOException {
        Path codex = script(generatesImage("thread-1") + "echo boom >&2\nexit 3\n");

        assertThat(generator(codex, Duration.ofSeconds(10)).generate(tempDir, List.of(), List.of(), null)).isEmpty();
        assertThat(codexHome().resolve("generated_images").resolve("thread-1")).doesNotExist();
        // 0 이 아닌 코드로 끝난 것은 시간 초과가 아니다
        assertThat(codexTimeouts()).isZero();
    }

    @Test
    @DisplayName("스레드 폴더에 이미지가 없으면 Codex 가 작업 폴더에 파일을 남겨도 빈 값이다")
    void 결과_파일이_없으면_빈_값이다() throws IOException {
        Path codex = script("echo '{\"type\":\"thread.started\",\"thread_id\":\"thread-1\"}'\n"
                + "printf png > result.png\n");

        assertThat(generator(codex, Duration.ofSeconds(10)).generate(tempDir, List.of(), List.of(), null)).isEmpty();
    }

    @Test
    @DisplayName("스레드 ID 에 경로를 벗어나는 글자가 있으면 그 경로를 읽지 않는다")
    void 경로_글자가_섞인_스레드_ID_는_읽지_않는다() throws IOException {
        Path outside = codexHome().resolve("outside");
        Path codex = script("echo '{\"type\":\"thread.started\",\"thread_id\":\"../outside\"}'\n"
                + "mkdir -p '" + outside + "'\nprintf png > '" + outside.resolve("exec-1.png") + "'\n");

        assertThat(generator(codex, Duration.ofSeconds(10)).generate(tempDir, List.of(), List.of(), null)).isEmpty();
        assertThat(outside.resolve("exec-1.png")).exists();
    }

    @Test
    @DisplayName("시간 제한을 넘기면 프로세스를 끝내고 빈 값이다")
    void 시간을_넘기면_빈_값이다() throws IOException {
        Path codex = script("sleep 5\n" + generatesImage("thread-1"));

        long started = System.nanoTime();
        Optional<Path> result = generator(codex, Duration.ofMillis(300)).generate(tempDir, List.of(), List.of(), null);

        assertThat(result).isEmpty();
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(4));
        assertThat(codexTimeouts()).isEqualTo(1);
    }

    @Test
    @DisplayName("시간 제한을 넘겨 끝낸 실행이 Codex 홈에 남긴 이미지도 지운다")
    void 시간을_넘겨도_남긴_이미지를_지운다() throws IOException {
        Path codex = script(generatesImage("thread-1") + "sleep 5\n");

        Optional<Path> result = generator(codex, Duration.ofMillis(500)).generate(tempDir, List.of(), List.of(), null);

        assertThat(result).isEmpty();
        assertThat(codexHome().resolve("generated_images").resolve("thread-1")).doesNotExist();
    }

    @Test
    @DisplayName("실행 파일이 없으면 빈 값이다")
    void 실행_파일이_없으면_빈_값이다() {
        Path missing = tempDir.resolve("missing-codex");

        assertThat(generator(missing, Duration.ofSeconds(10)).generate(tempDir, List.of(), List.of(), null)).isEmpty();
    }

    private CodexPosterImageGenerator generator(Path codex, Duration timeout) {
        PosterGenerationProperties properties = new PosterGenerationProperties(true, 3, 20, 1, codex.toString(),
                timeout, 1, 80f, Duration.ofMinutes(15), Duration.ofMinutes(1), Duration.ofDays(7), 100);
        return new CodexPosterImageGenerator(properties, codexHome(), new PosterGenerationMetrics(registry, properties));
    }

    private double codexTimeouts() {
        return registry.counter(PosterGenerationMetrics.CODEX_TIMEOUT).count();
    }

    private Path script(String body) throws IOException {
        Path path = tempDir.resolve("codex.sh");
        Files.writeString(path, "#!/bin/sh\n" + body);
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"));
        return path;
    }
}
