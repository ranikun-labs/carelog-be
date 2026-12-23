package carelog.carelog.customer.infra;

import carelog.carelog.common.crypto.KeyedFingerprint;
import carelog.carelog.common.crypto.OrganizationKeys;
import carelog.carelog.common.idempotency.IdempotencyKeyReusedException;
import carelog.carelog.common.idempotency.IdempotencyScope;
import carelog.carelog.common.web.exception.CustomException;
import carelog.carelog.common.web.exception.ExceptionStatus;
import carelog.carelog.customer.domain.CustomerRepository;
import carelog.carelog.user.domain.User;
import carelog.carelog.user.domain.UserRole;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.data.domain.AuditorAware;
import org.springframework.stereotype.Repository;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BatchGetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.BatchGetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.CancellationReason;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.KeysAndAttributes;
import software.amazon.awssdk.services.dynamodb.model.Put;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * DynamoDB 기반 CustomerRepository 구현. 기본은 꺼짐이다({@code carelog.customer.store=dynamodb}일 때만 생성).
 *
 * <ul>
 *   <li>생성: 멱등 기록과 고객을 {@code TransactWriteItems} 한 번으로 함께 저장한다.</li>
 *   <li>변경: 버전 조건부 쓰기다. 그 사이 다른 변경이 있었으면 최신 상태를 다시 읽어 변경을 다시 적용한다.</li>
 *   <li>암호화: 이름과 메모는 조직 키로 암호화한다. 조직 키가 없으면 쓰기를 거부하며 키를 대신 만들지 않는다.
 *       풀리지 않는 값이 하나라도 있으면 목록 전체가 실패한다.</li>
 *   <li>응답 유실: SDK 재시도는 같은 요청 토큰을 보낸다. 끝까지 실패하면 결과를 알 수 없으므로 SDK 오류를 그대로 던진다.</li>
 *   <li>크기: 아이템이 400KB를 넘으면 자르지 않고 {@code CUSTOMER_TOO_LARGE}로 거부한다. 제품의 글자 수 제한이 아니다.</li>
 * </ul>
 *
 * <p><b>이름 검색의 한계.</b> 같은 이름도 암호문이 매번 달라 저장소에서 이름으로 찾을 수 없다.
 * 조직의 고객을 모두 읽어 풀고 메모리에서 거른다. 결과가 한 명이어도 비용은 조직의 전체 고객 수에 비례한다.
 * 평균 1.5KB 고객 1,000명이면 검색 한 번에 약 375 읽기 단위, 2회 왕복이다(강한 일관성, 계산값).
 * 파티션 하나의 상한이 초당 3,000 단위이므로 이 규모에서 한 조직의 검색은 초당 약 8회가 한계다.
 * 목록 조회도 같다. 고객이 이보다 많이 늘면 페이지 나눔이나 별도 검색 방법이 필요하다.
 */
@Repository
@ConditionalOnProperty(prefix = "carelog.customer", name = "store", havingValue = "dynamodb")
class DynamoCustomerRepositoryAdapter implements CustomerRepository {

    static final int MAX_ATTEMPTS = 10;
    /** BatchGetItem 한 번에 넣을 수 있는 키 수. */
    static final int MAX_BATCH_KEYS = 100;
    static final int MAX_ITEM_BYTES = 400 * 1024;

    private static final String SYSTEM = "SYSTEM";
    private static final String CONDITION_FAILED = "ConditionalCheckFailed";
    private static final String TRANSACTION_CONFLICT = "TransactionConflict";

    private final DynamoDbClient dynamoDb;
    private final String tableName;
    private final Clock clock;
    private final AuditorAware<String> auditorAware;
    private final OrganizationKeys keys;
    private final CustomerDynamoMapper mapper;

    DynamoCustomerRepositoryAdapter(
            @Qualifier(CustomerDynamoDbConfiguration.CLIENT_BEAN) DynamoDbClient dynamoDb,
            @Value("${carelog.customer.dynamodb.table-name}") String tableName,
            Clock clock,
            AuditorAware<String> auditorAware,
            OrganizationKeys keys
    ) {
        this.dynamoDb = dynamoDb;
        this.tableName = tableName;
        this.clock = clock;
        this.auditorAware = auditorAware;
        this.keys = keys;
        this.mapper = new CustomerDynamoMapper(keys);
    }

    @Override
    public Optional<User> create(IdempotencyScope scope, String requestFingerprint, Supplier<User> newCustomer) {
        User customer = null;
        List<TransactWriteItem> writes = null;
        for (int attempt = 1; ; attempt++) {
            Optional<UUID> existing = findCreatedCustomerId(scope, requestFingerprint);
            if (existing.isPresent()) {
                return findByOrganizationIdAndPublicId(scope.organizationId(), existing.get());
            }
            if (customer == null) {
                customer = newCustomer.get();
                writes = createWrites(scope, requestFingerprint, customer);
            }
            try {
                write(writes);
                return Optional.of(customer);
            } catch (TransactionCanceledException e) {
                List<String> codes = reasonCodes(e);
                boolean keyUsed = codes.size() == 2 && CONDITION_FAILED.equals(codes.get(0));
                if (!keyUsed && codes.contains(CONDITION_FAILED)) {
                    throw new IllegalStateException("같은 식별자의 고객이 이미 있어 생성을 거부했다", e);
                }
                if (!keyUsed && !codes.contains(TRANSACTION_CONFLICT)) {
                    throw e;
                }
                // 처음으로 돌아가 승자의 기록을 읽는다. 기록이 있으면 재생 또는 거절로 끝난다.
                backOffOrGiveUp(attempt, e);
            }
        }
    }

