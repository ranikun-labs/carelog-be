package carelog.carelog.journal.infra;

import carelog.carelog.journal.domain.JournalTemplate;
import carelog.carelog.journal.domain.JournalTemplateRepository;
import carelog.carelog.journal.domain.JournalTemplateStatus;
import carelog.carelog.common.config.TenantContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.AuditorAware;
import org.springframework.stereotype.Repository;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.Put;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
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
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * DynamoDB 기반 JournalTemplateRepository 구현. 기본값은 꺼져 있다({@code carelog.journal-template.store=dynamodb}일 때만 생성).
 *
 * <p>규칙
 * <ul>
 *   <li>조직 컨텍스트({@link TenantContext})가 없으면 어떤 SDK 호출도 하지 않고 거부한다(fail-closed). 다른 조직을 읽지 않는다.</li>
 *   <li>PK에 조직 ID가 들어가므로 조회·목록은 항상 현재 조직 파티션 안에서만 일어난다.</li>
 *   <li>단건 조회는 강한 일관성(consistentRead)으로 읽는다. 목록은 PK Query + {@code begins_with}로 읽고 Scan은 쓰지 않는다.</li>
 *   <li>신규 생성은 {@code attribute_not_exists(pk)} 조건으로 같은 publicId가 조용히 덮어써지지 않게 한다.
 *       갱신은 {@code attribute_exists(pk)} 조건으로 저장된 항목이 있을 때만 쓴다.</li>
 *   <li>감사 필드(createdAt/updatedAt/createdBy/updatedBy)는 JPA 리스너 대신 이 어댑터가 Clock·AuditorAware로 채운다.</li>
 * </ul>
 *
 * <p>알려진 차이: publicId 유일성은 조직 범위다(PK에 조직이 들어가므로). JPA는 테이블 전체에서 유일하다.
 * 실제 운영 전환 전에 이 차이를 정책으로 확정해야 한다(UUID 충돌 확률은 무시 가능하지만 의미는 다르다).
 */
@Repository
@ConditionalOnProperty(prefix = "carelog.journal-template", name = "store", havingValue = "dynamodb")
class DynamoJournalTemplateRepositoryAdapter implements JournalTemplateRepository {

    static final int MAX_CREATE_ATTEMPTS = 10;

    private static final String SYSTEM = "SYSTEM";
    private static final String CONDITION_FAILED = "ConditionalCheckFailed";
    private static final String TRANSACTION_CONFLICT = "TransactionConflict";

    private final DynamoDbClient dynamoDb;
    private final String tableName;
    private final Clock clock;
    private final AuditorAware<String> auditorAware;
    private final JournalTemplateDynamoMapper mapper = new JournalTemplateDynamoMapper(new ObjectMapper());

    DynamoJournalTemplateRepositoryAdapter(
            @Qualifier(JournalTemplateDynamoDbConfiguration.CLIENT_BEAN) DynamoDbClient dynamoDb,
            @Value("${carelog.journal-template.dynamodb.table-name}") String tableName,
            Clock clock,
            AuditorAware<String> auditorAware
    ) {
        this.dynamoDb = dynamoDb;
        this.tableName = tableName;
        this.clock = clock;
        this.auditorAware = auditorAware;
    }

    @Override
    public JournalTemplate save(JournalTemplate template) {
        UUID organizationId = currentOrganizationId();
        if (!organizationId.equals(template.getOrganizationId())) {
            throw new IllegalArgumentException("현재 조직과 다른 조직의 템플릿은 저장할 수 없다");
        }
        template.requireNotReference();

        boolean isNew = template.getCreatedAt() == null;
        OffsetDateTime now = OffsetDateTime.now(clock);
        String auditor = auditorAware.getCurrentAuditor().orElse(SYSTEM);

        // 실패 시 원래 감사 값으로 되돌리기 위해 이전 값을 보관한다.
        OffsetDateTime previousCreatedAt = template.getCreatedAt();
        OffsetDateTime previousUpdatedAt = template.getUpdatedAt();
        String previousCreatedBy = template.getCreatedBy();
        String previousUpdatedBy = template.getUpdatedBy();
        template.recordAudit(
                isNew ? now : previousCreatedAt,
                now,
                isNew ? auditor : previousCreatedBy,
                auditor
        );

        try {
            if (isNew) {
                create(mapper.toItem(template));
            } else {
                dynamoDb.putItem(PutItemRequest.builder()
                        .tableName(tableName)
                        .item(mapper.toItem(template))
                        .conditionExpression("attribute_exists(#pk)")
                        .expressionAttributeNames(Map.of("#pk", "pk"))
                        .build());
            }
        } catch (RuntimeException e) {
            // 조건 실패뿐 아니라 모든 실패(네트워크·스로틀링 등)에서 엔티티 감사 값을 원래대로 되돌린다.
            template.recordAudit(previousCreatedAt, previousUpdatedAt, previousCreatedBy, previousUpdatedBy);
            if (isNew && isCanceledBy(e, CONDITION_FAILED)) {
                throw new IllegalStateException("같은 식별자의 진료 기록 템플릿이 이미 있어 생성을 거부했다", e);
            }
            if (e instanceof ConditionalCheckFailedException) {
                throw new IllegalStateException("저장된 적 없는 진료 기록 템플릿은 갱신할 수 없다", e);
            }
            throw e;
        }
        return template;
    }

