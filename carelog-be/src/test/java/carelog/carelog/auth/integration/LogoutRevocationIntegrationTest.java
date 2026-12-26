package carelog.carelog.auth.integration;

import carelog.carelog.CarelogApplication;
import carelog.carelog.PostgreSqlTestContainerConfiguration;
import carelog.carelog.auth.app.AuthService;
import carelog.carelog.auth.app.JwtTokenProvider;
import carelog.carelog.auth.app.LogoutIncompleteException;
import carelog.carelog.auth.app.port.TokenBlacklistPort;
import carelog.carelog.auth.domain.RefreshTokenRepository;
import carelog.carelog.auth.web.dto.request.LoginRequest;
import carelog.carelog.auth.web.dto.request.TokenRefreshRequest;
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
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * RPL-427 로그아웃·refresh 동시성과 장애 복구 DB 시험(Testcontainers PostgreSQL, CI에서 실행).
 *
 * <p>잠금 순서는 결정적으로 만든다. 먼저 잠근 쪽이 커밋하기 전까지 상대 요청은 대기해야 한다.
 * 잠금이 없으면 회전으로 생긴 새 세션이 로그아웃 뒤에도 남으므로 시험이 실패한다.
 */
@SpringBootTest(classes = CarelogApplication.class)
@ActiveProfiles("test")
@Import(PostgreSqlTestContainerConfiguration.class)
class LogoutRevocationIntegrationTest {

    private static final String PASSWORD = "password123!";

    @Autowired private UserService userService;
    @Autowired private UserRepository userRepository;
    @Autowired private AuthService authService;
    @Autowired private RefreshTokenRepository refreshTokenRepository;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private JwtTokenProvider jwtTokenProvider;
    @Autowired private PlatformTransactionManager transactionManager;

    @MockitoBean private TokenBlacklistPort tokenBlacklistPort;

    private UUID createManagerAndLogin(String prefix, String[] refreshOut) {
        String userId = prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
        userService.createManager(new ManagerCreateRequest(
                userId, userId + "@example.com", PASSWORD, "RPL-427 테스트",
                ManagerType.PHYSICAL_THERAPIST));
        User user = userRepository.findByUserId(userId).orElseThrow();
        refreshOut[0] = authService.login(new LoginRequest(userId, PASSWORD)).refreshToken();
        return user.getAccountId();
    }

