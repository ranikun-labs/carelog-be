package carelog.carelog.customerevent.infra;

import carelog.carelog.common.idempotency.IdempotencyScope;
import carelog.carelog.common.idempotency.IdempotentCreateExecutor;
import carelog.carelog.customerevent.domain.CustomerEvent;
import carelog.carelog.customerevent.domain.CustomerEventRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** JPA 기반 CustomerEventRepository 구현. 조직 조건은 모든 쿼리에 명시한다. */
// 기본 저장소다. carelog.customer-event.store가 없거나 jpa면 활성, dynamodb면 비활성(DynamoDB 어댑터와 상호 배타).
@Repository
@ConditionalOnProperty(prefix = "carelog.customer-event", name = "store", havingValue = "jpa", matchIfMissing = true)
@RequiredArgsConstructor
class JpaCustomerEventRepositoryAdapter implements CustomerEventRepository {

    private final CustomerEventJpaRepository jpaRepository;
    private final IdempotentCreateExecutor idempotentCreateExecutor;

    /** 멱등 기록은 고객 생성과 같은 PostgreSQL 테이블·실행기를 쓴다. 두 INSERT가 한 트랜잭션에서 확정된다. */
    @Override
    public Optional<CustomerEvent> create(
            IdempotencyScope scope, String requestFingerprint, Supplier<CustomerEvent> newEvent) {
        return idempotentCreateExecutor.execute(
                scope,
                requestFingerprint,
                () -> {
                    CustomerEvent saved = jpaRepository.save(newEvent.get());
                    return new IdempotentCreateExecutor.Created<>(saved.getPublicId(), Optional.of(saved));
                },
                eventId -> {
                    Optional<CustomerEvent> found =
                            jpaRepository.findByOrganizationIdAndPublicId(scope.organizationId(), eventId);
                    // 트랜잭션이 끝난 뒤에도 고객 식별자를 읽을 수 있게 지연 로딩을 여기서 끝낸다.
                    found.ifPresent(event -> event.getCustomer().getPublicId());
                    return found;
                });
    }

    @Override
    public Optional<CustomerEvent> findByOrganizationIdAndPublicId(UUID organizationId, UUID publicId) {
        return jpaRepository.findByOrganizationIdAndPublicId(organizationId, publicId);
    }

    // 서비스 트랜잭션이 있으면 참여해 커밋까지 행 잠금을 유지하고, 없으면 이 메서드만으로 원자성을 지킨다.
    @Override
    @Transactional
    public Optional<CustomerEvent> update(UUID organizationId, UUID publicId, Consumer<CustomerEvent> change) {
        Optional<CustomerEvent> locked =
                jpaRepository.findByOrganizationIdAndPublicIdForUpdate(organizationId, publicId);
        // 영속 상태라 별도 save 없이 커밋 시 UPDATE된다. 이 의존은 어댑터 안에만 둔다.
        locked.ifPresent(change);
        return locked;
    }

    @Override
    public List<CustomerEvent> findSchedule(UUID organizationId, OffsetDateTime from, OffsetDateTime to, int limit) {
        return jpaRepository.findSchedule(organizationId, from, to, PageRequest.of(0, limit));
    }

    @Override
    public List<CustomerEvent> findCustomerSchedule(
            UUID organizationId, UUID customerPublicId, OffsetDateTime from, OffsetDateTime to, int limit) {
        return jpaRepository.findCustomerSchedule(
                organizationId, customerPublicId, from, to, PageRequest.of(0, limit));
    }

    @Override
    public List<CustomerEvent> findCustomerHistory(UUID organizationId, UUID customerPublicId, int limit) {
        return jpaRepository.findCustomerHistory(organizationId, customerPublicId, PageRequest.of(0, limit));
    }
}
