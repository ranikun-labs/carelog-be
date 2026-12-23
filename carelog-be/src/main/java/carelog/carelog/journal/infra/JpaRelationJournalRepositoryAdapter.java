package carelog.carelog.journal.infra;

import carelog.carelog.common.web.exception.CustomException;
import carelog.carelog.common.web.exception.ExceptionStatus;
import carelog.carelog.journal.domain.JournalStatus;
import carelog.carelog.journal.domain.RelationJournal;
import carelog.carelog.journal.domain.RelationJournalRepository;
import carelog.carelog.journal.infra.RelationJournalJpaRepository.PublicIdOnly;
import carelog.carelog.relation.domain.Relation;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

/**
 * JPA 기반 RelationJournalRepository 구현. {@code carelog.journal.store}가 없거나 {@code jpa}일 때 쓴다.
 * 조직 필터(organizationFilter)는 서비스 트랜잭션의 Hibernate Session에 걸리므로
 * 이 어댑터가 같은 EntityManager로 호출하는 한 그대로 적용된다(TenantAspect는 app.*ServiceImpl 기준).
 */
@Repository
@ConditionalOnProperty(prefix = "carelog.journal", name = "store", havingValue = "jpa", matchIfMissing = true)
@RequiredArgsConstructor
class JpaRelationJournalRepositoryAdapter implements RelationJournalRepository {

    private final RelationJournalJpaRepository jpaRepository;

    @Override
    public RelationJournal save(RelationJournal journal) {
        return jpaRepository.save(journal);
    }

    @Override
    public List<RelationJournal> findAllByRelationAndStatus(Relation relation, JournalStatus status) {
        return withPreviousPublicIds(jpaRepository.findAllByRelationAndStatus(relation, status));
    }

    @Override
    public Optional<RelationJournal> findByPublicIdAndRelationAndStatus(UUID publicId, Relation relation, JournalStatus status) {
        return withPreviousPublicId(jpaRepository.findByPublicIdAndRelationAndStatus(publicId, relation, status));
    }

    @Override
    public Optional<RelationJournal> findPreviousRevision(RelationJournal journal) {
        return journal.getPreviousId() != null
                ? withPreviousPublicId(jpaRepository.findById(journal.getPreviousId()))
                : Optional.empty();
    }

    private Optional<RelationJournal> withPreviousPublicId(Optional<RelationJournal> journal) {
        journal.ifPresent(found -> withPreviousPublicIds(List.of(found)));
        return journal;
    }

    /** 이전 개정본은 숫자 ID로만 저장돼 있어, 공개 ID를 한 번에 묶어 읽어 채운다. */
    private List<RelationJournal> withPreviousPublicIds(List<RelationJournal> journals) {
        List<RelationJournal> revisions = journals.stream()
                .filter(journal -> journal.getPreviousId() != null && journal.getPreviousPublicId() == null)
                .toList();
        if (!revisions.isEmpty()) {
            Set<Long> ids = revisions.stream().map(RelationJournal::getPreviousId).collect(Collectors.toSet());
            Map<Long, UUID> publicIds = jpaRepository.findPublicIdsByIdIn(ids).stream()
                    .collect(Collectors.toMap(PublicIdOnly::getId, PublicIdOnly::getPublicId));
            revisions.forEach(journal -> journal.identifyPrevious(publicIds.get(journal.getPreviousId())));
        }
        return journals;
    }

    // 서비스 트랜잭션이 있으면 참여하고, 없으면 이 메서드만으로 원자성을 지킨다.
    @Override
    @Transactional
    public Optional<RelationJournal> replaceActiveRevision(
            UUID publicId, Relation relation, UnaryOperator<RelationJournal> revisionFactory) {
        // 행 잠금 후 상태를 확인해, 먼저 끝난 다른 수정이 있으면 ACTIVE가 둘이 되지 않고 409로 거절한다
        Optional<RelationJournal> locked = jpaRepository.findByPublicIdAndRelationForUpdate(publicId, relation);
        if (locked.isEmpty()) {
            return Optional.empty();
        }
        RelationJournal existing = locked.get();
        if (existing.getStatus() != JournalStatus.ACTIVE) {
            throw new CustomException(ExceptionStatus.JOURNAL_REVISION_CONFLICT);
        }

        RelationJournal revision = revisionFactory.apply(existing);

        // 영속 상태라 별도 save 없이 커밋 시 UPDATE된다. 이 의존은 어댑터 안에만 둔다.
        existing.supersede();
        return Optional.of(jpaRepository.save(revision));
    }
}
