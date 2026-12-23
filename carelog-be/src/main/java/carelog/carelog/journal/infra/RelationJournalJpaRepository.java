package carelog.carelog.journal.infra;

import carelog.carelog.common.web.exception.CustomException;
import carelog.carelog.common.web.exception.ExceptionStatus;
import carelog.carelog.journal.domain.JournalStatus;
import carelog.carelog.journal.domain.RelationJournal;
import carelog.carelog.relation.domain.Relation;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Spring Data JPA 구현 세부. 서비스는 이 인터페이스를 직접 참조하지 않고 domain 포트를 통해 접근한다. */
public interface RelationJournalJpaRepository extends JpaRepository<RelationJournal, Long> {

    List<RelationJournal> findAllByRelationAndStatus(Relation relation, JournalStatus status);

    // 경로의 relation에 실제 소속된 일지만 조회한다(RPL-570: 남의 relation 소속 일지 접근 차단)
    Optional<RelationJournal> findByPublicIdAndRelationAndStatus(UUID publicId, Relation relation, JournalStatus status);

    // 개정 직렬화용: 수정 대상 행을 SELECT ... FOR UPDATE로 잠가 같은 일지의 동시 수정을 한 줄로 세운다(RPL-571)
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select j from RelationJournal j where j.publicId = :publicId and j.relation = :relation")
    Optional<RelationJournal> findByPublicIdAndRelationForUpdate(@Param("publicId") UUID publicId, @Param("relation") Relation relation);

    @Query("select j.id as id, j.publicId as publicId from RelationJournal j where j.id in :ids")
    List<PublicIdOnly> findPublicIdsByIdIn(@Param("ids") Collection<Long> ids);

    /** 본문을 읽지 않고 공개 ID만 가져온다. */
    interface PublicIdOnly {
        Long getId();

        UUID getPublicId();
    }

    /**
     * Delete 차단
     */
    @Override
    default void deleteAll() {
        throw new CustomException(ExceptionStatus.JOURNAL_DELETE_NOT_ALLOWED);
    }

    @Override
    default void deleteAll(Iterable<? extends RelationJournal> entities) {
        throw new CustomException(ExceptionStatus.JOURNAL_DELETE_NOT_ALLOWED);
    }

    @Override
    default void deleteAllById(Iterable<? extends Long> ids) {
        throw new CustomException(ExceptionStatus.JOURNAL_DELETE_NOT_ALLOWED);
    }

    @Override
    default void deleteAllInBatch() {
        throw new CustomException(ExceptionStatus.JOURNAL_DELETE_NOT_ALLOWED);
    }

    @Override
    default void deleteAllInBatch(Iterable<RelationJournal> entities) {
        throw new CustomException(ExceptionStatus.JOURNAL_DELETE_NOT_ALLOWED);
    }

    @Override
    default void deleteAllByIdInBatch(Iterable<Long> ids) {
        throw new CustomException(ExceptionStatus.JOURNAL_DELETE_NOT_ALLOWED);
    }
}
