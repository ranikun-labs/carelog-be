package carelog.carelog.customer.infra;

import carelog.carelog.common.config.audit.AuditorAwareImpl;
import carelog.carelog.common.crypto.FieldEncryptionException;
import carelog.carelog.common.crypto.InMemoryOrganizationKeys;
import carelog.carelog.common.crypto.KeyId;
import carelog.carelog.common.crypto.OrganizationKeyException;
import carelog.carelog.common.idempotency.IdempotencyFingerprint;
import carelog.carelog.common.idempotency.IdempotencyOperation;
import carelog.carelog.common.web.exception.CustomException;
import carelog.carelog.common.web.exception.ExceptionStatus;
import carelog.carelog.customer.domain.CustomerRepository;
import carelog.carelog.user.domain.User;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.dao.TransientDataAccessResourceException;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BatchGetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.BatchGetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.CreateTableRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.KeysAndAttributes;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest;

import java.net.URI;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** DynamoDB 어댑터에 고객 저장소 계약 테스트를 적용한다. DynamoDB Local(Docker)이 필요하다. */
class DynamoCustomerRepositoryAdapterLocalIntegrationTest extends CustomerRepositoryContractTest {

    private static final String TABLE = "carelog-customer-it";
    private static final GenericContainer<?> DYNAMODB =
            new GenericContainer<>(DockerImageName.parse("amazon/dynamodb-local:2.5.2")).withExposedPorts(8000);
    private static final InMemoryOrganizationKeys KEYS = new InMemoryOrganizationKeys();

    private static DynamoDbClient client;

    private final CustomerRepository repository = adapter(client);

    @BeforeAll
    static void start() {
        DYNAMODB.start();
        client = DynamoDbClient.builder()
                .endpointOverride(URI.create("http://" + DYNAMODB.getHost() + ":" + DYNAMODB.getMappedPort(8000)))
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local")))
                .build();
        client.createTable(CreateTableRequest.builder()
                .tableName(TABLE)
                .billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(
                        AttributeDefinition.builder().attributeName("pk").attributeType(ScalarAttributeType.S).build(),
                        AttributeDefinition.builder().attributeName("sk").attributeType(ScalarAttributeType.S).build())
                .keySchema(
                        KeySchemaElement.builder().attributeName("pk").keyType(KeyType.HASH).build(),
                        KeySchemaElement.builder().attributeName("sk").keyType(KeyType.RANGE).build())
                .build());
    }

    @AfterAll
    static void stop() {
        if (client != null) {
            client.close();
        }
        DYNAMODB.stop();
    }

    private static CustomerRepository adapter(DynamoDbClient dynamoDb) {
        return new DynamoCustomerRepositoryAdapter(
                dynamoDb, TABLE, Clock.systemUTC(), new AuditorAwareImpl(), KEYS.open());
    }

    @Override
    protected CustomerRepository repository() {
        return repository;
    }

    @Override
    protected UUID newOrganization() {
        UUID organizationId = UUID.randomUUID();
        KEYS.rotate(organizationId);
        return organizationId;
    }

    @Test
    void 이름과_메모와_요청_지문은_원문이나_키_없는_해시로_저장되지_않는다() {
        UUID id = create(org, "key-1", "비밀이름", "비밀메모").orElseThrow().getPublicId();

        Map<String, AttributeValue> customer = stored(org, id);
        Map<String, AttributeValue> record = storedRecord(org);

        assertThat(customer.toString() + record).doesNotContain("비밀이름", "비밀메모",
                IdempotencyFingerprint.calculate(IdempotencyOperation.CUSTOMER_CREATE, "비밀이름"));
        assertThat(customer.get("name").s()).startsWith("ce1:");
        assertThat(customer.get("memo").s()).startsWith("ce1:");
        assertThat(record.get("requestFingerprint").s()).matches("v2:hs256:[A-Za-z0-9_-]{22}:[0-9a-f]{64}");
    }

    @Test
    void 조직_키가_없으면_저장을_거부하고_아무것도_남기지_않는다() {
        UUID noKey = UUID.randomUUID();

        assertThatThrownBy(() -> create(noKey, "key-1", "고객", null)).isInstanceOf(OrganizationKeyException.class);

        assertThat(repository.findAllByOrganizationId(noKey)).isEmpty();
        assertThat(storedRecord(noKey)).isEmpty();
    }

