package carelog.carelog.relation.infra;

import carelog.carelog.common.config.TenantContext;
import carelog.carelog.common.config.audit.AuditorAwareImpl;
import carelog.carelog.common.web.exception.CustomException;
import carelog.carelog.common.web.exception.ExceptionStatus;
import carelog.carelog.customer.domain.CustomerRepository;
import carelog.carelog.relation.domain.Relation;
import carelog.carelog.relation.domain.RelationRepository;
import carelog.carelog.relation.domain.RelationStatus;
import carelog.carelog.user.domain.User;
import carelog.carelog.user.domain.UserRole;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;

import java.net.URI;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * DynamoDB 어댑터에 관계 저장소 계약 테스트를 적용한다. DynamoDB Local(Docker)이 필요하다.
 * 고객 저장소는 대역이고 고객 항목은 키만 직접 넣는다. 실제 고객 저장소와의 연결은
 * {@link RelationDynamoStoreApiIntegrationTest}가 확인한다.
 */
class DynamoRelationRepositoryAdapterLocalIntegrationTest extends RelationRepositoryContractTest {

    private static final String TABLE = "carelog-relation-it";
    private static final GenericContainer<?> DYNAMODB =
            new GenericContainer<>(DockerImageName.parse("amazon/dynamodb-local:2.5.2")).withExposedPorts(8000);

    private static DynamoDbClient client;

    private final Map<UUID, User> customers = new ConcurrentHashMap<>();
    private final RelationRepository repository = new DynamoRelationRepositoryAdapter(
            client, TABLE, Clock.systemUTC(), new AuditorAwareImpl(), customerRepository());

    @BeforeAll
    static void start() {
        DYNAMODB.start();
        client = DynamoDbClient.builder()
                .endpointOverride(URI.create("http://" + DYNAMODB.getHost() + ":" + DYNAMODB.getMappedPort(8000)))
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local")))
                .build();
        client.createTable(table -> table.tableName(TABLE)
                .billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(
                        AttributeDefinition.builder().attributeName("pk").attributeType(ScalarAttributeType.S).build(),
                        AttributeDefinition.builder().attributeName("sk").attributeType(ScalarAttributeType.S).build())
                .keySchema(
                        KeySchemaElement.builder().attributeName("pk").keyType(KeyType.HASH).build(),
                        KeySchemaElement.builder().attributeName("sk").keyType(KeyType.RANGE).build()));
    }

    @AfterAll
    static void stop() {
        if (client != null) {
            client.close();
        }
        DYNAMODB.stop();
    }

    private CustomerRepository customerRepository() {
        CustomerRepository port = mock(CustomerRepository.class);
        when(port.findByOrganizationIdAndPublicId(any(), any())).thenAnswer(call ->
                Optional.ofNullable(customers.get(call.<UUID>getArgument(1)))
                        .filter(customer -> customer.getOrganizationId().equals(call.getArgument(0))));
        when(port.findAllByOrganizationIdAndPublicIds(any(), any())).thenAnswer(call -> customers.values().stream()
                .filter(customer -> customer.getOrganizationId().equals(call.getArgument(0)))
                .filter(customer -> call.<Set<UUID>>getArgument(1).contains(customer.getPublicId())).toList());
        return port;
    }

    @Override
    protected RelationRepository repository() {
        return repository;
    }

    @Override
    protected User newManager(UUID organizationId) {
        UUID accountId = UUID.randomUUID();
        return User.externalManager(
                accountId, accountId.toString(), accountId + "@example.test", "담당자", organizationId);
    }

    @Override
    protected User newCustomer(UUID organizationId) {
        User customer = User.builder().name("고객").role(UserRole.CUSTOMER).build();
        customer.assignOrganization(organizationId);
        customers.put(customer.getPublicId(), customer);
        client.putItem(put -> put.tableName(TABLE).item(customerKey(customer)));
        return customer;
    }

    @Override
    protected void deleteCustomer(User customer) {
        customers.remove(customer.getPublicId());
        client.updateItem(update -> update.tableName(TABLE).key(customerKey(customer))
                .updateExpression("SET deletedAt = :now")
                .expressionAttributeValues(Map.of(":now", AttributeValue.fromS("2026-08-20T00:00:00Z"))));
    }

    @Override
    protected <T> T inOrganization(UUID organizationId, Supplier<T> work) {
        TenantContext.set(organizationId);
        try {
            return work.get();
        } finally {
            TenantContext.clear();
        }
    }

    private Relation create(UUID org, User manager, User customer) {
        Relation relation = Relation.create(manager, customer);
        relation.assignOrganization(org);
        return repository.createIfAbsent(relation).orElseThrow();
    }

    private Relation find(UUID org, UUID id) {
        return inOrganization(org, () -> repository.findByPublicId(id)).orElseThrow();
    }

    @Test
    void 없는_고객이나_다른_조직의_고객과는_관계를_만들_수_없고_아무것도_남지_않는다() {
        UUID org = UUID.randomUUID();
        User manager = newManager(org);
        User foreign = newCustomer(UUID.randomUUID());
        User missing = User.customerReference(UUID.randomUUID(), org);

        for (User customer : List.of(foreign, missing)) {
            assertStatus(() -> create(org, manager, customer), ExceptionStatus.USER_NOT_FOUND);
        }
        assertThat(client.query(query -> query.tableName(TABLE).keyConditionExpression("pk = :pk")
                .expressionAttributeValues(Map.of(":pk", AttributeValue.fromS("ORG#" + org)))).items()).isEmpty();
    }

