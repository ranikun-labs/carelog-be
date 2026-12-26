package carelog.carelog.auth.app;

import carelog.carelog.auth.app.port.AccountStatusPort;
import carelog.carelog.auth.app.port.CRMIdentityProjectionPort;
import carelog.carelog.auth.app.port.CredentialPort;
import carelog.carelog.auth.app.port.TokenBlacklistPort;
import carelog.carelog.auth.app.port.TokenSessionPort;
import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.Claims;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * RPL-427 로그아웃 폐기 순서와 부분 실패 계약 시험.
 *
 * <p>계약(platform-v2-auth-contract §9.2~§9.4): refresh 세션 삭제를 먼저 확정하고, 그다음 access 차단(Redis)을 한다.
 * 세션 삭제가 실패하면 차단을 시도하지 않는다. 하나라도 실패하면 성공 응답을 주지 않는다.
 * 같은 요청을 다시 보내도 안전해야 한다(세션이 없어도 차단을 수행한다).
 */
@ExtendWith(MockitoExtension.class)
class AuthLogoutRevocationOrderTest {

    private static final UUID ACCOUNT_ID = UUID.fromString("33333333-3333-3333-3333-333333333333");
    private static final String ACCESS_TOKEN = "access-token-value";
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-26T00:00:00Z"), ZoneOffset.UTC);

    @Mock private CredentialPort credentialPort;
    @Mock private CRMIdentityProjectionPort crmIdentityProjectionPort;
    @Mock private TokenSessionPort tokenSessionPort;
    @Mock private JwtTokenProvider jwtTokenProvider;
    @Mock private TokenBlacklistPort tokenBlacklistPort;
    @Mock private AccountStatusPort accountStatusPort;

    private AuthServiceImpl authService;

    @BeforeEach
    void setUp() {
        authService = new AuthServiceImpl(
                credentialPort, crmIdentityProjectionPort, tokenSessionPort,
                jwtTokenProvider, tokenBlacklistPort, FIXED_CLOCK, accountStatusPort
        );
    }

    @DisplayName("성공 시 세션 삭제를 먼저 하고 그다음 access 토큰을 provider TTL로 차단한다")
    @Test
    void success_deletesSessionFirstThenBlacklists() {
        Duration ttl = Duration.ofMinutes(5);
        when(jwtTokenProvider.getRemainingValidity(ACCESS_TOKEN)).thenReturn(ttl);

        assertThatCode(() -> authService.logout(ACCOUNT_ID, ACCESS_TOKEN)).doesNotThrowAnyException();

        InOrder inOrder = inOrder(tokenSessionPort, tokenBlacklistPort);
        inOrder.verify(tokenSessionPort).deleteForAccount(ACCOUNT_ID);
        inOrder.verify(tokenBlacklistPort).addToBlacklist(ACCESS_TOKEN, ttl);
    }

    @DisplayName("Redis 차단이 실패하면 세션 삭제는 이미 끝난 상태이고 503용 예외(sessionRevoked=true)를 던진다")
    @Test
    void redisFailure_keepsSessionDeletedAndReportsIncomplete() {
        when(jwtTokenProvider.getRemainingValidity(ACCESS_TOKEN)).thenReturn(Duration.ofMinutes(5));
        doThrow(new RuntimeException("redis down")).when(tokenBlacklistPort).addToBlacklist(any(), any());

        assertThatThrownBy(() -> authService.logout(ACCOUNT_ID, ACCESS_TOKEN))
                .isInstanceOfSatisfying(LogoutIncompleteException.class,
                        e -> org.assertj.core.api.Assertions.assertThat(e.isSessionRevoked()).isTrue());

        InOrder inOrder = inOrder(tokenSessionPort, tokenBlacklistPort);
        inOrder.verify(tokenSessionPort).deleteForAccount(ACCOUNT_ID);
        inOrder.verify(tokenBlacklistPort).addToBlacklist(any(), any());
    }

    @DisplayName("세션 삭제가 실패하면 차단을 시도하지 않고 503용 예외(sessionRevoked=false)를 던진다")
    @Test
    void sessionDeleteFailure_skipsBlacklistAndReportsIncomplete() {
        doThrow(new RuntimeException("db down")).when(tokenSessionPort).deleteForAccount(ACCOUNT_ID);

        assertThatThrownBy(() -> authService.logout(ACCOUNT_ID, ACCESS_TOKEN))
                .isInstanceOfSatisfying(LogoutIncompleteException.class,
                        e -> org.assertj.core.api.Assertions.assertThat(e.isSessionRevoked()).isFalse());

        verify(tokenBlacklistPort, never()).addToBlacklist(any(), any());
    }

