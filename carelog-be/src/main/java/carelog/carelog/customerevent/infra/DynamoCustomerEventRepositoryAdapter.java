package carelog.carelog.customerevent.infra;

import carelog.carelog.common.idempotency.IdempotencyKeyReusedException;
import carelog.carelog.common.idempotency.IdempotencyScope;
import carelog.carelog.customerevent.domain.CustomerEvent;
import carelog.carelog.customerevent.domain.CustomerEventRepository;
import carelog.carelog.user.domain.UserRepository;
import carelog.carelog.user.domain.UserRole;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.data.domain.AuditorAware;
import org.springframework.stereotype.Repository;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.CancellationReason;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.Put;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;
import software.amazon.awssdk.services.dynamodb.model.Select;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;
import software.amazon.awssdk.services.dynamodb.model.TransactionConflictException;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * DynamoDB 기반 CustomerEventRepository 구현. 기본값은 꺼져 있다({@code carelog.customer-event.store=dynamodb}일 때만 생성).
 *
 * <ul>
 *   <li>생성: 멱등 기록과 일정을 {@code TransactWriteItems} 한 번으로 함께 저장한다. 둘 다 남거나 둘 다 남지 않는다.</li>
 *   <li>변경: 버전 조건부 쓰기다. 그 사이 다른 변경이 있었으면 최신 상태를 다시 읽어 변경을 다시 적용한다.</li>
 *   <li>조회: 조직 파티션 안에서만 강한 일관성으로 읽는다. Scan은 쓰지 않는다.</li>
 * </ul>
 *
 * <p>조건 실패 때 저장된 아이템을 돌려받는 옵션은 쓰지 않는다(메모가 예외로 새지 않게).
 * 메모 때문에 아이템 한도(400KB)를 넘으면 자르지 않고 저장에 실패한다. PostgreSQL에는 이 한도가 없다.
 */
@Repository
@ConditionalOnProperty(prefix = "carelog.customer-event", name = "store", havingValue = "dynamodb")
class DynamoCustomerEventRepositoryAdapter implements CustomerEventRepository {

    static final int MAX_ATTEMPTS = 10;

    private static final String SYSTEM = "SYSTEM";
    private static final String CONDITION_FAILED = "ConditionalCheckFailed";
    private static final String TRANSACTION_CONFLICT = "TransactionConflict";

    private final DynamoDbClient dynamoDb;
    private final String tableName;
    private final Clock clock;
    private final AuditorAware<String> auditorAware;
    private final UserRepository userRepository;

    DynamoCustomerEventRepositoryAdapter(
            @Qualifier(CustomerEventDynamoDbConfiguration.CLIENT_BEAN) DynamoDbClient dynamoDb,
            @Value("${carelog.customer-event.dynamodb.table-name}") String tableName,
            Clock clock,
            AuditorAware<String> auditorAware,
            UserRepository userRepository
    ) {
        this.dynamoDb = dynamoDb;
        this.tableName = tableName;
        this.clock = clock;
        this.auditorAware = auditorAware;
        this.userRepository = userRepository;
    }

    @Override
    public Optional<CustomerEvent> create(
            IdempotencyScope scope, String requestFingerprint, Supplier<CustomerEvent> newEvent) {
        CustomerEvent event = null;
        TransactWriteItemsRequest request = null;
        for (int attempt = 1; ; attempt++) {
            Optional<UUID> existing = findCreatedEventId(scope, requestFingerprint);
            if (existing.isPresent()) {
                return findByOrganizationIdAndPublicId(scope.organizationId(), existing.get());
            }
            if (event == null) {
                event = newEvent.get();
                request = createRequest(scope, requestFingerprint, event);
            }
            try {
                dynamoDb.transactWriteItems(request);
                return Optional.of(event);
            } catch (TransactionCanceledException e) {
                switch (classify(e)) {
                    case KEY_ALREADY_USED, CONFLICT -> {
                        // 처음으로 돌아가 승자의 기록을 읽는다. 기록이 있으면 재생 또는 거절로 끝난다.
                        if (attempt == MAX_ATTEMPTS) {
                            throw new ConcurrencyFailureException("일정 생성이 다른 요청과 계속 충돌해 중단했다", e);
                        }
                        backOff(attempt);
                    }
                    case EVENT_ALREADY_EXISTS ->
                            throw new IllegalStateException("같은 식별자의 일정이 이미 있어 생성을 거부했다", e);
                    case OTHER -> throw e;
                }
            }
        }
    }

