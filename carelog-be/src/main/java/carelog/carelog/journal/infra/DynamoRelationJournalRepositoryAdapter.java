package carelog.carelog.journal.infra;

import carelog.carelog.common.config.TenantContext;
import carelog.carelog.common.crypto.OrganizationKeys;
import carelog.carelog.common.web.exception.CustomException;
import carelog.carelog.common.web.exception.ExceptionStatus;
import carelog.carelog.journal.domain.JournalStatus;
import carelog.carelog.journal.domain.RelationJournal;
import carelog.carelog.journal.domain.RelationJournalRepository;
import carelog.carelog.relation.domain.Relation;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import software.amazon.awssdk.services.dynamodb.model.Select;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.UnaryOperator;

/**
 * DynamoDB 기반 RelationJournalRepository 구현. 기본은 꺼짐이다({@code carelog.journal.store=dynamodb}일 때만 생성).
 * 저장 형식은 {@link JournalDynamoMapper}, 암호화는 {@link JournalItemCipher}가 맡는다.
 *
 * <ul>
 *   <li>작성: 관계가 아직 있는지 확인하면서 저장한다. 그 사이 관계가 삭제됐으면 저장하지 않는다.</li>
 *   <li>수정: 옛 일지를 대체됨으로 바꾸고 새 개정본을 넣는 일이 한 트랜잭션이다. 동시에 수정하면 하나만 성공한다.
 *       옛 일지의 암호문은 바꾸지 않는다.</li>
 *   <li>조직: {@link TenantContext}의 조직만 본다. 조직이 없으면 전체를 보지 않고 실패하고, 관계의 조직과 다르면 없는 것으로 본다.</li>
 *   <li>응답 유실: SDK 재시도는 같은 요청 토큰을 보낸다. 끝까지 실패하면 결과를 알 수 없으므로 SDK 오류를 그대로 던진다.</li>
 *   <li>크기: 수정돼 대체된 뒤에도 항목이 400KB를 넘지 않을 때만 저장한다. 넘으면 자르지 않고 {@code JOURNAL_TOO_LARGE}로 거부한다. 제품의 글자 수 제한이 아니다.</li>
 *   <li>숫자 ID: 이 저장소에는 없다. 이전 개정본은 공개 ID로만 이어진다.</li>
 * </ul>
 *
 * <p>조건 실패 때 저장된 항목을 돌려받는 옵션은 쓰지 않는다(본문이 예외로 새지 않게).
 */
@Repository
@ConditionalOnProperty(prefix = "carelog.journal", name = "store", havingValue = "dynamodb")
class DynamoRelationJournalRepositoryAdapter implements RelationJournalRepository {

    static final int MAX_ATTEMPTS = 10;
    static final int MAX_ITEM_BYTES = 400 * 1024;

    private static final String SYSTEM = "SYSTEM";
    private static final String CONDITION_FAILED = "ConditionalCheckFailed";
    private static final String TRANSACTION_CONFLICT = "TransactionConflict";

    private final DynamoDbClient dynamoDb;
    private final String tableName;
    private final String relationTableName;
    private final Clock clock;
    private final AuditorAware<String> auditorAware;
    private final JournalDynamoMapper mapper;
    private final JournalItemCipher itemCipher;

    DynamoRelationJournalRepositoryAdapter(
            @Qualifier(JournalDynamoDbConfiguration.CLIENT_BEAN) DynamoDbClient dynamoDb,
            @Value("${carelog.journal.dynamodb.table-name}") String tableName,
            @Value("${carelog.customer.dynamodb.table-name}") String relationTableName,
            Clock clock,
            AuditorAware<String> auditorAware,
            ObjectMapper objectMapper,
            OrganizationKeys organizationKeys
    ) {
        this.dynamoDb = dynamoDb;
        this.tableName = tableName;
        this.relationTableName = relationTableName;
        this.clock = clock;
        this.auditorAware = auditorAware;
        this.mapper = new JournalDynamoMapper(objectMapper);
        this.itemCipher = new JournalItemCipher(organizationKeys);
    }

    @Override
    public RelationJournal save(RelationJournal journal) {
        requireOwned(journal, journal.getRelation());
        // 순서는 아래에서 보는 취소 원인 위치와 같아야 한다: 0 = 관계, 1 = 새 일지
        List<TransactWriteItem> writes = List.of(relationExists(journal.getRelation()), putIfAbsent(newItem(journal)));
        write(writes, codes -> new IllegalStateException("같은 식별자의 일지가 이미 있어 저장을 거부했다"));
        return journal;
    }

