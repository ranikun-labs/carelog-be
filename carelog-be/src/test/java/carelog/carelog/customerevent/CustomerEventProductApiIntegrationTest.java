package carelog.carelog.customerevent;

import carelog.carelog.CarelogApplication;
import carelog.carelog.PostgreSqlTestContainerConfiguration;
import carelog.carelog.user.domain.User;
import carelog.carelog.user.domain.UserRepository;
import carelog.carelog.user.domain.UserRole;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(classes = CarelogApplication.class)
@ActiveProfiles("test")
@Import(PostgreSqlTestContainerConfiguration.class)
@AutoConfigureMockMvc
class CustomerEventProductApiIntegrationTest {

    private static final String GATEWAY_SECRET = "test-gateway-internal-secret";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    // No outer @Transactional: controller requests commit through their service transaction;
    // JdbcTemplate assertions read outside the JPA persistence context.
    @Test
    @DisplayName("CustomerEvent API는 canonical lifecycle, ownership, bounded list와 PATCH wire contract를 보존한다")
    void customerEventApi_preservesCanonicalContract() throws Exception {
        UUID organizationA = UUID.randomUUID();
        UUID organizationB = UUID.randomUUID();
        User customerA = saveCustomer(organizationA, "A 고객");
        User customerB = saveCustomer(organizationA, "B 고객");

        mockMvc.perform(withManager(post("/customer-events"), organizationA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "customerId": "%s",
                                  "status": "PLANNED",
                                  "scheduledAt": "2026-08-20T09:00:00+09:00"
                                }
                                """.formatted(customerB.getPublicId())))
                .andExpect(status().isCreated());

        String createBody = mockMvc.perform(withManager(post("/customer-events"), organizationA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "customerId": "%s",
                                  "status": "PLANNED",
                                  "scheduledAt": "2026-08-20T10:00:00+09:00",
                                  "descriptor": "상담",
                                  "note": "초기 메모",
                                  "overdue": true,
                                  "organizationId": "%s"
                                }
                                """.formatted(customerA.getPublicId(), organizationB)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.customerId").value(customerA.getPublicId().toString()))
                .andExpect(jsonPath("$.data.status").value("PLANNED"))
                .andExpect(jsonPath("$.data.scheduledAt").value("2026-08-20T10:00:00+09:00"))
                .andExpect(jsonPath("$.data.occurredAt").doesNotExist())
                .andExpect(jsonPath("$.data.overdue").doesNotExist())
                .andReturn().getResponse().getContentAsString();

        String eventId = com.jayway.jsonpath.JsonPath.read(createBody, "$.data.id");
        UUID eventPublicId = UUID.fromString(eventId);
        assertEventRow(eventPublicId, organizationA, customerA.getPublicId(), "PLANNED", "초기 메모");
        assertScheduledAt(eventPublicId, "2026-08-20T10:00:00+09:00");

        mockMvc.perform(withManager(get("/customer-events/" + eventId), organizationA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(eventId));
        mockMvc.perform(withManager(get("/customer-events/" + eventId), organizationB))
                .andExpect(status().isNotFound());

        // 아무 범위도 없는 workspace 전체 dump와 부분 범위는 거부한다.
        mockMvc.perform(withManager(get("/customer-events"), organizationA))
                .andExpect(status().isBadRequest());
        mockMvc.perform(withManager(get("/customer-events")
                        .param("from", "2026-08-01T00:00:00Z"), organizationA))
                .andExpect(status().isBadRequest());

        mockMvc.perform(withManager(get("/customer-events")
                        .param("from", "2026-08-01T00:00:00Z")
                        .param("to", "2026-08-31T23:59:59Z"), organizationA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data", hasSize(2)));

        // customerId와 기간을 함께 주면 limit 적용 전에 DB에서 고객을 좁힌다.
        mockMvc.perform(withManager(get("/customer-events")
                        .param("customerId", customerA.getPublicId().toString())
                        .param("from", "2026-08-01T00:00:00Z")
                        .param("to", "2026-08-31T23:59:59Z")
                        .param("limit", "1"), organizationA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data", hasSize(1)))
                .andExpect(jsonPath("$.data[0].customerId")
                        .value(customerA.getPublicId().toString()));

        // customer history는 server limit으로 bounded하며 상한을 넘기면 거부한다.
        mockMvc.perform(withManager(get("/customer-events")
                        .param("customerId", customerA.getPublicId().toString())
                        .param("limit", "50"), organizationA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data", hasSize(1)));
        mockMvc.perform(withManager(get("/customer-events")
                        .param("customerId", customerA.getPublicId().toString())
                        .param("limit", "101"), organizationA))
                .andExpect(status().isBadRequest());

        // absent note는 유지하고, present null descriptor는 clear한다.
        mockMvc.perform(withManager(patch("/customer-events/" + eventId), organizationA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"descriptor\":null,\"expectedRevision\":0}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.descriptor").doesNotExist())
                .andExpect(jsonPath("$.data.note").value("초기 메모"));
        assertEventRow(eventPublicId, organizationA, customerA.getPublicId(), "PLANNED", "초기 메모");

        mockMvc.perform(withManager(patch("/customer-events/" + eventId), organizationA)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"note\":\"누락\"}"))
                .andExpect(status().isConflict());
        // PLANNED event reschedule은 API 응답뿐 아니라 독립 JDBC 조회에서도 확인한다.
        mockMvc.perform(withManager(patch("/customer-events/" + eventId), organizationA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"scheduledAt\":\"2026-08-20T10:15:00+09:00\",\"note\":\"재예약 메모\",\"expectedRevision\":1}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.scheduledAt").value("2026-08-20T10:15:00+09:00"))
                .andExpect(jsonPath("$.data.note").value("재예약 메모"));
        String rescheduledGetBody = mockMvc.perform(withManager(get("/customer-events/" + eventId), organizationA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.note").value("재예약 메모"))
                .andReturn().getResponse().getContentAsString();
        assertTimestampInstant(
                rescheduledGetBody, "$.data.scheduledAt", "2026-08-20T10:15:00+09:00");
        assertEventRow(eventPublicId, organizationA, customerA.getPublicId(), "PLANNED", "재예약 메모");
        assertScheduledAt(eventPublicId, "2026-08-20T10:15:00+09:00");

        // 부동소수점·문자열 revision을 정수로 변환하지 않는다.
        mockMvc.perform(withManager(patch("/customer-events/" + eventId), organizationA)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"note\":\"변환 금지\",\"expectedRevision\":2.5}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(withManager(patch("/customer-events/" + eventId), organizationA)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"note\":\"변환 금지\",\"expectedRevision\":\"2\"}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(withManager(post("/customer-events/" + eventId + "/occur"), organizationA)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"occurredAt\":\"2026-08-20T10:30:00+09:00\",\"expectedRevision\":2.5}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(withManager(post("/customer-events/" + eventId + "/cancel"), organizationA)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"expectedRevision\":2.5}"))
                .andExpect(status().isBadRequest());

        // 메모와 일정 필드를 함께 보낸 오래된 화면은 어느 필드도 바꾸지 못한다.
        mockMvc.perform(withManager(patch("/customer-events/" + eventId), organizationA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"descriptor\":\"이전 목적\",\"scheduledAt\":\"2026-08-21T10:00:00+09:00\",\"note\":\"이전 메모\",\"expectedRevision\":0}"))
                .andExpect(status().isConflict());
        mockMvc.perform(withManager(patch("/customer-events/" + eventId), organizationA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"descriptor\":\"누락 revision\"}"))
                .andExpect(status().isConflict());
        mockMvc.perform(withManager(post("/customer-events/" + eventId + "/occur"), organizationA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"occurredAt\":\"2026-08-20T10:30:00+09:00\"}"))
                .andExpect(status().isConflict());
        mockMvc.perform(withManager(post("/customer-events/" + eventId + "/occur"), organizationA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"occurredAt\":\"2026-08-20T10:30:00+09:00\",\"expectedRevision\":0}"))
                .andExpect(status().isConflict());
        mockMvc.perform(withManager(post("/customer-events/" + eventId + "/cancel"), organizationA))
                .andExpect(status().isConflict());
        mockMvc.perform(withManager(post("/customer-events/" + eventId + "/cancel"), organizationA)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"expectedRevision\":0}"))
                .andExpect(status().isConflict());
        mockMvc.perform(withManager(get("/customer-events/" + eventId), organizationA))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.descriptor").doesNotExist())
                .andExpect(jsonPath("$.data.note").value("재예약 메모"))
                .andExpect(jsonPath("$.data.revision").value(2));
        assertScheduledAt(eventPublicId, "2026-08-20T10:15:00+09:00");

        // PLANNED lifecycle에서 occurredAt 직접 수정과 scheduledAt clear는 거부한다.
        mockMvc.perform(withManager(patch("/customer-events/" + eventId), organizationA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"occurredAt\":\"2026-08-20T11:00:00+09:00\"}"))
                .andExpect(status().isConflict());
        mockMvc.perform(withManager(patch("/customer-events/" + eventId), organizationA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"scheduledAt\":null,\"expectedRevision\":2}"))
                .andExpect(status().isBadRequest());

        String occurredBody = mockMvc.perform(withManager(post("/customer-events/" + eventId + "/occur"), organizationA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"occurredAt\":\"2026-08-20T10:30:00+09:00\",\"expectedRevision\":2}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("OCCURRED"))
                .andExpect(jsonPath("$.data.occurredAt").value("2026-08-20T10:30:00+09:00"))
                .andReturn().getResponse().getContentAsString();
        assertTimestampInstant(occurredBody, "$.data.scheduledAt", "2026-08-20T10:15:00+09:00");
        String occurredGetBody = mockMvc.perform(withManager(get("/customer-events/" + eventId), organizationA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("OCCURRED"))
                .andReturn().getResponse().getContentAsString();
        assertTimestampInstant(
                occurredGetBody, "$.data.scheduledAt", "2026-08-20T10:15:00+09:00");
        assertTimestampInstant(
                occurredGetBody, "$.data.occurredAt", "2026-08-20T10:30:00+09:00");
        assertEventRow(eventPublicId, organizationA, customerA.getPublicId(), "OCCURRED", "재예약 메모");
        assertScheduledAt(eventPublicId, "2026-08-20T10:15:00+09:00");
        assertOccurredAt(eventPublicId, "2026-08-20T10:30:00+09:00");

        mockMvc.perform(withManager(post("/customer-events/" + eventId + "/cancel"), organizationA))
                .andExpect(status().isConflict());

        mockMvc.perform(withRole(get("/customer-events/" + eventId), organizationA, "USER"))
                .andExpect(status().isForbidden());
        mockMvc.perform(withManager(patch("/customer-events/" + eventId), organizationB)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"note\":\"침범\"}"))
                .andExpect(status().isNotFound());
        assertEventRow(eventPublicId, organizationA, customerA.getPublicId(), "OCCURRED", "재예약 메모");
        assertOccurredAt(eventPublicId, "2026-08-20T10:30:00+09:00");
    }

    @Test
    @DisplayName("CustomerEvent 요청 본문이 JSON null이면 500 대신 잘못된 요청으로 거부한다")
    void requestBodies_null_returnBadRequest() throws Exception {
        UUID organizationId = UUID.randomUUID();
        User customer = saveCustomer(organizationId, "본문 검증 고객");

        mockMvc.perform(withManager(post("/customer-events"), organizationId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("null"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.message").isNotEmpty());

        String createBody = mockMvc.perform(withManager(post("/customer-events"), organizationId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "customerId": "%s",
                                  "status": "PLANNED",
                                  "scheduledAt": "2026-08-20T10:00:00+09:00"
                                }
                                """.formatted(customer.getPublicId())))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        String eventId = com.jayway.jsonpath.JsonPath.read(createBody, "$.data.id");

        mockMvc.perform(withManager(patch("/customer-events/" + eventId), organizationId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("null"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.message").isNotEmpty());

        mockMvc.perform(withManager(post("/customer-events/" + eventId + "/occur"), organizationId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("null"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.message").isNotEmpty());
    }

    @Test
    @DisplayName("Spring binding과 JSON parsing 실패는 safe 400 envelope로 응답한다")
    void malformedInput_returnsSafeBadRequestEnvelope() throws Exception {
        UUID organizationId = UUID.randomUUID();

        mockMvc.perform(withManager(get("/customer-events/not-a-uuid"), organizationId))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.message").isNotEmpty());

        mockMvc.perform(withManager(get("/customer-events")
                        .param("customerId", "not-a-uuid"), organizationId))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.message").isNotEmpty());

        mockMvc.perform(withManager(get("/customer-events")
                        .param("customerId", UUID.randomUUID().toString())
                        .param("limit", "not-a-number"), organizationId))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.message").isNotEmpty());

        mockMvc.perform(withManager(post("/customer-events"), organizationId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.message").isNotEmpty());
    }

    @Test
    @DisplayName("immediate OCCURRED와 CANCELLED 성공 surface를 직접 제공한다")
    void lifecycleCreationAndCancellation_succeed() throws Exception {
        UUID organizationId = UUID.randomUUID();
        User customer = saveCustomer(organizationId, "생명주기 고객");

        mockMvc.perform(withManager(post("/customer-events"), organizationId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "customerId": "%s",
                                  "status": "OCCURRED",
                                  "occurredAt": "2026-08-20T09:30:00+09:00"
                                }
                                """.formatted(customer.getPublicId())))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.status").value("OCCURRED"))
                .andExpect(jsonPath("$.data.scheduledAt").doesNotExist())
                .andExpect(jsonPath("$.data.occurredAt").value("2026-08-20T09:30:00+09:00"));

        String plannedBody = mockMvc.perform(withManager(post("/customer-events"), organizationId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "customerId": "%s",
                                  "status": "PLANNED",
                                  "scheduledAt": "2026-08-20T10:00:00+09:00"
                                }
                                """.formatted(customer.getPublicId())))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        String plannedEventId = com.jayway.jsonpath.JsonPath.read(plannedBody, "$.data.id");

        UUID plannedPublicId = UUID.fromString(plannedEventId);
        assertEventRow(plannedPublicId, organizationId, customer.getPublicId(), "PLANNED", null);
        assertScheduledAt(plannedPublicId, "2026-08-20T10:00:00+09:00");

        String cancellationBody = mockMvc.perform(withManager(post("/customer-events/" + plannedEventId + "/cancel"), organizationId).contentType(MediaType.APPLICATION_JSON).content("{\"expectedRevision\":0}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("CANCELLED"))
                .andExpect(jsonPath("$.data.occurredAt").doesNotExist())
                .andReturn().getResponse().getContentAsString();
        assertTimestampInstant(
                cancellationBody, "$.data.scheduledAt", "2026-08-20T10:00:00+09:00");
        mockMvc.perform(withManager(get("/customer-events/" + plannedEventId), organizationId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("CANCELLED"));
        assertEventRow(plannedPublicId, organizationId, customer.getPublicId(), "CANCELLED", null);
        assertScheduledAt(plannedPublicId, "2026-08-20T10:00:00+09:00");
    }

    @Test
    @DisplayName("foreign Customer와 Event는 모든 보강 surface에서 404로 은닉한다")
    void foreignOwnership_isConcealedAcrossCreateListOccurAndCancel() throws Exception {
        UUID organizationA = UUID.randomUUID();
        UUID organizationB = UUID.randomUUID();
        User foreignCustomer = saveCustomer(organizationB, "외부 조직 고객");

        mockMvc.perform(withManager(post("/customer-events"), organizationA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "customerId": "%s",
                                  "status": "PLANNED",
                                  "scheduledAt": "2026-08-20T10:00:00+09:00"
                                }
                                """.formatted(foreignCustomer.getPublicId())))
                .andExpect(status().isNotFound());

        String foreignEventBody = mockMvc.perform(withManager(post("/customer-events"), organizationB)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "customerId": "%s",
                                  "status": "PLANNED",
                                  "scheduledAt": "2026-08-20T10:00:00+09:00"
                                }
                                """.formatted(foreignCustomer.getPublicId())))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        String foreignEventId = com.jayway.jsonpath.JsonPath.read(foreignEventBody, "$.data.id");

        mockMvc.perform(withManager(get("/customer-events")
                        .param("customerId", foreignCustomer.getPublicId().toString()), organizationA))
                .andExpect(status().isNotFound());
        mockMvc.perform(withManager(get("/customer-events")
                        .param("from", "2026-08-01T00:00:00Z")
                        .param("to", "2026-08-31T23:59:59Z"), organizationA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[*].customerId",
                        not(hasItem(foreignCustomer.getPublicId().toString()))));

        mockMvc.perform(withManager(post("/customer-events/" + foreignEventId + "/occur"), organizationA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"occurredAt\":\"2026-08-20T10:30:00+09:00\"}"))
                .andExpect(status().isNotFound());
        mockMvc.perform(withManager(post("/customer-events/" + foreignEventId + "/cancel"), organizationA))
                .andExpect(status().isNotFound());
        UUID foreignEventPublicId = UUID.fromString(foreignEventId);
        assertEventRow(foreignEventPublicId, organizationB, foreignCustomer.getPublicId(), "PLANNED", null);
        assertScheduledAt(foreignEventPublicId, "2026-08-20T10:00:00+09:00");
    }

    @Test
    @DisplayName("Gateway Secret이 없으면 403이고 사용자 식별이 없으면 401로 CustomerEvent API를 차단한다")
    void gatewayAuthenticationFailures_return403And401() throws Exception {
        UUID organizationId = UUID.randomUUID();

        mockMvc.perform(get("/customer-events")
                        .param("customerId", UUID.randomUUID().toString())
                        .param("limit", "1")
                        .header("X-User-Id", UUID.randomUUID().toString())
                        .header("X-Organization-Id", organizationId.toString())
                        .header("X-Role", "MANAGER")
                        .header("X-Public-Id", UUID.randomUUID().toString()))
                .andExpect(status().isForbidden());

        mockMvc.perform(withoutUserHeader(
                        get("/customer-events")
                                .param("customerId", UUID.randomUUID().toString())
                                .param("limit", "1"), organizationId))
                .andExpect(status().isUnauthorized());
    }

    private void assertEventRow(
            UUID eventId, UUID organizationId, UUID customerPublicId, String status, String note) {
        Map<String, Object> row = jdbcTemplate.queryForMap("""
                select event.organization_id, event.status, event.note,
                       customer.public_id as customer_public_id
                from customer_events event
                join users customer on customer.id = event.customer_id
                where event.public_id = ?
                """, eventId);
        assertThat(row.get("organization_id")).isEqualTo(organizationId);
        assertThat(row.get("customer_public_id")).isEqualTo(customerPublicId);
        assertThat(row.get("status")).isEqualTo(status);
        if (note == null) {
            assertThat(row.get("note")).isNull();
        } else {
            assertThat(row.get("note")).isEqualTo(note);
        }
    }

    private void assertScheduledAt(UUID eventId, String timestamp) {
        Boolean matches = jdbcTemplate.queryForObject("""
                select scheduled_at = cast(? as timestamptz)
                from customer_events
                where public_id = ?
                """, Boolean.class, timestamp, eventId);
        assertThat(matches).isTrue();
    }

    private void assertOccurredAt(UUID eventId, String timestamp) {
        Boolean matches = jdbcTemplate.queryForObject("""
                select occurred_at = cast(? as timestamptz)
                from customer_events
                where public_id = ?
                """, Boolean.class, timestamp, eventId);
        assertThat(matches).isTrue();
    }

    private void assertTimestampInstant(String responseBody, String jsonPath, String expectedTimestamp) {
        String actualTimestamp = com.jayway.jsonpath.JsonPath.read(responseBody, jsonPath);
        assertThat(OffsetDateTime.parse(actualTimestamp).toInstant())
                .isEqualTo(OffsetDateTime.parse(expectedTimestamp).toInstant());
    }

    private User saveCustomer(UUID organizationId, String name) {
        User customer = User.builder().name(name).role(UserRole.CUSTOMER).build();
        customer.assignOrganization(organizationId);
        return userRepository.saveAndFlush(customer);
    }

    private MockHttpServletRequestBuilder withManager(
            MockHttpServletRequestBuilder request, UUID organizationId) {
        return withRole(request, organizationId, "MANAGER");
    }

    private MockHttpServletRequestBuilder withoutUserHeader(
            MockHttpServletRequestBuilder request, UUID organizationId) {
        return request
                .header("X-Gateway-Secret", GATEWAY_SECRET)
                .header("X-Organization-Id", organizationId.toString())
                .header("X-Role", "MANAGER")
                .header("X-Public-Id", UUID.randomUUID().toString());
    }

    private MockHttpServletRequestBuilder withRole(
            MockHttpServletRequestBuilder request, UUID organizationId, String role) {
        return request
                .header("X-Gateway-Secret", GATEWAY_SECRET)
                .header("X-User-Id", UUID.randomUUID().toString())
                .header("X-Organization-Id", organizationId.toString())
                .header("X-Role", role)
                .header("X-Public-Id", UUID.randomUUID().toString());
    }
}
