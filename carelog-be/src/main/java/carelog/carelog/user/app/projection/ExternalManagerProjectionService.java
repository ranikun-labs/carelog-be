package carelog.carelog.user.app.projection;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Objects;
import java.util.UUID;

/** 신뢰된 호출자가 검증한 외부 계정에 대한 내부 전용 투영. 공개 엔드포인트는 없다. */
@Service
@RequiredArgsConstructor
public class ExternalManagerProjectionService {
    private final ExternalManagerProjectionStore store;

    public Projection project(UUID externalAccountId, String userId, String email, String name) {
        Objects.requireNonNull(externalAccountId, "externalAccountId");
        if (userId == null || userId.isBlank() || email == null || email.isBlank() || name == null || name.isBlank()) {
            throw new IllegalArgumentException("Projection fields are required");
        }
        return store.project(externalAccountId, userId, email, name);
    }

    public record Projection(UUID externalAccountId, UUID publicId, UUID organizationId) {}

    public static class ProjectionConflictException extends RuntimeException {
        public ProjectionConflictException() { super("Projection conflict"); }
    }
}
