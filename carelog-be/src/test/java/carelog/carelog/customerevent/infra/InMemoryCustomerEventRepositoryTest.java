package carelog.carelog.customerevent.infra;

import carelog.carelog.common.idempotency.IdempotencyKeyReusedException;
import carelog.carelog.common.idempotency.IdempotencyScope;
import carelog.carelog.customerevent.domain.CustomerEvent;
import carelog.carelog.customerevent.domain.CustomerEventRepository;
import carelog.carelog.user.domain.User;
import carelog.carelog.user.domain.UserRole;
import org.springframework.beans.BeanUtils;
import org.springframework.util.ReflectionUtils;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** 계약이 JPA에 묶이지 않았는지 메모리 구현으로 확인한다(Docker 불필요). 제품 코드에서는 쓰지 않는다. */
class InMemoryCustomerEventRepositoryTest extends CustomerEventRepositoryContractTest {

    private final InMemoryRepository repository = new InMemoryRepository();

    @Override
    protected CustomerEventRepository repository() {
        return repository;
    }

    @Override
    protected User newCustomer(UUID organizationId) {
        User customer = User.builder().name("고객").role(UserRole.CUSTOMER).build();
        customer.assignOrganization(organizationId);
        return customer;
    }

    @Override
    protected void deleteCustomer(User customer) {
        repository.deletedCustomers.add(customer.getPublicId());
    }

    // 메모리 구현은 호출 하나가 곧 확정 단위다.
    @Override
    protected <T> T committed(Supplier<T> work) {
        return work.get();
    }

    private static final class InMemoryRepository implements CustomerEventRepository {

        /** 등록 순서를 유지한다. 값은 항상 복사본이라 밖에서 바꿔도 저장된 내용은 그대로다. */
        private final Map<UUID, CustomerEvent> events = new LinkedHashMap<>();
        private final Set<UUID> deletedCustomers = new HashSet<>();
        private final Map<IdempotencyScope, Created> created = new HashMap<>();

        private record Created(String requestFingerprint, UUID eventId) {
        }

        @Override
        public synchronized Optional<CustomerEvent> create(
                IdempotencyScope scope, String requestFingerprint, Supplier<CustomerEvent> newEvent) {
            Created existing = created.get(scope);
            if (existing != null) {
                if (!existing.requestFingerprint().equals(requestFingerprint)) {
                    throw new IdempotencyKeyReusedException();
                }
                return findByOrganizationIdAndPublicId(scope.organizationId(), existing.eventId());
            }
            CustomerEvent event = newEvent.get();
            if (event.getDescriptor() != null && event.getDescriptor().length() > 200) {
                throw new IllegalArgumentException("제목 한도 초과");
            }
            events.put(event.getPublicId(), copy(event));
            created.put(scope, new Created(requestFingerprint, event.getPublicId()));
            return Optional.of(event);
        }

        @Override
        public synchronized Optional<CustomerEvent> findByOrganizationIdAndPublicId(UUID organizationId, UUID publicId) {
            return Optional.ofNullable(events.get(publicId))
                    .filter(event -> event.getOrganizationId().equals(organizationId))
                    .map(InMemoryRepository::copy);
        }

        @Override
        public synchronized Optional<CustomerEvent> update(
                UUID organizationId, UUID publicId, Consumer<CustomerEvent> change) {
            Optional<CustomerEvent> found = findByOrganizationIdAndPublicId(organizationId, publicId);
            found.ifPresent(event -> {
                change.accept(event);
                events.put(publicId, copy(event));
            });
            return found;
        }

        @Override
        public List<CustomerEvent> findSchedule(UUID organizationId, OffsetDateTime from, OffsetDateTime to, int limit) {
            return schedule(organizationId, from, to, limit, event -> true);
        }

        @Override
        public List<CustomerEvent> findCustomerSchedule(
                UUID organizationId, UUID customerPublicId, OffsetDateTime from, OffsetDateTime to, int limit) {
            return schedule(organizationId, from, to, limit, ofCustomer(customerPublicId));
        }

        @Override
        public synchronized List<CustomerEvent> findCustomerHistory(UUID organizationId, UUID customerPublicId, int limit) {
            List<CustomerEvent> found = new ArrayList<>();
            events.values().stream()
                    .filter(event -> event.getOrganizationId().equals(organizationId))
                    .filter(ofCustomer(customerPublicId))
                    .forEach(event -> found.add(0, copy(event)));
            return found.stream().limit(limit).toList();
        }

        private synchronized List<CustomerEvent> schedule(
                UUID organizationId, OffsetDateTime from, OffsetDateTime to, int limit, Predicate<CustomerEvent> extra) {
            return events.values().stream()
                    .filter(event -> event.getOrganizationId().equals(organizationId))
                    .filter(extra)
                    .filter(event -> !baseTime(event).isBefore(from.toInstant()) && baseTime(event).isBefore(to.toInstant()))
                    .sorted(Comparator.comparing(InMemoryRepository::baseTime)
                            .thenComparing(event -> event.getPublicId().toString()))
                    .limit(limit)
                    .map(InMemoryRepository::copy)
                    .toList();
        }

        private Predicate<CustomerEvent> ofCustomer(UUID customerPublicId) {
            return event -> event.getCustomer().getPublicId().equals(customerPublicId)
                    && !deletedCustomers.contains(customerPublicId);
        }

        private static Instant baseTime(CustomerEvent event) {
            return (event.getOccurredAt() != null ? event.getOccurredAt() : event.getScheduledAt()).toInstant();
        }

        private static CustomerEvent copy(CustomerEvent source) {
            CustomerEvent target = BeanUtils.instantiateClass(CustomerEvent.class);
            ReflectionUtils.shallowCopyFieldState(source, target);
            return target;
        }
    }
}
