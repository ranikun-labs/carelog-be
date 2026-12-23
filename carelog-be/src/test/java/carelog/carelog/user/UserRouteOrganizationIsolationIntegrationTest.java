package carelog.carelog.user;

import carelog.carelog.CarelogApplication;
import carelog.carelog.PostgreSqlTestContainerConfiguration;
import carelog.carelog.user.domain.ManagerType;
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
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * RPL-64 G1: /users/** 일반 경로는 서비스에 명시적 조직 조건이 없고 Hibernate Tenant Filter에만 의존한다.
 * 다른 조직 MANAGER가 대상 MANAGER를 조회·수정·삭제할 수 없음을 DB 상태까지 확인해 고정한다.
 */
@SpringBootTest(classes = CarelogApplication.class)
@ActiveProfiles("test")
@Import(PostgreSqlTestContainerConfiguration.class)
@AutoConfigureMockMvc
class UserRouteOrganizationIsolationIntegrationTest {

    private static final String GATEWAY_SECRET = "test-gateway-internal-secret";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    // 모든 요청은 FE 없이 MockMvc로 게이트웨이 신뢰 헤더(X-Gateway-Secret 등)만 붙여 직접 호출한다(검증 e).

    @Test
    @DisplayName("(a) 매니저는 자기 비밀번호를 바꿀 수 있고, 함께 보낸 전화·주소는 무시되며 저장된 값은 그대로다")
    void manager_canUpdateOwnAccount() throws Exception {
        UUID organizationA = UUID.randomUUID();
        User managerA = saveManager(organizationA, "own-" + suffix(), "own-" + suffix() + "@example.test");
        Object passwordBefore = managerRow(managerA.getPublicId()).get("password");

        mockMvc.perform(asManager(patch("/users/" + managerA.getPublicId()), organizationA, managerA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"phoneEncrypted": "own-phone", "addressEncrypted": "own-address", "password": "NewPassw0rd!"}
                                """))
                .andExpect(status().is2xxSuccessful());

        Map<String, Object> after = managerRow(managerA.getPublicId());
        assertThat(after.get("phone_encrypted")).isEqualTo("orig-phone");
        assertThat(after.get("address_encrypted")).isEqualTo("orig-address");
        assertThat(after.get("password")).isNotEqualTo(passwordBefore);
        assertThat(after.get("deleted_at")).isNull();
    }

    @Test
    @DisplayName("(b) 같은 조직의 다른 매니저는 대상 매니저를 수정·삭제할 수 없고 DB 행은 그대로다")
    void sameOrganizationOtherManager_cannotUpdateOrDeleteTargetManager() throws Exception {
        UUID organizationA = UUID.randomUUID();
        String suffix = suffix();
        User managerA = saveManager(organizationA, "same-a-" + suffix, "same-a-" + suffix + "@example.test");
        User managerA2 = saveManager(organizationA, "same-a2-" + suffix, "same-a2-" + suffix + "@example.test");
        Map<String, Object> before = managerRow(managerA.getPublicId());

        int patchStatus = mockMvc.perform(asManager(patch("/users/" + managerA.getPublicId()), organizationA, managerA2)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"phoneEncrypted": "hijacked-phone", "addressEncrypted": "hijacked-address", "password": "Hijacked1234!"}
                                """))
                .andReturn().getResponse().getStatus();
        int deleteStatus = mockMvc.perform(asManager(delete("/users/" + managerA.getPublicId()), organizationA, managerA2))
                .andReturn().getResponse().getStatus();
        System.out.println("RPL64_RESULT same-org other manager PATCH status=" + patchStatus
                + ", DELETE status=" + deleteStatus);

        Map<String, Object> after = managerRow(managerA.getPublicId());
        System.out.println("RPL64_RESULT same-org target row unchanged=" + after.equals(before)
                + ", deleted_at=" + after.get("deleted_at"));

