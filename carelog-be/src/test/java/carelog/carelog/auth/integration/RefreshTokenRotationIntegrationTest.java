package carelog.carelog.auth.integration;

import carelog.carelog.CarelogApplication;
import carelog.carelog.PostgreSqlTestContainerConfiguration;
import carelog.carelog.auth.app.AuthService;
import carelog.carelog.auth.app.JwtTokenProvider;
import carelog.carelog.auth.app.RefreshTokenHasher;
import carelog.carelog.auth.domain.RefreshTokenRepository;
import carelog.carelog.auth.web.dto.request.LoginRequest;
import carelog.carelog.auth.web.dto.request.TokenRefreshRequest;
import carelog.carelog.auth.web.dto.response.LoginResponse;
import carelog.carelog.auth.web.dto.response.TokenRefreshResponse;
import carelog.carelog.common.web.exception.CustomException;
import carelog.carelog.common.web.exception.ExceptionStatus;
import carelog.carelog.user.app.UserService;
import carelog.carelog.user.domain.ManagerType;
import carelog.carelog.user.domain.User;
import carelog.carelog.user.domain.UserRepository;
import carelog.carelog.user.web.dto.ManagerCreateRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * RPL-452 DB 수준 검증(Testcontainers PostgreSQL, CI에서 실행).
 * 동시 refresh 중 하나만 성공, 재사용 시 family 전체 폐기(폐기가 예외 뒤에도 커밋됨), 비활성 계정 차단,
 * 저장 값이 해시이고 원문이 없음을 확인한다.
 */
@SpringBootTest(classes = CarelogApplication.class)
@ActiveProfiles("test")
@Import(PostgreSqlTestContainerConfiguration.class)
class RefreshTokenRotationIntegrationTest {

    private static final String PASSWORD = "password123!";

    @Autowired private UserService userService;
    @Autowired private UserRepository userRepository;
    @Autowired private AuthService authService;
    @Autowired private RefreshTokenRepository refreshTokenRepository;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private JwtTokenProvider jwtTokenProvider;

    private UUID createManagerAndLogin(String prefix) {
        String userId = prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
        userService.createManager(new ManagerCreateRequest(
                userId, userId + "@example.com", PASSWORD, "RPL-452 테스트",
                ManagerType.PHYSICAL_THERAPIST, null, null));
        User user = userRepository.findByUserId(userId).orElseThrow();
        loginUserId = userId;
        return user.getAccountId();
    }

    private String loginUserId;

    @Test
    @DisplayName("같은 refresh token으로 동시에 두 번 갱신하면 정확히 한 요청만 성공하고 나머지는 401이다")
    void concurrentRefreshWithSameToken_onlyOneSucceeds() throws Exception {
        createManagerAndLogin("rpl452-race");
        String refresh = authService.login(new LoginRequest(loginUserId, PASSWORD)).refreshToken();

        int threads = 2;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Object>> results = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                Callable<Object> call = () -> {
                    start.await(10, TimeUnit.SECONDS);
                    try {
                        return authService.refreshToken(new TokenRefreshRequest(refresh));
                    } catch (CustomException e) {
                        return e;
                    }
                };
                results.add(pool.submit(call));
            }
            start.countDown();

