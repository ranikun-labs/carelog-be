package carelog.carelog.journal.infra;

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
import software.amazon.awssdk.services.dynamodb.model.ProjectionType;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;

import java.net.URI;
import java.util.List;
import java.util.stream.Stream;

/** 일지 표(로컬 보조 인덱스 포함)와 관계가 있는 고객 표를 DynamoDB Local에 만든다. Docker가 없으면 실패한다. */
final class LocalJournalTables implements AutoCloseable {

    static final String JOURNALS = "carelog-journal-it";
    static final String RELATIONS = "carelog-customer-it";

    private final GenericContainer<?> container =
            new GenericContainer<>(DockerImageName.parse("amazon/dynamodb-local:2.5.2")).withExposedPorts(8000);
    final DynamoDbClient client;

    LocalJournalTables() {
        container.start();
        client = DynamoDbClient.builder()
                .endpointOverride(URI.create(endpoint()))
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local")))
                .build();
        createTable(RELATIONS);
        createJournalTable(client, JOURNALS);
    }

    static void createJournalTable(DynamoDbClient client, String name) {
        client.createTable(table(name, "pk", "sk", JournalDynamoMapper.LIST_KEY)
                .localSecondaryIndexes(index -> index
                        .indexName(JournalDynamoMapper.LIST_INDEX)
                        .keySchema(keySchema(JournalDynamoMapper.LIST_KEY))
                        .projection(projection -> projection.projectionType(ProjectionType.KEYS_ONLY)))
                .build());
    }

    void createTable(String name) {
        client.createTable(table(name, "pk", "sk").build());
    }

    private static CreateTableRequest.Builder table(String name, String... attributes) {
        return CreateTableRequest.builder()
                .tableName(name)
                .billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(Stream.of(attributes).map(attribute -> AttributeDefinition.builder()
                        .attributeName(attribute).attributeType(ScalarAttributeType.S).build()).toList())
                .keySchema(keySchema("sk"));
    }

    private static List<KeySchemaElement> keySchema(String rangeKey) {
        return List.of(
                KeySchemaElement.builder().attributeName("pk").keyType(KeyType.HASH).build(),
                KeySchemaElement.builder().attributeName(rangeKey).keyType(KeyType.RANGE).build());
    }

    String endpoint() {
        return "http://" + container.getHost() + ":" + container.getMappedPort(8000);
    }

    @Override
    public void close() {
        client.close();
        container.stop();
    }
}
