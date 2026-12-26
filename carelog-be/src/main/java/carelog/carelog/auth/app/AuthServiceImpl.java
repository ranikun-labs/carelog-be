package carelog.carelog.auth.app;


import carelog.carelog.auth.app.port.*;
import io.jsonwebtoken.ExpiredJwtException;
import carelog.carelog.auth.web.dto.request.*;
import carelog.carelog.auth.web.dto.response.*;
import carelog.carelog.common.web.exception.*;
import lombok.extern.slf4j.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.*;
import org.springframework.transaction.annotation.*;

import java.time.*;
import java.util.UUID;

@Slf4j
@Service
@Transactional(readOnly = true)
public class AuthServiceImpl implements AuthService {
    // Identity 경계 Port에만 의존한다. 기존 CRM 직접 결합(인증/조회/세션)은 Adapter 뒤로 숨겼다.
    private final CredentialPort credentialPort;
    private final CRMIdentityProjectionPort crmIdentityProjectionPort;
    private final TokenSessionPort tokenSessionPort;
    private final JwtTokenProvider jwtTokenProvider;
    private final TokenBlacklistPort tokenBlacklistPort;
    private final Clock clock;
    private final AuthTokenIssuanceService authTokenIssuanceService;
    private final AccountStatusPort accountStatusPort;

    @Autowired
    public AuthServiceImpl(
            CredentialPort credentialPort,
            CRMIdentityProjectionPort crmIdentityProjectionPort,
            TokenSessionPort tokenSessionPort,
            JwtTokenProvider jwtTokenProvider,
            TokenBlacklistPort tokenBlacklistPort,
            Clock clock,
            AuthTokenIssuanceService authTokenIssuanceService,
            AccountStatusPort accountStatusPort
    ) {
        this.credentialPort = credentialPort;
        this.crmIdentityProjectionPort = crmIdentityProjectionPort;
        this.tokenSessionPort = tokenSessionPort;
        this.jwtTokenProvider = jwtTokenProvider;
        this.tokenBlacklistPort = tokenBlacklistPort;
        this.clock = clock;
        this.authTokenIssuanceService = authTokenIssuanceService;
        this.accountStatusPort = accountStatusPort;
    }

    /**
     * 기존 단위 테스트와 생성자 호출부의 호환을 위한 보조 생성자다.
     */
    public AuthServiceImpl(
            CredentialPort credentialPort,
            CRMIdentityProjectionPort crmIdentityProjectionPort,
            TokenSessionPort tokenSessionPort,
            JwtTokenProvider jwtTokenProvider,
            TokenBlacklistPort tokenBlacklistPort,
            Clock clock,
            AccountStatusPort accountStatusPort
    ) {
        this(
                credentialPort,
                crmIdentityProjectionPort,
                tokenSessionPort,
                jwtTokenProvider,
                tokenBlacklistPort,
                clock,
                new AuthTokenIssuanceService(jwtTokenProvider, tokenSessionPort),
                accountStatusPort
        );
    }


    @Override
    @Transactional
    public LoginResponse login(LoginRequest request) {
        // 1. 인증 (인증 실패는 Port가 기존과 동일하게 INVALID_CREDENTIALS로 매핑)
        UserPrincipal principal = credentialPort.authenticate(request.userId(), request.password());

        // 1-1. 비활성 계정은 비밀번호가 맞아도 잘못된 자격증명과 같은 응답으로 거부한다(계정 존재 노출 방지, RPL-452).
        if (!accountStatusPort.isActive(principal.getAccountId())) {
            throw new CustomException(ExceptionStatus.INVALID_CREDENTIALS);
        }

        // 2. 토큰 생성과 Refresh Session 교체는 Password/OAuth 공통 유스케이스에 위임한다.
        var tokens = authTokenIssuanceService.issueForPrincipal(principal);

        return new LoginResponse(tokens.accessToken(), tokens.refreshToken());
    }

    /**
     * 로그아웃 (RPL-427, 계약 §9.2~§9.4).
     *
     * <p>1단계: refresh 세션 삭제를 먼저 하고 세션 어댑터의 자체 트랜잭션으로 커밋을 확정한다.
     * 2단계: 커밋 뒤에 access 토큰을 Redis에 차단한다. 차단 실패가 세션 삭제를 되돌리지 않도록
     * 이 메서드는 트랜잭션을 열지 않는다(NOT_SUPPORTED). 하나라도 실패하면 {@link LogoutIncompleteException}.
     * 같은 요청을 다시 보내도 안전하다(세션이 없어도 차단을 수행한다).
     */
    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void logout(UUID accountId, String accessToken) {
        try {
            tokenSessionPort.deleteForAccount(accountId);
        } catch (RuntimeException e) {
            // 오류 상세·토큰 값은 로그에 남기지 않는다.
            log.error("로그아웃 세션 삭제 실패: accountId={}, errorType={}", accountId, e.getClass().getSimpleName());
            throw new LogoutIncompleteException(false);
        }

        Duration ttl = blacklistTtl(accessToken);
        if (ttl.isZero() || ttl.isNegative()) {
            // 서명은 유효하고 만료된 토큰만 여기로 온다. 살아 있는 access가 없으므로 차단할 것이 없다.
            log.info("로그아웃 완료(만료 토큰, 차단 대상 없음): {}", accountId);
            return;
        }

        try {
            tokenBlacklistPort.addToBlacklist(accessToken, ttl);
        } catch (RuntimeException e) {
            log.error("로그아웃 access 차단 실패: accountId={}, errorType={}", accountId, e.getClass().getSimpleName());
            throw new LogoutIncompleteException(true);
        }
        log.info("로그아웃: {}", accountId);
    }