    private Optional<UUID> findCreatedEventId(IdempotencyScope scope, String requestFingerprint) {
        Map<String, AttributeValue> record = getItem(CustomerEventDynamoMapper.idempotencyKey(scope));
        if (record.isEmpty()) {
            return Optional.empty();
        }
        if (!requestFingerprint.equals(
                CustomerEventDynamoMapper.required(record, CustomerEventDynamoMapper.REQUEST_FINGERPRINT))) {
            throw new IdempotencyKeyReusedException();
        }
        return Optional.of(UUID.fromString(
                CustomerEventDynamoMapper.required(record, CustomerEventDynamoMapper.RESOURCE_PUBLIC_ID)));
    }

    private TransactWriteItemsRequest createRequest(
            IdempotencyScope scope, String requestFingerprint, CustomerEvent event) {
        if (!scope.organizationId().equals(event.getOrganizationId())) {
            throw new IllegalArgumentException("요청 조직과 다른 조직의 일정은 저장할 수 없다");
        }
        OffsetDateTime now = OffsetDateTime.now(clock);
        String auditor = currentAuditor();
        event.recordAudit(now, now, auditor, auditor);
        // 순서는 classify가 보는 취소 원인 위치와 같아야 한다: 0 = 멱등 기록, 1 = 일정
        return TransactWriteItemsRequest.builder()
                .transactItems(
                        putIfAbsent(CustomerEventDynamoMapper.idempotencyItem(
                                scope, requestFingerprint, event.getPublicId(), now)),
                        putIfAbsent(CustomerEventDynamoMapper.toItem(event, 1)))
                .build();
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

    private enum Cancellation { KEY_ALREADY_USED, EVENT_ALREADY_EXISTS, CONFLICT, OTHER }

    /** 용량 초과·검증 실패처럼 동시 요청과 무관한 원인은 재생으로 오해하지 않도록 OTHER로 남긴다. */
    private static Cancellation classify(TransactionCanceledException e) {
        List<String> codes = e.cancellationReasons().stream().map(CancellationReason::code).toList();
        if (codes.size() != 2) {
            return Cancellation.OTHER;
        }
        if (CONDITION_FAILED.equals(codes.get(0))) {
            return Cancellation.KEY_ALREADY_USED;
        }
        if (CONDITION_FAILED.equals(codes.get(1))) {
            return Cancellation.EVENT_ALREADY_EXISTS;
        }
        return codes.contains(TRANSACTION_CONFLICT) ? Cancellation.CONFLICT : Cancellation.OTHER;
    }

    @Override
    public Optional<CustomerEvent> findByOrganizationIdAndPublicId(UUID organizationId, UUID publicId) {
        Map<String, AttributeValue> item = getItem(CustomerEventDynamoMapper.eventKey(organizationId, publicId));
        return item.isEmpty() ? Optional.empty() : Optional.of(toEventOf(organizationId, item));
    }

    @Override
    public Optional<CustomerEvent> update(UUID organizationId, UUID publicId, Consumer<CustomerEvent> change) {
        for (int attempt = 1; ; attempt++) {
            Map<String, AttributeValue> current =
                    getItem(CustomerEventDynamoMapper.eventKey(organizationId, publicId));
            if (current.isEmpty()) {
                return Optional.empty();
            }
            CustomerEvent event = toEventOf(organizationId, current);
            long version = CustomerEventDynamoMapper.version(current);
            change.accept(event);
            // JPA와 같이 바뀐 내용이 없으면 쓰지 않고 수정 시각도 그대로 둔다.
            if (CustomerEventDynamoMapper.toItem(event, version).equals(current)) {
                return Optional.of(event);
            }
            event.recordAudit(event.getCreatedAt(), OffsetDateTime.now(clock), event.getCreatedBy(), currentAuditor());
            try {
                dynamoDb.putItem(PutItemRequest.builder()
                        .tableName(tableName)
                        .item(CustomerEventDynamoMapper.toItem(event, version + 1))
                        .conditionExpression("#version = :version")
                        .expressionAttributeNames(Map.of("#version", CustomerEventDynamoMapper.VERSION))
                        .expressionAttributeValues(Map.of(
                                ":version", current.get(CustomerEventDynamoMapper.VERSION)))
                        .build());
                return Optional.of(event);
            } catch (ConditionalCheckFailedException | TransactionConflictException e) {
                if (attempt == MAX_ATTEMPTS) {
                    throw new ConcurrencyFailureException("일정 변경이 다른 요청과 계속 충돌해 중단했다", e);
                }
                backOff(attempt);
            }
        }
    }

    @Override
    public List<CustomerEvent> findSchedule(UUID organizationId, OffsetDateTime from, OffsetDateTime to, int limit) {
        return queryBetween(organizationId, CustomerEventDynamoMapper.SCHEDULE_INDEX,
                CustomerEventDynamoMapper.SCHEDULE_KEY, "", from, to, limit);
    }

    @Override
    public List<CustomerEvent> findCustomerSchedule(
            UUID organizationId, UUID customerPublicId, OffsetDateTime from, OffsetDateTime to, int limit) {
        if (!customerExists(organizationId, customerPublicId)) {
            return List.of();
        }
        return queryBetween(organizationId, CustomerEventDynamoMapper.CUSTOMER_SCHEDULE_INDEX,
                CustomerEventDynamoMapper.CUSTOMER_SCHEDULE_KEY,
                CustomerEventDynamoMapper.customerPrefix(customerPublicId), from, to, limit);
    }

    @Override
    public List<CustomerEvent> findCustomerHistory(UUID organizationId, UUID customerPublicId, int limit) {
        if (!customerExists(organizationId, customerPublicId)) {
            return List.of();
        }
        return query(organizationId, QueryRequest.builder()
                .indexName(CustomerEventDynamoMapper.CUSTOMER_HISTORY_INDEX)
                .keyConditionExpression("pk = :pk AND begins_with(#key, :prefix)")
                .expressionAttributeNames(Map.of("#key", CustomerEventDynamoMapper.CUSTOMER_HISTORY_KEY))
                .expressionAttributeValues(Map.of(
                        ":pk", pk(organizationId),
                        ":prefix", CustomerEventDynamoMapper.s(
                                CustomerEventDynamoMapper.customerPrefix(customerPublicId))))
                .scanIndexForward(false), limit);
    }

    /** 고객은 아직 PostgreSQL에 있다. 삭제된 고객의 목록은 비어야 하므로 고객이 살아 있는지 먼저 확인한다. */
    private boolean customerExists(UUID organizationId, UUID customerPublicId) {
        return userRepository.findByOrganizationIdAndRoleAndPublicId(
                organizationId, UserRole.CUSTOMER, customerPublicId).isPresent();
    }

    /** 정렬 키가 "시각#식별자"라서, 식별자 없는 to는 그 시각의 모든 일정보다 앞이다. BETWEEN이어도 to는 제외된다. */
    private List<CustomerEvent> queryBetween(
            UUID organizationId, String index, String keyName, String prefix,
            OffsetDateTime from, OffsetDateTime to, int limit) {
        return query(organizationId, QueryRequest.builder()
                .indexName(index)
                .keyConditionExpression("pk = :pk AND #key BETWEEN :from AND :to")
                .expressionAttributeNames(Map.of("#key", keyName))
                .expressionAttributeValues(Map.of(
                        ":pk", pk(organizationId),
                        ":from", CustomerEventDynamoMapper.s(prefix + CustomerEventDynamoMapper.sortableTime(from)),
                        ":to", CustomerEventDynamoMapper.s(prefix + CustomerEventDynamoMapper.sortableTime(to)))),
                limit);
    }

    private List<CustomerEvent> query(UUID organizationId, QueryRequest.Builder request, int limit) {
        request.tableName(tableName).consistentRead(true).select(Select.ALL_ATTRIBUTES);
        List<CustomerEvent> result = new ArrayList<>();
        Map<String, AttributeValue> startKey = null;
        do {
            QueryResponse response = dynamoDb.query(
                    request.limit(limit - result.size()).exclusiveStartKey(startKey).build());
            response.items().forEach(item -> result.add(toEventOf(organizationId, item)));
            startKey = response.hasLastEvaluatedKey() ? response.lastEvaluatedKey() : null;
        } while (startKey != null && !startKey.isEmpty() && result.size() < limit);
        return result;
    }

    private Map<String, AttributeValue> getItem(Map<String, AttributeValue> key) {
        return dynamoDb.getItem(GetItemRequest.builder()
                .tableName(tableName).key(key).consistentRead(true).build()).item();
    }

    /** 읽은 아이템이 요청한 조직 소속인지 한 번 더 확인한다(키 설계가 깨진 데이터를 조용히 넘기지 않는다). */
    private static CustomerEvent toEventOf(UUID organizationId, Map<String, AttributeValue> item) {
        CustomerEvent event = CustomerEventDynamoMapper.fromItem(item);
        if (!event.getOrganizationId().equals(organizationId)) {
            throw new IllegalStateException("조회 결과가 요청한 조직 소속이 아니다");
        }
        return event;
    }

    private static AttributeValue pk(UUID organizationId) {
        return CustomerEventDynamoMapper.s(CustomerEventDynamoMapper.partitionKey(organizationId));
    }

    private String currentAuditor() {
        return auditorAware.getCurrentAuditor().orElse(SYSTEM);
    }

    private static void backOff(int attempt) {
        try {
            Thread.sleep(ThreadLocalRandom.current().nextLong(5, 20L * attempt));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ConcurrencyFailureException("일정 저장 재시도 대기 중 중단되었다", e);
        }
    }
}
