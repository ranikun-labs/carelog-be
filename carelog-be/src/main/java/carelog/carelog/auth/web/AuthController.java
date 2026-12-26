package carelog.carelog.auth.web;

import carelog.carelog.auth.app.*;
import carelog.carelog.auth.app.oauth.*;
import carelog.carelog.auth.app.port.oauth.*;
import carelog.carelog.auth.web.dto.request.*;
import carelog.carelog.auth.web.dto.response.*;
import carelog.carelog.common.web.dto.response.*;
import carelog.carelog.common.web.dto.response.ApiResponse;
import carelog.carelog.common.web.exception.*;
import io.swagger.v3.oas.annotations.*;
import io.swagger.v3.oas.annotations.media.*;
import io.swagger.v3.oas.annotations.responses.*;
import io.swagger.v3.oas.annotations.tags.*;
import jakarta.validation.*;
import lombok.*;
import org.springframework.http.*;
import org.springframework.security.core.*;
import org.springframework.web.bind.annotation.*;

import java.util.*;

@Tag(name = "인증", description = "로그인, 로그아웃, 토큰 갱신 API")
@RestController
@RequestMapping("/auth")
@RequiredArgsConstructor
public class AuthController {

    private final AuthService authService;
    private final OAuthAuthorizationService oAuthAuthorizationService;
    private final OAuthLoginService oAuthLoginService;

