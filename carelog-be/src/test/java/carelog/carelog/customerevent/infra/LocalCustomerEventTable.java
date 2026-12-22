package carelog.carelog.customerevent.infra;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.CreateTableRequest;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.LocalSecondaryIndex;
import software.amazon.awssdk.services.dynamodb.model.ProjectionType;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;

import java.net.URI;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * 어댑터가 기대하는 일정 테이블을 DynamoDB Local에 만든다. Docker가 없으면 건너뛰지 않고 실패한다.
 * 자격 증명은 더미 값이고 엔드포인트는 컨테이너 주소다. 실제 AWS에는 연결하지 않는다.
 */
final class LocalCustomerEventTable implements AutoCloseable {

    /** Identity·platform-services와 같은 DynamoDB Local 이미지 버전. */
    private final GenericContainer<?> container =
            new GenericContainer<>(DockerImageName.parse("amazon/dynamodb-local:2.5.2")).withExposedPorts(8000);
    final String name = "carelog-customer-event-it-" + UUID.randomUUID();
    final DynamoDbClient client;

    LocalCustomerEventTable() {
        container.start();
        client = DynamoDbClient.builder()
                .endpointOverride(URI.create(endpoint()))
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local")))
                .build();
        client.createTable(CreateTableRequest.builder()
                .tableName(name)
                .billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(Stream.of("pk", "sk",
                                CustomerEventDynamoMapper.SCHEDULE_KEY,
                                CustomerEventDynamoMapper.CUSTOMER_SCHEDULE_KEY,
                                CustomerEventDynamoMapper.CUSTOMER_HISTORY_KEY)
                        .map(key -> AttributeDefinition.builder()
                                .attributeName(key).attributeType(ScalarAttributeType.S).build())
                        .toList())
                .keySchema(keySchema("sk"))
                .localSecondaryIndexes(
                        index(CustomerEventDynamoMapper.SCHEDULE_INDEX, CustomerEventDynamoMapper.SCHEDULE_KEY),
                        index(CustomerEventDynamoMapper.CUSTOMER_SCHEDULE_INDEX,
                                CustomerEventDynamoMapper.CUSTOMER_SCHEDULE_KEY),
                        index(CustomerEventDynamoMapper.CUSTOMER_HISTORY_INDEX,
                                CustomerEventDynamoMapper.CUSTOMER_HISTORY_KEY))
                .build());
    }

    String endpoint() {
        return "http://" + container.getHost() + ":" + container.getMappedPort(8000);
    }

    @Override
    public void close() {
        client.close();
        container.stop();
    }

    private static LocalSecondaryIndex index(String name, String rangeKey) {
        return LocalSecondaryIndex.builder()
                .indexName(name)
                .keySchema(keySchema(rangeKey))
                .projection(projection -> projection.projectionType(ProjectionType.KEYS_ONLY))
                .build();
    }

    private static List<KeySchemaElement> keySchema(String rangeKey) {
        return List.of(
                KeySchemaElement.builder().attributeName("pk").keyType(KeyType.HASH).build(),
                KeySchemaElement.builder().attributeName(rangeKey).keyType(KeyType.RANGE).build());
    }
}
