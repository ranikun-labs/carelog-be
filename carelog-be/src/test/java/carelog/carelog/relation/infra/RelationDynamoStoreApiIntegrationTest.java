package carelog.carelog.relation.infra;

import carelog.carelog.CarelogApplication;
import carelog.carelog.PostgreSqlTestContainerConfiguration;
import carelog.carelog.common.crypto.OrganizationKeys;
import carelog.carelog.user.domain.User;
import carelog.carelog.user.domain.UserRepository;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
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
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 고객과 관계를 함께 DynamoDB로 켠 실제 앱에서 관계 API와 접근 판정이 같은지 확인한다. 담당자는 아직 PostgreSQL에서 확인하므로 직접 넣는다. */
@SpringBootTest(classes = CarelogApplication.class)
@ActiveProfiles("test")
@Import(PostgreSqlTestContainerConfiguration.class)
@AutoConfigureMockMvc
@DirtiesContext
class RelationDynamoStoreApiIntegrationTest {

    private static final GenericContainer<?> DYNAMODB =
            new GenericContainer<>(DockerImageName.parse("amazon/dynamodb-local:2.5.2")).withExposedPorts(8000);

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private UserRepository userRepository;
    @Autowired private OrganizationKeys organizationKeys;

    @DynamicPropertySource
    static void dynamoDbStores(DynamicPropertyRegistry registry) {
        DYNAMODB.start();
        String endpoint = endpoint();
        // SDK 기본 자격 증명 체인에 DynamoDB Local용 더미 값을 준다.
        System.setProperty("aws.accessKeyId", "local");
        System.setProperty("aws.secretAccessKey", "local");
        for (String store : List.of("customer", "customer-event", "organization", "organization-key")) {
            createTable(endpoint, store);
            registry.add("carelog." + store + ".store", () -> "dynamodb");
            registry.add("carelog." + store + ".dynamodb.table-name", () -> store);
            registry.add("carelog." + store + ".dynamodb.region", () -> "us-east-1");
            registry.add("carelog." + store + ".dynamodb.endpoint", () -> endpoint);
        }
        registry.add("carelog.relation.store", () -> "dynamodb");
        byte[] wrappingKey = new byte[32];
        new SecureRandom().nextBytes(wrappingKey);
        registry.add("carelog.organization-key.local.wrapping-key",
                () -> Base64.getEncoder().encodeToString(wrappingKey));
    }

    @AfterAll
    static void stop() {
        System.clearProperty("aws.accessKeyId");
        System.clearProperty("aws.secretAccessKey");
        DYNAMODB.stop();
    }

