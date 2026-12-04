package carelog.carelog.common.idempotency;

import carelog.carelog.common.web.exception.CustomException;
import carelog.carelog.common.web.exception.ExceptionStatus;

import java.util.UUID;

/**
 * Idempotency 키의 유일성 범위: (organization, manager account, operation, key).
 * 다른 조직이나 다른 매니저가 같은 키를 써도 서로 독립이다.
 */
public record IdempotencyScope(UUID organizationId, UUID managerAccountId, String operation, String key) {

    public static IdempotencyScope of(UUID organizationId, UUID managerAccountId, String operation, String key) {
        if (organizationId == null || managerAccountId == null) {
            throw new CustomException(ExceptionStatus.ACCESS_DENIED);
        }
        return new IdempotencyScope(organizationId, managerAccountId, operation, key);
    }
}
