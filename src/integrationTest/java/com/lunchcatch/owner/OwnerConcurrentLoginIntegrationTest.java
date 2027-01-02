package com.lunchcatch.owner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.reset;

import com.lunchcatch.auth.opaque.TokenHasher;
import com.lunchcatch.owner.dto.OwnerLoginRequest;
import com.lunchcatch.owner.entity.Owner;
import com.lunchcatch.owner.entity.OwnerSession;
import com.lunchcatch.owner.service.OwnerLoginService;
import jakarta.persistence.EntityManager;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;

class OwnerConcurrentLoginIntegrationTest extends AbstractOwnerIntegrationTest {
    private static final String PASSWORD = "password12";

    @Autowired OwnerLoginService login;
    @Autowired PasswordEncoder encoder;
    @Autowired JdbcTemplate jdbc;
    @Autowired EntityManager entityManager;
    private final List<Long> ownerIds = new ArrayList<>();

    @BeforeEach
    void setUp() {
        reset(sessions, owners, clock, sessionTokens);
    }

    @AfterEach
    void tearDown() {
        reset(sessions);
        ownerIds.forEach(id -> {
            jdbc.update("delete from owner_session where owner_id = ?", id);
            jdbc.update("delete from owner where owner_id = ?", id);
        });
    }

    /*
     * 지울 세션이 없는 DELETE 는 인덱스의 빈 구간을 잠근다. 두 로그인이 같은 구간을 잠근 채 INSERT 하면 교착이 난다(#217).
     * 둘 다 만료 세션 정리를 마친 뒤에 INSERT 하게 맞춰, 우연에 기대지 않고 그 순서를 만든다.
     */
    @Test
    void 처음_로그인하는_두_점주가_동시에_로그인해도_모두_성공한다() throws Exception {
        OwnerLoginRequest first = register();
        OwnerLoginRequest second = register();
        CyclicBarrier bothCleaned = new CyclicBarrier(2);
        doAnswer(invocation -> {
            bothCleaned.await(4, TimeUnit.SECONDS);
            // 저장소는 인터페이스라 실제 메서드를 부를 수 없어 새 엔티티의 saveAndFlush 와 같은 일을 직접 한다
            entityManager.persist(invocation.getArgument(0));
            entityManager.flush();
            return invocation.getArgument(0);
        }).when(sessions).saveAndFlush(any(OwnerSession.class));

        try (var workers = Executors.newFixedThreadPool(2)) {
            var a = workers.submit(() -> login.login(first));
            var b = workers.submit(() -> login.login(second));

            assertThat(a.get(20, TimeUnit.SECONDS).refreshToken()).isNotBlank();
            assertThat(b.get(20, TimeUnit.SECONDS).refreshToken()).isNotBlank();
        }
    }

    @Test
    void 로그인은_만료된_세션만_지우고_다른_기기의_세션은_남긴다() {
        OwnerLoginRequest request = register();
        String expired = TokenHasher.sha256(login.login(request).refreshToken());
        String alive = TokenHasher.sha256(login.login(request).refreshToken());
        jdbc.update("update owner_session set expires_at = ? where refresh_token_hash = ?",
                LocalDateTime.now().minusDays(1), expired);

        String current = TokenHasher.sha256(login.login(request).refreshToken());

        assertThat(jdbc.queryForList("select refresh_token_hash from owner_session where owner_id = ?",
                String.class, ownerIds.getLast())).containsExactlyInAnyOrder(alive, current);
    }

    private OwnerLoginRequest register() {
        String email = UUID.randomUUID() + "@example.com";
        ownerIds.add(owners.saveAndFlush(Owner.create(email, encoder.encode(PASSWORD))).getId());
        return new OwnerLoginRequest(email, PASSWORD);
    }
}
