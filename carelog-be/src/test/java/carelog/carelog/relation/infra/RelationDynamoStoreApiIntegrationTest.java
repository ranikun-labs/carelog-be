package carelog.carelog.relation.infra;

import carelog.carelog.CarelogApplication;
import carelog.carelog.PostgreSqlTestContainerConfiguration;
import carelog.carelog.user.app.projection.ExternalManagerProjectionService;
import carelog.carelog.user.app.projection.ExternalManagerProjectionService.Projection;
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
import java.util.HashMap;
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

/** 가입, 고객, 관계를 모두 DynamoDB로 켠 실제 앱에서 관계 API와 접근 판정이 같은지 확인한다. */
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
    @Autowired private ExternalManagerProjectionService projection;

    @DynamicPropertySource
    static void dynamoDbStores(DynamicPropertyRegistry registry) {
        DYNAMODB.start();
        String endpoint = endpoint();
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
    void 관계_API가_같은_계약과_접근_판정을_지킨다() throws Exception {
        Projection manager = signUp();
        UUID org = manager.organizationId();
        Projection colleague = addColleague(manager);
        Projection outsider = signUp();
        String customer = createCustomer(manager, "k");

        String id = JsonPath.read(mockMvc.perform(create(manager, customer)).andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.customerName").value("고객 A"))
                .andReturn().getResponse().getContentAsString(), "$.data.publicId");
        mockMvc.perform(create(manager, customer)).andExpect(status().isConflict());
        mockMvc.perform(create(manager, UUID.randomUUID().toString())).andExpect(status().isNotFound());

        String path = "/relations/" + id;
        String pair = "/relations/manager/" + manager.publicId() + "/customer/";
        mockMvc.perform(as(get(path), manager)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.managerPublicId").value(manager.publicId().toString()))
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

        // 가입부터 관계까지 PostgreSQL에는 아무것도 남지 않는다.
        for (String table : List.of("users", "relations")) {
            assertThat(jdbcTemplate.queryForObject(
                    "select count(*) from " + table + " where organization_id = ?", Integer.class, org)).isZero();
        }
    }

    @Test
    void 탈퇴한_담당자는_관계를_새로_만들_수_없다() throws Exception {
        Projection manager = signUp();
        String linked = createCustomer(manager, "a");
        String notLinked = createCustomer(manager, "b");
        mockMvc.perform(create(manager, linked)).andExpect(status().isCreated());

        mockMvc.perform(as(delete("/users/" + manager.publicId()), manager)).andExpect(status().isNoContent());

        mockMvc.perform(create(manager, notLinked)).andExpect(status().isNotFound());
        mockMvc.perform(as(get("/relations/manager"), manager)).andExpect(status().isNotFound());
    }

    @Test
    void 조직이나_공개_ID가_맞지_않는_담당자는_관계를_만들거나_볼_수_없다() throws Exception {
        Projection manager = signUp();
        String customer = createCustomer(manager, "k");
        for (Projection wrong : List.of(
                new Projection(manager.externalAccountId(), manager.publicId(), UUID.randomUUID()),
                new Projection(manager.externalAccountId(), UUID.randomUUID(), manager.organizationId()),
                new Projection(UUID.randomUUID(), manager.publicId(), manager.organizationId()))) {
            mockMvc.perform(create(wrong, customer)).andExpect(status().isNotFound());
            mockMvc.perform(as(get("/relations/manager"), wrong)).andExpect(status().isNotFound());
        }
    }

    @Test
    void 담당이_아닌_고객의_값이_손상돼도_내_관계_목록은_보인다() throws Exception {
        Projection manager = signUp();
        UUID org = manager.organizationId();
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

    @Test
    void 가입_고객_일정_관계의_저장_원본에_이름과_제목과_메모가_평문으로_남지_않는다() throws Exception {
        UUID account = UUID.randomUUID();
        Projection manager = projection.project(account, "비밀로그인", "secret@example.test", "비밀담당자");
        String customer = JsonPath.read(mockMvc.perform(as(post("/users/customers"), manager)
                        .header("Idempotency-Key", "k").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"displayName\": \"비밀고객\", \"customerMemo\": \"비밀고객메모\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString(), "$.data.publicId");
        String event = JsonPath.read(mockMvc.perform(as(post("/customer-events"), manager)
                        .header("Idempotency-Key", "k").contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"customerId": "%s", "status": "PLANNED", "scheduledAt": "2026-08-20T10:00:00Z",
                                 "descriptor": "비밀제목", "note": "비밀일정메모"}
                                """.formatted(customer)))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString(), "$.data.id");
        mockMvc.perform(create(manager, customer)).andExpect(status().isCreated());
        // 수정 경로도 암호문으로만 저장해야 한다.
        mockMvc.perform(as(patch("/users/customers/" + customer), manager).contentType(MediaType.APPLICATION_JSON)
                .content("{\"displayName\": \"비밀새이름\"}")).andExpect(status().isOk());
        mockMvc.perform(as(patch("/customer-events/" + event), manager).contentType(MediaType.APPLICATION_JSON)
                .content("{\"note\": \"비밀새메모\"}")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.descriptor").value("비밀제목"));

        try (DynamoDbClient client = client(endpoint())) {
            for (String table : List.of("customer", "customer-event", "organization")) {
                List<Map<String, AttributeValue>> items =
                        client.scanPaginator(scan -> scan.tableName(table)).items().stream().toList();
                assertThat(items).filteredOn(item -> item.get("pk").s().contains(manager.organizationId().toString()))
                        .isNotEmpty();
                // v1은 키 없는 요청 지문이다. 이름을 추측해 맞출 수 있어 함께 막는다.
                assertThat(items).allSatisfy(item ->
                        assertThat(item.toString()).doesNotContain("비밀", "secret@example.test", "v1:sha256:"));
            }
            // 작성자는 로그인 ID가 아니라 계정 ID다.
            assertThat(client.getItem(get -> get.tableName("customer").key(Map.of(
                    "pk", AttributeValue.fromS("ORG#" + manager.organizationId()),
                    "sk", AttributeValue.fromS("CUSTOMER#" + customer)))).item().get("createdBy").s())
                    .isEqualTo(account.toString());
        }
    }

    private String createCustomer(Projection manager, String key) throws Exception {
        return JsonPath.read(mockMvc.perform(as(post("/users/customers"), manager)
                        .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"displayName\": \"고객 A\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString(), "$.data.publicId");
    }

    private static MockHttpServletRequestBuilder create(Projection manager, String customerId) {
        return as(post("/relations"), manager).contentType(MediaType.APPLICATION_JSON)
                .content("{\"customerPublicId\": \"" + customerId + "\"}");
    }

    private static MockHttpServletRequestBuilder terminate(String path) {
        return patch(path + "/status").contentType(MediaType.APPLICATION_JSON).content("{\"status\": \"TERMINATED\"}");
    }

    /** 실제 가입 경로로 조직, 조직 키, 담당자를 만든다. */
    private Projection signUp() {
        UUID account = UUID.randomUUID();
        return projection.project(account, account.toString(), account + "@example.test", "담당자");
    }

    /** 같은 조직에 담당자를 더하는 제품 기능은 아직 없다. 가입한 담당자의 항목을 새 식별자로 옮겨 적는다. */
    private static Projection addColleague(Projection manager) {
        Projection colleague = new Projection(UUID.randomUUID(), UUID.randomUUID(), manager.organizationId());
        try (DynamoDbClient client = client(endpoint())) {
            for (List<String> keys : List.of(
                    List.of("ORG#" + manager.organizationId(), "MANAGER#" + manager.publicId(),
                            "ORG#" + manager.organizationId(), "MANAGER#" + colleague.publicId()),
                    List.of("PRINCIPAL#" + manager.externalAccountId(), "ENROLLMENT",
                            "PRINCIPAL#" + colleague.externalAccountId(), "ENROLLMENT"))) {
                Map<String, AttributeValue> item = new HashMap<>(client.getItem(get -> get.tableName("organization")
                        .key(Map.of("pk", AttributeValue.fromS(keys.get(0)), "sk", AttributeValue.fromS(keys.get(1)))))
                        .item());
                item.put("pk", AttributeValue.fromS(keys.get(2)));
                item.put("sk", AttributeValue.fromS(keys.get(3)));
                item.put("publicId", AttributeValue.fromS(colleague.publicId().toString()));
                item.computeIfPresent("externalAccountId",
                        (name, value) -> AttributeValue.fromS(colleague.externalAccountId().toString()));
                client.putItem(put -> put.tableName("organization").item(item));
            }
        }
        return colleague;
    }

    private static MockHttpServletRequestBuilder as(MockHttpServletRequestBuilder request, Projection manager) {
        return request
                .header("X-Gateway-Secret", "test-gateway-internal-secret")
                .header("X-User-Id", manager.externalAccountId().toString())
                .header("X-Organization-Id", manager.organizationId().toString())
                .header("X-Role", "MANAGER")
                .header("X-Public-Id", manager.publicId().toString());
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
