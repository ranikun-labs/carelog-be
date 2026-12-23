package carelog.carelog.common.crypto;

import java.util.Objects;
import java.util.UUID;

/** 값이 놓이는 자리(조직, 행, 필드). 암호문은 이 자리에서만 풀린다. */
public record FieldLocation(UUID organizationId, UUID rowPublicId, FieldKind kind) {

    public FieldLocation {
        Objects.requireNonNull(organizationId, "organizationId");
        Objects.requireNonNull(rowPublicId, "rowPublicId");
        Objects.requireNonNull(kind, "kind");
    }
}