    @Test
    void 관계_API가_같은_계약과_접근_판정을_지킨다() throws Exception {
        UUID org = UUID.randomUUID();
        organizationKeys.createFirst(org);
        User manager = saveManager(org);
        User colleague = saveManager(org);
        User outsider = saveManager(UUID.randomUUID());
        String customer = createCustomer(manager, "k");

        String id = JsonPath.read(mockMvc.perform(create(manager, customer)).andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.customerName").value("고객 A"))
                .andReturn().getResponse().getContentAsString(), "$.data.publicId");
        mockMvc.perform(create(manager, customer)).andExpect(status().isConflict());
        mockMvc.perform(create(manager, UUID.randomUUID().toString())).andExpect(status().isNotFound());

        String path = "/relations/" + id;
        String pair = "/relations/manager/" + manager.getPublicId() + "/customer/";
        mockMvc.perform(as(get(path), manager)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.managerPublicId").value(manager.getPublicId().toString()))
                .andExpect(jsonPath("$.data.customerPublicId").value(customer))
                .andExpect(jsonPath("$.data.customerName").value("고객 A"));
        mockMvc.perform(as(get(pair + customer), manager)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.publicId").value(id));
        mockMvc.perform(as(get("/relations/customer/" + customer), manager)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data", hasSize(1)));

        // 같은 조직의 다른 담당자는 403, 다른 조직의 담당자는 있는지도 알 수 없게 404다
        for (MockHttpServletRequestBuilder request : List.of(get(path), terminate(path), delete(path))) {
            mockMvc.perform(as(request, colleague)).andExpect(status().isForbidden());
        }
        for (MockHttpServletRequestBuilder request : List.of(get(path), terminate(path), delete(path))) {
            mockMvc.perform(as(request, outsider)).andExpect(status().isNotFound());
        }
        mockMvc.perform(as(get("/relations/manager"), colleague)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data", hasSize(0)));

        mockMvc.perform(as(terminate(path), manager)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("TERMINATED"));
        mockMvc.perform(as(get("/relations/manager"), manager)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].status").value("TERMINATED"));
        mockMvc.perform(as(delete(path), manager)).andExpect(status().is2xxSuccessful());
        mockMvc.perform(as(get(path), manager)).andExpect(status().isNotFound());
        mockMvc.perform(create(manager, customer)).andExpect(status().isCreated());

        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from relations where organization_id = ?", Integer.class, org)).isZero();
    }

    @Test
    void 담당이_아닌_고객의_값이_손상돼도_내_관계_목록은_보인다() throws Exception {
        UUID org = UUID.randomUUID();
        organizationKeys.createFirst(org);
        User manager = saveManager(org);
        for (String key : List.of("a", "b")) {
            mockMvc.perform(create(manager, createCustomer(manager, key))).andExpect(status().isCreated());
        }
        String notMine = createCustomer(manager, "c");
        try (DynamoDbClient client = client(endpoint())) {
            client.updateItem(update -> update.tableName("customer")
                    .key(Map.of("pk", AttributeValue.fromS("ORG#" + org), "sk", AttributeValue.fromS("CUSTOMER#" + notMine)))
                    .updateExpression("SET #name = :broken")
                    .expressionAttributeNames(Map.of("#name", "name"))
                    .expressionAttributeValues(Map.of(":broken", AttributeValue.fromS("broken"))));
        }

        mockMvc.perform(as(get("/relations/manager"), manager)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data", hasSize(2)))
                .andExpect(jsonPath("$.data[0].customerName").value("고객 A"));
        // 손상은 숨기지 않는다. 그 고객이 들어가는 고객 목록은 그대로 실패한다.
        mockMvc.perform(as(get("/users/customers"), manager)).andExpect(status().isInternalServerError());
    }

    private String createCustomer(User manager, String key) throws Exception {
        return JsonPath.read(mockMvc.perform(as(post("/users/customers"), manager)
                        .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"displayName\": \"고객 A\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString(), "$.data.publicId");
    }

    private static MockHttpServletRequestBuilder create(User manager, String customerId) {
        return as(post("/relations"), manager).contentType(MediaType.APPLICATION_JSON)
                .content("{\"customerPublicId\": \"" + customerId + "\"}");
    }

    private static MockHttpServletRequestBuilder terminate(String path) {
        return patch(path + "/status").contentType(MediaType.APPLICATION_JSON).content("{\"status\": \"TERMINATED\"}");
    }

    private User saveManager(UUID org) {
        UUID accountId = UUID.randomUUID();
        return userRepository.saveAndFlush(User.externalManager(
                accountId, accountId.toString(), accountId + "@example.test", "담당자", org));
    }

    private static MockHttpServletRequestBuilder as(MockHttpServletRequestBuilder request, User manager) {
        return request
                .header("X-Gateway-Secret", "test-gateway-internal-secret")
                .header("X-User-Id", manager.getExternalAccountId().toString())
                .header("X-Organization-Id", manager.getOrganizationId().toString())
                .header("X-Role", "MANAGER")
                .header("X-Public-Id", manager.getPublicId().toString());
    }

    /** 이 시험은 색인을 쓰는 일정 목록을 부르지 않으므로 모든 표에 pk와 sk만 둔다. */
    private static void createTable(String endpoint, String name) {
        try (DynamoDbClient client = client(endpoint)) {
            client.createTable(table -> table.tableName(name)
                    .billingMode(BillingMode.PAY_PER_REQUEST)
                    .attributeDefinitions(
                            AttributeDefinition.builder()
                                    .attributeName("pk").attributeType(ScalarAttributeType.S).build(),
                            AttributeDefinition.builder()
                                    .attributeName("sk").attributeType(ScalarAttributeType.S).build())
                    .keySchema(
                            KeySchemaElement.builder().attributeName("pk").keyType(KeyType.HASH).build(),
                            KeySchemaElement.builder().attributeName("sk").keyType(KeyType.RANGE).build()));
        }
    }

    private static String endpoint() {
        return "http://" + DYNAMODB.getHost() + ":" + DYNAMODB.getMappedPort(8000);
    }

    private static DynamoDbClient client(String endpoint) {
        return DynamoDbClient.builder()
                .endpointOverride(URI.create(endpoint))
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local")))
                .build();
    }
}
