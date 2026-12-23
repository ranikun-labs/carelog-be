package carelog.carelog.lambda;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Docker 없이 도는 단위 시험(RPL-638). 실제 흐름과 같이 StreamLambdaHandler가 /api/v1을 뗀 뒤의 주소를 가드가 본다.
 * 원격 주소와 무관하게 /internal 경로가 막히는지, 정규화 우회(중복 슬래시, dot, 퍼센트 인코딩, 세미콜론, 대소문자,
 * 접두사 중복)를 막는지, 접두사 경계(/api/v10 등)를 확인한다.
 */
class LambdaInternalPathGuardTest {

    /** 핸들러가 뗀 뒤의 주소(실제 운영 경로). Spring context-path는 비어 있다. */
    @Test
    void strippedInternalPathsAreRefusedWhateverTheRemoteAddress() throws Exception {
        String[] refused = {
                "/internal/identity/claims/1",
                "/internal/v1/identity/carelog/enrollments/1",
                "//internal/identity/claims/1",
                "///internal//identity/claims/1",
                "/./internal/identity/claims/1",
                "/users/../internal/identity/claims/1",
                "/%2e/internal/identity/claims/1",
                "/%2e%2e/internal/identity/claims/1",
                "/%2Finternal/identity/claims/1",
                "/%69nternal/identity/claims/1",
                "/INTERNAL/identity/claims/1",
                "/Internal/identity/claims/1",
                "/internal;jsessionid=abc/identity/claims/1",
                "/;x/internal/identity/claims/1",
                "/internal",
                "/%zz/internal/identity/claims/1",
                // 접두사가 두 번 남은 주소(우회 시도)
                "/api/v1/internal/identity/claims/1",
                "/api/v1/api/v1/internal/identity/claims/1",
                "/api/v1/users/customers",
        };
        for (String remote : new String[] {"127.0.0.1", "10.0.0.5", "203.0.113.9", "::1"}) {
            for (String uri : refused) {
                assertThat(run(uri, remote).getStatus()).as(uri + " from " + remote).isEqualTo(403);
            }
        }
    }

    @Test
    void strippedPublicPathsPassThrough() throws Exception {
        String[] passed = {
                "/users/customers",
                "/customer-events",
                "/users/internal-report",
                "/internals-report",
                "/users/internal/../customers",
                "/customers/../internals/x",
        };
        for (String uri : passed) {
            assertThat(run(uri, "127.0.0.1").getStatus()).as(uri).isEqualTo(200);
        }
    }

    /** 실제 문자열 접두사 경계: /api/v1 자체 또는 /api/v1/로 시작할 때만 핸들러가 받는다. */
    @Test
    void handlerAcceptsOnlyTheExactPrefixBoundary() {
        assertThat(ApiPrefixBoundary.accepts("/api/v1")).isTrue();
        assertThat(ApiPrefixBoundary.accepts("/api/v1/")).isTrue();
        assertThat(ApiPrefixBoundary.accepts("/api/v1/users/customers")).isTrue();
        assertThat(ApiPrefixBoundary.accepts("/api/v1/api/v1/internal/x")).isTrue();
        assertThat(ApiPrefixBoundary.accepts("/api/v10/users/customers")).isFalse();
        assertThat(ApiPrefixBoundary.accepts("/api/v1x/users")).isFalse();
        assertThat(ApiPrefixBoundary.accepts("/API/v1/users")).isFalse();
        assertThat(ApiPrefixBoundary.accepts("/api/v1%2Fusers")).isFalse();
        assertThat(ApiPrefixBoundary.accepts("/api")).isFalse();
        assertThat(ApiPrefixBoundary.accepts("users/customers")).isFalse();
        assertThat(ApiPrefixBoundary.accepts("")).isFalse();
        assertThat(ApiPrefixBoundary.accepts(null)).isFalse();
    }

    private static MockHttpServletResponse run(String uri, String remote) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", uri);
        request.setContextPath("");
        request.setRemoteAddr(remote);
        request.setServletPath(uri);
        MockHttpServletResponse response = new MockHttpServletResponse();
        new LambdaInternalPathGuard().doFilter(request, response, new MockFilterChain());
        return response;
    }
}