        // 계약(RPL-465): 남의 계정은 같은 조직이어도 존재를 숨기는 404이고 대상 행은 불변이어야 한다.
        assertThat(patchStatus).as("PATCH status").isEqualTo(404);
        assertThat(deleteStatus).as("DELETE status").isEqualTo(404);
        assertThat(after.get("password")).isEqualTo(before.get("password"));
        assertThat(after).isEqualTo(before);
        assertThat(after.get("deleted_at")).isNull();
    }

    @Test
    @DisplayName("(c) 다른 조직 매니저는 대상 매니저를 이메일·userId 조회, 수정, 삭제할 수 없고 DB 행은 그대로다")
    void otherOrganizationManager_cannotReadUpdateOrDeleteTargetManager() throws Exception {
        UUID organizationA = UUID.randomUUID();
        UUID organizationB = UUID.randomUUID();
        String suffix = suffix();
        User managerA = saveManager(organizationA, "iso-a-" + suffix, "iso-a-" + suffix + "@example.test");
        User managerB = saveManager(organizationB, "iso-b-" + suffix, "iso-b-" + suffix + "@example.test");
        Map<String, Object> before = managerRow(managerA.getPublicId());

        int emailStatus = mockMvc.perform(asManager(get("/users/email/" + managerA.getEmail()), organizationB, managerB))
                .andReturn().getResponse().getStatus();
        int userIdStatus = mockMvc.perform(asManager(get("/users/user-id/" + managerA.getUserId()), organizationB, managerB))
                .andReturn().getResponse().getStatus();
        int patchStatus = mockMvc.perform(asManager(patch("/users/" + managerA.getPublicId()), organizationB, managerB)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"phoneEncrypted": "hijacked-phone", "addressEncrypted": "hijacked-address"}
                                """))
                .andReturn().getResponse().getStatus();
        int deleteStatus = mockMvc.perform(asManager(delete("/users/" + managerA.getPublicId()), organizationB, managerB))
                .andReturn().getResponse().getStatus();
        System.out.println("RPL64_RESULT cross-org GET email=" + emailStatus + ", GET user-id=" + userIdStatus
                + ", PATCH=" + patchStatus + ", DELETE=" + deleteStatus);

        assertThat(is2xx(emailStatus)).as("GET email" + " status=" + emailStatus).isFalse();
        assertThat(is2xx(userIdStatus)).as("GET user-id" + " status=" + userIdStatus).isFalse();
        assertThat(patchStatus).as("PATCH").isEqualTo(404);
        assertThat(deleteStatus).as("DELETE").isEqualTo(404);
        assertThat(managerRow(managerA.getPublicId())).isEqualTo(before);
        assertThat(managerRow(managerA.getPublicId()).get("deleted_at")).isNull();

        // 대조군: 자기 조직 자신 조회는 성공한다(테스트 구성이 전부 거부를 내는 것이 아님을 증명).
        mockMvc.perform(asManager(get("/users/email/" + managerB.getEmail()), organizationB, managerB))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.publicId").value(managerB.getPublicId().toString()));
    }

    @Test
    @DisplayName("(d) 회귀: 매니저의 고객 API 생성·목록은 계속 동작한다")
    void manager_customerApiStillWorks() throws Exception {
        UUID organizationA = UUID.randomUUID();
        User managerA = saveManager(organizationA, "cust-" + suffix(), "cust-" + suffix() + "@example.test");

        mockMvc.perform(asManager(post("/users/customers"), organizationA, managerA)
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"displayName": "RPL64 합성 고객", "customerMemo": "메모"}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.displayName").value("RPL64 합성 고객"));

        mockMvc.perform(asManager(get("/users/customers"), organizationA, managerA))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("(e) RPL-476: 같은 조직 다른 매니저는 이메일 조회로 대상 매니저를 404로만 받고 개인정보가 노출되지 않는다")
    void sameOrganizationOtherManager_emailLookupIsNotFoundWithoutLeakingTarget() throws Exception {
        UUID organizationA = UUID.randomUUID();
        String suffix = suffix();
        User managerA = saveManagerWithPii(organizationA, "lk-a-" + suffix, "lk-a-" + suffix + "@example.test", "010-1111-2222");
        User managerA2 = saveManager(organizationA, "lk-a2-" + suffix, "lk-a2-" + suffix + "@example.test");

        MvcResult result = mockMvc.perform(asManager(get("/users/email/" + managerA.getEmail()), organizationA, managerA2))
                .andReturn();

        assertThat(result.getResponse().getStatus()).as("GET email status").isEqualTo(404);
        assertNoTargetLeak(result, managerA.getEmail(), "010-1111-2222");
    }

    @Test
    @DisplayName("(f) RPL-476: 같은 조직 다른 매니저는 userId 조회로 대상 매니저를 404로만 받고 개인정보가 노출되지 않는다")
    void sameOrganizationOtherManager_userIdLookupIsNotFoundWithoutLeakingTarget() throws Exception {
        UUID organizationA = UUID.randomUUID();
        String suffix = suffix();
        User managerA = saveManagerWithPii(organizationA, "lu-a-" + suffix, "lu-a-" + suffix + "@example.test", "010-3333-4444");
        User managerA2 = saveManager(organizationA, "lu-a2-" + suffix, "lu-a2-" + suffix + "@example.test");

        MvcResult result = mockMvc.perform(asManager(get("/users/user-id/" + managerA.getUserId()), organizationA, managerA2))
                .andReturn();

        assertThat(result.getResponse().getStatus()).as("GET user-id status").isEqualTo(404);
        assertNoTargetLeak(result, managerA.getEmail(), "010-3333-4444");
    }

    @Test
    @DisplayName("(g) RPL-476: 본인 계정은 이메일·userId 두 경로 모두 200으로 받고, 저장된 전화·주소는 응답에 없다")
    void self_lookupReturnsOwnFullProfileOnBothRoutes() throws Exception {
        UUID organizationA = UUID.randomUUID();
        String suffix = suffix();
        User managerA = saveManagerWithPii(organizationA, "self-" + suffix, "self-" + suffix + "@example.test", "010-5555-6666");

        mockMvc.perform(asManager(get("/users/email/" + managerA.getEmail()), organizationA, managerA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.publicId").value(managerA.getPublicId().toString()))
                .andExpect(jsonPath("$.data.userId").value(managerA.getUserId()))
                .andExpect(jsonPath("$.data.email").value(managerA.getEmail()))
                .andExpect(jsonPath("$.data.phoneEncrypted").doesNotExist())
                .andExpect(jsonPath("$.data.addressEncrypted").doesNotExist());

        mockMvc.perform(asManager(get("/users/user-id/" + managerA.getUserId()), organizationA, managerA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.publicId").value(managerA.getPublicId().toString()))
                .andExpect(jsonPath("$.data.email").value(managerA.getEmail()))
                .andExpect(jsonPath("$.data.phoneEncrypted").doesNotExist())
                .andExpect(jsonPath("$.data.addressEncrypted").doesNotExist());
    }

    @Test
    @DisplayName("(h) RPL-476: 같은 조직 고객 행의 이메일 조회도 404로만 답하고 개인정보를 노출하지 않는다")
    void sameOrganizationCustomer_emailLookupIsNotFoundWithoutLeakingCustomer() throws Exception {
        UUID organizationA = UUID.randomUUID();
        String suffix = suffix();
        User managerA = saveManager(organizationA, "cu-m-" + suffix, "cu-m-" + suffix + "@example.test");
        User customer = User.builder()
                .userId("cu-c-" + suffix)
                .email("cu-c-" + suffix + "@example.test")
                .name("고객 " + suffix)
                .role(UserRole.CUSTOMER)
                .phoneEncrypted("010-7777-8888")
                .addressEncrypted("customer-address")
                .build();
        customer.assignOrganization(organizationA);
        customer = userRepository.saveAndFlush(customer);

        MvcResult result = mockMvc.perform(asManager(get("/users/email/" + customer.getEmail()), organizationA, managerA))
                .andReturn();

        assertThat(result.getResponse().getStatus()).as("GET customer email status").isEqualTo(404);
        assertNoTargetLeak(result, customer.getEmail(), "010-7777-8888");
    }

    private void assertNoTargetLeak(MvcResult result, String email, String phone) throws Exception {
        String body = result.getResponse().getContentAsString();
        assertThat(body).as("404 body must not expose target email").doesNotContain(email);
        assertThat(body).as("404 body must not expose target phone").doesNotContain(phone);
    }

    private User saveManagerWithPii(UUID organizationId, String userId, String email, String phone) {
        User manager = User.builder()
                .userId(userId)
                .email(email)
                .password("encoded-password")
                .name("매니저 " + userId)
                .role(UserRole.MANAGER)
                .managerType(ManagerType.PHYSICAL_THERAPIST)
                .phoneEncrypted(phone)
                .addressEncrypted("orig-address")
                .build();
        manager.assignOrganization(organizationId);
        return userRepository.saveAndFlush(manager);
    }

    private static boolean is2xx(int status) {
        return status >= 200 && status < 300;
    }

    private static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private Map<String, Object> managerRow(UUID publicId) {
        return jdbcTemplate.queryForMap("""
                select organization_id, role, name, email, user_id, phone_encrypted, address_encrypted,
                       password, deleted_at
                from users
                where public_id = ?
                """, publicId);
    }

    private User saveManager(UUID organizationId, String userId, String email) {
        User manager = User.builder()
                .userId(userId)
                .email(email)
                .password("encoded-password")
                .name("매니저 " + userId)
                .role(UserRole.MANAGER)
                .managerType(ManagerType.PHYSICAL_THERAPIST)
                .phoneEncrypted("orig-phone")
                .addressEncrypted("orig-address")
                .build();
        manager.assignOrganization(organizationId);
        return userRepository.saveAndFlush(manager);
    }

    private MockHttpServletRequestBuilder asManager(
            MockHttpServletRequestBuilder request, UUID organizationId, User caller) {
        return request
                .header("X-Gateway-Secret", GATEWAY_SECRET)
                .header("X-User-Id", caller.getPublicId().toString())
                .header("X-Organization-Id", organizationId.toString())
                .header("X-Role", "MANAGER")
                .header("X-Public-Id", caller.getPublicId().toString());
    }
}