    @DisplayName("Redis 복구 뒤 같은 요청을 다시 보내면 세션 삭제와 차단을 모두 수행해 성공한다")
    @Test
    void retryAfterRedisRecovery_succeedsAndBlacklists() {
        Duration ttl = Duration.ofMinutes(5);
        when(jwtTokenProvider.getRemainingValidity(ACCESS_TOKEN)).thenReturn(ttl);
        doThrow(new RuntimeException("redis down"))
                .doNothing()
                .when(tokenBlacklistPort).addToBlacklist(ACCESS_TOKEN, ttl);

        assertThatThrownBy(() -> authService.logout(ACCOUNT_ID, ACCESS_TOKEN))
                .isInstanceOf(LogoutIncompleteException.class);
        assertThatCode(() -> authService.logout(ACCOUNT_ID, ACCESS_TOKEN)).doesNotThrowAnyException();

        verify(tokenSessionPort, org.mockito.Mockito.times(2)).deleteForAccount(ACCOUNT_ID);
        verify(tokenBlacklistPort, org.mockito.Mockito.times(2)).addToBlacklist(ACCESS_TOKEN, ttl);
    }

    @DisplayName("이미 세션이 없는 중복 로그아웃도 성공하고 차단을 수행한다(멱등)")
    @Test
    void duplicateLogout_isIdempotentAndStillBlacklists() {
        Duration ttl = Duration.ofMinutes(5);
        when(jwtTokenProvider.getRemainingValidity(ACCESS_TOKEN)).thenReturn(ttl);

        assertThatCode(() -> authService.logout(ACCOUNT_ID, ACCESS_TOKEN)).doesNotThrowAnyException();
        assertThatCode(() -> authService.logout(ACCOUNT_ID, ACCESS_TOKEN)).doesNotThrowAnyException();

        verify(tokenSessionPort, org.mockito.Mockito.times(2)).deleteForAccount(ACCOUNT_ID);
        verify(tokenBlacklistPort, org.mockito.Mockito.times(2)).addToBlacklist(ACCESS_TOKEN, ttl);
    }

    @DisplayName("만료된 access 토큰이라도 TTL 계산 예외로 세션 삭제를 건너뛰지 않고, 차단할 것이 없으므로 성공한다")
    @Test
    void expiredAccessToken_stillDeletesSessionAndDoesNotFail() {
        Claims claims = mock(Claims.class);
        when(jwtTokenProvider.getRemainingValidity(ACCESS_TOKEN))
                .thenThrow(new ExpiredJwtException(null, claims, "expired"));

        assertThatCode(() -> authService.logout(ACCOUNT_ID, ACCESS_TOKEN)).doesNotThrowAnyException();

        verify(tokenSessionPort).deleteForAccount(ACCOUNT_ID);
        verify(tokenBlacklistPort, never()).addToBlacklist(any(), any());
    }

    @DisplayName("0 이하 TTL(경계 시각 만료)이면 차단 등록 없이 세션 삭제 후 성공한다")
    @Test
    void zeroTtl_deletesSessionAndSkipsBlacklist() {
        when(jwtTokenProvider.getRemainingValidity(ACCESS_TOKEN)).thenReturn(Duration.ZERO);

        assertThatCode(() -> authService.logout(ACCOUNT_ID, ACCESS_TOKEN)).doesNotThrowAnyException();

        verify(tokenSessionPort).deleteForAccount(ACCOUNT_ID);
        verify(tokenBlacklistPort, never()).addToBlacklist(any(), any());
    }

    @DisplayName("서명 불일치 토큰은 204가 아니라 세션 삭제를 확정한 뒤 503용 예외(sessionRevoked=true)를 던지고 차단은 기록하지 않는다")
    @Test
    void invalidSignature_keepsSessionDeletedAndReportsIncomplete() {
        when(jwtTokenProvider.getRemainingValidity(ACCESS_TOKEN))
                .thenThrow(new io.jsonwebtoken.security.SignatureException("bad signature"));

        assertThatThrownBy(() -> authService.logout(ACCOUNT_ID, ACCESS_TOKEN))
                .isInstanceOfSatisfying(LogoutIncompleteException.class,
                        e -> org.assertj.core.api.Assertions.assertThat(e.isSessionRevoked()).isTrue());

        verify(tokenSessionPort).deleteForAccount(ACCOUNT_ID);
        verify(tokenBlacklistPort, never()).addToBlacklist(any(), any());
    }

    @DisplayName("형식이 깨진 토큰도 204가 아니라 세션 삭제 확정 뒤 503용 예외(sessionRevoked=true)를 던진다")
    @Test
    void malformedToken_keepsSessionDeletedAndReportsIncomplete() {
        when(jwtTokenProvider.getRemainingValidity(ACCESS_TOKEN))
                .thenThrow(new io.jsonwebtoken.MalformedJwtException("malformed"));

        assertThatThrownBy(() -> authService.logout(ACCOUNT_ID, ACCESS_TOKEN))
                .isInstanceOfSatisfying(LogoutIncompleteException.class,
                        e -> org.assertj.core.api.Assertions.assertThat(e.isSessionRevoked()).isTrue());

        verify(tokenSessionPort).deleteForAccount(ACCOUNT_ID);
        verify(tokenBlacklistPort, never()).addToBlacklist(any(), any());
    }
}
