package carelog.carelog.relation.domain;

import carelog.carelog.common.domain.TenantBaseEntity;
import carelog.carelog.common.web.exception.CustomException;
import carelog.carelog.common.web.exception.ExceptionStatus;
import carelog.carelog.user.domain.User;
import carelog.carelog.user.domain.UserRole;
import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.SQLDelete;
import org.hibernate.annotations.SQLRestriction;

import java.time.OffsetDateTime;
import java.util.UUID;

@Entity
@SQLDelete(sql = "UPDATE relations SET deleted_at = NOW() WHERE id = ?")
@SQLRestriction("deleted_at IS NULL")
@Table(name = "relations")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Relation extends TenantBaseEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id", updatable = false, nullable = false)
    private Long id;

    @Column(name = "public_id", unique = true, nullable = false, updatable = false)
    private UUID publicId;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "manager_id", referencedColumnName = "id", nullable = false)
    private User manager;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "customer_id", referencedColumnName = "id", nullable = false)
    private User customer;

    @Enumerated(EnumType.STRING)
    private RelationStatus status;

    @Column(name = "deleted_at")
    private OffsetDateTime deletedAt;

    private Relation(User manager, User customer, RelationStatus status) {
        this.publicId = UUID.randomUUID();
        this.manager = manager;
        this.customer = customer;
        this.status = status;
    }

    public static Relation create(User manager, User customer) {
        if (manager.getRole() != UserRole.MANAGER) {
            throw new CustomException(ExceptionStatus.INVALID_USER_ROLE);
        }
        if (customer.getRole() != UserRole.CUSTOMER) {
            throw new CustomException(ExceptionStatus.INVALID_USER_ROLE);
        }

        return new Relation(manager, customer, RelationStatus.ACTIVE);
    }

    /**
     * 저장소에 있던 값으로 관계를 다시 만든다. JPA가 아닌 저장소 어댑터만 쓴다.
     * 삭제된 관계는 복원 대상이 아니다. 응답에 고객 이름이 쓰이므로 customer에는 이름까지 채운 고객을 넘긴다.
     */
    public static Relation restore(
            UUID publicId, UUID organizationId, User manager, User customer, RelationStatus status,
            OffsetDateTime createdAt, OffsetDateTime updatedAt, String createdBy, String updatedBy) {
        Relation relation = new Relation(manager, customer, status);
        relation.publicId = publicId;
        relation.assignOrganization(organizationId);
        relation.recordAudit(createdAt, updatedAt, createdBy, updatedBy);
        return relation;
    }

    /** JPA 감사 리스너가 없는 저장소 어댑터가 감사 값을 기록할 때 쓴다. */
    @Override
    public void recordAudit(OffsetDateTime createdAt, OffsetDateTime updatedAt, String createdBy, String updatedBy) {
        super.recordAudit(createdAt, updatedAt, createdBy, updatedBy);
    }

    public void updateStatus(RelationStatus status) {
        this.status = status;
    }
}
