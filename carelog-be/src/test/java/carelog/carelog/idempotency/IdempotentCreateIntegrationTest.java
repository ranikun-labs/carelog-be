package carelog.carelog.idempotency;

import carelog.carelog.CarelogApplication;
import carelog.carelog.PostgreSqlTestContainerConfiguration;
import carelog.carelog.common.idempotency.IdempotencyRecordRepository;
import carelog.carelog.user.domain.User;
import carelog.carelog.user.domain.UserRepository;
import carelog.carelog.user.domain.UserRole;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.UUID;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * RPL-255: POST /users/customers, POST /customer-events의 Idempotency-Key 계약 통합 검증.
 * 실제 PostgreSQL(Testcontainers) 대상이므로 CI에서 실행된다.
 */
@SpringBootTest(classes = CarelogApplication.class)
@ActiveProfiles("test")
@Import(PostgreSqlTestContainerConfiguration.class)
@AutoConfigureMockMvc
class IdempotentCreateIntegrationTest {

    private static final String GATEWAY_SECRET = "test-gateway-internal-secret";
    // 멱등 범위는 매니저 계정 단위이므로 같은 키 재요청은 같은 계정이어야 한다.
    private static final UUID MANAGER_ACCOUNT = UUID.fromString("11111111-2222-3333-4444-555555555555");
    private static final String CUSTOMER_BODY = "{\"displayName\": \"고객 A\", \"customerMemo\": \"메모\"}";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoSpyBean
    private IdempotencyRecordRepository idempotencyRecordRepository;

    // 테스트는 외부 @Transactional 없이 실행한다. 각 요청은 자체 트랜잭션으로 커밋/롤백된다.

    @Test
    @DisplayName("고객: 같은 키 + 같은 본문 재요청은 같은 고객을 201로 반환하고 1건만 남긴다")
    void customer_sameKeySameBody_replaysSameResource() throws Exception {
        UUID organization = UUID.randomUUID();
        String key = "cust-" + UUID.randomUUID();

        String first = createCustomer(organization, key, CUSTOMER_BODY).andExpect(status().isCreated()).andReturn()
                .getResponse().getContentAsString();
        String second = createCustomer(organization, key, CUSTOMER_BODY).andExpect(status().isCreated()).andReturn()
                .getResponse().getContentAsString();

        assertThat(JsonPath.<String>read(second, "$.data.publicId"))
                .isEqualTo(JsonPath.<String>read(first, "$.data.publicId"));
        assertThat(countCustomers(organization)).isEqualTo(1);
    }

    @Test
    @DisplayName("고객: 같은 키 + 다른 본문은 409 idempotency_key_reused이고 고객을 만들지 않는다")
    void customer_sameKeyDifferentBody_isConflict() throws Exception {
        UUID organization = UUID.randomUUID();
        String key = "cust-" + UUID.randomUUID();
        createCustomer(organization, key, CUSTOMER_BODY).andExpect(status().isCreated());

        createCustomer(organization, key, "{\"displayName\": \"다른 고객\"}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.data.code").value("idempotency_key_reused"));

