package carelog.carelog.auth.app;

import carelog.carelog.auth.app.port.AccountStatusPort;
import carelog.carelog.auth.app.port.CRMIdentityProjectionPort;
import carelog.carelog.auth.app.port.CredentialPort;
import carelog.carelog.auth.app.port.RefreshSession;
import carelog.carelog.auth.app.port.TokenBlacklistPort;
import carelog.carelog.auth.app.port.TokenSessionPort;
import carelog.carelog.auth.web.dto.request.LoginRequest;
import carelog.carelog.auth.web.dto.request.TokenRefreshRequest;
import carelog.carelog.common.web.exception.CustomException;
import carelog.carelog.common.web.exception.ExceptionStatus;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * RPL-452 회귀 테스트: 재사용 감지(family 폐기), 비활성 계정 로그인·refresh 거부,
 * 예외 메시지에 원문 토큰 미포함, 해시 저장 값, refresh JWT의 jti/typ 클레임.
 */
@ExtendWith(MockitoExtension.class)
class RefreshTokenHardeningTest {

    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-07-20T00:00:00Z"), ZoneOffset.UTC);
    private static final UUID ACCOUNT_ID = UUID.fromString("33333333-3333-3333-3333-333333333333");
    private static final UUID FAMILY_ID = UUID.fromString("66666666-6666-6666-6666-666666666666");
    private static final String RAW_TOKEN = "raw-refresh-token-SECRET-MARKER";

    @Mock private CredentialPort credentialPort;
    @Mock private CRMIdentityProjectionPort crmIdentityProjectionPort;
    @Mock private TokenSessionPort tokenSessionPort;
    @Mock private JwtTokenProvider jwtTokenProvider;
    @Mock private TokenBlacklistPort tokenBlacklistPort;
    @Mock private AccountStatusPort accountStatusPort;

    private AuthServiceImpl newService() {
        return new AuthServiceImpl(credentialPort, crmIdentityProjectionPort, tokenSessionPort,
                jwtTokenProvider, tokenBlacklistPort, FIXED_CLOCK, accountStatusPort);
    }

    private static UserPrincipal principal() {
        return new UserPrincipal() {
            @Override public UUID getAccountId() { return ACCOUNT_ID; }
            @Override public String getUserId() { return "manager"; }
            @Override public UUID getOrganizationId() { return UUID.randomUUID(); }
            @Override public String getRole() { return "MANAGER"; }
            @Override public UUID getPublicId() { return UUID.randomUUID(); }
        };
    }

    @DisplayName("이미 회전된 토큰이 재제출되면 같은 family를 폐기하고 401(INVALID_REFRESH_TOKEN)을 던진다")
    @Test
    void reuseOfConsumedToken_revokesFamilyAndRejects() {
        RefreshSession consumed = new RefreshSession(
                RefreshTokenHasher.sha256Hex(RAW_TOKEN), ACCOUNT_ID, FAMILY_ID,
                OffsetDateTime.now(FIXED_CLOCK).plusDays(1), true);
        when(jwtTokenProvider.validateToken(RAW_TOKEN)).thenReturn(true);
        when(jwtTokenProvider.getAccountIdFromToken(RAW_TOKEN)).thenReturn(ACCOUNT_ID);
        when(tokenSessionPort.findByToken(RAW_TOKEN)).thenReturn(java.util.Optional.of(consumed));

        assertThatThrownBy(() -> newService().refreshToken(new TokenRefreshRequest(RAW_TOKEN)))
                .isInstanceOf(CustomException.class)
                .hasFieldOrPropertyWithValue("exceptionStatus", ExceptionStatus.INVALID_REFRESH_TOKEN);

        verify(tokenSessionPort).revokeFamily(consumed);
        verify(tokenSessionPort, never()).rotate(any(), any(), any());
        verifyNoInteractions(crmIdentityProjectionPort);
        verify(jwtTokenProvider, never()).generateRefreshToken(any());
    }

