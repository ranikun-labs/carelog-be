package carelog.carelog.organization.infra;

import carelog.carelog.common.crypto.KeyId;
import carelog.carelog.organization.domain.OrganizationRepository;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Repository;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionCheck;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.Put;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;
import software.amazon.awssdk.services.dynamodb.model.TransactionConflictException;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;

import java.time.Clock;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 조직 항목의 DynamoDB 구현.
 *
 * <pre>pk=ORG#&lt;조직&gt;  sk=ORGANIZATION  조직 ID, 만든 시각, 첫 키 ID(기록한 뒤에만)</pre>
 *
 * <p>조직 항목은 조직을 만드는 쪽의 트랜잭션에 넣어 만든다({@link #newOrganization}).
 * 따로 만들면 "아직 안 만든 조직"과 "항목을 잃은 조직"을 구분할 수 없다.
 */
@Repository
@ConditionalOnProperty(prefix = "carelog.organization", name = "store", havingValue = "dynamodb")
public class DynamoOrganizationRepository implements OrganizationRepository {

    private static final int MAX_ATTEMPTS = 10;
    private static final String SORT_KEY = "ORGANIZATION";
    private static final String ORGANIZATION_ID = "organizationId";
    private static final String FIRST_KEY_ID = "firstKeyId";

    private final DynamoDbClient dynamoDb;
    private final String tableName;
    private final Clock clock;

    public DynamoOrganizationRepository(
            @Qualifier(OrganizationDynamoDbConfiguration.CLIENT_BEAN) DynamoDbClient dynamoDb,
            @Value("${carelog.organization.dynamodb.table-name}") String tableName,
            Clock clock
    ) {
        this.dynamoDb = dynamoDb;
        this.tableName = tableName;
        this.clock = clock;
    }

    public static String partitionKey(UUID organizationId) {
        return "ORG#" + organizationId;
    }

    /** 새 조직 항목을 "없을 때만" 쓰는 트랜잭션 조각. */
    public TransactWriteItem newOrganization(UUID organizationId) {
        return TransactWriteItem.builder().put(Put.builder()
                .tableName(tableName)
                .item(Map.of(
                        "pk", s(partitionKey(organizationId)),
                        "sk", s(SORT_KEY),
                        ORGANIZATION_ID, s(organizationId.toString()),
                        "createdAt", s(clock.instant().toString())))
                .conditionExpression("attribute_not_exists(pk)")
                .build()).build();
    }

    /** 첫 키 ID가 기록된 조직일 때만 트랜잭션이 성공하게 하는 조각. */
    public TransactWriteItem requireFirstKeyRecorded(UUID organizationId) {
        return TransactWriteItem.builder().conditionCheck(ConditionCheck.builder()
                .tableName(tableName)
                .key(key(organizationId))
                .conditionExpression("attribute_exists(" + FIRST_KEY_ID + ")")
                .build()).build();
    }

    @Override
    public Optional<Organization> find(UUID organizationId) {
        Map<String, AttributeValue> item = dynamoDb.getItem(GetItemRequest.builder()
                .tableName(tableName)
                .key(key(organizationId))
                .consistentRead(true)
                .build()).item();
        if (item == null || item.isEmpty()) {
            return Optional.empty();
        }
        AttributeValue storedId = item.get(ORGANIZATION_ID);
        if (storedId == null || !organizationId.toString().equals(storedId.s())) {
            throw new IllegalStateException("조직 항목의 내용이 키와 다르다");
        }
        // 기록이 깨졌으면 없는 것으로 보지 않는다. 없다고 보면 새 키를 만들게 된다.
        KeyId firstKeyId = item.containsKey(FIRST_KEY_ID) ? parseKeyId(item.get(FIRST_KEY_ID).s()) : null;
        return Optional.of(new Organization(organizationId, firstKeyId));
    }

    @Override
    public KeyId recordFirstKeyId(UUID organizationId, KeyId keyId) {
        for (int attempt = 1; ; attempt++) {
            try {
                dynamoDb.updateItem(UpdateItemRequest.builder()
                        .tableName(tableName)
                        .key(key(organizationId))
                        .updateExpression("SET " + FIRST_KEY_ID + " = :keyId")
                        .conditionExpression("attribute_exists(pk) AND attribute_not_exists(" + FIRST_KEY_ID + ")")
                        .expressionAttributeValues(Map.of(":keyId", s(keyId.value())))
                        .build());
                return keyId;
            } catch (ConditionalCheckFailedException e) {
                // 다른 요청이 먼저 기록했거나, 응답만 잃은 내 기록이 이미 남아 있다. 어느 쪽이든 남은 값을 돌려준다.
                return find(organizationId).map(Organization::firstKeyId)
                        .orElseThrow(() -> new IllegalStateException("조직 항목이 없어 첫 키 ID를 기록할 수 없다"));
            } catch (TransactionConflictException e) {
                if (attempt == MAX_ATTEMPTS) {
                    throw e;
                }
                backOff(attempt, e);
            }
        }
    }

    private static KeyId parseKeyId(String value) {
        if (value == null) {
            throw new IllegalStateException("첫 키 ID 기록을 읽을 수 없다");
        }
        try {
            return new KeyId(value);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("첫 키 ID 기록을 읽을 수 없다", e);
        }
    }

    private static Map<String, AttributeValue> key(UUID organizationId) {
        return Map.of("pk", s(partitionKey(organizationId)), "sk", s(SORT_KEY));
    }

    private static AttributeValue s(String value) {
        return AttributeValue.fromS(value);
    }

    private static void backOff(int attempt, RuntimeException conflict) {
        try {
            Thread.sleep(ThreadLocalRandom.current().nextLong(5, 20L * attempt));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw conflict;
        }
    }
}
