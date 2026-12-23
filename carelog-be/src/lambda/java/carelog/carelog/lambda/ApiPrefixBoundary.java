package carelog.carelog.lambda;

/**
 * 외부 주소의 {@code /api/v1} 접두사 경계(RPL-638). StreamLambdaHandler와 분리해서, Spring 기동 없이 시험할 수 있게 한다.
 *
 * <p>라이브러리의 stripBasePath는 단순 startsWith로 접두사를 자른다. 그래서 {@code /api/v10/x}는 {@code 0/x}가 되어 잘못 처리된다.
 * 이 검사는 접두사 자체이거나 접두사 다음에 {@code /}가 오는 주소만 받는다. 대소문자는 구분한다(Spring 기본과 같다).
 */
final class ApiPrefixBoundary {

    static final String API_PREFIX = "/api/v1";

    private ApiPrefixBoundary() {
    }

    static boolean accepts(String path) {
        return path != null && (path.equals(API_PREFIX) || path.startsWith(API_PREFIX + "/"));
    }
}
