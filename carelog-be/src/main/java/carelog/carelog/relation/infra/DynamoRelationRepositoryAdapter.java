package carelog.carelog.relation.infra;

import carelog.carelog.common.config.TenantContext;
import carelog.carelog.common.web.exception.CustomException;
import carelog.carelog.common.web.exception.ExceptionStatus;
import carelog.carelog.customer.domain.CustomerRepository;
import carelog.carelog.relation.domain.Relation;
import carelog.carelog.relation.domain.RelationRepository;
import carelog.carelog.relation.domain.RelationStatus;
import carelog.carelog.user.domain.User;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.data.domain.AuditorAware;
import org.springframework.stereotype.Repository;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.CancellationReason;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * DynamoDB 기반 RelationRepository 구현. 기본은 꺼짐이다({@code carelog.relation.store=dynamodb}일 때만 생성).
 *
 * <pre>
 * 고객        pk = ORG#조직  sk = CUSTOMER#고객                 고객 저장소가 쓴다. 여기서는 있는지만 확인한다
 * 관계        pk = ORG#조직  sk = RELATION_PAIR#담당자#고객      지금 유효한 관계. 같은 쌍은 이 키 하나뿐이다
 * 관계 식별자  pk = ORG#조직  sk = RELATION#관계                 어느 쌍인지. 삭제하면 마지막 내용과 삭제 시각이 남는다
 * </pre>
 *
 * <ul>
 *   <li>생성: 고객이 있는지, 같은 쌍이 없는지를 저장과 한 트랜잭션에서 확인한다.</li>
 *   <li>상태 변경: 읽은 그 관계가 아직 있을 때만 상태를 바꾼다. 삭제되거나 다시 만들어진 관계는 바꾸지 않는다.
 *       같은 관계를 동시에 바꾸면 PostgreSQL처럼 나중 변경이 남는다. 이 저장소가 바꾸는 값은 상태 하나다.</li>
 *   <li>조직: 조직을 받지 않는 조회는 {@link TenantContext}의 조직만 본다. 조직이 없으면 전체를 보지 않고 실패한다.</li>
 *   <li>담당자: 공개 ID만 가진 참조로 돌려준다. 이름 같은 값은 비어 있다.</li>
 * </ul>
 */
@Repository
@ConditionalOnProperty(prefix = "carelog.relation", name = "store", havingValue = "dynamodb")
class DynamoRelationRepositoryAdapter implements RelationRepository {

    private static final int MAX_ATTEMPTS = 10;
    private static final String SYSTEM = "SYSTEM";
    private static final String CONDITION_FAILED = "ConditionalCheckFailed";
    private static final String TRANSACTION_CONFLICT = "TransactionConflict";
    private static final String PAIR_PREFIX = "RELATION_PAIR#";

    private final DynamoDbClient dynamoDb;
    private final String tableName;
    private final Clock clock;
    private final AuditorAware<String> auditorAware;
    private final CustomerRepository customerRepository;

    DynamoRelationRepositoryAdapter(
            @Qualifier(RelationDynamoDbConfiguration.CLIENT_BEAN) DynamoDbClient dynamoDb,
            @Value("${carelog.customer.dynamodb.table-name}") String tableName,
            Clock clock,
            AuditorAware<String> auditorAware,
            CustomerRepository customerRepository
    ) {
        this.dynamoDb = dynamoDb;
        this.tableName = tableName;
        this.clock = clock;
        this.auditorAware = auditorAware;
        this.customerRepository = customerRepository;
    }

