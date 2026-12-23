package carelog.carelog.journal.domain;

import carelog.carelog.common.domain.TenantBaseEntity;
import carelog.carelog.relation.domain.Relation;
import io.hypersistence.utils.hibernate.type.json.JsonBinaryType;
import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.Type;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;

@Entity
@Table(name = "relation_journals")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class RelationJournal extends TenantBaseEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "relation_journals_id", updatable = false, nullable = false)
    private Long id;

    @Column(name = "public_id", unique = true, nullable = false, updatable = false)
    private UUID publicId;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "relation_id", nullable = false)
    private Relation relation;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "template_id")
    private JournalTemplate template;

    @Column(name = "title", nullable = false)
    private String title;

    @Column(name = "visit_date", nullable = false)
    private LocalDate visitDate;

    @Type(JsonBinaryType.class)
    @Column(name = "case_data", columnDefinition = "jsonb", nullable = false)
    private Map<String, Object> caseData;

    @Type(JsonBinaryType.class)
    @Column(name = "private_data", columnDefinition = "jsonb")
    private Map<String, Object> privateData; // 내부 전용 PII — AI 파이프라인 진입 불가

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private JournalStatus status;

    @Column(name = "previous_id")
    private Long previousId;

    /**
     * 이전 버전의 공개 ID. 열이 없어 저장소 어댑터가 읽을 때 채운다. 최초 일지면 null이다.
     * PostgreSQL 저장소에서는 이전 버전의 행을 찾지 못한 때도 null이다. 이때 {@link #previousId}는 남아 있다.
     */
    @Transient
    private UUID previousPublicId;

    /** 저장된 값으로 되살린 일지인지. 이미 저장된 일지이므로 새로 저장하면 안 된다. */
    @Transient
    @Getter(AccessLevel.NONE)
    private boolean restored;

    private RelationJournal(
            Relation relation, JournalTemplate template,
            String title, LocalDate visitDate,
            Map<String, Object> caseData,  Map<String, Object> privateData
    ) {
        this.publicId = UUID.randomUUID();
        this.relation = relation;
        this.template = template;
        this.title = title;
        this.visitDate = visitDate;
        this.caseData = caseData;
        this.privateData = privateData;
        this.status = JournalStatus.ACTIVE;
    }

    // 최초 진료 일지 생성
    public static RelationJournal create(
            Relation relation, JournalTemplate template,
            String title, LocalDate visitDate,
            Map<String, Object> caseData, Map<String, Object> privateData
    ) {
        return new RelationJournal(relation, template, title, visitDate,
                caseData, privateData);
    }

    // 기존 일지의 수정본 생성 (이전 버전 연결). 숫자 ID가 없는 저장소에서는 공개 ID만 이어진다
    public static RelationJournal createAsRevision(
            Relation relation, JournalTemplate template,
            String title, LocalDate visitDate,
            Map<String, Object> caseData, Map<String, Object> privateData,
            RelationJournal previous
    ) {
        RelationJournal revision = new RelationJournal(relation, template, title, visitDate,
                caseData, privateData);
        revision.previousId = previous.id;
        revision.previousPublicId = previous.publicId;
        return revision;
    }

    /**
     * 저장소에 있던 값으로 일지를 다시 만든다. JPA가 아닌 저장소 어댑터만 쓴다(구조 시험으로 고정).
     * 값을 검사하지 않으므로, 부르는 쪽이 식별자가 키와 같고 필수 값이 있는지 먼저 확인한다.
     * template은 공개 ID만 가진 참조일 수 있다({@link JournalTemplate#reference}).
     */
    public static RelationJournal restore(
            UUID publicId, UUID organizationId, Relation relation, JournalTemplate template,
            String title, LocalDate visitDate, Map<String, Object> caseData, Map<String, Object> privateData,
            JournalStatus status, UUID previousPublicId,
            OffsetDateTime createdAt, OffsetDateTime updatedAt, String createdBy, String updatedBy
    ) {
        RelationJournal journal = new RelationJournal(relation, template, title, visitDate, caseData, privateData);
        journal.publicId = publicId;
        journal.status = status;
        journal.previousPublicId = previousPublicId;
        journal.assignOrganization(organizationId);
        journal.recordAudit(createdAt, updatedAt, createdBy, updatedBy);
        journal.restored = true;
        return journal;
    }

    /** 새로 저장해도 되는 일지인지 확인한다. JPA는 저장 직전에 스스로 부르고, 다른 저장소 어댑터는 직접 부른다. */
    @PrePersist
    public void requireNew() {
        if (restored) {
            throw new IllegalStateException("저장된 값으로 되살린 일지는 새로 저장할 수 없다");
        }
    }

    /** JPA 감사 리스너가 없는 저장소 어댑터가 감사 값을 기록할 때 쓴다. */
    @Override
    public void recordAudit(OffsetDateTime createdAt, OffsetDateTime updatedAt, String createdBy, String updatedBy) {
        super.recordAudit(createdAt, updatedAt, createdBy, updatedBy);
    }

    /** 숫자 ID로만 이전 버전을 저장하는 저장소 어댑터가 공개 ID를 채울 때 쓴다. */
    public void identifyPrevious(UUID previousPublicId) {
        this.previousPublicId = previousPublicId;
    }

    // 이전 버전을 대체됨 상태로 변경
    public void supersede() {
        this.status = JournalStatus.SUPERSEDED;
    }

}