    /**
     * 남은 수명 계산. 만료된 토큰(서명은 유효)만 0으로 본다.
     * 서명 불일치·형식 오류 등 그 밖의 검증 실패는 204로 바꾸지 않고 미완료(sessionRevoked=true, 503)로 알린다.
     * 세션 삭제는 이미 커밋되었으므로 되돌리지 않는다(계약 §9.2, §9.4).
     */
    private Duration blacklistTtl(String accessToken) {
        try {
            return jwtTokenProvider.getRemainingValidity(accessToken);
        } catch (ExpiredJwtException e) {
            return Duration.ZERO;
        } catch (RuntimeException e) {
            log.error("로그아웃 access 토큰 검증 실패: errorType={}", e.getClass().getSimpleName());
            throw new LogoutIncompleteException(true);
        }
    }

    // noRollbackFor: 재사용 감지·만료·비활성 처리는 폐기/삭제를 커밋한 뒤 예외로 응답해야 한다.
    // 기본 롤백이면 폐기가 함께 취소되어 탈취된 토큰이 살아남는다(RPL-452).
    @Override
    @Transactional(noRollbackFor = CustomException.class)
    public TokenRefreshResponse refreshToken(TokenRefreshRequest request) {
        String refreshToken = request.refreshToken();

        // 1. 유효성 검증
        if (!jwtTokenProvider.validateToken(refreshToken)) {
            throw new CustomException(ExceptionStatus.INVALID_REFRESH_TOKEN);
        }

        // 2. accountId 추출 (B0 이전에 발급된 loginId subject 토큰은 UUID 파싱이 실패하므로
        //    기존 계약과 동일하게 INVALID_REFRESH_TOKEN으로 매핑한다 — cut-over 정책)
        UUID accountId;
        try {
            accountId = jwtTokenProvider.getAccountIdFromToken(refreshToken);
        } catch (IllegalArgumentException e) {
            throw new CustomException(ExceptionStatus.INVALID_REFRESH_TOKEN);
        }

        // 2-1. 로그아웃과 직렬화: 같은 계정의 세션 변경을 트랜잭션 끝까지 잠근다(RPL-427).
        // 잠금 없이는 회전(새 행 삽입)과 로그아웃 삭제가 겹쳐 회전으로 만든 새 세션이 로그아웃 뒤에도 남는다.
        tokenSessionPort.lockAccountSessions(accountId);

        // 3. Session 조회 (원문은 해시로만 조회하고 행을 잠근다, 로그·예외에 토큰 값을 넣지 않는다)
        RefreshSession session = tokenSessionPort.findByToken(refreshToken)
                .orElseThrow(() -> new CustomException(ExceptionStatus.REFRESH_TOKEN_NOT_FOUND));

        // 3-1. 재사용 감지: 이미 회전되었거나 폐기된 토큰이 다시 제출되면 같은 family를 모두 폐기한다.
        if (session.used()) {
            tokenSessionPort.revokeFamily(session);
            log.warn("Refresh Token 재사용 감지 - family 폐기, accountId: {}", accountId);
            throw new CustomException(ExceptionStatus.INVALID_REFRESH_TOKEN);
        }

        // 4. 만료 여부 검증 (만료 시 Session 삭제 후 예외 — 기존 삭제 순서 보존)
        if (OffsetDateTime.now(clock).isAfter(session.expiresAt())) {
            tokenSessionPort.delete(session);
            throw new CustomException(ExceptionStatus.REFRESH_TOKEN_EXPIRED);
        }

        // 5. accountId 일치 여부 검증
        if (!session.accountId().equals(accountId)) {
            throw new CustomException(ExceptionStatus.INVALID_REFRESH_TOKEN);
        }

        // 5-1. 계정 상태 검증: 비활성이면 이 계정의 세션을 모두 지우고 거부한다.
        if (!accountStatusPort.isActive(accountId)) {
            tokenSessionPort.deleteForAccount(accountId);
            throw new CustomException(ExceptionStatus.INVALID_REFRESH_TOKEN);
        }

        // Rotation: 최신 CRM claim 재조회로 최신 클레임 보장
        CRMIdentityClaims claims = crmIdentityProjectionPort.getIdentityClaims(accountId);

        // 6. 새 토큰 생성
        String newAccessToken = jwtTokenProvider.generateAccessToken(
                accountId,
                claims.organizationId(),
                claims.role(),
                claims.publicId()
        );
        String newRefreshToken = jwtTokenProvider.generateRefreshToken(accountId);

        // 7. Session 회전 (findByToken이 반환한 기존 Session을 그대로 전달, dirty checking 보존)
        tokenSessionPort.rotate(session, newRefreshToken, jwtTokenProvider.getRefreshTokenExpiryDate());

        return new TokenRefreshResponse(newAccessToken, newRefreshToken);
    }
}