    private Optional<UUID> findCreatedCustomerId(IdempotencyScope scope, String requestFingerprint) {
        Map<String, AttributeValue> record = getItem(CustomerDynamoMapper.idempotencyKey(scope));
        if (record.isEmpty()) {
            return Optional.empty();
        }
        String stored = CustomerDynamoMapper.required(record, CustomerDynamoMapper.REQUEST_FINGERPRINT);
        if (!KeyedFingerprint.matches(
                keys.byId(scope.organizationId(), KeyedFingerprint.keyIdOf(stored)), requestFingerprint, stored)) {
            throw new IdempotencyKeyReusedException();
        }
        return Optional.of(UUID.fromString(
                CustomerDynamoMapper.required(record, CustomerDynamoMapper.RESOURCE_PUBLIC_ID)));
    }

    private List<TransactWriteItem> createWrites(IdempotencyScope scope, String requestFingerprint, User customer) {
        if (!scope.organizationId().equals(customer.getOrganizationId())
                || customer.getRole() != UserRole.CUSTOMER) {
            throw new IllegalArgumentException("요청 조직의 고객만 저장할 수 있다");
        }
        OffsetDateTime now = OffsetDateTime.now(clock);
        String auditor = currentAuditor();
        customer.recordAudit(now, now, auditor, auditor);
        // 순서는 create가 보는 취소 원인 위치와 같아야 한다: 0 = 멱등 기록, 1 = 고객
        return List.of(
                putIfAbsent(CustomerDynamoMapper.idempotencyItem(
                        scope,
                        KeyedFingerprint.calculate(keys.active(scope.organizationId()), requestFingerprint),
                        customer.getPublicId(), now)),
                putIfAbsent(requireStorable(mapper.newItem(customer))));
    }

    @Override
    public Optional<User> findByOrganizationIdAndPublicId(UUID organizationId, UUID publicId) {
        Map<String, AttributeValue> item = getItem(CustomerDynamoMapper.customerKey(organizationId, publicId));
        return item.isEmpty() ? Optional.empty() : Optional.of(mapper.fromItem(organizationId, item));
    }

    @Override
    public List<User> findAllByOrganizationId(UUID organizationId) {
        QueryRequest.Builder request = QueryRequest.builder()
                .tableName(tableName)
                .consistentRead(true)
                .keyConditionExpression("pk = :pk AND begins_with(sk, :prefix)")
                .expressionAttributeValues(Map.of(
                        ":pk", CustomerDynamoMapper.s(CustomerDynamoMapper.partitionKey(organizationId)),
                        ":prefix", CustomerDynamoMapper.s(CustomerDynamoMapper.SK_PREFIX)));
        List<User> result = new ArrayList<>();
        Map<String, AttributeValue> startKey;
        do {
            QueryResponse page = dynamoDb.query(request.build());
            page.items().forEach(item -> result.add(mapper.fromItem(organizationId, item)));
            startKey = page.lastEvaluatedKey();
            request.exclusiveStartKey(startKey);
        } while (startKey != null && !startKey.isEmpty());
        return result;
    }

    @Override
    public List<User> findAllByOrganizationIdAndPublicIds(UUID organizationId, Set<UUID> publicIds) {
        List<Map<String, AttributeValue>> keys = publicIds.stream()
                .map(publicId -> CustomerDynamoMapper.customerKey(organizationId, publicId)).toList();
        List<User> result = new ArrayList<>();
        for (int from = 0; from < keys.size(); from += MAX_BATCH_KEYS) {
            batchGet(keys.subList(from, Math.min(from + MAX_BATCH_KEYS, keys.size())))
                    .forEach(item -> result.add(mapper.fromItem(organizationId, item)));
        }
        return result;
    }

    /** 응답이 16MB를 넘거나 용량이 모자라면 일부 키가 처리되지 않고 돌아온다. 빠뜨리지 않고 다시 읽는다. */
    private List<Map<String, AttributeValue>> batchGet(List<Map<String, AttributeValue>> keys) {
        List<Map<String, AttributeValue>> items = new ArrayList<>();
        List<Map<String, AttributeValue>> remaining = keys;
        int attemptsWithoutProgress = 0;
        while (true) {
            BatchGetItemResponse response = dynamoDb.batchGetItem(BatchGetItemRequest.builder()
                    .requestItems(Map.of(tableName,
                            KeysAndAttributes.builder().keys(remaining).consistentRead(true).build()))
                    .build());
            items.addAll(response.responses().getOrDefault(tableName, List.of()));
            KeysAndAttributes unprocessed = response.unprocessedKeys().get(tableName);
            if (unprocessed == null || unprocessed.keys().isEmpty()) {
                return items;
            }
            attemptsWithoutProgress = unprocessed.keys().size() < remaining.size() ? 0 : attemptsWithoutProgress + 1;
            if (attemptsWithoutProgress == MAX_ATTEMPTS) {
                throw new TransientDataAccessResourceException("고객을 모두 읽지 못해 중단했다");
            }
            remaining = unprocessed.keys();
            backOff(attemptsWithoutProgress + 1);
        }
    }

