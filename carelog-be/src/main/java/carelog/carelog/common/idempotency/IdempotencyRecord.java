package carelog.carelog.common.idempotency;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.OffsetDateTime;
import java.util.UUID;

/** Idempotency-Key 기록. 키·fingerprint·리소스 공개 ID만 가진다(PII 없음). */
@Entity
@Table(name = "idempotency_records")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class IdempotencyRecord {

    /** V10 마이그레이션의 유니크 제약 이름. 충돌 원인 판별에 사용한다. */
    public static final String SCOPE_CONSTRAINT = "uq_idempotency_records_scope";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id", updatable = false, nullable = false)
    private Long id;

    @Column(name = "organization_id", nullable = false, updatable = false)
    private UUID organizationId;

    @Column(name = "manager_account_id", nullable = false, updatable = false)
    private UUID managerAccountId;

    @Column(name = "operation", nullable = false, length = 64, updatable = false)
    private String operation;

    @Column(name = "idempotency_key", nullable = false, length = 128, updatable = false)
    private String idempotencyKey;

    @Column(name = "request_fingerprint", nullable = false, length = 80, updatable = false)
    private String requestFingerprint;

    @Column(name = "resource_public_id", nullable = false, updatable = false)
    private UUID resourcePublicId;

    @Column(name = "created_at", nullable = false, updatable = false)
    private OffsetDateTime createdAt;

    private IdempotencyRecord(IdempotencyScope scope, String requestFingerprint, UUID resourcePublicId) {
        this.organizationId = scope.organizationId();
        this.managerAccountId = scope.managerAccountId();
        this.operation = scope.operation();
        this.idempotencyKey = scope.key();
        this.requestFingerprint = requestFingerprint;
        this.resourcePublicId = resourcePublicId;
        this.createdAt = OffsetDateTime.now();
    }

    public static IdempotencyRecord of(IdempotencyScope scope, String requestFingerprint, UUID resourcePublicId) {
        return new IdempotencyRecord(scope, requestFingerprint, resourcePublicId);
    }
}