            long successes = 0;
            long unauthorized = 0;
            for (Future<Object> f : results) {
                Object r = f.get(30, TimeUnit.SECONDS);
                if (r instanceof TokenRefreshResponse) {
                    successes++;
                } else if (r instanceof CustomException e
                        && e.getExceptionStatus() == ExceptionStatus.INVALID_REFRESH_TOKEN) {
                    unauthorized++;
                }
            }
            assertThat(successes).isEqualTo(1);
            assertThat(unauthorized).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
        // 원래 토큰 행은 소모(consumed) 또는 폐기(revoked) 상태여야 한다.
        Integer unusedOriginal = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM refresh_token WHERE token_hash = ? AND consumed_at IS NULL AND revoked_at IS NULL",
                Integer.class, RefreshTokenHasher.sha256Hex(refresh));
        assertThat(unusedOriginal).isZero();

    }

    @Test
    @DisplayName("회전된 토큰을 재사용하면 family 전체를 폐기하고, 최신 토큰도 이후 401이 된다")
    void reuseOfRotatedToken_revokesWholeFamilyAndPersists() {
        createManagerAndLogin("rpl452-reuse");
        LoginResponse login = authService.login(new LoginRequest(loginUserId, PASSWORD));
        String first = login.refreshToken();

        TokenRefreshResponse second = authService.refreshToken(new TokenRefreshRequest(first));
        String latest = second.refreshToken();

        // 이미 회전된 first를 재사용 -> 401, family 폐기
        assertThatThrownBy(() -> authService.refreshToken(new TokenRefreshRequest(first)))
                .isInstanceOf(CustomException.class)
                .hasFieldOrPropertyWithValue("exceptionStatus", ExceptionStatus.INVALID_REFRESH_TOKEN)
                .satisfies(e -> assertThat(((Throwable) e).getMessage()).doesNotContain(first, latest));

        // 폐기는 예외 뒤에도 커밋되어야 하므로, 정상 발급되었던 최신 토큰도 이제 거부된다
        assertThatThrownBy(() -> authService.refreshToken(new TokenRefreshRequest(latest)))
                .isInstanceOf(CustomException.class)
                .hasFieldOrPropertyWithValue("exceptionStatus", ExceptionStatus.INVALID_REFRESH_TOKEN);

        // family 전체(first, latest)의 행이 모두 revoked_at을 가져야 한다
        Integer activeInFamily = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM refresh_token WHERE revoked_at IS NULL AND family_id = " +
                        "(SELECT family_id FROM refresh_token WHERE token_hash = ?)",
                Integer.class, RefreshTokenHasher.sha256Hex(first));
        assertThat(activeInFamily).isZero();
        Integer firstRevoked = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM refresh_token WHERE token_hash = ? AND revoked_at IS NOT NULL",
                Integer.class, RefreshTokenHasher.sha256Hex(first));
        assertThat(firstRevoked).isEqualTo(1);
    }

    @Test
    @DisplayName("해시 컬럼에는 원문이 없고 해시로 행을 찾는다(1단계: 구 코드 호환 평문은 함께 남는다)")
    void storedValueIsHashNotRawToken() {
        createManagerAndLogin("rpl452-hash");
        String raw = authService.login(new LoginRequest(loginUserId, PASSWORD)).refreshToken();

        // 해시 컬럼에는 원문이 없고, 해시로 행을 찾을 수 있어야 한다.
        Integer rawInHashColumn = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM refresh_token WHERE token_hash = ?", Integer.class, raw);
        assertThat(rawInHashColumn).isZero();
        Integer hashedRows = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM refresh_token WHERE token_hash = ?", Integer.class,
                RefreshTokenHasher.sha256Hex(raw));
        assertThat(hashedRows).isEqualTo(1);
        // 1단계 호환: 구 코드 롤백을 위해 유효 토큰의 평문은 함께 남는다(2단계에서 제거).
        Integer plaintextRows = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM refresh_token WHERE refresh_token = ?", Integer.class, raw);
        assertThat(plaintextRows).isEqualTo(1);
    }

    @Test
    @DisplayName("구 코드가 쓴 해시 NULL 행(평문만 있음)도 신 코드가 갱신하고, 재제출은 재사용으로 거부한다")
    void legacyRowWithNullHash_refreshesAdoptsHashAndDetectsReuse() {
        UUID accountId = createManagerAndLogin("rpl452-legacy");
        String raw = jwtTokenProvider.generateRefreshToken(accountId);
        // 구 코드(1단계 이전 INSERT 형태)가 만든 행: 평문만 있고 token_hash·family_id가 없다
        jdbcTemplate.update(
                "INSERT INTO refresh_token (refresh_token, account_id, token_expires_at, created_at, updated_at) " +
                        "VALUES (?, ?, ?, now(), now())",
                raw, accountId, OffsetDateTime.now().plusDays(7));

        TokenRefreshResponse refreshed = authService.refreshToken(new TokenRefreshRequest(raw));
        assertThat(refreshed.refreshToken()).isNotBlank();

        // 평문 일치로 찾은 행에 해시가 채워지고 소모 표시가 찍혔는지 확인한다
        Integer adoptedAndConsumed = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM refresh_token WHERE token_hash = ? AND consumed_at IS NOT NULL " +
                        "AND family_id IS NOT NULL",
                Integer.class, RefreshTokenHasher.sha256Hex(raw));
        assertThat(adoptedAndConsumed).isEqualTo(1);

        assertThatThrownBy(() -> authService.refreshToken(new TokenRefreshRequest(raw)))
                .isInstanceOf(CustomException.class)
                .hasFieldOrPropertyWithValue("exceptionStatus", ExceptionStatus.INVALID_REFRESH_TOKEN);
    }

    @Test
    @DisplayName("백필된 행을 구 코드 SQL로 회전한 뒤 이전 토큰을 제출하면 401이고 family 전체를 폐기한다")
    void backfilledRowRotatedByOldCode_previousTokenRevokesFamily() {
        UUID accountId = createManagerAndLogin("rpl452-oldrot");
        String previous = jwtTokenProvider.generateRefreshToken(accountId);
        String rotatedByOldCode = jwtTokenProvider.generateRefreshToken(accountId);
        UUID family = UUID.randomUUID();
        OffsetDateTime expiry = OffsetDateTime.now().plusDays(7);
        // V11 백필과 같은 상태: 해시·family가 채워진 행
        jdbcTemplate.update(
                "INSERT INTO refresh_token (refresh_token, token_hash, family_id, account_id, token_expires_at, created_at, updated_at) " +
                        "VALUES (?, ?, ?, ?, ?, now(), now())",
                previous, RefreshTokenHasher.sha256Hex(previous), family, accountId, expiry);
        // 구 코드 회전 SQL: 평문만 바뀌고 해시는 이전 토큰을 가리킨 채 남는다
        Integer overwritten = jdbcTemplate.update(
                "UPDATE refresh_token SET refresh_token = ?, token_expires_at = ?, updated_at = now() WHERE refresh_token = ?",
                rotatedByOldCode, expiry, previous);
        assertThat(overwritten).isEqualTo(1);

        // 이전 토큰 재제출: 재사용으로 401, 같은 family 전체 폐기
        assertThatThrownBy(() -> authService.refreshToken(new TokenRefreshRequest(previous)))
                .isInstanceOf(CustomException.class)
                .hasFieldOrPropertyWithValue("exceptionStatus", ExceptionStatus.INVALID_REFRESH_TOKEN);

        Integer activeInFamily = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM refresh_token WHERE family_id = ? AND revoked_at IS NULL",
                Integer.class, family);
        assertThat(activeInFamily).isZero();
    }

    @Test
    @DisplayName("비활성 계정은 로그인과 갱신 모두 거부되고, 기존 토큰은 401이 된다")
    void inactiveAccount_cannotLoginOrRefresh() {
        UUID accountId = createManagerAndLogin("rpl452-inactive");
        String raw = authService.login(new LoginRequest(loginUserId, PASSWORD)).refreshToken();

        jdbcTemplate.update("UPDATE platform_accounts SET status = 'INACTIVE' WHERE id = ?", accountId);

        assertThatThrownBy(() -> authService.login(new LoginRequest(loginUserId, PASSWORD)))
                .isInstanceOf(CustomException.class)
                .hasFieldOrPropertyWithValue("exceptionStatus", ExceptionStatus.INVALID_CREDENTIALS);
        assertThatThrownBy(() -> authService.refreshToken(new TokenRefreshRequest(raw)))
                .isInstanceOf(CustomException.class)
                .hasFieldOrPropertyWithValue("exceptionStatus", ExceptionStatus.INVALID_REFRESH_TOKEN);
    }
}
