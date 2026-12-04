package carelog.carelog.common.idempotency;

import carelog.carelog.common.web.exception.CustomException;
import carelog.carelog.common.web.exception.ExceptionStatus;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Idempotency-Key 헤더 검증. 없음, 여러 개, 형식 오류는 모두 400이다.
 * 필수 여부를 설정으로 끄지 않는다(FE 헤더 배포 후 BE 필수 전환 순서는 PR 본문 참고).
 */
@Component
public class IdempotencyKeyValidator {

    public static final String HEADER_NAME = "Idempotency-Key";

    private static final Pattern KEY_PATTERN = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._~-]{0,127}");

    public String validate(HttpServletRequest request) {
        List<String> values = Collections.list(request.getHeaders(HEADER_NAME));
        if (values.size() != 1) {
            throw invalid();
        }
        String value = values.get(0);
        if (value == null || !KEY_PATTERN.matcher(value).matches()) {
            throw invalid();
        }
        return value;
    }

    private static CustomException invalid() {
        return new CustomException(ExceptionStatus.INVALID_IDEMPOTENCY_KEY);
    }
}
