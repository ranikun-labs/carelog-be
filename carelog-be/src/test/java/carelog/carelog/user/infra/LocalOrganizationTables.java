package carelog.carelog.user.infra;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;

import java.net.URI;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** DynamoDB Local에 조직 표와 조직 키 표를 만들고 원시 항목을 다룬다. 자격 증명은 더미 값이다. */
final class LocalOrganizationTables implements AutoCloseable {

    static final String ORGANIZATIONS = "carelog-organization-it";
    static final String KEYS = "carelog-organization-key-it";

    private final GenericContainer<?> container =
            new GenericContainer<>(DockerImageName.parse("amazon/dynamodb-local:2.5.2")).withExposedPorts(8000);
    private final String wrappingKey = randomKey();
    final DynamoDbClient client;

    LocalOrganizationTables() {
        container.start();
        client = DynamoDbClient.builder()
                .endpointOverride(URI.create(endpoint()))
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local")))
                .build();
        for (String table : List.of(ORGANIZATIONS, KEYS)) {
            client.createTable(request -> request.tableName(table).billingMode(BillingMode.PAY_PER_REQUEST)
                    .attributeDefinitions(
                            AttributeDefinition.builder().attributeName("pk").attributeType(ScalarAttributeType.S).build(),
                            AttributeDefinition.builder().attributeName("sk").attributeType(ScalarAttributeType.S).build())
                    .keySchema(
                            KeySchemaElement.builder().attributeName("pk").keyType(KeyType.HASH).build(),
                            KeySchemaElement.builder().attributeName("sk").keyType(KeyType.RANGE).build()));
        }
    }

    /** 애플리케이션을 이 표에 연결하는 설정. 함께 켜야 하는 나머지 저장소는 켜기만 하고 표는 만들지 않는다. */
    Map<String, Object> properties() {
        Map<String, Object> properties = new HashMap<>();
        for (String[] store : new String[][]{{"organization", ORGANIZATIONS}, {"organization-key", KEYS},
                {"customer", "unused"}, {"customer-event", "unused"}, {"relation", "unused"},
                {"journal", "unused"}, {"journal-template", "unused"}}) {
            String prefix = "carelog." + store[0];
            properties.put(prefix + ".store", "dynamodb");
            properties.put(prefix + ".dynamodb.table-name", store[1]);
            properties.put(prefix + ".dynamodb.region", "us-east-1");
            properties.put(prefix + ".dynamodb.endpoint", endpoint());
        }
        properties.put("carelog.organization-key.local.wrapping-key", wrappingKey);
        return properties;
    }

    List<Map<String, AttributeValue>> items(String table, String pk) {
        return client.query(request -> request.tableName(table).consistentRead(true)
                .keyConditionExpression("pk = :pk")
                .expressionAttributeValues(Map.of(":pk", AttributeValue.fromS(pk)))).items();
    }

    List<Map<String, AttributeValue>> all(String table) {
        return client.scanPaginator(request -> request.tableName(table).consistentRead(true)).items().stream().toList();
    }

    void delete(String table, Map<String, AttributeValue> item) {
        client.deleteItem(request -> request.tableName(table)
                .key(Map.of("pk", item.get("pk"), "sk", item.get("sk"))));
    }

    /** 값이 null이면 속성을 지운다. */
    void change(String table, Map<String, AttributeValue> item, String attribute, String value) {
        Map<String, AttributeValue> changed = new HashMap<>(item);
        if (value == null) {
            changed.remove(attribute);
        } else {
            changed.put(attribute, AttributeValue.fromS(value));
        }
        client.putItem(request -> request.tableName(table).item(changed));
    }

    private String endpoint() {
        return "http://" + container.getHost() + ":" + container.getMappedPort(8000);
    }

    private static String randomKey() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return Base64.getEncoder().encodeToString(key);
    }

    @Override
    public void close() {
        client.close();
        container.stop();
    }
}