    @Test
    void 키를_교체해도_이전_값을_읽고_같은_요청을_알아보며_바뀐_필드만_새_키를_쓴다() {
        UUID id = create(org, "key-1", "고객", "메모").orElseThrow().getPublicId();
        String oldName = stored(org, id).get("name").s();
        KeyId rotated = KEYS.rotate(org);
        CustomerRepository afterRotation = adapter(client);

        assertThat(afterRotation.create(scope(org, "key-1"),
                IdempotencyFingerprint.calculate(IdempotencyOperation.CUSTOMER_CREATE, "고객"),
                () -> customer(org, "고객", "메모")).orElseThrow().getPublicId()).isEqualTo(id);
        afterRotation.update(org, id, customer -> customer.updateCustomerMemo("새 메모"));

        assertThat(stored(org, id).get("name").s()).isEqualTo(oldName);
        assertThat(stored(org, id).get("memo").s()).startsWith("ce1:" + rotated.value());
        User found = afterRotation.findByOrganizationIdAndPublicId(org, id).orElseThrow();
        assertThat(found.getName()).isEqualTo("고객");
        assertThat(found.getCustomerMemo()).isEqualTo("새 메모");
    }

    @Test
    void 다른_고객의_암호문을_옮겨_넣으면_조회와_목록과_변경이_모두_실패한다() {
        UUID victim = save(org, "원래 이름", null);
        UUID other = save(org, "다른 이름", null);
        Map<String, AttributeValue> forged = new HashMap<>(stored(org, victim));
        forged.put("name", stored(org, other).get("name"));
        client.putItem(put -> put.tableName(TABLE).item(forged));

        assertThatThrownBy(() -> repository.findByOrganizationIdAndPublicId(org, victim))
                .isInstanceOf(FieldEncryptionException.class);
        assertThatThrownBy(() -> repository.findAllByOrganizationId(org))
                .isInstanceOf(FieldEncryptionException.class);
        assertThatThrownBy(() -> repository.update(org, victim, customer -> customer.updateName("덮어쓰기")))
                .isInstanceOf(FieldEncryptionException.class);
        assertThat(stored(org, victim)).isEqualTo(forged);
    }

    @Test
    void 저장_한도를_넘으면_명확한_오류로_거부하고_키와_이전_내용을_지킨다() {
        String oversized = "a".repeat(400 * 1024);
        assertTooLarge(() -> create(org, "key-1", "고객", oversized));
        assertThat(repository.findAllByOrganizationId(org)).isEmpty();

        UUID id = create(org, "key-1", "고객", "메모").orElseThrow().getPublicId();
        assertTooLarge(() -> repository.update(org, id, customer -> customer.updateCustomerMemo(oversized)));
        assertThat(repository.findByOrganizationIdAndPublicId(org, id).orElseThrow().getCustomerMemo())
                .isEqualTo("메모");
    }

    @Test
    void 한도_바로_아래의_고객은_실제_엔진도_받아_준다() {
        // 암호문은 base64url이라 원문의 4/3배가 된다.
        UUID id = save(org, "고객", "a".repeat(306_700));

        assertThat(CustomerDynamoMapper.sizeOf(stored(org, id)))
                .isBetween(DynamoCustomerRepositoryAdapter.MAX_ITEM_BYTES - 1024,
                        DynamoCustomerRepositoryAdapter.MAX_ITEM_BYTES);
    }

    @Test
    void 목록과_이름_검색은_한_번에_읽을_수_있는_1MB를_넘어도_모두_찾는다() {
        for (int i = 0; i < 6; i++) {
            save(org, "고객 " + i, "a".repeat(200 * 1024));
        }

        assertThat(repository.findAllByOrganizationId(org)).hasSize(6);
        assertThat(repository.findAllByOrganizationIdAndNameContaining(org, "고객")).hasSize(6);
    }

    @Test
    void 묶음_한도인_100건을_넘게_골라도_나누어_모두_읽는다() {
        Set<UUID> ids = new HashSet<>();
        for (int i = 0; i < 101; i++) {
            ids.add(save(org, "고객 " + i, null));
        }
        DynamoDbClient recording = mock(DynamoDbClient.class, delegatesTo(client));

        assertThat(adapter(recording).findAllByOrganizationIdAndPublicIds(org, ids))
                .extracting(User::getPublicId).containsExactlyInAnyOrderElementsOf(ids);
        verify(recording, times(2)).batchGetItem(any(BatchGetItemRequest.class));
    }