    @Test
    void 읽은_관계에는_고객_이름이_있고_담당자는_공개_ID만_있다() {
        UUID org = UUID.randomUUID();
        User manager = newManager(org);
        create(org, manager, newCustomer(org));
        create(org, manager, newCustomer(org));

        assertThat(repository.findAllByOrganizationIdAndManager(org, manager)).hasSize(2).allSatisfy(relation -> {
            assertThat(relation.getCustomer().getName()).isEqualTo("고객");
            assertThat(relation.getManager().getPublicId()).isEqualTo(manager.getPublicId());
            assertThat(relation.getManager().getRole()).isEqualTo(UserRole.MANAGER);
            assertThat(relation.getManager().getName()).isNull();
        });
    }

    @Test
    void 조직_없이_조회하면_다른_조직까지_보지_않고_실패한다() {
        UUID org = UUID.randomUUID();
        User manager = newManager(org);
        User customer = newCustomer(org);
        Relation saved = create(org, manager, customer);

        assertThatThrownBy(() -> repository.findByPublicId(saved.getPublicId()))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> repository.findByManagerAndCustomer(manager, customer))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void 삭제되고_다시_만든_관계는_이전_관계로_바꾸거나_지울_수_없다() {
        UUID org = UUID.randomUUID();
        User manager = newManager(org);
        User customer = newCustomer(org);
        Relation old = create(org, manager, customer);
        Relation stale = find(org, old.getPublicId());
        repository.delete(old);
        Relation renewed = create(org, manager, customer);

        stale.updateStatus(RelationStatus.TERMINATED);
        assertStatus(() -> repository.update(stale), ExceptionStatus.RELATION_NOT_FOUND);
        repository.delete(stale);

        assertThat(find(org, renewed.getPublicId()).getStatus()).isEqualTo(RelationStatus.ACTIVE);
        assertThat(inOrganization(org, () -> repository.findByPublicId(old.getPublicId()))).isEmpty();
    }

    @Test
    void 삭제하면_마지막_상태와_삭제_시각이_남는다() {
        UUID org = UUID.randomUUID();
        Relation relation = create(org, newManager(org), newCustomer(org));
        Relation beforeChange = find(org, relation.getPublicId());
        relation.updateStatus(RelationStatus.TERMINATED);
        repository.update(relation);

        repository.delete(beforeChange);

        Map<String, AttributeValue> left = client.getItem(get -> get.tableName(TABLE).key(Map.of(
                "pk", AttributeValue.fromS("ORG#" + org),
                "sk", AttributeValue.fromS("RELATION#" + relation.getPublicId())))).item();
        assertThat(left).containsKeys("deletedAt", "managerId", "customerId");
        assertThat(left.get("status").s()).isEqualTo("TERMINATED");
    }

    @Test
    void 바뀐_내용이_없으면_수정_시각이_그대로다() {
        UUID org = UUID.randomUUID();
        Relation saved = create(org, newManager(org), newCustomer(org));

        repository.update(find(org, saved.getPublicId()));

        assertThat(find(org, saved.getPublicId()).getUpdatedAt()).isEqualTo(saved.getUpdatedAt());
    }

    @Test
    void 상태_변경과_삭제가_동시에_와도_삭제된_관계가_되살아나지_않는다() throws Exception {
        UUID org = UUID.randomUUID();
        User manager = newManager(org);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            for (int round = 0; round < 10; round++) {
                Relation saved = create(org, manager, newCustomer(org));
                CountDownLatch go = new CountDownLatch(1);
                List<Future<?>> results = new ArrayList<>();
                for (int i = 0; i < 3; i++) {
                    Relation read = find(org, saved.getPublicId());
                    read.updateStatus(i % 2 == 0 ? RelationStatus.TERMINATED : RelationStatus.ACTIVE);
                    results.add(pool.submit(() -> {
                        go.await();
                        try {
                            repository.update(read);
                        } catch (CustomException e) {
                            assertThat(e.getExceptionStatus()).isEqualTo(ExceptionStatus.RELATION_NOT_FOUND);
                        }
                        return null;
                    }));
                }
                results.add(pool.submit(() -> {
                    go.await();
                    repository.delete(saved);
                    return null;
                }));
                go.countDown();
                for (Future<?> result : results) {
                    result.get(30, TimeUnit.SECONDS);
                }
                assertThat(inOrganization(org, () -> repository.findByPublicId(saved.getPublicId()))).isEmpty();
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(repository.findAllByOrganizationIdAndManager(org, manager)).isEmpty();
    }

    private static void assertStatus(org.assertj.core.api.ThrowableAssert.ThrowingCallable work, ExceptionStatus status) {
        assertThatThrownBy(work).isInstanceOf(CustomException.class)
                .hasFieldOrPropertyWithValue("exceptionStatus", status);
    }

    private static Map<String, AttributeValue> customerKey(User customer) {
        return Map.of(
                "pk", AttributeValue.fromS("ORG#" + customer.getOrganizationId()),
                "sk", AttributeValue.fromS("CUSTOMER#" + customer.getPublicId()));
    }
}
