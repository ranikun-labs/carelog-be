package carelog.carelog.customerevent.infra;

import carelog.carelog.common.crypto.FieldEncryptionException;
import carelog.carelog.common.crypto.InMemoryOrganizationKeys;
import carelog.carelog.common.crypto.OrganizationKeyException;
import carelog.carelog.common.config.audit.AuditorAwareImpl;
import carelog.carelog.common.idempotency.IdempotencyFingerprint;
import carelog.carelog.common.idempotency.IdempotencyKeyReusedException;
import carelog.carelog.common.idempotency.IdempotencyOperation;
import carelog.carelog.common.idempotency.IdempotencyScope;
import carelog.carelog.customerevent.domain.CustomerEvent;
import carelog.carelog.customerevent.domain.CustomerEventRepository;
import carelog.carelog.user.domain.User;
import carelog.carelog.user.domain.UserRepository;
import carelog.carelog.user.domain.UserRole;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** DynamoDB 어댑터에 고객 이벤트 저장소 계약 테스트를 적용한다. DynamoDB Local(Docker)이 필요하다. */
class DynamoCustomerEventRepositoryAdapterLocalIntegrationTest extends CustomerEventRepositoryContractTest {

    private static LocalCustomerEventTable table;
    private static final InMemoryOrganizationKeys KEYS = new InMemoryOrganizationKeys();

    // 고객은 아직 PostgreSQL에 있으므로 고객 조회만 대역으로 둔다.
    private final UserRepository userRepository = mock(UserRepository.class);

    @BeforeAll
    static void start() {
        table = new LocalCustomerEventTable();
    }

    @AfterAll
    static void stop() {
        table.close();
    }

    @Override
    protected CustomerEventRepository repository() {
        return new DynamoCustomerEventRepositoryAdapter(
                table.client, table.name, Clock.systemUTC(), new AuditorAwareImpl(), userRepository, KEYS.open());
    }

    @Override
    protected User newCustomer(UUID organizationId) {
        KEYS.rotate(organizationId);
        User customer = User.builder().name("고객").role(UserRole.CUSTOMER).build();
        customer.assignOrganization(organizationId);
        when(userRepository.findByOrganizationIdAndRoleAndPublicId(
                organizationId, UserRole.CUSTOMER, customer.getPublicId())).thenReturn(Optional.of(customer));
        return customer;
    }

    @Override
    protected void deleteCustomer(User customer) {
        when(userRepository.findByOrganizationIdAndRoleAndPublicId(
                customer.getOrganizationId(), UserRole.CUSTOMER, customer.getPublicId())).thenReturn(Optional.empty());
    }

    // DynamoDB 어댑터는 호출 하나가 곧 확정 단위다.
    @Override
    protected <T> T committed(Supplier<T> work) {
        return work.get();
    }

    @Test
    void 메모_제목_고객_이름은_저장된_어떤_값에도_원문으로_남지_않는다() {
        UUID org = UUID.randomUUID();
        KEYS.rotate(org);
        User customer = User.builder().name("비밀이름").role(UserRole.CUSTOMER).build();
        customer.assignOrganization(org);
        CustomerEvent event = CustomerEvent.createPlanned(
                customer, OffsetDateTime.parse("2026-08-20T10:00:00+09:00"), "비밀제목", "비밀메모");
        event.assignOrganization(org);
        repository().create(
                IdempotencyScope.of(org, UUID.randomUUID(), IdempotencyOperation.CUSTOMER_EVENT_CREATE, "k"),
                IdempotencyFingerprint.calculate("test"), () -> event);

        List<Map<String, AttributeValue>> items = table.client.scanPaginator(scan -> scan.tableName(table.name))
                .items().stream()
                .filter(item -> item.get("pk").s().startsWith(CustomerEventDynamoMapper.partitionKey(org)))
                .toList();

        assertThat(items).hasSize(2).allSatisfy(item -> {
            assertThat(item.toString()).doesNotContain("비밀", IdempotencyFingerprint.calculate("test"));
        });
        assertThat(items).filteredOn(item -> item.containsKey("note")).singleElement().satisfies(item -> {
            assertThat(item.get("note").s()).startsWith("ce1:");
            assertThat(item.get("descriptor").s()).startsWith("ce1:");
        });
    }

    @Test
    void 조직_키가_없으면_저장하지_않는다() {
        UUID org = UUID.randomUUID();
        CustomerEvent event = CustomerEvent.createPlanned(
                newCustomer(org), OffsetDateTime.parse("2026-08-20T10:00:00+09:00"), null, null);
        event.assignOrganization(org);
        CustomerEventRepository keyless = new DynamoCustomerEventRepositoryAdapter(
                table.client, table.name, Clock.systemUTC(), new AuditorAwareImpl(), userRepository,
                new InMemoryOrganizationKeys().open());

        assertThatThrownBy(() -> keyless.create(
                IdempotencyScope.of(org, UUID.randomUUID(), IdempotencyOperation.CUSTOMER_EVENT_CREATE, "k"),
                IdempotencyFingerprint.calculate("test"), () -> event))
                .isInstanceOf(OrganizationKeyException.class);

        assertThat(repository().findByOrganizationIdAndPublicId(org, event.getPublicId())).isEmpty();
    }

