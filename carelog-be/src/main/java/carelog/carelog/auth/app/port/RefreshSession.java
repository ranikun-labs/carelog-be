package carelog.carelog.auth.app.port;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Refresh Token 세션의 내부 표현. 원문 토큰을 담지 않는다(RPL-452).
 *
 * <p>{@code tokenHash}는 원문의 SHA-256 hex로, 회전·삭제 시 행을 다시 찾는 자연 키다.
 * {@code used}가 true면 이 토큰은 이미 회전되었거나 폐기된 것이므로 재제출은 재사용이다.
 */
public record RefreshSession(
        String tokenHash,
        UUID accountId,
        UUID familyId,
        OffsetDateTime expiresAt,
        boolean used
) {
}
