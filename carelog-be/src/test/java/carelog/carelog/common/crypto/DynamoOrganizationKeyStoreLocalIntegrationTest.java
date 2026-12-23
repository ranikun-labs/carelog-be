package carelog.carelog.common.crypto;

import carelog.carelog.common.crypto.OrganizationKeyException.Reason;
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
import software.amazon.awssdk.services.dynamodb.model.CreateTableRequest;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;

import java.net.URI;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * DynamoDB Local(실제 엔진)로 조직 키 보관을 시험한다. Docker가 없으면 건너뛰지 않고 실패한다.
 * 자격 증명은 더미 값이고 컨테이너에만 연결한다.
 */
class DynamoOrganizationKeyStoreLocalIntegrationTest {

    private static final GenericContainer<?> DYNAMODB =
            new GenericContainer<>(DockerImageName.parse("amazon/dynamodb-local:2.5.2")).withExposedPorts(8000);
    private static final String TABLE = "carelog-organization-key-it";

    private static DynamoDbClient client;
    private static DynamoOrganizationKeyStore store;

    private final UUID organizationId = UUID.randomUUID();
    private final LocalDataKeyWrapper wrapper = new LocalDataKeyWrapper(new String[]{"test"}, randomKey());

    @BeforeAll
    static void createTable() {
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
        store = new DynamoOrganizationKeyStore(client, TABLE, Clock.systemUTC());
    }

    @AfterAll
    static void stop() {
        if (client != null) {
            client.close();
        }
        DYNAMODB.stop();
    }

    @Test
    void 첫_키를_만들면_키_항목과_ACTIVE가_함께_생기고_다시_읽힌다() {
        WrappedDataKey created = createFirst();

        assertThat(store.getActive(organizationId)).isEqualTo(created);
        assertThat(store.get(organizationId, created.keyId())).isEqualTo(created);
        assertThat(sortKeys()).containsExactly("ACTIVE", "KEY#" + created.keyId().value());
    }

    @Test
    void 다시_만들어도_이미_있는_키를_쓰고_새_키를_만들지_않는다() {
        WrappedDataKey created = createFirst();

        assertThat(store.getOrCreateFirst(organizationId, () -> {
            throw new AssertionError("새 키를 만들면 안 된다");
        })).isEqualTo(created);
    }

