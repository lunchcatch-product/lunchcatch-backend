package com.lunchcatch.campaign;

import static org.assertj.core.api.Assertions.assertThat;

import com.lunchcatch.IntegrationTestSupport;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/*
 * campaign V20 이 템플릿으로 만든 옛 포스터를 지우고 템플릿 표 셋과 poster.template_id 를 지우는지 본다 (#66).
 *
 * 다른 통합 테스트와 같은 컨테이너를 쓰되 데이터베이스를 따로 만들고, 컨텍스트 없이 Flyway 를 직접 돌린다.
 * V19 까지 올린 DB 에 옛 포스터와 생성 포스터를 넣고 V20 을 적용해 그 행이 어떻게 남는지 본다.
 */
class CampaignTemplateDropMigrationIntegrationTest extends IntegrationTestSupport {

    private static final long OLD_CAMPAIGN = 501L;
    private static final long GENERATED_CAMPAIGN = 502L;

    private DataSource dataSource;
    private JdbcTemplate jdbc;

    @BeforeEach
    void V19까지_올린_데이터베이스를_만든다() throws SQLException {
        String database = "campaign_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection root = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
                Statement statement = root.createStatement()) {
            statement.execute("CREATE DATABASE " + database + " CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
        }
        String url = MYSQL.getJdbcUrl().replace("/" + MYSQL.getDatabaseName(), "/" + database);
        dataSource = new DriverManagerDataSource(url, "root", MYSQL.getPassword());
        jdbc = new JdbcTemplate(dataSource);
        flyway().target("19").load().migrate();
    }

    private FluentConfiguration flyway() {
        return Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration/campaign")
                .table("flyway_history_campaign")
                .baselineOnMigrate(true)
                .baselineVersion("0");
    }

    private void insertCampaign(long campaignId) {
        jdbc.update("INSERT INTO campaign (campaign_id, owner_id, store_id, status, status_changed_at, discount_target_type, "
                + "discount_type, discount_value, issue_quantity, usable_start_time, usable_end_time, target_radius, "
                + "target_gender, target_age_groups, created_at, updated_at) VALUES (?, 1, ?, 'DRAFT', NOW(6), 'ALL', "
                + "'AMOUNT', 1000, 10, '11:30:00', '13:30:00', 1000, 'ALL', 'AGE_20S', NOW(6), NOW(6))", campaignId, campaignId);
    }

    /*
     * 옛 포스터는 template_id 를 가지고 생성 포스터는 NULL 이다.
     * 둘 다 검수 결과 한 행이 딸려 있어 포스터를 지우기 전에 검수 결과가 먼저 지워지는지 함께 본다.
     */
    private void insertPoster(long campaignId, Long templateId) {
        jdbc.update("INSERT INTO poster (campaign_id, template_id, title, slot_values, html_content, image_object_key, "
                + "created_at, updated_at) VALUES (?, ?, '포스터', JSON_OBJECT(), '<div></div>', 'posters/a.jpg', NOW(6), NOW(6))",
                campaignId, templateId);
        jdbc.update("INSERT INTO poster_moderation_result (poster_id, result, created_at, updated_at) "
                + "SELECT poster_id, 'PASS', NOW(6), NOW(6) FROM poster WHERE campaign_id = ?", campaignId);
    }

    private long count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }

    private List<String> tables() {
        return jdbc.queryForList("SELECT table_name FROM information_schema.tables WHERE table_schema = DATABASE()",
                String.class);
    }

    @Test
    void 템플릿으로_만든_옛_포스터와_그_검수_결과를_지우고_생성_포스터는_남긴다() {
        insertCampaign(OLD_CAMPAIGN);
        insertCampaign(GENERATED_CAMPAIGN);
        jdbc.update("INSERT INTO template (template_id, name, status, active, created_at, updated_at) "
                + "VALUES (9001, '옛 템플릿', 'DRAFT', 0, NOW(6), NOW(6))");
        insertPoster(OLD_CAMPAIGN, 9001L);
        insertPoster(GENERATED_CAMPAIGN, null);

        flyway().load().migrate();

        assertThat(count("SELECT COUNT(*) FROM poster WHERE campaign_id = ?", OLD_CAMPAIGN)).isZero();
        assertThat(count("SELECT COUNT(*) FROM poster_moderation_result r JOIN poster p ON p.poster_id = r.poster_id "
                + "WHERE p.campaign_id = ?", OLD_CAMPAIGN)).isZero();
        assertThat(count("SELECT COUNT(*) FROM poster WHERE campaign_id = ?", GENERATED_CAMPAIGN)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM poster_moderation_result")).isEqualTo(1);
        // 포스터를 잃은 캠페인은 그대로 남는다
        assertThat(count("SELECT COUNT(*) FROM campaign WHERE campaign_id IN (?, ?)", OLD_CAMPAIGN, GENERATED_CAMPAIGN))
                .isEqualTo(2);
    }

    @Test
    void 템플릿_표_셋과_poster의_template_id_열과_외래키가_없다() {
        flyway().load().migrate();

        assertThat(tables()).doesNotContain("template", "template_version", "template_quota");
        assertThat(count("SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() "
                + "AND table_name = 'poster' AND column_name = 'template_id'")).isZero();
        assertThat(count("SELECT COUNT(*) FROM information_schema.table_constraints WHERE table_schema = DATABASE() "
                + "AND constraint_name = 'fk_poster_template'")).isZero();
        assertThat(count("SELECT COUNT(*) FROM flyway_history_campaign WHERE version = '20' AND success = 1")).isEqualTo(1);
    }

    @Test
    void 템플릿_표가_비어_있어도_적용된다() {
        flyway().load().migrate();

        assertThat(count("SELECT COUNT(*) FROM poster")).isZero();
        assertThat(tables()).contains("poster", "poster_moderation_result", "poster_generation");
    }
}
