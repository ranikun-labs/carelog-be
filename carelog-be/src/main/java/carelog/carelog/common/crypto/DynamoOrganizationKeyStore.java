package carelog.carelog.common.crypto;

import carelog.carelog.common.crypto.OrganizationKeyException.Reason;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.Put;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;

import java.time.Clock;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

/**
 * 키 전용 표에 조직 키를 보관한다. 조직마다 두 종류의 항목이 있다.
 *
 * <pre>
 * pk=ORG#&lt;조직&gt;  sk=KEY#&lt;키 ID&gt;  감싼 키, 만든 시각
 * pk=ORG#&lt;조직&gt;  sk=ACTIVE         지금 쓰는 키 ID
 * </pre>
 *
 * <ul>
 *   <li>모든 읽기는 강한 일관성으로 한다. 방금 만든 키를 없다고 판단하지 않기 위해서다.</li>
 *   <li>첫 키는 두 항목을 한 트랜잭션으로, 둘 다 "없을 때만" 쓴다. 항목을 고치거나 지우는 동작은 없다.</li>
 *   <li>키 교체는 이 클래스가 하지 않는다.</li>
 * </ul>
 */
final class DynamoOrganizationKeyStore implements OrganizationKeyStore {

    static final String PK = "pk";
    static final String SK = "sk";
    static final String ACTIVE = "ACTIVE";
    static final String KEY_PREFIX = "KEY#";
    static final String ACTIVE_KEY_ID = "activeKeyId";
    static final String WRAPPED_KEY = "wrappedKey";
    static final String CREATED_AT = "createdAt";

    private static final int MAX_ATTEMPTS = 5;
    private static final Set<String> LOST_RACE = Set.of("ConditionalCheckFailed", "TransactionConflict");

    private final DynamoDbClient dynamoDb;
    private final String tableName;
    private final Clock clock;

    DynamoOrganizationKeyStore(DynamoDbClient dynamoDb, String tableName, Clock clock) {
        this.dynamoDb = dynamoDb;
        this.tableName = tableName;
        this.clock = clock;
    }

    @Override
    public WrappedDataKey getActive(UUID organizationId) {
        return findExisting(organizationId)
                .orElseThrow(() -> new OrganizationKeyException(Reason.NO_KEY_ITEMS));
    }

    @Override
    public WrappedDataKey get(UUID organizationId, KeyId keyId) {
        Map<String, AttributeValue> item = getItem(organizationId, KEY_PREFIX + keyId.value());
        if (item.isEmpty()) {
            throw new OrganizationKeyException(Reason.KEY_NOT_FOUND);
        }
        return new WrappedDataKey(organizationId, keyId, required(item, WRAPPED_KEY));
    }

