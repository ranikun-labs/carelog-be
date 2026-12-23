package carelog.carelog.lambda;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Lambda에서 {@code /internal/**} 경로를 원격 주소와 무관하게 403으로 거절한다(RPL-638).
 *
 * <p>이유: 컨테이너 라이브러리는 원격 주소(getRemoteAddr)를 이렇게 채운다. API Gateway 이벤트에 요청 identity가
 * 없으면 {@code 127.0.0.1}, ALB 이벤트면 {@code X-Forwarded-For} 헤더 값이다. 둘 다 클라이언트가 바꿀 수 있거나
 * 항상 loopback이라서, {@link carelog.carelog.common.config.InternalLoopbackOnlyFilter}의 loopback 판정은
 * Lambda에서 신뢰 경계가 되지 못한다. 그래서 Lambda에서는 경로로 막는다.
 *
 * <p>경로 판정은 컨테이너·서블릿이 해석하기 전의 값을 정규화해서 본다: 퍼센트 인코딩 해제, {@code ;} 경로 파라미터 제거,
 * 중복 슬래시 축약, {@code .}/{@code ..} 세그먼트 해석, 대소문자 무시. 정규화 뒤 context path 다음 첫 세그먼트가
 * {@code internal}이면 거절한다. 판정이 애매하면 거절한다(fail-closed).
 * 이 필터는 Spring Security 체인보다 앞에 등록된다(LambdaRuntimeConfiguration).
 */
public final class LambdaInternalPathGuard extends OncePerRequestFilter {

    private static final String INTERNAL = "internal";

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (isInternalPath(request)) {
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            return;
        }
        chain.doFilter(request, response);
    }

    static boolean isInternalPath(HttpServletRequest request) {
        try {
            List<String> contextSegments = segments(nullToEmpty(request.getContextPath()));
            List<String> uriSegments = segments(nullToEmpty(request.getRequestURI()));
            List<String> servletSegments = segments(nullToEmpty(request.getServletPath()));
            return startsWithInternal(withoutPrefix(uriSegments, contextSegments))
                    || startsWithInternal(servletSegments);
        } catch (IllegalArgumentException invalidEncoding) {
            // 해석할 수 없는 퍼센트 인코딩은 판정 불가이므로 거절한다(fail-closed).
            return true;
        }
    }

    /**
     * 첫 세그먼트가 internal이면 거절한다. 접두사가 두 번 붙은 주소({@code /api/v1/api/v1/...})도 거절한다:
     * StreamLambdaHandler가 한 번만 떼므로 남은 접두사는 우회 시도다.
     */
    private static boolean startsWithInternal(List<String> segments) {
        if (segments.isEmpty()) {
            return false;
        }
        if (INTERNAL.equals(segments.get(0))) {
            return true;
        }
        return segments.size() >= 2 && "api".equals(segments.get(0)) && "v1".equals(segments.get(1));
    }

    private static List<String> withoutPrefix(List<String> segments, List<String> prefix) {
        if (segments.size() >= prefix.size() && segments.subList(0, prefix.size()).equals(prefix)) {
            return segments.subList(prefix.size(), segments.size());
        }
        return segments;
    }

    /** 퍼센트 해제 → 경로 파라미터 제거 → 세그먼트 분해·dot 해석 → 소문자. 빈 세그먼트는 버린다. */
    static List<String> segments(String raw) {
        String decoded = percentDecode(raw);
        List<String> out = new ArrayList<>();
        for (String part : decoded.split("/")) {
            String segment = stripPathParameters(part).trim().toLowerCase(Locale.ROOT);
            if (segment.isEmpty() || ".".equals(segment)) {
                continue;
            }
            if ("..".equals(segment)) {
                if (!out.isEmpty()) {
                    out.remove(out.size() - 1);
                }
                continue;
            }
            out.add(segment);
        }
        return out;
    }

    private static String stripPathParameters(String segment) {
        int semicolon = segment.indexOf(';');
        return semicolon < 0 ? segment : segment.substring(0, semicolon);
    }

    private static String percentDecode(String raw) {
        // '+'는 공백으로 바꾸지 않도록 먼저 %2B로 바꾼 뒤 해제한다(경로에서 '+'는 문자 그대로다).
        // 잘못된 인코딩이면 IllegalArgumentException이 나고, isInternalPath가 거절로 처리한다.
        return URLDecoder.decode(raw.replace("+", "%2B"), StandardCharsets.UTF_8);
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

}
