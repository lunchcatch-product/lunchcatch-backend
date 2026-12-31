package com.lunchcatch.owner.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.spi.ILoggingEvent;
import com.lunchcatch.owner.exception.OwnerException;
import com.lunchcatch.owner.service.LogCapture;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.mail.javamail.JavaMailSenderImpl;

// 가짜 SMTP 서버를 띄워 실제로 주고받는 내용을 본다.
class OwnerMailSenderTest {
    private static final String TO = "owner@example.com";

    private final StringBuffer received = new StringBuffer();
    private ServerSocket server;
    private OwnerMailSender sender;
    private volatile String rcptReply = "250 ok";
    private volatile boolean silent;

    @BeforeEach
    void setUp() throws Exception {
        server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        Thread.ofVirtual().start(this::serve);
        JavaMailSenderImpl mail = new JavaMailSenderImpl();
        mail.setHost(server.getInetAddress().getHostAddress());
        mail.setPort(server.getLocalPort());
        mail.setDefaultEncoding("UTF-8");
        mail.getJavaMailProperties().setProperty("mail.smtp.timeout", "300");
        sender = new OwnerMailSender(mail, "lunchcatch@example.com");
    }

    @AfterEach
    void tearDown() throws IOException {
        server.close();
    }

    @Test
    void 보내는_사람의_이름과_본문을_메일_서버로_보낸다() {
        sender.send(TO, "제목", "code 012345");

        assertThat(received.toString()).contains("MAIL FROM:<lunchcatch@example.com>", "RCPT TO:<" + TO + ">",
                "From: =?UTF-8?B?" + base64("런치캐치") + "?= <lunchcatch@example.com>",
                base64("제목"), "code 012345");
    }

    @Test
    void 메일_서버가_거절하면_주소를_뺀_SMTP_코드만_로그에_남긴다() {
        rcptReply = "550 5.4.5 Daily limit exceeded for " + TO;

        try (LogCapture logs = LogCapture.attach(OwnerMailSender.class)) {
            assertUnavailable();

            ILoggingEvent event = logs.only();
            assertThat(event.getFormattedMessage())
                    .contains("event=OWNER_MAIL_SEND_FAILED", "smtpCode=550 5.4.5").doesNotContain(TO);
            assertThat(event.getThrowableProxy()).isNull();
        }
    }

    @Test
    @Timeout(5)
    void 메일_서버가_답하지_않으면_제한_시간_뒤에_실패한다() {
        silent = true;

        assertUnavailable();
    }

    @Test
    void 메일_서버에_연결하지_못하면_실패한다() throws IOException {
        server.close();

        assertUnavailable();
    }

    private static String base64(String text) {
        return Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    private void assertUnavailable() {
        assertThatThrownBy(() -> sender.send(TO, "제목", "본문")).isInstanceOfSatisfying(OwnerException.class,
                e -> assertThat(e.getErrorCode().getCode()).isEqualTo("OWNER-008"));
    }

    private void serve() {
        try (Socket socket = server.accept();
                BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                PrintWriter out = new PrintWriter(socket.getOutputStream(), true, StandardCharsets.UTF_8)) {
            if (silent) {
                in.readLine();
                return;
            }
            out.print("220 fake\r\n");
            out.flush();
            boolean data = false;
            for (String line = in.readLine(); line != null; line = in.readLine()) {
                received.append(line).append('\n');
                if (data && !line.equals(".")) {
                    continue;
                }
                String reply = line.startsWith("RCPT") ? rcptReply : line.equals("DATA") ? "354 go" : "250 ok";
                data = line.equals("DATA");
                out.print(reply + "\r\n");
                out.flush();
            }
        } catch (IOException e) {
            // 연결이 끊기면 끝난다.
        }
    }
}