    private Integer activeSessions(UUID accountId) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM refresh_token WHERE account_id = ? AND revoked_at IS NULL AND consumed_at IS NULL",
                Integer.class, accountId);
    }

    /**
     * 상대 요청이 advisory lock 대기(granted=false)에 실제로 들어갔는지 pg_locks로 확인한다.
     * 시간 대기 대신 대기 상태를 관측하므로 결과가 실행 속도에 의존하지 않는다.
     */
    private void awaitBlockedOnAdvisoryLock() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < deadline) {
            Integer waiting = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM pg_locks WHERE locktype = 'advisory' AND NOT granted",
                    Integer.class);
            if (waiting != null && waiting > 0) {
                return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("상대 요청이 계정 잠금에서 대기하지 않았다");
    }

    @Test
    @DisplayName("회전이 먼저 잠근 뒤 로그아웃이 대기하면, 로그아웃 뒤에 사용 가능한 세션이 남지 않는다")
    void rotationHoldsLockFirst_logoutAfterLeavesNoUsableSession() throws Exception {
        String[] refresh = new String[1];
        UUID accountId = createManagerAndLogin("rpl427-rot-first", refresh);
        String access = jwtTokenProvider.generateAccessToken(accountId, UUID.randomUUID(), "MANAGER", UUID.randomUUID());
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch refreshed = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            // 회전 트랜잭션: refresh 호출 뒤 커밋을 release가 풀 때까지 멈춘다. 계정 잠금은 그동안 유지된다.
            Future<Object> rotation = pool.submit(() -> tx.execute(status -> {
                try {
                    TokenRefreshResponse response = authService.refreshToken(new TokenRefreshRequest(refresh[0]));
                    refreshed.countDown();
                    release.await(60, TimeUnit.SECONDS);
                    return response;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                } finally {
                    refreshed.countDown();
                }
            }));
            assertThat(refreshed.await(30, TimeUnit.SECONDS)).isTrue();

            // 로그아웃은 회전이 잡은 잠금에서 대기해야 한다.
            Future<Object> logout = pool.submit((Callable<Object>) () -> {
                authService.logout(accountId, access);
                return "done";
            });
            awaitBlockedOnAdvisoryLock();
            assertThat(logout.isDone()).as("로그아웃은 회전 커밋 전까지 대기해야 한다").isFalse();

            // 회전 커밋을 풀고, 대기하던 로그아웃이 그 뒤에 끝나야 한다.
            release.countDown();
            assertThat(rotation.get(30, TimeUnit.SECONDS)).isNotNull();
            assertThat(logout.get(30, TimeUnit.SECONDS)).isEqualTo("done");
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
        assertThat(activeSessions(accountId)).as("로그아웃 뒤 사용 가능한 세션이 없어야 한다").isZero();
        assertThatThrownBy(() -> authService.refreshToken(new TokenRefreshRequest(refresh[0])))
                .isInstanceOf(CustomException.class);
    }

    @Test
    @DisplayName("로그아웃이 먼저 잠근 뒤 회전이 대기하면, 회전은 삭제된 세션을 쓰지 못하고 새 세션도 생기지 않는다")
    void logoutHoldsLockFirst_rotationAfterCreatesNoSession() throws Exception {
        String[] refresh = new String[1];
        UUID accountId = createManagerAndLogin("rpl427-out-first", refresh);
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            // 로그아웃 쪽 임계구역을 재현한다: 같은 잠금 키와 같은 삭제를 실행하고 커밋을 release까지 늦춘다.
            Future<Object> logoutHold = pool.submit(() -> tx.execute(status -> {
                refreshTokenRepository.lockAccountSessions(accountId.toString());
                refreshTokenRepository.deleteByAccountId(accountId);
                held.countDown();
                try {
                    release.await(60, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
                return "held";
            }));
            assertThat(held.await(30, TimeUnit.SECONDS)).isTrue();
            Future<Object> rotation = pool.submit(() -> {
                try {
                    return authService.refreshToken(new TokenRefreshRequest(refresh[0]));
                } catch (CustomException e) {
                    return e;
                }
            });
            awaitBlockedOnAdvisoryLock();
            assertThat(rotation.isDone()).as("회전은 로그아웃 커밋 전까지 대기해야 한다").isFalse();
            release.countDown();
            Object rotationResult = rotation.get(30, TimeUnit.SECONDS);
            assertThat(logoutHold.get(30, TimeUnit.SECONDS)).isEqualTo("held");
            assertThat(rotationResult).isInstanceOf(CustomException.class);
            assertThat(((CustomException) rotationResult).getExceptionStatus())
                    .isEqualTo(ExceptionStatus.REFRESH_TOKEN_NOT_FOUND);
        } finally {
            pool.shutdownNow();
        }
        assertThat(activeSessions(accountId)).as("로그아웃 뒤 새 세션이 생기면 안 된다").isZero();
    }

    @Test
    @DisplayName("차단이 처음 실패(503)하고 세션은 DB에서 커밋 삭제된 뒤, 같은 요청 재시도는 204이고 차단이 기록되며 옛 refresh는 거절된다")
    void blacklistFailureThenRetry_completesAndOldRefreshRejected() {
        String[] refresh = new String[1];
        UUID accountId = createManagerAndLogin("rpl427-recover", refresh);
        String access = jwtTokenProvider.generateAccessToken(accountId, UUID.randomUUID(), "MANAGER", UUID.randomUUID());
        doThrow(new RuntimeException("redis down")).doNothing()
                .when(tokenBlacklistPort).addToBlacklist(anyString(), any(Duration.class));

        // 1차: 세션은 커밋 삭제되고 차단만 실패 → 503용 예외
        assertThatThrownBy(() -> authService.logout(accountId, access))
                .isInstanceOfSatisfying(LogoutIncompleteException.class,
                        e -> assertThat(e.isSessionRevoked()).isTrue());
        // 별도 연결(JdbcTemplate)에서 보이므로 세션 삭제가 실제로 커밋되었다
        assertThat(activeSessions(accountId)).isZero();

        // 옛 refresh token은 이 시점에 이미 거절된다
        assertThatThrownBy(() -> authService.refreshToken(new TokenRefreshRequest(refresh[0])))
                .isInstanceOf(CustomException.class);

        // 2차: 같은 요청 재시도는 성공하고 차단이 기록된다(세션이 없어도 차단 수행)
        authService.logout(accountId, access);
        verify(tokenBlacklistPort, times(2)).addToBlacklist(anyString(), any(Duration.class));
        assertThat(activeSessions(accountId)).isZero();
    }
}
