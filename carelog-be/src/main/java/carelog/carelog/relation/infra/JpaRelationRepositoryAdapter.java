package carelog.carelog.relation.infra;

import carelog.carelog.common.web.exception.CustomException;
import carelog.carelog.common.web.exception.ExceptionStatus;
import carelog.carelog.relation.domain.Relation;
import carelog.carelog.relation.domain.RelationRepository;
import carelog.carelog.user.domain.User;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * JPA 기반 RelationRepository 구현.
 * 조직 필터(organizationFilter)는 서비스 트랜잭션의 Hibernate Session에 걸리므로
 * 이 어댑터가 같은 EntityManager로 호출하는 한 그대로 적용된다(TenantAspect는 app.*ServiceImpl 기준).
 */
// 기본 저장소다. DynamoDB 어댑터와 동시에 뜨지 않는다.
@Repository
@ConditionalOnProperty(prefix = "carelog.relation", name = "store", havingValue = "jpa", matchIfMissing = true)
@RequiredArgsConstructor
class JpaRelationRepositoryAdapter implements RelationRepository {

    private final RelationJpaRepository jpaRepository;

    // 서비스 트랜잭션이 있으면 참여하고, 없으면 이 메서드만으로 원자성을 지킨다.
    @Override
    @Transactional
    public Optional<Relation> createIfAbsent(Relation relation) {
        // 빈 결과에 대한 FOR UPDATE는 잠금이 안 되므로, 이미 있는 고객 행을 먼저 잠가 같은 쌍의 생성을 직렬화한다(RPL-572).
        jpaRepository.lockCustomer(relation.getCustomer())
                .orElseThrow(() -> new CustomException(ExceptionStatus.USER_NOT_FOUND));
        if (jpaRepository.findByManagerAndCustomerForUpdate(relation.getManager(), relation.getCustomer()).isPresent()) {
            return Optional.empty();
        }
        return Optional.of(jpaRepository.save(relation));
    }

    @Override
    public Optional<Relation> findByPublicId(UUID publicId) {
        return jpaRepository.findByPublicId(publicId);
    }

    @Override
    public Optional<Relation> findByManagerAndCustomer(User manager, User customer) {
        return jpaRepository.findByManagerAndCustomer(manager, customer);
    }

    @Override
    public List<Relation> findAllByOrganizationIdAndManager(UUID organizationId, User manager) {
        return jpaRepository.findAllByOrganizationIdAndManager(organizationId, manager);
    }

    @Override
    public Relation update(Relation relation) {
        return jpaRepository.save(relation);
    }

    @Override
    public void delete(Relation relation) {
        jpaRepository.delete(relation);
    }
}
