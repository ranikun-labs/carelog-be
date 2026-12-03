package carelog.carelog.user.web.internal;

import carelog.carelog.user.app.projection.ExternalManagerProjectionService.ProjectionConflictException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import lombok.extern.slf4j.Slf4j;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.StringJoiner;

@Slf4j
@RestControllerAdvice(assignableTypes = EnrollmentController.class)
@Order(Ordered.HIGHEST_PRECEDENCE)
@ConditionalOnProperty(prefix = "carelog.identity.enrollment", name = "enabled", havingValue = "true")
public class EnrollmentExceptionHandler {
    @ExceptionHandler(ProjectionConflictException.class)
    ResponseEntity<Void> conflict(Exception ignored) { return ResponseEntity.status(409).build(); }
    @ExceptionHandler({MethodArgumentTypeMismatchException.class, HttpMessageNotReadableException.class, MethodArgumentNotValidException.class})
    ResponseEntity<Void> malformed(Exception ignored) { return ResponseEntity.badRequest().build(); }
    // 예기치 못한 실패만 ERROR로 남긴다(가입 실패 원인 추적용). 응답 계약(500, 빈 본문)은 그대로 둔다.
    // 예외 메시지와 stack trace는 로그에 남기지 않는다. DB 제약 위반 메시지 등에 개인정보 값
    // (예: Key (email)=(...))이 들어올 수 있어서다. 예외 타입 이름 체인만 기록한다.
    // 요청 본문, 토큰, accountId도 로그에 넣지 않는다.
    @ExceptionHandler(Exception.class)
    ResponseEntity<Void> failure(Exception ex) {
        log.error("carelog_enrollment_unexpected_error exception={} causes={}",
                ex.getClass().getSimpleName(), causeChain(ex));
        return ResponseEntity.internalServerError().build();
    }

    private static final int MAX_CAUSE_DEPTH = 10;

    /** 원인 예외 체인의 클래스 단순 이름을 '>'로 잇는다. 최대 10단계, 순환 참조에서도 멈춘다. */
    static String causeChain(Throwable ex) {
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
