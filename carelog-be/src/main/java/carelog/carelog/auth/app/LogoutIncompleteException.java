package carelog.carelog.auth.app;

/**
 * 로그아웃 2단계 중 하나가 실패했음을 알린다(RPL-427, 계약 §9.4).
 *
 * <p>{@code sessionRevoked}가 true면 refresh 세션 삭제는 이미 커밋됐고 access 차단만 실패한 상태다.
 * 메시지에는 내부 저장소 이름이나 오류 상세를 넣지 않는다. 컨트롤러가 503과 최소 정보로만 변환한다.
 */
public class LogoutIncompleteException extends RuntimeException {

    private final boolean sessionRevoked;

    public LogoutIncompleteException(boolean sessionRevoked) {
        super("LOGOUT_INCOMPLETE");
        this.sessionRevoked = sessionRevoked;
    }

    public boolean isSessionRevoked() {
        return sessionRevoked;
    }
}
