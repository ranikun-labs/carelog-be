package carelog.carelog.journal.domain;

import carelog.carelog.common.domain.TenantBaseEntity;
import io.hypersistence.utils.hibernate.type.json.JsonBinaryType;
import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.Type;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Entity
@Table(name = "journal_templates")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class JournalTemplate extends TenantBaseEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "journal_templates_id", updatable = false, nullable = false)
    private Long id;

    @Column(name = "public_id", unique = true,nullable = false, updatable = false)
    private UUID publicId;

    @Column(name = "name", nullable = false)
    private String name;

    @Type(JsonBinaryType.class)
    @Column(name = "fields", columnDefinition = "jsonb", nullable = false)
    private List<Map<String, Object>> fields;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private JournalTemplateStatus status;

    /** 공개 ID와 조직만 아는 참조인지. */
    @Transient
    @Getter(AccessLevel.NONE)
    private boolean reference;

    public JournalTemplate(
            String name,
            List<Map<String, Object>> fields
    ) {
        this.publicId = UUID.randomUUID();
        this.name = name;
        this.fields = fields;
        this.status = JournalTemplateStatus.ACTIVE;
    }

    public static JournalTemplate create(
            String name,
            List<Map<String, Object>> fields
    ) {
        return new JournalTemplate(name, fields);
    }

    /**
     * 저장소에 있던 값으로 템플릿을 다시 만든다(리플렉션 없이 도메인 팩토리로만 복원).
     * createdAt이 null이면 아직 저장되지 않은 신규 객체로 본다. 어댑터는 이 기준으로 생성/갱신 경로를 고른다.
     */
    public static JournalTemplate restore(
            UUID publicId,
            UUID organizationId,
            String name,
            List<Map<String, Object>> fields,
            JournalTemplateStatus status,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt,
            String createdBy,
            String updatedBy
    ) {
        JournalTemplate template = new JournalTemplate(publicId, name, fields, status);
        template.assignOrganization(organizationId);
        template.recordAudit(createdAt, updatedAt, createdBy, updatedBy);
        return template;
    }

    /** 공개 ID와 조직만 아는 템플릿. 일지가 어떤 템플릿을 썼는지 나타낼 때만 쓰고 저장할 수 없다. */
    public static JournalTemplate reference(UUID publicId, UUID organizationId) {
        JournalTemplate template = new JournalTemplate(publicId, null, null, null);
        template.reference = true;
        template.assignOrganization(organizationId);
        return template;
    }

    /** 참조는 저장할 수 없다. JPA는 저장 직전에 스스로 부르고, 다른 저장소 어댑터는 직접 부른다. */
    @PrePersist
    public void requireNotReference() {
        if (reference) {
            throw new IllegalStateException("공개 ID만 가진 템플릿 참조는 저장할 수 없다");
        }
    }

    /** 저장소 어댑터가 저장 성공 후 감사 값을 반영할 때 쓴다. */
    public void recordAudit(OffsetDateTime createdAt, OffsetDateTime updatedAt, String createdBy, String updatedBy) {
        super.recordAudit(createdAt, updatedAt, createdBy, updatedBy);
    }

    private JournalTemplate(UUID publicId, String name, List<Map<String, Object>> fields, JournalTemplateStatus status) {
        this.publicId = publicId;
        this.name = name;
        this.fields = fields;
        this.status = status;
    }

    public void deactivate() {
        this.status = JournalTemplateStatus.INACTIVE;
    }
}
