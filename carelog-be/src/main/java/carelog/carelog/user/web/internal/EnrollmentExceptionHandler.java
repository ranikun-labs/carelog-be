package carelog.carelog.user.web.internal;

import carelog.carelog.common.logging.ExceptionTypeChain;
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
                ex.getClass().getSimpleName(), ExceptionTypeChain.causeChain(ex));
        return ResponseEntity.internalServerError().build();
    }
}