    /** 조직의 고객을 모두 읽는다. 규모의 한계는 클래스 설명을 본다. */
    @Override
    public List<User> findAllByOrganizationIdAndNameContaining(UUID organizationId, String text) {
        return findAllByOrganizationId(organizationId).stream()
                .filter(customer -> customer.getName().contains(text))
                .toList();
    }

    @Override
    public Optional<User> update(UUID organizationId, UUID publicId, Consumer<User> change) {
        for (int attempt = 1; ; attempt++) {
            Map<String, AttributeValue> current =
                    getItem(CustomerDynamoMapper.customerKey(organizationId, publicId));
            if (current.isEmpty()) {
                return Optional.empty();
            }
            User before = mapper.fromItem(organizationId, current);
            User customer = mapper.fromItem(organizationId, current);
            change.accept(customer);
            // JPA와 같이 바뀐 내용이 없으면 쓰지 않고 수정 시각도 그대로 둔다. 암호문은 매번 달라 평문으로 비교한다.
            if (Objects.equals(before.getName(), customer.getName())
                    && Objects.equals(before.getCustomerMemo(), customer.getCustomerMemo())) {
                return Optional.of(customer);
            }
            customer.recordAudit(
                    before.getCreatedAt(), OffsetDateTime.now(clock), before.getCreatedBy(), currentAuditor());
            try {
                write(List.of(putIfVersion(
                        requireStorable(mapper.changedItem(before, customer, current)),
                        current.get(CustomerDynamoMapper.VERSION))));
                return Optional.of(customer);
            } catch (TransactionCanceledException e) {
                List<String> codes = reasonCodes(e);
                if (!codes.equals(List.of(CONDITION_FAILED)) && !codes.equals(List.of(TRANSACTION_CONFLICT))) {
                    throw e;
                }
                backOffOrGiveUp(attempt, e);
            }
        }
    }

    private static Map<String, AttributeValue> requireStorable(Map<String, AttributeValue> item) {
        if (CustomerDynamoMapper.sizeOf(item) > MAX_ITEM_BYTES) {
            throw new CustomException(ExceptionStatus.CUSTOMER_TOO_LARGE);
        }
        return item;
    }

    /** 부를 때마다 새 요청 토큰을 쓴다. 같은 토큰은 한 번의 호출 안에서 일어나는 SDK 재시도에만 쓰인다. */
    private void write(List<TransactWriteItem> writes) {
        dynamoDb.transactWriteItems(TransactWriteItemsRequest.builder()
                .clientRequestToken(UUID.randomUUID().toString())
                .transactItems(writes)
                .build());
    }

    private TransactWriteItem putIfAbsent(Map<String, AttributeValue> item) {
        return TransactWriteItem.builder()
                .put(Put.builder().tableName(tableName).item(item)
                        .conditionExpression("attribute_not_exists(pk)").build())
                .build();
    }

    private TransactWriteItem putIfVersion(Map<String, AttributeValue> item, AttributeValue expectedVersion) {
        return TransactWriteItem.builder()
                .put(Put.builder().tableName(tableName).item(item)
                        .conditionExpression("#version = :version")
                        .expressionAttributeNames(Map.of("#version", CustomerDynamoMapper.VERSION))
                        .expressionAttributeValues(Map.of(":version", expectedVersion)).build())
                .build();
    }

    private static List<String> reasonCodes(TransactionCanceledException e) {
        return e.cancellationReasons().stream().map(CancellationReason::code).toList();
    }

    private Map<String, AttributeValue> getItem(Map<String, AttributeValue> key) {
        return dynamoDb.getItem(GetItemRequest.builder()
                .tableName(tableName).key(key).consistentRead(true).build()).item();
    }

    private String currentAuditor() {
        return auditorAware.getCurrentAuditor().orElse(SYSTEM);
    }

    private static void backOffOrGiveUp(int attempt, TransactionCanceledException cause) {
        if (attempt == MAX_ATTEMPTS) {
            throw new ConcurrencyFailureException("고객 저장이 다른 요청과 계속 충돌해 중단했다", cause);
        }
        backOff(attempt);
    }

    private static void backOff(int attempt) {
        try {
            Thread.sleep(ThreadLocalRandom.current().nextLong(5, 20L * attempt));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ConcurrencyFailureException("고객 저장소 재시도 대기 중 중단되었다", e);
        }
    }
}
