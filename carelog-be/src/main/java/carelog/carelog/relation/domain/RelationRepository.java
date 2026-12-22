package carelog.carelog.relation.domain;

import carelog.carelog.user.domain.User;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 담당자·고객 관계 저장소 포트. 서비스가 실제로 쓰는 동작만 노출한다.
 * Spring Data 타입과 잠금·더티 체킹 같은 JPA 개념은 노출하지 않는다.
 * 모든 조회는 현재 조직의 삭제되지 않은 관계만 대상으로 한다.
 * 담당자 본인의 관계인지는 저장소가 판정하지 않는다. 호출하는 서비스가 검증한다.
 */
public interface RelationRepository {

    /**
     * 같은 담당자·고객 쌍의 관계가 없을 때만 저장한다.
     * 같은 쌍을 동시에 만들어도 하나만 저장된다(RPL-572). 삭제된 관계는 없는 것으로 본다.
     *
     * @return 저장된 관계. 이미 있으면 아무것도 바꾸지 않고 빈 결과
     * @throws carelog.carelog.common.web.exception.CustomException 고객이 없거나 그 사이 삭제됐으면 USER_NOT_FOUND
     */
    Optional<Relation> createIfAbsent(Relation relation);

    Optional<Relation> findByPublicId(UUID publicId);

    Optional<Relation> findByManagerAndCustomer(User manager, User customer);

    /** 조직에서 담당자가 맡은 관계 전부. 순서는 보장하지 않는다. */
    List<Relation> findAllByOrganizationIdAndManager(UUID organizationId, User manager);

    /** 이미 저장된 관계의 바뀐 상태를 반영한다. 새 관계는 {@link #createIfAbsent}만 쓴다. */
    Relation update(Relation relation);

    /** 논리 삭제한다. 이후 조회에 나오지 않고, 같은 쌍을 다시 만들 수 있다. */
    void delete(Relation relation);
}
