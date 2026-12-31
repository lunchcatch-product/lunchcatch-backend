package com.lunchcatch.owner;

import static org.hamcrest.Matchers.matchesPattern;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.lunchcatch.owner.entity.Owner;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

class OwnerFindEmailIntegrationTest extends AbstractOwnerIntegrationTest {
    private static final String PATH = "/v1/owners:findEmail";

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;

    private final String number = String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 10_000_000_000L));
    // 다른 테스트와 IP 카운터를 나누지 않게 한다.
    private final String ip = "10.0." + ThreadLocalRandom.current().nextInt(256) + "."
            + ThreadLocalRandom.current().nextInt(256);

    @Test
    void 로그인_없이_가린_이메일을_찾고_정지된_계정은_로그인할_수_없다고_알린다() throws Exception {
        register("ab", "ACTIVE");
        register("cd", "SUSPENDED");

        find(number, "홍길동").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.accounts.length()").value(2))
                .andExpect(jsonPath("$.data.accounts[?(@.canLogin == true)].email").value(masked("ab")))
                .andExpect(jsonPath("$.data.accounts[?(@.canLogin == false)].email").value(masked("cd")));
    }

    @Test
    void 이름이나_번호가_틀리면_같은_404로_답한다() throws Exception {
        register("ab", "ACTIVE");

        find(number, "김길동").andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("OWNER-003"));
        find("0000000000", "홍길동").andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("OWNER-003"));
    }

    @ParameterizedTest
    @CsvSource({"123-45-67890,홍길동", "123456789,홍길동", "1234567890,' '"})
    void 형식이_틀리면_400이다(String businessNumber, String name) throws Exception {
        find(businessNumber, name).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("COMMON-002"));
    }

    @Test
    void 같은_번호로_여섯_번째부터는_맞는_값이어도_막는다() throws Exception {
        register("ab", "ACTIVE");
        for (int i = 0; i < 5; i++) {
            find(number, "김길동").andExpect(status().isNotFound());
        }

        find(number, "홍길동").andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("OWNER-004"))
                .andExpect(header().string("Retry-After", matchesPattern("8[89][0-9]|900")));
    }

    @Test
    void 번호를_바꿔도_같은_IP에서_분당_열_번을_넘으면_막는다() throws Exception {
        for (int i = 0; i < 10; i++) {
            find("%010d".formatted(ThreadLocalRandom.current().nextLong(1_000_000_000L)), "홍길동")
                    .andExpect(status().isNotFound());
        }

        find(number, "홍길동").andExpect(status().isTooManyRequests()).andExpect(header().exists("Retry-After"));
    }

    @Test
    void 다른_메서드는_열지_않는다() throws Exception {
        mvc.perform(get(PATH)).andExpect(status().isUnauthorized());
    }

    private ResultActions find(String businessNumber, String name) throws Exception {
        return mvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON)
                .with(request -> {
                    request.setRemoteAddr(ip);
                    return request;
                })
                .content("""
                        {"businessRegistrationNumber": "%s", "representativeName": "%s"}
                        """.formatted(businessNumber, name)));
    }

    private void register(String prefix, String status) {
        Owner owner = owners.saveAndFlush(Owner.create(prefix + UUID.randomUUID() + "@example.com", "hash"));
        jdbc.update("update owner set status = ?, suspended_at = now(6) where owner_id = ?", status, owner.getId());
        jdbc.update("""
                insert into store (owner_id, name, category_code, representative_name, business_registration_number,
                    created_at, updated_at)
                values (?, '가게', 'KOREAN', '홍길동', ?, now(6), now(6))
                """, owner.getId(), number);
    }

    // UUID 36자가 모두 가려진다.
    private static String masked(String prefix) {
        return prefix + "*".repeat(36) + "@example.com";
    }
}
