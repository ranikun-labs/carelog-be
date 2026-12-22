package carelog.carelog.journal.infra;

import carelog.carelog.common.web.exception.CustomException;
import carelog.carelog.common.web.exception.ExceptionStatus;
import carelog.carelog.journal.domain.JournalStatus;
import carelog.carelog.journal.domain.RelationJournal;
import carelog.carelog.journal.domain.RelationJournalRepository;
import carelog.carelog.relation.domain.Relation;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.UnaryOperator;

/**
 * JPA 기반 RelationJournalRepository 구현.
 * 조직 필터(organizationFilter)는 서비스 트랜잭션의 Hibernate Session에 걸리므로
 * 이 어댑터가 같은 EntityManager로 호출하는 한 그대로 적용된다(TenantAspect는 app.*ServiceImpl 기준).
 */
@Repository
@RequiredArgsConstructor
class JpaRelationJournalRepositoryAdapter implements RelationJournalRepository {

    private final RelationJournalJpaRepository jpaRepository;

    @Override
    public RelationJournal save(RelationJournal journal) {
        return jpaRepository.save(journal);
    }

    @Override
    public List<RelationJournal> findAllByRelationAndStatus(Relation relation, JournalStatus status) {
        return jpaRepository.findAllByRelationAndStatus(relation, status);
    }

    @Override
    public Optional<RelationJournal> findByPublicIdAndRelationAndStatus(UUID publicId, Relation relation, JournalStatus status) {
        return jpaRepository.findByPublicIdAndRelationAndStatus(publicId, relation, status);
    }

    @Override
    public Optional<RelationJournal> findPreviousRevision(RelationJournal journal) {
        return journal.getPreviousId() != null
                ? jpaRepository.findById(journal.getPreviousId())
                : Optional.empty();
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
