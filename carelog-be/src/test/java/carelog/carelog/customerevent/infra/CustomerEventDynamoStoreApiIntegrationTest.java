package carelog.carelog.customerevent.infra;

import carelog.carelog.CarelogApplication;
import carelog.carelog.PostgreSqlTestContainerConfiguration;
import carelog.carelog.common.crypto.OrganizationKeys;
import carelog.carelog.user.domain.User;
import carelog.carelog.user.domain.UserRepository;
import carelog.carelog.user.domain.UserRole;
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
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 저장소만 DynamoDB로 바꿔도 일정 API 동작이 같고, 고객 생성용 멱등 기록은 PostgreSQL에 남는지 확인한다.
 * 애플리케이션을 실제 설정으로 띄우므로 어댑터·AOP·클라이언트 구성도 함께 검증된다.
 */
@SpringBootTest(classes = CarelogApplication.class)
@ActiveProfiles("test")
@Import(PostgreSqlTestContainerConfiguration.class)
@AutoConfigureMockMvc
@DirtiesContext
class CustomerEventDynamoStoreApiIntegrationTest {

    private static final LocalCustomerEventTable TABLE = new LocalCustomerEventTable();
    private static final String KEY_TABLE = "carelog-organization-key-it";
    private static final UUID MANAGER_ACCOUNT = UUID.randomUUID();

    @Autowired private MockMvc mockMvc;
    @Autowired private UserRepository userRepository;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private OrganizationKeys organizationKeys;

    @DynamicPropertySource
    static void dynamoDbStore(DynamicPropertyRegistry registry) {
        // SDK 기본 자격 증명 체인에 DynamoDB Local용 더미 값을 준다.
        System.setProperty("aws.accessKeyId", "local");
        System.setProperty("aws.secretAccessKey", "local");
        registry.add("carelog.customer-event.store", () -> "dynamodb");
        registry.add("carelog.customer-event.dynamodb.table-name", () -> TABLE.name);
        registry.add("carelog.customer-event.dynamodb.region", () -> "us-east-1");
        registry.add("carelog.customer-event.dynamodb.endpoint", TABLE::endpoint);
        createKeyTable();
        registry.add("carelog.organization-key.store", () -> "dynamodb");
        registry.add("carelog.organization-key.dynamodb.table-name", () -> KEY_TABLE);
        registry.add("carelog.organization-key.dynamodb.region", () -> "us-east-1");
        registry.add("carelog.organization-key.dynamodb.endpoint", TABLE::endpoint);
        byte[] wrappingKey = new byte[32];
        new SecureRandom().nextBytes(wrappingKey);
        registry.add("carelog.organization-key.local.wrapping-key",
                () -> Base64.getEncoder().encodeToString(wrappingKey));
    }

    private static void createKeyTable() {
        TABLE.client.createTable(request -> request.tableName(KEY_TABLE).billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(
                        AttributeDefinition.builder().attributeName("pk").attributeType(ScalarAttributeType.S).build(),
                        AttributeDefinition.builder().attributeName("sk").attributeType(ScalarAttributeType.S).build())
                .keySchema(
                        KeySchemaElement.builder().attributeName("pk").keyType(KeyType.HASH).build(),
                        KeySchemaElement.builder().attributeName("sk").keyType(KeyType.RANGE).build()));
    }

    @AfterAll
    static void stop() {
        System.clearProperty("aws.accessKeyId");
        System.clearProperty("aws.secretAccessKey");
        TABLE.close();
    }

    @Test
    void 일정_API가_DynamoDB_저장소에서도_같은_계약을_지킨다() throws Exception {
        UUID org = UUID.randomUUID();
        organizationKeys.createFirst(org);
        UUID customerId = saveCustomer(org);
        String body = """
                {"customerId": "%s", "status": "PLANNED", "scheduledAt": "2026-08-20T10:00:00+09:00",
                 "descriptor": "상담", "note": "메모"}
                """.formatted(customerId);

        String first = mockMvc.perform(create(org, "k", body)).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        String eventId = JsonPath.read(first, "$.data.id");
        mockMvc.perform(create(org, "k", body)).andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.id").value(eventId))
                .andExpect(jsonPath("$.data.customerId").value(customerId.toString()));
        mockMvc.perform(create(org, "k", body.replace("상담", "재상담"))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.data.code").value("idempotency_key_reused"));
        // 없는 고객은 404이고 키를 남기지 않는다
        mockMvc.perform(create(org, "k2", body.replace(customerId.toString(), UUID.randomUUID().toString())))
                .andExpect(status().isNotFound());
        mockMvc.perform(create(org, "k2", body.replace("20T10", "21T10"))).andExpect(status().isCreated());

        mockMvc.perform(manager(patch("/customer-events/" + eventId), org)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"scheduledAt\": \"2026-08-22T10:00:00+09:00\", \"note\": null}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.descriptor").value("상담"))
                .andExpect(jsonPath("$.data.note").doesNotExist());
        // 시각을 바꾸면 기간 목록의 위치도 함께 바뀐다
        mockMvc.perform(manager(get("/customer-events"), org)
                        .param("from", "2026-08-20T00:00:00Z").param("to", "2026-08-23T00:00:00Z"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data", hasSize(2)))
                .andExpect(jsonPath("$.data[1].id").value(eventId));
        mockMvc.perform(manager(get("/customer-events"), org).param("customerId", customerId.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data", hasSize(2)));
        mockMvc.perform(manager(get("/customer-events/" + eventId), UUID.randomUUID()))
                .andExpect(status().isNotFound());

        assertThat(count("customer_events", org)).isZero();
        assertThat(count("idempotency_records", org)).isZero();
    }

    @Test
    void 고객_생성용_멱등_기록은_PostgreSQL에_남는다() throws Exception {
        UUID org = UUID.randomUUID();

        mockMvc.perform(manager(post("/users/customers"), org).header("Idempotency-Key", "k")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"displayName\": \"고객 A\"}"))
                .andExpect(status().isCreated());

        assertThat(count("idempotency_records", org)).isEqualTo(1);
    }

    private MockHttpServletRequestBuilder create(UUID org, String key, String body) {
        return manager(post("/customer-events"), org).header("Idempotency-Key", key)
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

    private UUID saveCustomer(UUID org) {
        User customer = User.builder().name("고객").role(UserRole.CUSTOMER).build();
        customer.assignOrganization(org);
        return userRepository.saveAndFlush(customer).getPublicId();
    }

    private Integer count(String table, UUID org) {
        return jdbcTemplate.queryForObject(
                "select count(*) from " + table + " where organization_id = ?", Integer.class, org);
    }
}