    @Override
    public Optional<Relation> createIfAbsent(Relation relation) {
        UUID org = relation.getOrganizationId();
        UUID customerId = relation.getCustomer().getPublicId();
        OffsetDateTime now = now();
        String auditor = currentAuditor();
        relation.recordAudit(now, now, auditor, auditor);

        Map<String, AttributeValue> pair = new HashMap<>(pairKey(org, relation.getManager().getPublicId(), customerId));
        pair.putAll(attributes(relation));
        Map<String, AttributeValue> pointer = new HashMap<>(relationKey(org, relation.getPublicId()));
        pointer.put("managerId", s(relation.getManager().getPublicId().toString()));
        pointer.put("customerId", s(customerId.toString()));

        // 순서는 아래에서 보는 취소 원인 위치와 같아야 한다: 0 = 고객, 1 = 쌍, 2 = 식별자
        List<TransactWriteItem> writes = List.of(
                TransactWriteItem.builder().conditionCheck(check -> check
                        .tableName(tableName)
                        .key(key(org, "CUSTOMER#" + customerId))
                        .conditionExpression("attribute_exists(pk) AND attribute_not_exists(deletedAt)")).build(),
                putIfAbsent(pair),
                putIfAbsent(pointer));
        return withRetry(() -> {
            write(writes);
            return Optional.of(relation);
        }, codes -> {
            if (CONDITION_FAILED.equals(codes.get(0))) {
                throw new CustomException(ExceptionStatus.USER_NOT_FOUND);
            }
            if (CONDITION_FAILED.equals(codes.get(1))) {
                return Optional.empty();
            }
            throw new IllegalStateException("같은 식별자의 관계가 이미 있어 생성을 거부했다");
        });
    }

    @Override
    public Optional<Relation> findByPublicId(UUID publicId) {
        UUID org = currentOrganization();
        Map<String, AttributeValue> pointer = getItem(relationKey(org, publicId));
        if (pointer.isEmpty() || pointer.containsKey("deletedAt")) {
            return Optional.empty();
        }
        // 그 사이 삭제되고 같은 쌍이 다시 만들어졌으면 식별자가 다르다. 찾던 관계가 아니므로 없는 것으로 본다.
        return findPair(org, uuid(pointer, "managerId"), uuid(pointer, "customerId"))
                .filter(relation -> relation.getPublicId().equals(publicId));
    }

    @Override
    public Optional<Relation> findByManagerAndCustomer(User manager, User customer) {
        return findPair(currentOrganization(), manager.getPublicId(), customer.getPublicId());
    }

    private Optional<Relation> findPair(UUID org, UUID managerId, UUID customerId) {
        Map<String, AttributeValue> item = getItem(pairKey(org, managerId, customerId));
        return item.isEmpty() ? Optional.empty() : Optional.of(toRelation(org, item, findCustomer(org, customerId)));
    }

    private User findCustomer(UUID org, UUID customerId) {
        return customerRepository.findByOrganizationIdAndPublicId(org, customerId)
                .orElseThrow(DynamoRelationRepositoryAdapter::missingCustomer);
    }

    /** 응답에 고객 이름이 필요하다. 관계가 여럿이면 고객을 하나씩 읽지 않고 조직의 고객을 한 번에 읽는다. */
    @Override
    public List<Relation> findAllByOrganizationIdAndManager(UUID organizationId, User manager) {
        List<Map<String, AttributeValue>> items = queryPairs(organizationId, manager.getPublicId());
        if (items.isEmpty()) {
            return List.of();
        }
        if (items.size() == 1) {
            Map<String, AttributeValue> item = items.get(0);
            return List.of(toRelation(organizationId, item, findCustomer(organizationId, uuid(item, "customerId"))));
        }
        Map<UUID, User> customers = customerRepository.findAllByOrganizationId(organizationId).stream()
                .collect(Collectors.toMap(User::getPublicId, Function.identity()));
        return items.stream().map(item -> {
            User customer = customers.get(uuid(item, "customerId"));
            if (customer == null) {
                throw missingCustomer();
            }
            return toRelation(organizationId, item, customer);
        }).toList();
    }

    private List<Map<String, AttributeValue>> queryPairs(UUID org, UUID managerId) {
        QueryRequest.Builder request = QueryRequest.builder()
                .tableName(tableName)
                .consistentRead(true)
                .keyConditionExpression("pk = :pk AND begins_with(sk, :prefix)")
                .expressionAttributeValues(Map.of(
                        ":pk", s("ORG#" + org), ":prefix", s(PAIR_PREFIX + managerId + "#")));
        List<Map<String, AttributeValue>> items = new ArrayList<>();
        Map<String, AttributeValue> startKey;
        do {
            QueryResponse page = dynamoDb.query(request.build());
            items.addAll(page.items());
            startKey = page.lastEvaluatedKey();
            request.exclusiveStartKey(startKey);
        } while (startKey != null && !startKey.isEmpty());
        return items;
    }

