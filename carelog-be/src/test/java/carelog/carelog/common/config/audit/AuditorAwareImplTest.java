package carelog.carelog.common.config.audit;

import carelog.carelog.auth.app.UserPrincipal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetails;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

class AuditorAwareImplTest {

    private static final String LOGIN_ID = "manager@example.test";

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void 작성자는_로그인_ID가_아니라_계정_ID다() {
        UUID accountId = UUID.randomUUID();

        assertThat(auditorOf(principal(accountId))).isEqualTo(accountId.toString());
    }

    @Test
    void 계정_ID가_없으면_로그인_ID를_대신_남기지_않는다() {
        assertThat(auditorOf(principal(null))).isEqualTo("SYSTEM");
    }

    @Test
    void 내부_호출의_이름은_그대로_남는다() {
        assertThat(auditorOf("enrollment-writer")).isEqualTo("enrollment-writer");
    }

    /** 앱의 로그인 사용자처럼 두 인터페이스를 모두 구현한다. */
    private static Object principal(UUID accountId) {
        UserPrincipal principal = mock(UserPrincipal.class, withSettings().extraInterfaces(UserDetails.class));
        when(principal.getAccountId()).thenReturn(accountId);
        when(((UserDetails) principal).getUsername()).thenReturn(LOGIN_ID);
        return principal;
    }

    private static String auditorOf(Object principal) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, List.of()));
        return new AuditorAwareImpl().getCurrentAuditor().orElseThrow();
    }
}