    @Test
    void 다른_고객이나_다른_일정으로_옮긴_암호문은_읽지_않는다() {
        UUID org = UUID.randomUUID();
        CustomerEvent event = save(org, "k1");
        CustomerEvent other = save(org, "k2");
        Map<String, AttributeValue> stored = item(event);

        put(stored, "customerId", other.getCustomer().getPublicId().toString());
        assertUnreadable(event);
        put(stored, "note", item(other).get("note").s());
        assertUnreadable(event);
        put(stored, "note", stored.get("descriptor").s());
        assertUnreadable(event);

        table.client.putItem(request -> request.tableName(table.name).item(stored));
        assertThat(read(event).getNote()).isEqualTo("메모k1");
    }

    @Test
    void 원문이_들어_있는_항목은_읽지도_고치지도_않는다() {
        CustomerEvent event = save(UUID.randomUUID(), "k");
        put(item(event), "note", "원문");
        Map<String, AttributeValue> before = item(event);

        assertUnreadable(event);
        assertThatThrownBy(() -> repository().update(
                event.getOrganizationId(), event.getPublicId(), found -> found.updateNote("새 메모")))
                .isInstanceOf(FieldEncryptionException.class);
        assertThat(item(event)).isEqualTo(before);
    }

    @Test
    void 항목의_내용이_키와_다르거나_다른_고객의_일정이_섞이면_실패한다() {
        UUID org = UUID.randomUUID();
        CustomerEvent event = save(org, "k");
        Map<String, AttributeValue> stored = item(event);
        put(stored, "publicId", UUID.randomUUID().toString());
        assertThatThrownBy(() -> read(event)).hasMessageContaining("키와 다르다");

        // 제목과 메모가 비어 풀어 볼 암호문이 없어도, 고객을 지정한 목록은 고객을 확인한다
        Map<String, AttributeValue> empty = new HashMap<>(stored);
        empty.keySet().removeAll(List.of("note", "descriptor"));
        put(empty, "customerId", UUID.randomUUID().toString());
        assertThatThrownBy(() -> repository().findCustomerHistory(org, event.getCustomer().getPublicId(), 10))
                .hasMessageContaining("요청한 고객의 일정이 아니다");
    }

    @Test
    void 바뀐_내용이_없으면_저장된_항목이_그대로다() {
        CustomerEvent event = save(UUID.randomUUID(), "k");
        Map<String, AttributeValue> before = item(event);

        repository().update(event.getOrganizationId(), event.getPublicId(), found -> found.updateNote("메모k"));

        assertThat(item(event)).isEqualTo(before);
    }

    @Test
    void 키를_교체해도_이전_일정을_읽고_같은_요청을_재생하며_고치면_새_키로_저장한다() {
        UUID org = UUID.randomUUID();
        IdempotencyScope scope = scope(org, "k");
        CustomerEvent event = save(scope, "k");
        String newKeyId = KEYS.rotate(org).value();

        assertThat(read(event).getNote()).isEqualTo("메모k");
        assertThat(repository().create(scope, IdempotencyFingerprint.calculate("k"), () -> {
            throw new AssertionError("재생이면 새로 만들지 않는다");
        })).get().extracting(CustomerEvent::getPublicId).isEqualTo(event.getPublicId());
        assertThatThrownBy(() -> repository().create(scope, IdempotencyFingerprint.calculate("다름"), () -> event))
                .isInstanceOf(IdempotencyKeyReusedException.class);

        repository().update(org, event.getPublicId(), found -> found.updateNote("새 메모"));
        assertThat(item(event).get("note").s()).startsWith("ce1:" + newKeyId + ":");
        assertThat(item(event).get("descriptor").s()).startsWith("ce1:" + newKeyId + ":");
        assertThat(read(event).getNote()).isEqualTo("새 메모");
    }

    private static IdempotencyScope scope(UUID org, String key) {
        return IdempotencyScope.of(org, UUID.randomUUID(), IdempotencyOperation.CUSTOMER_EVENT_CREATE, key);
    }

    private CustomerEvent save(UUID org, String suffix) {
        return save(scope(org, suffix), suffix);
    }

    private CustomerEvent save(IdempotencyScope scope, String suffix) {
        CustomerEvent event = CustomerEvent.createPlanned(newCustomer(scope.organizationId()),
                OffsetDateTime.parse("2026-08-20T10:00:00+09:00"), "제목" + suffix, "메모" + suffix);
        event.assignOrganization(scope.organizationId());
        return repository().create(scope, IdempotencyFingerprint.calculate(suffix), () -> event).orElseThrow();
    }

    private CustomerEvent read(CustomerEvent event) {
        return repository().findByOrganizationIdAndPublicId(
                event.getOrganizationId(), event.getPublicId()).orElseThrow();
    }

    private void assertUnreadable(CustomerEvent event) {
        assertThatThrownBy(() -> read(event)).isInstanceOf(FieldEncryptionException.class);
    }

    private static Map<String, AttributeValue> item(CustomerEvent event) {
        return table.client.getItem(request -> request.tableName(table.name).consistentRead(true)
                .key(CustomerEventDynamoMapper.eventKey(event.getOrganizationId(), event.getPublicId()))).item();
    }

    private static void put(Map<String, AttributeValue> item, String name, String value) {
        Map<String, AttributeValue> changed = new HashMap<>(item);
        changed.put(name, AttributeValue.fromS(value));
        table.client.putItem(request -> request.tableName(table.name).item(changed));
    }
}