    @Override
    public Relation update(Relation relation) {
        return withRetry(() -> {
            Map<String, AttributeValue> key = pairKey(relation);
            Map<String, AttributeValue> current = getItem(key);
            if (!isSameRelation(current, relation)) {
                throw new CustomException(ExceptionStatus.RELATION_NOT_FOUND);
            }
            // JPA와 같이 바뀐 내용이 없으면 쓰지 않고 수정 시각도 그대로 둔다.
            if (relation.getStatus().name().equals(current.get("status").s())) {
                return relation;
            }
            OffsetDateTime now = now();
            String auditor = currentAuditor();
            write(List.of(TransactWriteItem.builder().update(update -> update
                    .tableName(tableName)
                    .key(key)
                    .updateExpression("SET #status = :status, updatedAt = :now, updatedBy = :auditor")
                    .conditionExpression("relationId = :id")
                    .expressionAttributeNames(Map.of("#status", "status"))
                    .expressionAttributeValues(Map.of(
                            ":id", s(relation.getPublicId().toString()),
                            ":status", s(relation.getStatus().name()),
                            ":now", s(now.toString()),
                            ":auditor", s(auditor)))).build()));
            relation.recordAudit(relation.getCreatedAt(), now, relation.getCreatedBy(), auditor);
            return relation;
        }, codes -> {
            throw new CustomException(ExceptionStatus.RELATION_NOT_FOUND);
        });
    }

    /** 이미 삭제됐으면 아무것도 하지 않는다. 다시 만들어진 관계는 건드리지 않는다. */
    @Override
    public void delete(Relation relation) {
        withRetry(() -> {
            Map<String, AttributeValue> key = pairKey(relation);
            Map<String, AttributeValue> current = getItem(key);
            if (!isSameRelation(current, relation)) {
                return null;
            }
            Map<String, AttributeValue> deleted = new HashMap<>(current);
            deleted.putAll(relationKey(relation.getOrganizationId(), relation.getPublicId()));
            deleted.put("deletedAt", s(now().toString()));
            write(List.of(
                    // 읽은 뒤 상태가 바뀌었으면 최신 내용을 다시 읽어 남긴다.
                    TransactWriteItem.builder().delete(delete -> delete
                            .tableName(tableName)
                            .key(key)
                            .conditionExpression("relationId = :id AND #status = :status AND updatedAt = :updatedAt")
                            .expressionAttributeNames(Map.of("#status", "status"))
                            .expressionAttributeValues(Map.of(
                                    ":id", s(relation.getPublicId().toString()),
                                    ":status", current.get("status"),
                                    ":updatedAt", current.get("updatedAt")))).build(),
                    TransactWriteItem.builder().put(put -> put.tableName(tableName).item(deleted)).build()));
            return null;
        }, null);
    }

    private interface Attempt<T> {
        T run();
    }

    /**
     * 동시 요청과 부딪히면 다시 시도한다.
     *
     * @param onConditionFailed 조건이 맞지 않을 때의 결과. null이면 처음부터 다시 읽고 시도한다
     */
    private <T> T withRetry(Attempt<T> attempt, Function<List<String>, T> onConditionFailed) {
        for (int count = 1; ; count++) {
            try {
                return attempt.run();
            } catch (TransactionCanceledException e) {
                List<String> codes = e.cancellationReasons().stream().map(CancellationReason::code).toList();
                boolean conditionFailed = codes.contains(CONDITION_FAILED);
                if (conditionFailed && onConditionFailed != null) {
                    return onConditionFailed.apply(codes);
                }
                if (!conditionFailed && !codes.contains(TRANSACTION_CONFLICT)) {
                    throw e;
                }
                if (count == MAX_ATTEMPTS) {
                    throw new ConcurrencyFailureException("관계 저장이 다른 요청과 계속 충돌해 중단했다", e);
                }
                backOff(count);
            }
        }
    }