    @Test
    void 동시에_만들어도_모두_같은_키를_받고_키는_하나만_남는다() throws Exception {
        int contenders = 16;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(contenders);
        List<WrappedDataKey> results = new ArrayList<>();
        try {
            List<Future<WrappedDataKey>> futures = new ArrayList<>();
            for (int i = 0; i < contenders; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return createFirst();
                }));
            }
            start.countDown();
            for (Future<WrappedDataKey> future : futures) {
                results.add(future.get(60, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(results).hasSize(contenders).containsOnly(store.getActive(organizationId));
        assertThat(sortKeys()).hasSize(2);
    }

    /** 확인과 쓰기 사이에 다른 요청이 끼어드는 순서를 고정해, 진 쪽이 이긴 키를 쓰는지 본다. */
    @Test
    void 확인한_뒤_다른_요청이_먼저_만들면_그_키를_쓴다() {
        List<WrappedDataKey> winner = new ArrayList<>();

        WrappedDataKey result = store.getOrCreateFirst(organizationId, () -> {
            winner.add(createFirst());
            return wrapper.create(organizationId);
        });

        assertThat(winner).containsExactly(result);
        assertThat(sortKeys()).hasSize(2);
    }

    @Test
    void 만든_적이_없으면_읽기는_실패하고_아무것도_쓰지_않는다() {
        assertReason(Reason.NEVER_CREATED, () -> store.getActive(organizationId));
        assertReason(Reason.KEY_NOT_FOUND, () -> store.get(organizationId, someKeyId()));
        assertThat(sortKeys()).isEmpty();
    }

    @Test
    void ACTIVE만_사라지면_새_키를_만들지_않고_멈춘다() {
        WrappedDataKey created = createFirst();
        delete("ACTIVE");

        assertReason(Reason.ACTIVE_MISSING, () -> store.getActive(organizationId));
        assertReason(Reason.ACTIVE_MISSING, this::createFirst);
        assertThat(sortKeys()).containsExactly("KEY#" + created.keyId().value());
        // 남은 키로 이전 값은 계속 읽을 수 있다
        assertThat(store.get(organizationId, created.keyId())).isEqualTo(created);
    }

    @Test
    void ACTIVE가_가리키는_키가_사라지면_새_키를_만들지_않고_멈춘다() {
        WrappedDataKey created = createFirst();
        delete("KEY#" + created.keyId().value());

        assertReason(Reason.KEY_NOT_FOUND, () -> store.getActive(organizationId));
        assertReason(Reason.KEY_NOT_FOUND, this::createFirst);
        assertThat(sortKeys()).containsExactly("ACTIVE");
    }

    @Test
    void 항목이_깨졌으면_없는_것으로_보지_않고_깨졌다고_알린다() {
        WrappedDataKey created = createFirst();
        String keySk = "KEY#" + created.keyId().value();

        put(keySk, Map.of());
        assertReason(Reason.CORRUPTED, () -> store.get(organizationId, created.keyId()));
        put(keySk, Map.of("wrappedKey", AttributeValue.fromN("1")));
        assertReason(Reason.CORRUPTED, () -> store.getActive(organizationId));

        put("ACTIVE", Map.of());
        assertReason(Reason.CORRUPTED, () -> store.getActive(organizationId));
        put("ACTIVE", Map.of("activeKeyId", AttributeValue.fromS("형식이 아님")));
        assertReason(Reason.CORRUPTED, () -> store.getActive(organizationId));
        assertReason(Reason.CORRUPTED, this::createFirst);
    }

    @Test
    void 다른_조직의_키는_보이지_않고_항목을_옮겨도_풀리지_않는다() {
        WrappedDataKey created = createFirst();
        UUID other = UUID.randomUUID();

        assertReason(Reason.KEY_NOT_FOUND, () -> store.get(other, created.keyId()));
        assertReason(Reason.NEVER_CREATED, () -> store.getActive(other));

        put(other, "KEY#" + created.keyId().value(), Map.of("wrappedKey", AttributeValue.fromS(created.wrapped())));
        assertThatThrownBy(() -> wrapper.unwrap(store.get(other, created.keyId())))
                .isInstanceOf(FieldEncryptionException.class);
    }

    @Test
    void 교체된_뒤에는_새_키를_쓰고_이전_키도_ID로_읽힌다() {
        WrappedDataKey first = createFirst();
        WrappedDataKey second = wrapper.create(organizationId);
        // 교체는 앱이 하지 않으므로 운영 역할이 쓴 결과를 직접 만든다
        put("KEY#" + second.keyId().value(), Map.of("wrappedKey", AttributeValue.fromS(second.wrapped())));
        put("ACTIVE", Map.of("activeKeyId", AttributeValue.fromS(second.keyId().value())));

        assertThat(store.getActive(organizationId)).isEqualTo(second);
        assertThat(store.get(organizationId, first.keyId())).isEqualTo(first);
        assertThat(createFirst()).isEqualTo(second);
    }

    @Test
    void 만든_키로_암호화한_값을_새로_뜬_서버가_읽는다() {
        FieldCipher cipher = new FieldCipher();
        FieldLocation location = FieldLocation.topLevel(organizationId, UUID.randomUUID(), FieldKind.CUSTOMER_NAME);
        String ciphertext = cipher.encrypt(newServer().createFirst(organizationId), location, "시험값");

        OrganizationKey key = newServer().byId(organizationId, FieldCipher.keyIdOf(ciphertext));

        assertThat(cipher.decrypt(key, location, ciphertext)).isEqualTo("시험값");
    }

    private OrganizationKeys newServer() {
        return new OrganizationKeys(store, wrapper, Duration.ofMinutes(5), 10);
    }

    private WrappedDataKey createFirst() {
        return store.getOrCreateFirst(organizationId, () -> wrapper.create(organizationId));
    }

    private List<String> sortKeys() {
        return client.query(request -> request.tableName(TABLE).consistentRead(true)
                        .keyConditionExpression("pk = :pk")
                        .expressionAttributeValues(Map.of(":pk", AttributeValue.fromS("ORG#" + organizationId))))
                .items().stream().map(item -> item.get("sk").s()).toList();
    }

    private void delete(String sk) {
        client.deleteItem(request -> request.tableName(TABLE).key(Map.of(
                "pk", AttributeValue.fromS("ORG#" + organizationId), "sk", AttributeValue.fromS(sk))));
    }

    private void put(String sk, Map<String, AttributeValue> attributes) {
        put(organizationId, sk, attributes);
    }

    private static void put(UUID organizationId, String sk, Map<String, AttributeValue> attributes) {
        Map<String, AttributeValue> item = new HashMap<>(attributes);
        item.put("pk", AttributeValue.fromS("ORG#" + organizationId));
        item.put("sk", AttributeValue.fromS(sk));
        client.putItem(request -> request.tableName(TABLE).item(item));
    }

    private static void assertReason(Reason reason, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(OrganizationKeyException.class,
                e -> assertThat(e.reason()).isEqualTo(reason));
    }

    private static KeyId someKeyId() {
        return KeyId.random(new SecureRandom());
    }

    private static String randomKey() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return Base64.getEncoder().encodeToString(key);
    }
}
