package carelog.carelog.migration;

import carelog.carelog.auth.app.RefreshTokenHasher;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.OffsetDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * RPL-452 1단계(Expand) V11 마이그레이션 검증.
 *
 * <p>(1) V11 이전에 있던 평문 행이 V11 후에도 평문을 유지하고 해시·family가 백필된다.
 * (2) V11 적용 DB 위에서 구 코드 SQL(평문 INSERT·평문 조회·평문 UPDATE)이 그대로 성공한다(롤백 가능성).
 * Spring 컨텍스트 없이 Flyway와 Testcontainers만 쓴다.
 */
class RefreshTokenExpandMigrationTest {

    static PostgreSQLContainer<?> POSTGRES;
    private static final String MIGRATION_DIR = "src/main/resources/db/migration/";

    @BeforeAll
    static void startContainer() {
        POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");
        POSTGRES.start();
    }

    @AfterAll
    static void stopContainer() {
        POSTGRES.stop();
    }

    @DisplayName("V11 이전의 평문 행은 V11 후에도 평문이 남고, 해시와 family가 백필되며, 평문 컬럼은 NOT NULL을 유지한다")
    @Test
    void legacyPlaintextRow_keepsPlaintextAndBackfillsHashAndFamily() throws Exception {
        String jdbcUrl = createDatabase("expand_backfill_db");
        applyV1Directly(jdbcUrl);
        migrateTo(jdbcUrl, "10");

        UUID accountId = UUID.randomUUID();
        String legacyToken = "legacy-plaintext-token-for-expand-test";
        try (Connection conn = connect(jdbcUrl)) {
            insertPlatformAccount(conn, accountId);
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO refresh_token (refresh_token, account_id, token_expires_at, created_at, updated_at) " +
                            "VALUES (?, ?, ?, now(), now())")) {
                ps.setString(1, legacyToken);
                ps.setObject(2, accountId);
                ps.setObject(3, OffsetDateTime.now().plusDays(7));
                ps.executeUpdate();
            }
        }

        var result = migrateTo(jdbcUrl, null);
        assertThat(result.success).isTrue();

        try (Connection conn = connect(jdbcUrl)) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT refresh_token, token_hash, family_id FROM refresh_token WHERE account_id = ?")) {
                ps.setObject(1, accountId);
                try (ResultSet rs = ps.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getString("refresh_token")).isEqualTo(legacyToken);
                    assertThat(rs.getString("token_hash")).isEqualTo(RefreshTokenHasher.sha256Hex(legacyToken));
                    assertThat(rs.getObject("family_id", UUID.class)).isNotNull();
                }
            }
            assertThat(nullable(conn, "refresh_token", "refresh_token")).isEqualTo("NO");
            assertThat(nullable(conn, "refresh_token", "token_hash")).isEqualTo("YES");
            assertThat(nullable(conn, "refresh_token", "family_id")).isEqualTo("YES");
        }
    }

    @DisplayName("V11 적용 DB 위에서 구 코드 SQL(평문 INSERT·평문 조회·평문 UPDATE)이 그대로 성공한다")
    @Test
    void oldCodeSql_succeedsOnV11Schema() throws Exception {
        String jdbcUrl = createDatabase("expand_rollback_db");
        applyV1Directly(jdbcUrl);
        var result = migrateTo(jdbcUrl, null);
        assertThat(result.success).isTrue();

        UUID accountId = UUID.randomUUID();
        String oldToken = "old-code-token";
        String rotatedToken = "old-code-rotated-token";
        try (Connection conn = connect(jdbcUrl)) {
            insertPlatformAccount(conn, accountId);

            // 구 코드 로그인 INSERT 형태(해시·family 컬럼 없음)
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO refresh_token (refresh_token, account_id, token_expires_at, created_at, updated_at) " +
                            "VALUES (?, ?, ?, now(), now())")) {
                ps.setString(1, oldToken);
                ps.setObject(2, accountId);
                ps.setObject(3, OffsetDateTime.now().plusDays(7));
                ps.executeUpdate();
            }
            // 구 코드 조회 형태(평문 일치)
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT COUNT(*) FROM refresh_token WHERE refresh_token = ?")) {
                ps.setString(1, oldToken);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    assertThat(rs.getInt(1)).isEqualTo(1);
                }
            }
            // 구 코드 회전 형태(같은 행의 평문 갱신)
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE refresh_token SET refresh_token = ?, token_expires_at = ?, updated_at = now() " +
                            "WHERE refresh_token = ?")) {
                ps.setString(1, rotatedToken);
                ps.setObject(2, OffsetDateTime.now().plusDays(14));
                ps.setString(3, oldToken);
                assertThat(ps.executeUpdate()).isEqualTo(1);
            }
        }
    }

    private static String nullable(Connection conn, String table, String column) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT is_nullable FROM information_schema.columns WHERE table_name = ? AND column_name = ?")) {
            ps.setString(1, table);
            ps.setString(2, column);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getString(1);
            }
        }
    }

    private static void insertPlatformAccount(Connection conn, UUID accountId) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO platform_accounts (id, status, created_at, updated_at) VALUES (?, 'ACTIVE', now(), now())")) {
            ps.setObject(1, accountId);
            ps.executeUpdate();
        }
    }

    private static Flyway configure(String jdbcUrl, String target) {
        var config = Flyway.configure()
                .dataSource(jdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword())
                .baselineOnMigrate(true)
                .baselineVersion("1");
        if (target != null) {
            config = config.target(target);
        }
        return config.load();
    }

    private static org.flywaydb.core.api.output.MigrateResult migrateTo(String jdbcUrl, String target) {
        return configure(jdbcUrl, target).migrate();
    }

    private static Connection connect(String jdbcUrl) throws Exception {
        return DriverManager.getConnection(jdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    private static void applyV1Directly(String jdbcUrl) throws Exception {
        String sql = Files.readString(Path.of(MIGRATION_DIR + "V1__baseline_current_schema.sql"));
        try (Connection conn = connect(jdbcUrl); Statement st = conn.createStatement()) {
            st.execute(sql);
        }
    }

    private static String createDatabase(String dbName) throws Exception {
        try (Connection admin = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             Statement st = admin.createStatement()) {
            st.executeUpdate("CREATE DATABASE " + dbName);
        }
        String base = POSTGRES.getJdbcUrl();
        return base.substring(0, base.lastIndexOf('/') + 1) + dbName;
    }
}
