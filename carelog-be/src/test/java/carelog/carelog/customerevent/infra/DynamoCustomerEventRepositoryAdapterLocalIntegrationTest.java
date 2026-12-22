package carelog.carelog.customerevent.infra;

import carelog.carelog.common.config.audit.AuditorAwareImpl;
import carelog.carelog.common.idempotency.IdempotencyFingerprint;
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
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** DynamoDB 어댑터에 고객 이벤트 저장소 계약 테스트를 적용한다. DynamoDB Local(Docker)이 필요하다. */
class DynamoCustomerEventRepositoryAdapterLocalIntegrationTest extends CustomerEventRepositoryContractTest {

    private static LocalCustomerEventTable table;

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
                table.client, table.name, Clock.systemUTC(), new AuditorAwareImpl(), userRepository);
    }

    @Override
    protected User newCustomer(UUID organizationId) {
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
    void 메모_제목_고객_이름은_키와_멱등_기록에_들어가지_않는다() {
        UUID org = UUID.randomUUID();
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
            assertThat(item.toString()).doesNotContain("비밀이름");
            assertThat(item).allSatisfy((name, value) -> {
                if (!name.equals("note") && !name.equals("descriptor")) {
                    assertThat(value.toString()).doesNotContain("비밀");
                }
            });
        });
        assertThat(items).filteredOn(item -> item.containsKey("note")).hasSize(1);
    }
}
