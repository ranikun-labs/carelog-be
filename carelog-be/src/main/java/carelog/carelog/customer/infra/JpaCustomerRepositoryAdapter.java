package carelog.carelog.customer.infra;

import carelog.carelog.common.idempotency.IdempotencyScope;
import carelog.carelog.common.idempotency.IdempotentCreateExecutor;
import carelog.carelog.customer.domain.CustomerRepository;
import carelog.carelog.user.domain.User;
import carelog.carelog.user.domain.UserRepository;
import carelog.carelog.user.domain.UserRole;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** JPA 기반 CustomerRepository 구현. 조직과 CUSTOMER 역할 조건은 모든 쿼리에 명시한다. */
// 기본 저장소다. DynamoDB 어댑터와 동시에 뜨지 않는다.
@Repository
@ConditionalOnProperty(prefix = "carelog.customer", name = "store", havingValue = "jpa", matchIfMissing = true)
@RequiredArgsConstructor
class JpaCustomerRepositoryAdapter implements CustomerRepository {

    private final UserRepository userRepository;
    private final IdempotentCreateExecutor idempotentCreateExecutor;

    /** 고객 INSERT와 멱등 기록 INSERT가 실행기의 한 트랜잭션에서 확정된다. */
    @Override
    public Optional<User> create(IdempotencyScope scope, String requestFingerprint, Supplier<User> newCustomer) {
        return idempotentCreateExecutor.execute(
                scope,
                requestFingerprint,
                () -> {
                    User saved = userRepository.save(newCustomer.get());
                    return new IdempotentCreateExecutor.Created<>(saved.getPublicId(), Optional.of(saved));
                },
                publicId -> findByOrganizationIdAndPublicId(scope.organizationId(), publicId));
    }

    @Override
    public Optional<User> findByOrganizationIdAndPublicId(UUID organizationId, UUID publicId) {
        return userRepository.findByOrganizationIdAndRoleAndPublicId(organizationId, UserRole.CUSTOMER, publicId);
    }

    @Override
    public List<User> findAllByOrganizationId(UUID organizationId) {
        return userRepository.findAllByOrganizationIdAndRole(organizationId, UserRole.CUSTOMER);
    }

    @Override
    public List<User> findAllByOrganizationIdAndPublicIds(UUID organizationId, Set<UUID> publicIds) {
        return userRepository.findAllByOrganizationIdAndRoleAndPublicIdIn(
                organizationId, UserRole.CUSTOMER, publicIds);
    }

    @Override
    public List<User> findAllByOrganizationIdAndNameContaining(UUID organizationId, String text) {
        return userRepository.findAllByOrganizationIdAndRoleAndNameContaining(
                organizationId, UserRole.CUSTOMER, text);
    }

    @Override
    @Transactional
    public Optional<User> update(UUID organizationId, UUID publicId, Consumer<User> change) {
        Optional<User> found = findByOrganizationIdAndPublicId(organizationId, publicId);
        // 영속 상태라 별도 save 없이 커밋 시 UPDATE된다. 이 의존은 어댑터 안에만 둔다.
        found.ifPresent(change);
        return found;
    }
}
