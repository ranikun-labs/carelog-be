package carelog.carelog.common.logging;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.StringJoiner;

/**
 * 예외 로그용 타입 체인 유틸.
 *
 * <p>예외 메시지와 stack trace는 로그에 남기지 않는다. DB 제약 위반 메시지(예: {@code Key (email)=(...)})처럼
 * 메시지에 개인정보 값이 들어가는 경우가 있기 때문이다. 대신 원인 예외의 클래스 단순 이름만 순서대로 남긴다.
 * 이 규칙은 Controller/Service AOP 로그와 Enrollment 예외 핸들러가 함께 따른다.
 */
public final class ExceptionTypeChain {

    /** 원인 체인을 따라가는 최대 단계 수. 이보다 깊은 원인은 기록하지 않는다. */
    public static final int MAX_CAUSE_DEPTH = 10;

    private ExceptionTypeChain() {
    }

    /**
     * 원인 예외 타입 체인을 {@code >}로 잇는다. 원인이 없으면 빈 문자열을 반환한다.
     * 순환 참조가 있어도 같은 예외를 두 번 따라가지 않도록 identity 기준으로 막는다.
     */
    public static String causeChain(Throwable ex) {
        StringJoiner joiner = new StringJoiner(">");
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        seen.add(ex);
        Throwable cause = ex.getCause();
        int depth = 0;
        while (cause != null && depth < MAX_CAUSE_DEPTH && seen.add(cause)) {
            joiner.add(cause.getClass().getSimpleName());
            cause = cause.getCause();
            depth++;
        }
        return joiner.toString();
    }
}
