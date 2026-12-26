package carelog.carelog.auth.web;

import carelog.carelog.auth.app.AuthService;
import carelog.carelog.auth.app.LogoutIncompleteException;
import carelog.carelog.auth.app.oauth.OAuthAuthorizationService;
import carelog.carelog.auth.app.oauth.OAuthLoginService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * RPL-427 로그아웃 HTTP 계약: Bearer 없음은 401(폐기 없음), 미완료는 503 최소 본문 + no-store.
 */
class AuthLogoutControllerTest {

    private static final UUID ACCOUNT_ID = UUID.fromString("44444444-4444-4444-4444-444444444444");
    private static final String TOKEN = "secret-access-token-value";

    private final AuthService authService = mock(AuthService.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new AuthController(
            authService,
            mock(OAuthAuthorizationService.class),
            mock(OAuthLoginService.class)
    )).build();

    private UsernamePasswordAuthenticationToken authentication() {
        return new UsernamePasswordAuthenticationToken(ACCOUNT_ID.toString(), null, java.util.List.of());
    }

    @DisplayName("Bearer가 아닌 Authorization이면 401이고 폐기를 시도하지 않는다")
    @Test
    void nonBearerAuthorization_returns401AndNeverRevokes() throws Exception {
        mvc.perform(post("/auth/logout")
                        .principal(authentication())
                        .header(HttpHeaders.AUTHORIZATION, "Basic " + TOKEN))
                .andExpect(status().isUnauthorized());

        verify(authService, never()).logout(any(), anyString());
    }

    @DisplayName("Authorization 헤더가 아예 없어도 500이 아니라 401이고 폐기를 시도하지 않는다")
    @Test
    void missingAuthorizationHeader_returns401AndNeverRevokes() throws Exception {
        mvc.perform(post("/auth/logout")
                        .principal(authentication()))
                .andExpect(status().isUnauthorized());

        verify(authService, never()).logout(any(), anyString());
    }

    @DisplayName("인증 주체가 없으면 401이고 폐기를 시도하지 않는다")
    @Test
    void missingAuthentication_returns401AndNeverRevokes() throws Exception {
        mvc.perform(post("/auth/logout")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + TOKEN))
                .andExpect(status().isUnauthorized());

        verify(authService, never()).logout(any(), anyString());
    }

    @DisplayName("미완료 로그아웃은 503이고 본문은 code·retryable·sessionRevoked만 담으며 no-store다")
    @Test
    void incompleteLogout_returns503MinimalBodyNoStore() throws Exception {
        doThrow(new LogoutIncompleteException(true)).when(authService).logout(any(), anyString());

        String body = mvc.perform(post("/auth/logout")
                        .principal(authentication())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + TOKEN))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, org.hamcrest.Matchers.containsString("no-store")))
                .andExpect(jsonPath("$.data.code").value("LOGOUT_INCOMPLETE"))
                .andExpect(jsonPath("$.data.retryable").value(true))
                .andExpect(jsonPath("$.data.sessionRevoked").value(true))
                .andReturn().getResponse().getContentAsString();

        // 내부 저장소 이름, 오류 상세, 토큰 원문은 본문에 없어야 한다.
        assertThat(body)
                .doesNotContain(TOKEN)
                .doesNotContainIgnoringCase("redis")
                .doesNotContainIgnoringCase("postgres")
                .doesNotContainIgnoringCase("blacklist")
                .doesNotContainIgnoringCase("refresh_token")
                .doesNotContainIgnoringCase("RuntimeException");
    }

    @DisplayName("세션 삭제 실패(sessionRevoked=false)도 같은 최소 본문으로 503이다")
    @Test
    void sessionNotRevoked_returns503WithSessionRevokedFalse() throws Exception {
        doThrow(new LogoutIncompleteException(false)).when(authService).logout(any(), anyString());

        mvc.perform(post("/auth/logout")
                        .principal(authentication())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + TOKEN))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.data.sessionRevoked").value(false));
    }
}