    @DisplayName("재사용 거부 예외 메시지에는 원문 토큰이 없다")
    @Test
    void reuseRejection_messageHasNoRawToken() {
        RefreshSession consumed = new RefreshSession(
                RefreshTokenHasher.sha256Hex(RAW_TOKEN), ACCOUNT_ID, FAMILY_ID, OffsetDateTime.now(FIXED_CLOCK), true);
        when(jwtTokenProvider.validateToken(RAW_TOKEN)).thenReturn(true);
        when(jwtTokenProvider.getAccountIdFromToken(RAW_TOKEN)).thenReturn(ACCOUNT_ID);
        when(tokenSessionPort.findByToken(RAW_TOKEN)).thenReturn(java.util.Optional.of(consumed));

        assertThatThrownBy(() -> newService().refreshToken(new TokenRefreshRequest(RAW_TOKEN)))
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain(RAW_TOKEN));
    }

    @DisplayName("비활성 계정은 비밀번호가 맞아도 INVALID_CREDENTIALS로 거부되고 토큰·세션을 만들지 않는다")
    @Test
    void inactiveAccount_loginRejectedWithoutTokensOrSession() {
        when(credentialPort.authenticate("manager", "pw")).thenReturn(principal());
        when(accountStatusPort.isActive(any())).thenReturn(false);

        assertThatThrownBy(() -> newService().login(new LoginRequest("manager", "pw")))
                .isInstanceOf(CustomException.class)
                .hasFieldOrPropertyWithValue("exceptionStatus", ExceptionStatus.INVALID_CREDENTIALS);

        verifyNoInteractions(tokenSessionPort);
        verify(jwtTokenProvider, never()).generateAccessToken(any(), any(), any(), any());
        verify(jwtTokenProvider, never()).generateRefreshToken(any());
    }

    @DisplayName("비활성 계정의 refresh는 세션을 삭제하고 INVALID_REFRESH_TOKEN(401)으로 거부하며 회전하지 않는다")
    @Test
    void inactiveAccount_refreshDeletesSessionsAndRejects() {
        RefreshSession session = new RefreshSession(
                RefreshTokenHasher.sha256Hex(RAW_TOKEN), ACCOUNT_ID, FAMILY_ID,
                OffsetDateTime.now(FIXED_CLOCK).plusDays(1), false);
        when(jwtTokenProvider.validateToken(RAW_TOKEN)).thenReturn(true);
        when(jwtTokenProvider.getAccountIdFromToken(RAW_TOKEN)).thenReturn(ACCOUNT_ID);
        when(tokenSessionPort.findByToken(RAW_TOKEN)).thenReturn(java.util.Optional.of(session));
        when(accountStatusPort.isActive(ACCOUNT_ID)).thenReturn(false);

        assertThatThrownBy(() -> newService().refreshToken(new TokenRefreshRequest(RAW_TOKEN)))
                .isInstanceOf(CustomException.class)
                .hasFieldOrPropertyWithValue("exceptionStatus", ExceptionStatus.INVALID_REFRESH_TOKEN);

        verify(tokenSessionPort).deleteForAccount(ACCOUNT_ID);
        verify(tokenSessionPort, never()).rotate(any(), any(), any());
        verifyNoInteractions(crmIdentityProjectionPort);
    }

    @DisplayName("저장 값은 원문과 다른 SHA-256 hex이며 알려진 벡터와 일치한다")
    @Test
    void hasher_isSha256HexAndNotRaw() {
        assertThat(RefreshTokenHasher.sha256Hex("abc"))
                .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
        assertThat(RefreshTokenHasher.sha256Hex(RAW_TOKEN)).hasSize(64).isNotEqualTo(RAW_TOKEN);
    }

    @DisplayName("refresh JWT는 jti와 token_use=refresh를, access JWT는 token_use=access를 담고, 같은 초에 발급돼도 문자열이 달라진다")
    @Test
    void refreshJwt_hasJtiAndTypAndIsUniquePerIssuance() {
        String secret = "test-signing-key-with-at-least-thirty-two-bytes-for-hs256";
        JwtTokenProvider provider = new JwtTokenProvider(secret, 3_600_000L, 86_400_000L, FIXED_CLOCK);

        String first = provider.generateRefreshToken(ACCOUNT_ID);
        String second = provider.generateRefreshToken(ACCOUNT_ID);

        Claims claims = Jwts.parser()
                .verifyWith(Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8)))
                // 발급 시각(고정 Clock)과 같은 시계로 검증해 만료 판정이 실제 현재 시각에 흔들리지 않게 한다.
                .clock(() -> java.util.Date.from(FIXED_CLOCK.instant()))
                .build().parseSignedClaims(first).getPayload();
        assertThat(claims.getId()).isNotBlank();
        assertThat(claims.get("token_use", String.class)).isEqualTo("refresh");
        assertThat(first).isNotEqualTo(second);

        String access = provider.generateAccessToken(
                ACCOUNT_ID, UUID.randomUUID(), "MANAGER", UUID.randomUUID());
        Claims accessClaims = Jwts.parser()
                .verifyWith(Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8)))
                .clock(() -> java.util.Date.from(FIXED_CLOCK.instant()))
                .build().parseSignedClaims(access).getPayload();
        assertThat(accessClaims.get("token_use", String.class)).isEqualTo("access");
    }
}
