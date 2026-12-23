package carelog.carelog.lambda;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Docker 없이 도는 단위 시험(RPL-638). 원격 주소와 무관하게 /internal 경로가 막히는지,
 * 경로 정규화 우회(중복 슬래시, dot 세그먼트, 퍼센트 인코딩, 세미콜론 파라미터, 대소문자, context path)를 막는지 확인한다.
 */
class LambdaInternalPathGuardTest {

    private static final String CONTEXT = "/api/v1";

    @Test
    void internalPathsAreRefusedWhateverTheRemoteAddress() throws Exception {
        String[] refused = {
                "/api/v1/internal/identity/claims/1",
                "/api/v1/internal/v1/identity/carelog/enrollments/1",
                "/api/v1//internal/identity/claims/1",
                "/api/v1///internal//identity/claims/1",
                "/api/v1/./internal/identity/claims/1",
                "/api/v1/users/../internal/identity/claims/1",
                "/api/v1/%2e/internal/identity/claims/1",
                "/api/v1/%2Finternal/identity/claims/1",
                "/api/v1/%69nternal/identity/claims/1",
                "/api/v1/INTERNAL/identity/claims/1",
                "/api/v1/Internal/identity/claims/1",
                "/api/v1/internal;jsessionid=abc/identity/claims/1",
                "/api/v1/;x/internal/identity/claims/1",
                "/api/v1/internal",
                "/internal/identity/claims/1",
                "/api/v1/%zz/internal/identity/claims/1",
        };
        for (String remote : new String[] {"127.0.0.1", "10.0.0.5", "203.0.113.9", "::1"}) {
            for (String uri : refused) {
                assertThat(run(uri, remote).getStatus()).as(uri + " from " + remote).isEqualTo(403);
            }
        }
    }

    @Test
    void publicApiPathsPassThrough() throws Exception {
        String[] passed = {
                "/api/v1/users/customers",
                "/api/v1/customer-events",
                "/api/v1/users/internal-report",
                "/api/v1/internals-report",
                "/api/v1/users/internal/../customers",
                "/api/v1/customers/../internals/x",
        };
        for (String uri : passed) {
            assertThat(run(uri, "127.0.0.1").getStatus()).as(uri).isEqualTo(200);
        }
    }

    private static MockHttpServletResponse run(String uri, String remote) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", uri);
        request.setContextPath(CONTEXT);
        request.setRemoteAddr(remote);
        String servlet = uri.startsWith(CONTEXT) ? uri.substring(CONTEXT.length()) : uri;
        request.setServletPath(servlet);
        MockHttpServletResponse response = new MockHttpServletResponse();
        new LambdaInternalPathGuard().doFilter(request, response, new MockFilterChain());
        return response;
    }
}