    @Override
    public WrappedDataKey getOrCreateFirst(UUID organizationId, Supplier<WrappedDataKey> newKey) {
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            Optional<WrappedDataKey> existing = findExisting(organizationId);
            if (existing.isPresent()) {
                return existing.get();
            }
            WrappedDataKey created = newKey.get();
            if (!created.organizationId().equals(organizationId)) {
                throw new IllegalArgumentException("다른 조직의 키는 보관할 수 없다");
            }
            if (writeFirst(created)) {
                return created;
            }
            backOff(attempt);
        }
        throw new OrganizationKeyException(Reason.STORE_UNAVAILABLE);
    }

    /** 항목이 하나도 없을 때만 빈 값이다. 키 항목만 남아 있으면 잃은 것으로 보고 실패한다. */
    private Optional<WrappedDataKey> findExisting(UUID organizationId) {
        Optional<WrappedDataKey> active = findActive(organizationId);
        if (active.isPresent() || !hasAnyKey(organizationId)) {
            return active;
        }
        // 두 항목은 함께 생긴다. 키 항목을 본 뒤에 다시 읽어도 ACTIVE가 없으면 방금 만들어지는 중이 아니라 잃은 것이다.
        return Optional.of(findActive(organizationId)
                .orElseThrow(() -> new OrganizationKeyException(Reason.ACTIVE_MISSING)));
    }

    private Optional<WrappedDataKey> findActive(UUID organizationId) {
        Map<String, AttributeValue> item = getItem(organizationId, ACTIVE);
        if (item.isEmpty()) {
            return Optional.empty();
        }
        KeyId keyId;
        try {
            keyId = new KeyId(required(item, ACTIVE_KEY_ID));
        } catch (IllegalArgumentException e) {
            throw new OrganizationKeyException(Reason.CORRUPTED);
        }
        return Optional.of(get(organizationId, keyId));
    }

    private boolean hasAnyKey(UUID organizationId) {
        try {
            return !dynamoDb.query(QueryRequest.builder()
                    .tableName(tableName)
                    .consistentRead(true)
                    .keyConditionExpression("pk = :pk AND begins_with(sk, :prefix)")
                    .expressionAttributeValues(Map.of(":pk", pk(organizationId), ":prefix", s(KEY_PREFIX)))
                    .limit(1)
                    .build()).items().isEmpty();
        } catch (SdkException e) {
            throw new OrganizationKeyException(Reason.STORE_UNAVAILABLE, e);
        }
    }

    /** @return 다른 요청이 먼저 썼으면 false. 응답을 받지 못한 경우는 성공 여부를 알 수 없으므로 실패로 알린다 */
    private boolean writeFirst(WrappedDataKey key) {
        AttributeValue pk = pk(key.organizationId());
        AttributeValue createdAt = s(clock.instant().toString());
        try {
            dynamoDb.transactWriteItems(TransactWriteItemsRequest.builder()
                    .clientRequestToken(UUID.randomUUID().toString())
                    .transactItems(
                            putIfAbsent(Map.of(PK, pk, SK, s(KEY_PREFIX + key.keyId().value()),
                                    WRAPPED_KEY, s(key.wrapped()), CREATED_AT, createdAt)),
                            putIfAbsent(Map.of(PK, pk, SK, s(ACTIVE),
                                    ACTIVE_KEY_ID, s(key.keyId().value()), CREATED_AT, createdAt)))
                    .build());
            return true;
        } catch (TransactionCanceledException e) {
            if (e.cancellationReasons().stream().anyMatch(reason -> LOST_RACE.contains(reason.code()))) {
                return false;
            }
            throw new OrganizationKeyException(Reason.STORE_UNAVAILABLE, e);
        } catch (SdkException e) {
            throw new OrganizationKeyException(Reason.STORE_UNAVAILABLE, e);
        }
    }

    private TransactWriteItem putIfAbsent(Map<String, AttributeValue> item) {
        return TransactWriteItem.builder()
                .put(Put.builder()
                        .tableName(tableName)
                        .item(item)
                        .conditionExpression("attribute_not_exists(pk)")
                        .build())
                .build();
    }

    private Map<String, AttributeValue> getItem(UUID organizationId, String sk) {
        try {
            return dynamoDb.getItem(GetItemRequest.builder()
                    .tableName(tableName)
                    .key(Map.of(PK, pk(organizationId), SK, s(sk)))
                    .consistentRead(true)
                    .build()).item();
        } catch (SdkException e) {
            throw new OrganizationKeyException(Reason.STORE_UNAVAILABLE, e);
        }
    }

    private static String required(Map<String, AttributeValue> item, String name) {
        AttributeValue value = item.get(name);
        if (value == null || value.s() == null || value.s().isBlank()) {
            throw new OrganizationKeyException(Reason.CORRUPTED);
        }
        return value.s();
    }

    private static AttributeValue pk(UUID organizationId) {
        return s("ORG#" + organizationId);
    }

    private static AttributeValue s(String value) {
        return AttributeValue.fromS(value);
    }

    private static void backOff(int attempt) {
        try {
            Thread.sleep(ThreadLocalRandom.current().nextLong(5, 20L * attempt));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new OrganizationKeyException(Reason.STORE_UNAVAILABLE, e);
        }
    }
}