        assertThat(countCustomers(organization)).isEqualTo(1);
    }

    @Test
    @DisplayName("고객·이벤트: Idempotency-Key가 없거나 여러 개거나 형식이 잘못되면 400이다")
    void missingOrInvalidKey_isBadRequest() throws Exception {
        UUID organization = UUID.randomUUID();
        UUID customerId = saveCustomer(organization).getPublicId();

        mockMvc.perform(withManager(post("/users/customers"), organization)
                        .contentType(MediaType.APPLICATION_JSON).content(CUSTOMER_BODY))
                .andExpect(status().isBadRequest());
        createCustomer(organization, "bad key!", CUSTOMER_BODY).andExpect(status().isBadRequest());
        mockMvc.perform(withManager(post("/users/customers"), organization)
                        .header("Idempotency-Key", "k1").header("Idempotency-Key", "k2")
                        .contentType(MediaType.APPLICATION_JSON).content(CUSTOMER_BODY))
                .andExpect(status().isBadRequest());
        mockMvc.perform(withManager(post("/customer-events"), organization)
                        .contentType(MediaType.APPLICATION_JSON).content(eventBody(customerId, "PLANNED")))
                .andExpect(status().isBadRequest());

        assertThat(countCustomers(organization)).isEqualTo(1);
        assertThat(countKeyRecords(organization)).isZero();
    }

    @Test
    @DisplayName("동시 2건(같은 키·같은 본문)은 고객 1건만 만들고 두 응답이 같은 ID를 가진다")
    void customer_concurrentSameKey_createsOnce() throws Exception {
        UUID organization = UUID.randomUUID();
        String key = "cust-" + UUID.randomUUID();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Callable<String> call = () -> {
                start.await();
                MvcResult result = createCustomer(organization, key, CUSTOMER_BODY).andReturn();
                assertThat(result.getResponse().getStatus()).isEqualTo(201);
                return result.getResponse().getContentAsString();
            };
            Future<String> a = executor.submit(call);
            Future<String> b = executor.submit(call);
            start.countDown();
            assertThat(JsonPath.<String>read(a.get(), "$.data.publicId"))
                    .isEqualTo(JsonPath.<String>read(b.get(), "$.data.publicId"));
        } finally {
            executor.shutdownNow();
        }
        assertThat(countCustomers(organization)).isEqualTo(1);
        assertThat(countKeyRecords(organization)).isEqualTo(1);
    }

    @Test
    @DisplayName("동시 2건(같은 키·다른 본문)은 한 건만 생성되고 다른 쪽은 409다")
    void customer_concurrentSameKeyDifferentBody_onlyOneWins() throws Exception {
        UUID organization = UUID.randomUUID();
        String key = "cust-" + UUID.randomUUID();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> a = executor.submit(() -> {
                start.await();
                return createCustomer(organization, key, CUSTOMER_BODY).andReturn().getResponse().getStatus();
            });
            Future<Integer> b = executor.submit(() -> {
                start.await();
                return createCustomer(organization, key, "{\"displayName\": \"다른 고객\"}")
                        .andReturn().getResponse().getStatus();
            });
            start.countDown();
            assertThat(List.of(a.get(), b.get())).containsExactlyInAnyOrder(201, 409);
        } finally {
            executor.shutdownNow();
        }
        assertThat(countCustomers(organization)).isEqualTo(1);
    }

    @Test
    @DisplayName("커밋 전 실패하면 리소스도 키도 남지 않아 같은 키로 재시도할 수 있다")
    void failureBeforeCommit_leavesNoTrace() throws Exception {
        UUID organization = UUID.randomUUID();
        String key = "cust-" + UUID.randomUUID();
        doThrow(new IllegalStateException("simulated failure before commit"))
                .when(idempotencyRecordRepository).saveAndFlush(any());

        createCustomer(organization, key, CUSTOMER_BODY).andExpect(status().isInternalServerError());
        // Spring Data 프록시는 doCallRealMethod를 쓸 수 없어 스텁을 지워 실제 위임으로 되돌린다.
        org.mockito.Mockito.reset(idempotencyRecordRepository);
        assertThat(countCustomers(organization)).isZero();
        assertThat(countKeyRecords(organization)).isZero();

        createCustomer(organization, key, CUSTOMER_BODY).andExpect(status().isCreated());
        assertThat(countCustomers(organization)).isEqualTo(1);
        assertThat(countKeyRecords(organization)).isEqualTo(1);
    }

    @Test
    @DisplayName("다른 조직이 같은 키를 써도 독립적으로 생성된다")
    void sameKeyInOtherOrganization_isIndependent() throws Exception {
        String key = "cust-" + UUID.randomUUID();
        UUID orgA = UUID.randomUUID();
        UUID orgB = UUID.randomUUID();

        String a = createCustomer(orgA, key, CUSTOMER_BODY).andExpect(status().isCreated()).andReturn()
                .getResponse().getContentAsString();
        String b = createCustomer(orgB, key, CUSTOMER_BODY).andExpect(status().isCreated()).andReturn()
                .getResponse().getContentAsString();

        assertThat(JsonPath.<String>read(a, "$.data.publicId"))
                .isNotEqualTo(JsonPath.<String>read(b, "$.data.publicId"));
    }

    @Test
    @DisplayName("재생 대상 고객이 삭제됐으면 같은 키 재요청은 404다")
    void replayAfterCustomerDeleted_isNotFound() throws Exception {
        UUID organization = UUID.randomUUID();
        String key = "cust-" + UUID.randomUUID();
        String created = createCustomer(organization, key, CUSTOMER_BODY).andReturn().getResponse().getContentAsString();
        String publicId = JsonPath.read(created, "$.data.publicId");

        jdbcTemplate.update("update users set deleted_at = now() where public_id = ?", UUID.fromString(publicId));

        createCustomer(organization, key, CUSTOMER_BODY).andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("고객 이벤트: 같은 키 재요청은 같은 이벤트를 201로 반환하고, 대상이 삭제되면 404다")
    void customerEvent_replayAndDeletedTarget() throws Exception {
        UUID organization = UUID.randomUUID();
        UUID customerId = saveCustomer(organization).getPublicId();
        String key = "evt-" + UUID.randomUUID();
        String body = eventBody(customerId, "PLANNED");

        String first = createEvent(organization, key, body).andExpect(status().isCreated()).andReturn()
                .getResponse().getContentAsString();
        String second = createEvent(organization, key, body).andExpect(status().isCreated()).andReturn()
                .getResponse().getContentAsString();
        String eventId = JsonPath.read(first, "$.data.id");
        assertThat(JsonPath.<String>read(second, "$.data.id")).isEqualTo(eventId);

        createEvent(organization, key, eventBody(customerId, "OCCURRED"))
                .andExpect(status().isConflict());

        jdbcTemplate.update("delete from customer_events where public_id = ?", UUID.fromString(eventId));
        createEvent(organization, key, body).andExpect(status().isNotFound());
    }

    private org.springframework.test.web.servlet.ResultActions createCustomer(UUID organization, String key, String body)
            throws Exception {
        return mockMvc.perform(withManager(post("/users/customers"), organization)
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private org.springframework.test.web.servlet.ResultActions createEvent(UUID organization, String key, String body)
            throws Exception {
        return mockMvc.perform(withManager(post("/customer-events"), organization)
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private static String eventBody(UUID customerId, String status) {
        return "{\"customerId\": \"" + customerId + "\", \"status\": \"" + status + "\""
                + (status.equals("PLANNED") ? ", \"scheduledAt\": \"2026-08-20T10:00:00+09:00\"" : ", \"occurredAt\": \"2026-08-20T10:00:00+09:00\"")
                + ", \"descriptor\": \"상담\"}";
    }

    private User saveCustomer(UUID organization) {
        User customer = User.builder().name("고객").role(UserRole.CUSTOMER).build();
        customer.assignOrganization(organization);
        return userRepository.saveAndFlush(customer);
    }

    private Integer countCustomers(UUID organization) {
        return jdbcTemplate.queryForObject(
                "select count(*) from users where organization_id = ? and role = 'CUSTOMER' and deleted_at is null",
                Integer.class, organization);
    }

    private Integer countKeyRecords(UUID organization) {
        return jdbcTemplate.queryForObject(
                "select count(*) from idempotency_records where organization_id = ?", Integer.class, organization);
    }

    private MockHttpServletRequestBuilder withManager(MockHttpServletRequestBuilder request, UUID organization) {
        return request
                .header("X-Gateway-Secret", GATEWAY_SECRET)
                .header("X-User-Id", MANAGER_ACCOUNT.toString())
                .header("X-Organization-Id", organization.toString())
                .header("X-Role", "MANAGER")
                .header("X-Public-Id", UUID.randomUUID().toString());
    }
}
