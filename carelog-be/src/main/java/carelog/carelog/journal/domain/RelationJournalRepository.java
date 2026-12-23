package carelog.carelog.journal.domain;

import carelog.carelog.relation.domain.Relation;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.UnaryOperator;

/**
 * 진료 일지 저장소 포트. 서비스가 실제로 쓰는 동작만 노출한다.
 * Spring Data 타입과 잠금·flush 같은 JPA 개념은 노출하지 않는다.
 * 일지는 지우지 않으므로 삭제 메서드가 없다.
 * publicId·관계로 찾는 조회와 교체는 현재 조직의 일지만 대상으로 한다.
 * 이전 개정본은 그렇게 조회한 일지에서만 이어서 찾는다.
 * 돌려주는 일지에는 이전 개정본의 공개 ID({@link RelationJournal#getPreviousPublicId})가 채워져 있다. 최초 일지면 비어 있다.
 * 예외: PostgreSQL 저장소는 이전 개정본의 행을 찾지 못하면 공개 ID를 비워 둔다.
 */
public interface RelationJournalRepository {

    /** 새 일지를 저장한다. 되살린 일지는 거부한다. 기존 일지의 수정은 {@link #replaceActiveRevision}만 쓴다. */
    RelationJournal save(RelationJournal journal);

    /** 관계에 속한 해당 상태의 일지 전부. 순서는 보장하지 않는다. */
    List<RelationJournal> findAllByRelationAndStatus(Relation relation, JournalStatus status);

    /** 관계에 실제로 속한 일지만 찾는다. 다른 관계의 일지면 빈 결과다(RPL-570). */
    Optional<RelationJournal> findByPublicIdAndRelationAndStatus(UUID publicId, Relation relation, JournalStatus status);

    /**
     * 바로 이전 개정본. 최초 일지면 빈 결과다.
     * 이전 개정본이 적혀 있는데 저장소에서 찾지 못하면, 이력이 거기서 끝난 것처럼 보이지 않게 실패한다.
     * 예외: PostgreSQL 저장소는 기존 동작대로 빈 결과를 돌려준다.
     */
    Optional<RelationJournal> findPreviousRevision(RelationJournal journal);

    /**
     * ACTIVE 일지를 대체됨(SUPERSEDED)으로 바꾸고 새 개정본을 넣는다. 둘 다 반영되거나 둘 다 반영되지 않는다.
     * 같은 일지를 동시에 교체하면 하나만 성공한다(RPL-571).
     *
     * @param revisionFactory 현재 일지를 받아 새 개정본을 만든다. 대상이 있고 ACTIVE일 때만 호출되며,
     *                        예외를 던지면 아무것도 바뀌지 않는다. 받은 일지를 직접 바꾸지 않는다.
     * @return 저장된 새 개정본. 관계에 속한 대상 일지가 없으면 빈 결과
     * @throws carelog.carelog.common.web.exception.CustomException 이미 대체된 일지면 JOURNAL_REVISION_CONFLICT
     */
    Optional<RelationJournal> replaceActiveRevision(
            UUID publicId, Relation relation, UnaryOperator<RelationJournal> revisionFactory);
}