    @Override
    public Optional<RelationJournal> replaceActiveRevision(
            UUID publicId, Relation relation, UnaryOperator<RelationJournal> revisionFactory) {
        Optional<RelationJournal> found = find(publicId, relation);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        RelationJournal existing = found.get();
        if (existing.getStatus() != JournalStatus.ACTIVE) {
            throw new CustomException(ExceptionStatus.JOURNAL_REVISION_CONFLICT);
        }

        RelationJournal revision = revisionFactory.apply(existing);
        requireOwned(revision, relation);
        if (!publicId.equals(revision.getPreviousPublicId())) {
            throw new IllegalArgumentException("새 개정본이 교체할 일지를 가리키지 않는다");
        }

        // 순서는 아래에서 보는 취소 원인 위치와 같아야 한다: 0 = 관계, 1 = 옛 일지, 2 = 새 개정본
        Map<String, AttributeValue> revisionItem = newItem(revision);
        List<TransactWriteItem> writes = List.of(
                relationExists(relation), supersede(existing, revision), putIfAbsent(revisionItem));
        write(writes, codes -> CONDITION_FAILED.equals(codes.get(1))
                ? new CustomException(ExceptionStatus.JOURNAL_REVISION_CONFLICT)
                : new IllegalStateException("같은 식별자의 일지가 이미 있어 저장을 거부했다"));
        return Optional.of(revision);
    }

    @Override
    public Optional<RelationJournal> findByPublicIdAndRelationAndStatus(
            UUID publicId, Relation relation, JournalStatus status) {
        return find(publicId, relation).filter(journal -> journal.getStatus() == status);
    }

    /** 이전 개정본이 적혀 있는데 없으면 이력이 끝난 것처럼 보이지 않게 실패한다. */
    @Override
    public Optional<RelationJournal> findPreviousRevision(RelationJournal journal) {
        if (journal.getPreviousPublicId() == null || !isCurrentOrganization(journal.getRelation())) {
            return Optional.empty();
        }
        return Optional.of(find(journal.getPreviousPublicId(), journal.getRelation())
                .orElseThrow(() -> new IllegalStateException("이전 개정본이 저장소에 없다")));
    }

    /** 최신 방문일이 먼저다. 순서는 포트가 약속하지 않는다. */
    @Override
    public List<RelationJournal> findAllByRelationAndStatus(Relation relation, JournalStatus status) {
        if (!isCurrentOrganization(relation)) {
            return List.of();
        }
        QueryRequest.Builder request = QueryRequest.builder()
                .tableName(tableName)
                .indexName(JournalDynamoMapper.LIST_INDEX)
                .consistentRead(true)
                .select(Select.ALL_ATTRIBUTES)
                .scanIndexForward(false)
                .keyConditionExpression("pk = :pk AND begins_with(#listKey, :status)")
                .expressionAttributeNames(Map.of("#listKey", JournalDynamoMapper.LIST_KEY))
                .expressionAttributeValues(Map.of(
                        ":pk", JournalDynamoMapper.s(JournalDynamoMapper.partitionKey(
                                relation.getOrganizationId(), relation.getPublicId())),
                        ":status", JournalDynamoMapper.s(status + "#")));
        List<RelationJournal> journals = new ArrayList<>();
        Map<String, AttributeValue> startKey;
        do {
            QueryResponse page = dynamoDb.query(request.build());
            page.items().forEach(item -> journals.add(toJournal(item, relation)));
            startKey = page.lastEvaluatedKey();
            request.exclusiveStartKey(startKey);
        } while (startKey != null && !startKey.isEmpty());
        if (journals.stream().anyMatch(journal -> journal.getStatus() != status)) {
            throw new IllegalStateException("일지 항목의 상태가 목록 키와 다르다");
        }
        return journals;
    }

    private Optional<RelationJournal> find(UUID publicId, Relation relation) {
        if (!isCurrentOrganization(relation)) {
            return Optional.empty();
        }
        Map<String, AttributeValue> item = dynamoDb.getItem(GetItemRequest.builder()
                .tableName(tableName)
                .key(JournalDynamoMapper.key(relation.getOrganizationId(), relation.getPublicId(), publicId))
                .consistentRead(true).build()).item();
        return item.isEmpty() ? Optional.empty() : Optional.of(toJournal(item, relation));
    }

    /** 키는 요청한 조직과 관계로 만들었다. 항목의 내용이 키와 같은지는 {@link JournalItemCipher#open}이 확인한다. */
    private RelationJournal toJournal(Map<String, AttributeValue> item, Relation relation) {
        Map<String, AttributeValue> plain = itemCipher.open(item);
        if (!JournalDynamoMapper.uuid(plain, "organizationId").equals(relation.getOrganizationId())
                || !JournalDynamoMapper.uuid(plain, "relationId").equals(relation.getPublicId())) {
            throw new IllegalStateException("조회 결과가 요청한 관계의 일지가 아니다");
        }
        return mapper.fromItem(plain, relation);
    }

    private static boolean isCurrentOrganization(Relation relation) {
        UUID current = TenantContext.get();
        if (current == null) {
            throw new IllegalStateException("조직 정보 없이 일지를 다룰 수 없다");
        }
        return current.equals(relation.getOrganizationId());
    }

    private static void requireOwned(RelationJournal journal, Relation relation) {
        if (!isCurrentOrganization(relation)
                || !relation.getOrganizationId().equals(journal.getOrganizationId())
                || !relation.getPublicId().equals(journal.getRelation().getPublicId())) {
            throw new IllegalArgumentException("요청 조직이나 관계가 다른 일지는 저장할 수 없다");
        }
    }