    @Test
    void 처리되지_않은_키는_그_키만_다시_읽는다() {
        UUID first = save(org, "가", null);
        UUID second = save(org, "나", null);
        List<Integer> requested = new ArrayList<>();
        DynamoDbClient partial = mock(DynamoDbClient.class);
        when(partial.batchGetItem(any(BatchGetItemRequest.class))).thenAnswer(call -> {
            List<Map<String, AttributeValue>> keys =
                    call.<BatchGetItemRequest>getArgument(0).requestItems().get(TABLE).keys();
            requested.add(keys.size());
            // 한 번에 하나만 처리하고 나머지는 돌려준다.
            BatchGetItemResponse.Builder response = client.batchGetItem(get -> get.requestItems(Map.of(
                    TABLE, KeysAndAttributes.builder().keys(keys.subList(0, 1)).build()))).toBuilder();
            return keys.size() == 1 ? response.build() : response.unprocessedKeys(Map.of(
                    TABLE, KeysAndAttributes.builder().keys(keys.subList(1, keys.size())).build())).build();
        });

        assertThat(adapter(partial).findAllByOrganizationIdAndPublicIds(org, Set.of(first, second)))
                .extracting(User::getPublicId).containsExactlyInAnyOrder(first, second);
        assertThat(requested).containsExactly(2, 1);
    }

    @Test
    void 계속_처리되지_않으면_일부만_돌려주지_않고_실패한다() {
        DynamoDbClient stuck = mock(DynamoDbClient.class);
        when(stuck.batchGetItem(any(BatchGetItemRequest.class))).thenAnswer(call -> BatchGetItemResponse.builder()
                .unprocessedKeys(call.<BatchGetItemRequest>getArgument(0).requestItems()).build());

        assertThatThrownBy(() -> adapter(stuck).findAllByOrganizationIdAndPublicIds(org, Set.of(UUID.randomUUID())))
                .isInstanceOf(TransientDataAccessResourceException.class);
        verify(stuck, times(DynamoCustomerRepositoryAdapter.MAX_ATTEMPTS)).batchGetItem(any(BatchGetItemRequest.class));
    }

    @Test
    void 변경_도중_다른_변경이_끼어들면_최신_상태에_다시_적용한다() {
        UUID id = save(org, "이전", "이전 메모");
        AtomicInteger calls = new AtomicInteger();

        repository.update(org, id, customer -> {
            if (calls.incrementAndGet() == 1) {
                repository.update(org, id, inner -> inner.updateCustomerMemo("끼어든 메모"));
            }
            customer.updateName("이후");
        });

        User found = repository.findByOrganizationIdAndPublicId(org, id).orElseThrow();
        assertThat(calls).hasValue(2);
        assertThat(found.getName()).isEqualTo("이후");
        assertThat(found.getCustomerMemo()).isEqualTo("끼어든 메모");
    }

    @Test
    void 저장_결과를_알_수_없으면_다시_쓰지_않고_오류를_그대로_알린다() {
        DynamoDbClient broken = mock(DynamoDbClient.class);
        when(broken.getItem(any(GetItemRequest.class))).thenReturn(GetItemResponse.builder().build());
        when(broken.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenThrow(SdkClientException.create("응답 유실"));

        assertThatThrownBy(() -> adapter(broken).create(
                scope(org, "key-1"), "지문", () -> customer(org, "고객", null)))
                .isInstanceOf(SdkClientException.class);

        verify(broken, times(1)).transactWriteItems(argThat(
                (TransactWriteItemsRequest request) -> !request.clientRequestToken().isBlank()));
    }

    @Test
    void 이_저장소가_다루지_않는_값이_있으면_버리지_않고_거부한다() {
        User customer = customer(org, "고객", null);
        customer.updatePhoneEncrypted("값");

        assertThatThrownBy(() -> repository.create(scope(org, "key-1"), "지문", () -> customer))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(repository.findAllByOrganizationId(org)).isEmpty();
    }

    private static void assertTooLarge(ThrowingCallable work) {
        assertThatThrownBy(work).isInstanceOf(CustomException.class)
                .hasFieldOrPropertyWithValue("exceptionStatus", ExceptionStatus.CUSTOMER_TOO_LARGE);
    }

    private static Map<String, AttributeValue> stored(UUID org, UUID id) {
        return client.getItem(get -> get.tableName(TABLE).key(CustomerDynamoMapper.customerKey(org, id))).item();
    }

    private static Map<String, AttributeValue> storedRecord(UUID org) {
        return client.getItem(get -> get.tableName(TABLE)
                .key(CustomerDynamoMapper.idempotencyKey(scope(org, "key-1")))).item();
    }
}
