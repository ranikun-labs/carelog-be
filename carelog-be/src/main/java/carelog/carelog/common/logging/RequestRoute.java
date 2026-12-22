package carelog.carelog.common.logging;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.servlet.HandlerMapping;

/**
 * 로그에 남길 요청 경로. 실제 주소 대신 컨트롤러에 선언된 경로 틀(예: {@code /users/email/{email}})을 쓴다.
 *
 * <p>실제 주소와 쿼리 문자열에는 이메일·로그인 ID·검색어가 들어갈 수 있다. 필터 단계처럼 틀이 아직 정해지지 않은
 * 시점에도 실제 주소로 대신하지 않고 고정 문자열을 남긴다. 로그 전용이며 라우팅·권한 판정에는 쓰지 않는다.
 */
public final class RequestRoute {

    static final String UNKNOWN = "(route unknown)";

    private RequestRoute() {
    }

    public static String of(HttpServletRequest request) {
        Object pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        return pattern == null ? UNKNOWN : pattern.toString();
    }
}