    @Operation(summary = "로그인", description = "사용자 ID와 비밀번호로 로그인하여 JWT 토큰을 발급받습니다.")
    @ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "로그인 성공",
                    content = @Content(schema = @Schema(implementation = LoginResponse.class))),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "인증 실패 - 아이디 또는 비밀번호 불일치",
                    content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    })
    @PostMapping("/login")
    public ResponseEntity<ApiResponse<LoginResponse>> login(
            @Valid @RequestBody LoginRequest request
    ) {
        LoginResponse response = authService.login(request);
        return ApiResponse.ok(response);
    }

    @Operation(summary = "로그아웃", description = "현재 로그인된 사용자의 Refresh Token을 삭제하고 Access Token을 차단합니다. 두 단계가 모두 성공해야 204입니다.")
    @ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "로그아웃 성공(세션 삭제와 Access 차단 모두 완료)"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "인증 필요 - 유효한 Bearer Access Token이 필요합니다.",
                    content = @Content(schema = @Schema(implementation = ErrorResponse.class))),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "503", description = "로그아웃 미완료 - 같은 요청을 다시 보내면 됩니다. sessionRevoked는 세션 삭제 완료 여부입니다.",
                    content = @Content(schema = @Schema(implementation = LogoutIncompleteResponse.class)))
    })
    // RPL-427: 폐기 없이 204를 주면 거짓 성공이므로, 인증 주체나 Bearer 토큰이 없으면 401로 거부한다.
    // 세션 삭제 또는 access 차단 중 하나라도 실패하면 204가 아니라 503(LogoutIncompleteException 처리기)이다.
    @PostMapping("/logout")
    public ResponseEntity<?> logout(
            @Parameter(hidden = true) Authentication authentication,
            @RequestHeader(value = "Authorization", required = false) String authHeader
    ) {
        if (authentication == null || authentication.getName() == null
                || authHeader == null || !authHeader.startsWith("Bearer ")) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        // authentication.getName()은 Identity Foundation B0부터 accountId 문자열이다(과거 loginId 대체).
        UUID accountId = UUID.fromString(authentication.getName());
        String accessToken = authHeader.substring(7);
        authService.logout(accountId, accessToken);
        return ApiResponse.noContent();
    }

    /**
     * 503 본문은 재시도 가능 여부와 세션 폐기 여부만 담는다. 저장소 이름·오류 상세·토큰은 넣지 않는다.
     */
    @ExceptionHandler(LogoutIncompleteException.class)
    public ResponseEntity<ApiResponse<LogoutIncompleteResponse>> handleLogoutIncomplete(LogoutIncompleteException e) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .cacheControl(CacheControl.noStore())
                .body(ApiResponse.of(
                        HttpStatus.SERVICE_UNAVAILABLE,
                        "로그아웃을 완료하지 못했습니다. 같은 요청을 다시 보내 주세요.",
                        new LogoutIncompleteResponse("LOGOUT_INCOMPLETE", true, e.isSessionRevoked())
                ));
    }

    @Operation(summary = "토큰 갱신", description = "Refresh Token으로 새로운 Access Token과 Refresh Token을 발급받습니다.")
    @ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "토큰 갱신 성공",
                    content = @Content(schema = @Schema(implementation = TokenRefreshResponse.class))),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "유효하지 않은 Refresh Token",
                    content = @Content(schema = @Schema(implementation = ErrorResponse.class))),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404", description = "Refresh Token을 찾을 수 없음",
                    content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    })
    @PostMapping("/refresh")
    public ResponseEntity<ApiResponse<TokenRefreshResponse>> refreshToken(
            @Valid @RequestBody TokenRefreshRequest request
    ) {
        TokenRefreshResponse response = authService.refreshToken(request);
        return ApiResponse.ok(response);
    }

    @PostMapping("/oauth/kakao/authorization")
    public ResponseEntity<ApiResponse<KakaoAuthorizationResponse>> startKakaoAuthorization(
            @Valid @RequestBody KakaoAuthorizationRequest request
    ) {
        OAuthAuthorizationService.AuthorizationUrlResult result =
                oAuthAuthorizationService.startAuthorization(
                        new OAuthAuthorizationCommand(
                                "kakao",
                                request.clientChannel(),
                                request.returnTo()
                        )
                );
        return ApiResponse.ok(
                new KakaoAuthorizationResponse(result.authorizationUrl().toString())
        );
    }

    @PostMapping("/oauth/kakao/exchange")
    public ResponseEntity<ApiResponse<KakaoExchangeResponse>> exchangeKakaoCode(
            @Valid @RequestBody KakaoExchangeRequest request
    ) {
        OAuthLoginResult result = oAuthLoginService.completeLogin(
                new OAuthCallbackCommand(
                        "kakao",
                        request.code(),
                        request.state()
                )
        );
        return ApiResponse.ok(toKakaoExchangeResponse(result));
    }

    private KakaoExchangeResponse toKakaoExchangeResponse(OAuthLoginResult result) {
        if (result instanceof OAuthLoginResult.ExistingAccountAuthenticated authenticated) {
            return new KakaoExchangeResponse(
                    authenticated.tokens().accessToken(),
                    authenticated.tokens().refreshToken()
            );
        }

        if (result instanceof OAuthLoginResult.NewAccountOnboardingRequired ignored) {
            throw new CustomException(ExceptionStatus.OAUTH_ACCOUNT_NOT_LINKED);
        }

        if (result instanceof OAuthLoginResult.ExternalIdentityConflict conflict) {
            if (conflict.reason() == OAuthLoginResult.ConflictReason.ACCOUNT_INACTIVE) {
                throw new CustomException(ExceptionStatus.OAUTH_IDENTITY_CONFLICT);
            }

            if (conflict.reason() == OAuthLoginResult.ConflictReason.ORPHANED_IDENTITY) {
                throw new CustomException(ExceptionStatus.OAUTH_IDENTITY_CONFLICT);
            }
        }

        if (result instanceof OAuthLoginResult.ProviderAuthenticationFailed ignored) {
            throw new CustomException(ExceptionStatus.OAUTH_PROVIDER_AUTH_FAILED);
        }

        if (result instanceof OAuthLoginResult.InvalidOrExpiredState) {
            throw new CustomException(ExceptionStatus.INVALID_OAUTH_STATE);
        }

        throw new IllegalStateException("지원하지 않는 OAuth 로그인 결과입니다.");
    }
}