    /**
     * 요청 토큰이 있는 트랜잭션 1건으로 생성한다. 저장된 뒤 응답만 유실돼도 SDK 재시도가 같은 토큰을 보내
     * 성공을 돌려받는다(토큰 유효 시간 10분). 조건부 PutItem이면 이때 자기가 만든 항목을 중복으로 오해한다.
     * 같은 식별자의 동시 생성과 겹치면 새 토큰으로 다시 시도해, 중복인지 아닌지를 조건 검사로 확정한다.
     */
    private void create(Map<String, AttributeValue> item) {
        TransactWriteItem write = TransactWriteItem.builder()
                .put(Put.builder()
                        .tableName(tableName)
                        .item(item)
                        .conditionExpression("attribute_not_exists(#pk)")
                        .expressionAttributeNames(Map.of("#pk", "pk"))
                        .build())
                .build();
        for (int attempt = 1; ; attempt++) {
            try {
                dynamoDb.transactWriteItems(TransactWriteItemsRequest.builder()
                        .clientRequestToken(UUID.randomUUID().toString())
                        .transactItems(write)
                        .build());
                return;
            } catch (TransactionCanceledException e) {
                if (attempt == MAX_CREATE_ATTEMPTS || !isCanceledBy(e, TRANSACTION_CONFLICT)) {
                    throw e;
                }
                backOff(attempt, e);
            }
        }
    }

    /** 용량 초과·검증 실패로 취소된 쓰기를 중복이나 충돌로 오해하지 않도록 원인 코드를 정확히 비교한다. */
    private static boolean isCanceledBy(RuntimeException e, String reasonCode) {
        return e instanceof TransactionCanceledException canceled
                && canceled.cancellationReasons().size() == 1
                && reasonCode.equals(canceled.cancellationReasons().get(0).code());
    }

    private static void backOff(int attempt, TransactionCanceledException conflict) {
        try {
            Thread.sleep(ThreadLocalRandom.current().nextLong(5, 20L * attempt));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw conflict;
        }
    }

    @Override
    public Optional<JournalTemplate> findByPublicId(UUID publicId) {
        UUID organizationId = currentOrganizationId();
        GetItemResponse response = dynamoDb.getItem(GetItemRequest.builder()
                .tableName(tableName)
                .key(keyOf(organizationId, publicId))
                .consistentRead(true)
                .build());
        if (response.item() == null || response.item().isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(toTemplateOf(organizationId, response.item()));
    }

    @Override
    public List<JournalTemplate> findAllByStatus(JournalTemplateStatus status) {
        UUID organizationId = currentOrganizationId();
        String partitionKey = JournalTemplateDynamoMapper.partitionKey(organizationId);
        List<JournalTemplate> result = new ArrayList<>();
        Map<String, AttributeValue> startKey = null;
        do {
            QueryRequest.Builder request = QueryRequest.builder()
                    .tableName(tableName)
                    .consistentRead(true)
                    .keyConditionExpression("#pk = :pk AND begins_with(#sk, :prefix)")
                    .filterExpression("#status = :status")
                    .expressionAttributeNames(Map.of("#pk", "pk", "#sk", "sk", "#status", "status"))
                    .expressionAttributeValues(Map.of(
                            ":pk", AttributeValue.builder().s(partitionKey).build(),
                            ":prefix", AttributeValue.builder().s(JournalTemplateDynamoMapper.TEMPLATE_PREFIX).build(),
                            ":status", AttributeValue.builder().s(status.name()).build()));
            if (startKey != null) {
                request.exclusiveStartKey(startKey);
            }
            QueryResponse response = dynamoDb.query(request.build());
            for (Map<String, AttributeValue> item : response.items()) {
                result.add(toTemplateOf(organizationId, item));
            }
            startKey = response.lastEvaluatedKey();
        } while (startKey != null && !startKey.isEmpty());
        return result;
    }

    /** 조직 컨텍스트가 없으면 거부한다. 어떤 저장소 호출도 하기 전에 실패해야 다른 조직을 읽지 않는다. */
    private static UUID currentOrganizationId() {
        UUID organizationId = TenantContext.get();
        if (organizationId == null) {
            throw new IllegalStateException("조직 컨텍스트가 없어 진료 기록 템플릿 접근을 거부했다");
        }
        return organizationId;
    }

    private static Map<String, AttributeValue> keyOf(UUID organizationId, UUID publicId) {
        return Map.of(
                "pk", AttributeValue.builder().s(JournalTemplateDynamoMapper.partitionKey(organizationId)).build(),
                "sk", AttributeValue.builder().s(JournalTemplateDynamoMapper.sortKey(publicId)).build());
    }

    /** 읽은 아이템이 현재 조직 소속인지 한 번 더 확인한다(키 설계가 깨진 데이터를 조용히 넘기지 않는다). */
    private JournalTemplate toTemplateOf(UUID organizationId, Map<String, AttributeValue> item) {
        JournalTemplate template = mapper.fromItem(item);
        if (!organizationId.equals(template.getOrganizationId())) {
            throw new IllegalStateException("조회 결과가 현재 조직 소속이 아니다");
        }
        return template;
    }
}