    /** 부를 때마다 새 요청 토큰을 쓴다. 같은 토큰은 한 번의 호출 안에서 일어나는 SDK 재시도에만 쓰인다. */
    private void write(List<TransactWriteItem> writes) {
        dynamoDb.transactWriteItems(TransactWriteItemsRequest.builder()
                .clientRequestToken(UUID.randomUUID().toString())
                .transactItems(writes)
                .build());
    }

    private TransactWriteItem putIfAbsent(Map<String, AttributeValue> item) {
        return TransactWriteItem.builder().put(put -> put
                .tableName(tableName).item(item).conditionExpression("attribute_not_exists(pk)")).build();
    }

    private Map<String, AttributeValue> getItem(Map<String, AttributeValue> key) {
        return dynamoDb.getItem(GetItemRequest.builder()
                .tableName(tableName).key(key).consistentRead(true).build()).item();
    }

    private static boolean isSameRelation(Map<String, AttributeValue> item, Relation relation) {
        return !item.isEmpty() && uuid(item, "relationId").equals(relation.getPublicId());
    }

    private static Map<String, AttributeValue> attributes(Relation relation) {
        return Map.of(
                "relationId", s(relation.getPublicId().toString()),
                "managerId", s(relation.getManager().getPublicId().toString()),
                "customerId", s(relation.getCustomer().getPublicId().toString()),
                "status", s(relation.getStatus().name()),
                "createdAt", s(relation.getCreatedAt().toString()),
                "updatedAt", s(relation.getUpdatedAt().toString()),
                "createdBy", s(relation.getCreatedBy()),
                "updatedBy", s(relation.getUpdatedBy()));
    }

    private static Relation toRelation(UUID org, Map<String, AttributeValue> item, User customer) {
        return Relation.restore(
                uuid(item, "relationId"),
                org,
                User.managerReference(uuid(item, "managerId"), org),
                customer,
                RelationStatus.valueOf(required(item, "status")),
                OffsetDateTime.parse(required(item, "createdAt")),
                OffsetDateTime.parse(required(item, "updatedAt")),
                required(item, "createdBy"),
                required(item, "updatedBy"));
    }

    private static Map<String, AttributeValue> pairKey(Relation relation) {
        return pairKey(relation.getOrganizationId(),
                relation.getManager().getPublicId(), relation.getCustomer().getPublicId());
    }

    private static Map<String, AttributeValue> pairKey(UUID org, UUID managerId, UUID customerId) {
        return key(org, PAIR_PREFIX + managerId + "#" + customerId);
    }

    private static Map<String, AttributeValue> relationKey(UUID org, UUID relationId) {
        return key(org, "RELATION#" + relationId);
    }

    private static Map<String, AttributeValue> key(UUID org, String sortKey) {
        return Map.of("pk", s("ORG#" + org), "sk", s(sortKey));
    }

    private static UUID uuid(Map<String, AttributeValue> item, String name) {
        return UUID.fromString(required(item, name));
    }

    private static String required(Map<String, AttributeValue> item, String name) {
        AttributeValue value = item.get(name);
        if (value == null || value.s() == null) {
            throw new IllegalStateException("저장된 관계 아이템에 필수 속성이 없다: " + name);
        }
        return value.s();
    }

    private static AttributeValue s(String value) {
        return AttributeValue.builder().s(value).build();
    }

    private static IllegalStateException missingCustomer() {
        return new IllegalStateException("관계는 있는데 고객을 찾을 수 없다");
    }

    private static UUID currentOrganization() {
        UUID org = TenantContext.get();
        if (org == null) {
            throw new IllegalStateException("조직 없이 관계를 조회할 수 없다");
        }
        return org;
    }

    /** PostgreSQL처럼 마이크로초까지만 남긴다. */
    private OffsetDateTime now() {
        return OffsetDateTime.now(clock).withOffsetSameInstant(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
    }

    private String currentAuditor() {
        return auditorAware.getCurrentAuditor().orElse(SYSTEM);
    }

    private static void backOff(int attempt) {
        try {
            Thread.sleep(ThreadLocalRandom.current().nextLong(5, 20L * attempt));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ConcurrencyFailureException("관계 저장 재시도 대기 중 중단되었다", e);
        }
    }
}
