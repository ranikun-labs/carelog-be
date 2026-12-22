package carelog.carelog.common.logging;

import java.util.Set;

/**
 * 로그에 남길 요청 경로에서 개인정보가 들어갈 수 있는 부분을 가린다.
 *
 * <p>공개 ID(UUID)는 장애 추적에 필요하므로 그대로 둔다. 로그인 ID·이메일을 경로로 받는 API는 바로 앞 구간 이름으로
 * 구분한다. 문자열을 경로 변수로 받는 API를 새로 만들면 {@link #SENSITIVE_PARENTS}에 앞 구간 이름을 추가해야 한다
 * (빠뜨리면 {@code RequestPathMaskerTest}가 실패한다).
 *
 * <p>로그 전용이다. 라우팅·권한 판정이나 응답 본문에는 쓰지 않는다.
 */
public final class RequestPathMasker {

    static final String MASK = "{masked}";
    static final Set<String> SENSITIVE_PARENTS = Set.of("user-id", "email");

    private RequestPathMasker() {
    }

    public static String mask(String path) {
        if (path == null) {
            return "";
        }
        // 인코딩이나 경로 매개변수가 섞이면 구간 이름을 믿을 수 없다. 이 API의 정상 경로에는 필요 없는 문자라 전체를 가린다.
        if (path.indexOf('%') >= 0 || path.indexOf(';') >= 0) {
            return MASK;
        }
        String[] segments = path.split("/", -1);
        boolean afterSensitiveParent = false;
        for (int i = 0; i < segments.length; i++) {
            String segment = segments[i];
            if (segment.isEmpty()) {
                continue;
            }
            if (afterSensitiveParent || segment.indexOf('@') >= 0) {
                segments[i] = MASK;
            }
            afterSensitiveParent = !afterSensitiveParent && SENSITIVE_PARENTS.contains(segment);
        }
        return String.join("/", segments);
    }
}
