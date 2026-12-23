package carelog.carelog.common.crypto;

import carelog.carelog.common.crypto.FieldKind.Owner;

import java.util.Objects;
import java.util.UUID;

/**
 * 값이 놓이는 자리(조직, 상위 항목, 행, 필드). 암호문은 이 자리에서만 풀린다.
 *
 * <p>일정은 고객에, 일지는 관계에 속한다. 상위 항목이 있는 종류인데 빠뜨리거나, 없는 종류인데 넣으면 만들 수 없다.
 */
public final class FieldLocation {

    private final UUID organizationId;
    private final UUID ownerPublicId;
    private final UUID rowPublicId;
    private final FieldKind kind;

    private FieldLocation(UUID organizationId, UUID ownerPublicId, UUID rowPublicId, FieldKind kind) {
        this.organizationId = Objects.requireNonNull(organizationId, "organizationId");
        this.ownerPublicId = ownerPublicId;
        this.rowPublicId = Objects.requireNonNull(rowPublicId, "rowPublicId");
        this.kind = kind;
    }

    /** 상위 항목이 없는 종류(고객, 매니저)의 자리. */
    public static FieldLocation topLevel(UUID organizationId, UUID rowPublicId, FieldKind kind) {
        if (kind.owner() != Owner.NONE) {
            throw new IllegalArgumentException("상위 항목이 필요한 필드다: " + kind);
        }
        return new FieldLocation(organizationId, null, rowPublicId, kind);
    }

    /** 상위 항목에 속한 종류(일정은 고객, 일지는 관계)의 자리. */
    public static FieldLocation ownedBy(UUID organizationId, UUID ownerPublicId, UUID rowPublicId, FieldKind kind) {
        if (kind.owner() == Owner.NONE) {
            throw new IllegalArgumentException("상위 항목이 없는 필드다: " + kind);
        }
        return new FieldLocation(
                organizationId, Objects.requireNonNull(ownerPublicId, "ownerPublicId"), rowPublicId, kind);
    }

    UUID organizationId() {
        return organizationId;
    }

    UUID rowPublicId() {
        return rowPublicId;
    }

    FieldKind kind() {
        return kind;
    }

    /** 상위 항목이 없으면 {@code none}, 있으면 {@code 종류:publicId}다. 없음을 빈 값으로 적지 않는다. */
    String owner() {
        String label = kind.owner().label();
        return ownerPublicId == null ? label : label + ":" + ownerPublicId;
    }
}
