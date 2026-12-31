package com.lunchcatch.global.exception;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import org.apache.catalina.Context;
import org.apache.catalina.startup.Tomcat;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

/*
 * 쿼리 파라미터를 해석하지 못한 예외는 톰캣이 던진다.
 * MockMvc 는 톰캣을 거치지 않아 재현하지 못하므로 톰캣을 직접 띄운다.
 */
class InvalidQueryParameterTest {

    private static Tomcat tomcat;

    @BeforeAll
    static void start(@TempDir Path baseDir) throws Exception {
        AnnotationConfigWebApplicationContext spring = new AnnotationConfigWebApplicationContext();
        spring.register(WebConfig.class, EchoController.class, GlobalExceptionHandler.class);

        tomcat = new Tomcat();
        tomcat.setBaseDir(baseDir.toString());
        tomcat.setPort(0);
        tomcat.getConnector();
        Context context = tomcat.addContext("", baseDir.toString());
        Tomcat.addServlet(context, "dispatcher", new DispatcherServlet(spring));
        context.addServletMappingDecoded("/", "dispatcher");
        tomcat.start();
    }

    @AfterAll
    static void stop() throws Exception {
        tomcat.stop();
        tomcat.destroy();
    }

    @ParameterizedTest
    @ValueSource(strings = {"?=", "?a=%zz", "?name=lunch&=x"})
    @DisplayName("쿼리 파라미터를 해석하지 못하면 400 과 COMMON-003 으로 답한다")
    void respondsBadRequestWhenQueryParameterIsInvalid(String query) throws IOException {
        Response response = get(query);

        assertThat(response.status()).isEqualTo(400);
        assertThat(response.body()).contains("COMMON-003");
    }

    @Test
    @DisplayName("쿼리 파라미터가 올바르면 200 으로 답한다")
    void respondsOkWhenQueryParameterIsValid() throws IOException {
        Response response = get("?name=lunch");

        assertThat(response.status()).isEqualTo(200);
        assertThat(response.body()).contains("lunch");
    }

    private Response get(String query) throws IOException {
        // java.net.URI 는 깨진 인코딩을 거절해 HttpClient 로는 이 요청을 보낼 수 없다
        URL url = new URL(URI.create("http://localhost:" + tomcat.getConnector().getLocalPort()).toURL(), "/echo" + query);
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        int status = connection.getResponseCode();
        try (InputStream body = status < 400 ? connection.getInputStream() : connection.getErrorStream()) {
            return new Response(status, new String(body.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    private record Response(int status, String body) {
    }

    @EnableWebMvc
    static class WebConfig {
    }

    @RestController
    static class EchoController {

        @GetMapping("/echo")
        String echo(@RequestParam(required = false) String name) {
            return name;
        }
    }
}
