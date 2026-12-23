package carelog.carelog.customer.infra;

import carelog.carelog.CarelogApplication;
import carelog.carelog.PostgreSqlTestContainerConfiguration;
import carelog.carelog.user.app.projection.ExternalManagerProjectionService;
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
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;

import java.net.URI;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 고객과 함께 켜야 하는 저장소를 모두 DynamoDB로 켠 실제 앱에서 고객 API 계약이 같은지 확인한다. */
@SpringBootTest(classes = CarelogApplication.class)
@ActiveProfiles("test")
@Import(PostgreSqlTestContainerConfiguration.class)
@AutoConfigureMockMvc
@DirtiesContext
class CustomerDynamoStoreApiIntegrationTest {

    private static final GenericContainer<?> DYNAMODB =
            new GenericContainer<>(DockerImageName.parse("amazon/dynamodb-local:2.5.2")).withExposedPorts(8000);
    private static final UUID MANAGER_ACCOUNT = UUID.randomUUID();

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private ExternalManagerProjectionService projection;

    @DynamicPropertySource
    static void dynamoDbStores(DynamicPropertyRegistry registry) {
        DYNAMODB.start();
        String endpoint = "http://" + DYNAMODB.getHost() + ":" + DYNAMODB.getMappedPort(8000);
        // SDK 기본 자격 증명 체인에 DynamoDB Local용 더미 값을 준다.
        System.setProperty("aws.accessKeyId", "local");
        System.setProperty("aws.secretAccessKey", "local");
        for (String store : List.of("customer", "customer-event", "organization", "organization-key",
                "journal", "journal-template")) {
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
    void 고객_API와_일정의_고객_확인이_같은_계약을_지킨다() throws Exception {
        // 조직과 조직 키는 실제 가입 경로로 만든다.
        UUID account = UUID.randomUUID();
        UUID org = projection.project(account, account.toString(), account + "@example.test", "담당자")
                .organizationId();
        String body = "{\"displayName\": \"고객 A\", \"customerMemo\": \"메모\"}";

        String created = mockMvc.perform(create(org, "k", body)).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        String id = JsonPath.read(created, "$.data.publicId");
        mockMvc.perform(create(org, "k", body)).andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.publicId").value(id));
        mockMvc.perform(create(org, "k", "{\"displayName\": \"고객 B\"}")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.data.code").value("idempotency_key_reused"));
        mockMvc.perform(manager(patch("/users/customers/" + id), org)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"displayName\": \"고객 C\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.displayName").value("고객 C"))
                .andExpect(jsonPath("$.data.customerMemo").value("메모"));
        mockMvc.perform(manager(get("/users/customers"), org).param("name", "객 C"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data", hasSize(1)));
        mockMvc.perform(manager(get("/users/customers"), org).param("name", "객 A"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data", hasSize(0)));
        mockMvc.perform(manager(get("/users/customers/" + id), UUID.randomUUID())).andExpect(status().isNotFound());
        mockMvc.perform(create(org, "big", "{\"displayName\": \"고객\", \"customerMemo\": \""
                        + "a".repeat(400 * 1024) + "\"}"))
                .andExpect(status().isPayloadTooLarge());

        String event = "{\"customerId\": \"%s\", \"status\": \"PLANNED\", \"scheduledAt\": \"2026-08-20T10:00:00Z\"}";
        mockMvc.perform(manager(post("/customer-events"), org).header("Idempotency-Key", "e")
                        .contentType(MediaType.APPLICATION_JSON).content(event.formatted(id)))
                .andExpect(status().isCreated());
        mockMvc.perform(manager(post("/customer-events"), org).header("Idempotency-Key", "e2")
                        .contentType(MediaType.APPLICATION_JSON).content(event.formatted(UUID.randomUUID())))
                .andExpect(status().isNotFound());

        for (String table : List.of("users", "idempotency_records")) {
            assertThat(jdbcTemplate.queryForObject("select count(*) from " + table + " where organization_id = ?",
                    Integer.class, org)).isZero();
        }
    }

    @Test
    void 조직_키가_없는_조직의_생성은_서버_오류로_거부한다() throws Exception {
        UUID org = UUID.randomUUID();

        mockMvc.perform(create(org, "k", "{\"displayName\": \"고객 A\"}"))
                .andExpect(status().isInternalServerError());

        mockMvc.perform(manager(get("/users/customers"), org))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data", hasSize(0)));
    }

    private static MockHttpServletRequestBuilder create(UUID org, String key, String body) {
        return manager(post("/users/customers"), org).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private static MockHttpServletRequestBuilder manager(MockHttpServletRequestBuilder request, UUID org) {
        return request
                .header("X-Gateway-Secret", "test-gateway-internal-secret")
                .header("X-User-Id", MANAGER_ACCOUNT.toString())
                .header("X-Organization-Id", org.toString())
                .header("X-Role", "MANAGER")
                .header("X-Public-Id", UUID.randomUUID().toString());
    }

    /** 이 시험은 색인을 쓰는 일정 목록을 부르지 않으므로 모든 표에 pk와 sk만 둔다. */
    private static void createTable(String endpoint, String name) {
        try (DynamoDbClient client = DynamoDbClient.builder()
                .endpointOverride(URI.create(endpoint))
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local")))
                .build()) {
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
}