    /** 암호화와 크기 확인까지 마친 저장할 항목. 재시도에도 이 항목을 그대로 쓴다. */
    private Map<String, AttributeValue> newItem(RelationJournal journal) {
        journal.requireNew();
        OffsetDateTime now = JournalDynamoMapper.utcMicros(OffsetDateTime.now(clock));
        String auditor = auditorAware.getCurrentAuditor().orElse(SYSTEM);
        journal.recordAudit(now, now, auditor, auditor);
        Map<String, AttributeValue> item = itemCipher.seal(mapper.toItem(journal));
        if (JournalDynamoMapper.largestSizeOf(item) > MAX_ITEM_BYTES) {
            throw new CustomException(ExceptionStatus.JOURNAL_TOO_LARGE);
        }
        return item;
    }

    /**
     * 관계 저장소가 쓰는 키다. 삭제되면 항목이 없고, 같은 쌍을 다시 만들면 관계 ID가 다르다.
     * 종결된 관계는 막지 않는다. PostgreSQL 저장소와 같다.
     */
    private TransactWriteItem relationExists(Relation relation) {
        return TransactWriteItem.builder().conditionCheck(check -> check
                .tableName(relationTableName)
                .key(Map.of(
                        "pk", JournalDynamoMapper.s("ORG#" + relation.getOrganizationId()),
                        "sk", JournalDynamoMapper.s("RELATION_PAIR#" + relation.getManager().getPublicId()
                                + "#" + relation.getCustomer().getPublicId())))
                .conditionExpression("relationId = :relationId")
                .expressionAttributeValues(Map.of(
                        ":relationId", JournalDynamoMapper.s(relation.getPublicId().toString())))).build();
    }

    private TransactWriteItem supersede(RelationJournal existing, RelationJournal revision) {
        return TransactWriteItem.builder().update(update -> update
                .tableName(tableName)
                .key(JournalDynamoMapper.key(existing.getOrganizationId(),
                        existing.getRelation().getPublicId(), existing.getPublicId()))
                .updateExpression("SET #status = :superseded, #listKey = :listKey, updatedAt = :now, updatedBy = :auditor")
                .conditionExpression("#status = :active")
                .expressionAttributeNames(Map.of("#status", "status", "#listKey", JournalDynamoMapper.LIST_KEY))
                .expressionAttributeValues(Map.of(
                        ":active", JournalDynamoMapper.s(JournalStatus.ACTIVE.name()),
                        ":superseded", JournalDynamoMapper.s(JournalStatus.SUPERSEDED.name()),
                        ":listKey", JournalDynamoMapper.s(
                                JournalDynamoMapper.listKey(JournalStatus.SUPERSEDED, existing)),
                        ":now", JournalDynamoMapper.s(revision.getCreatedAt().toString()),
                        ":auditor", JournalDynamoMapper.s(revision.getCreatedBy())))).build();
    }

    private TransactWriteItem putIfAbsent(Map<String, AttributeValue> item) {
        return TransactWriteItem.builder().put(put -> put
                .tableName(tableName).item(item).conditionExpression("attribute_not_exists(pk)")).build();
    }

    private interface ConditionFailure {
        RuntimeException toException(List<String> codes);
    }

    /**
     * 다른 트랜잭션과 겹쳐 취소됐을 때만 다시 시도한다. 이때는 저장되지 않은 것이 확실하다.
     *
     * @param onConditionFailed 관계 말고 다른 조건이 맞지 않을 때 던질 예외
     */
    private void write(List<TransactWriteItem> writes, ConditionFailure onConditionFailed) {
        for (int attempt = 1; ; attempt++) {
            try {
                // 부를 때마다 새 요청 토큰을 쓴다. 같은 토큰은 한 번의 호출 안에서 일어나는 SDK 재시도에만 쓰인다.
                dynamoDb.transactWriteItems(TransactWriteItemsRequest.builder()
                        .clientRequestToken(UUID.randomUUID().toString())
                        .transactItems(writes)
                        .build());
                return;
            } catch (TransactionCanceledException e) {
                List<String> codes = e.cancellationReasons().stream().map(CancellationReason::code).toList();
                if (codes.contains(CONDITION_FAILED)) {
                    throw CONDITION_FAILED.equals(codes.get(0))
                            ? new CustomException(ExceptionStatus.RELATION_NOT_FOUND)
                            : onConditionFailed.toException(codes);
                }
                if (!codes.contains(TRANSACTION_CONFLICT)) {
                    throw e;
                }
                if (attempt == MAX_ATTEMPTS) {
                    throw new ConcurrencyFailureException("일지 저장이 다른 요청과 계속 충돌해 중단했다", e);
                }
                backOff(attempt);
            }
        }
    }

    private static void backOff(int attempt) {
        try {
            Thread.sleep(ThreadLocalRandom.current().nextLong(5, 20L * attempt));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ConcurrencyFailureException("일지 저장 재시도 대기 중 중단되었다", e);
        }
    }
}
