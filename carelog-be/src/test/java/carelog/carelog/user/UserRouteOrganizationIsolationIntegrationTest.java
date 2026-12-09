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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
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

    @Test
    @DisplayName("다른 조직 MANAGER는 대상 MANAGER를 수정·삭제·이메일 조회·userId 조회할 수 없고 데이터는 그대로다")
    void otherOrganizationManager_cannotReadUpdateOrDeleteTargetManager() throws Exception {
        UUID organizationA = UUID.randomUUID();
        UUID organizationB = UUID.randomUUID();
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        User managerA = saveManager(organizationA, "iso-a-" + suffix, "iso-a-" + suffix + "@example.test");
        User managerB = saveManager(organizationB, "iso-b-" + suffix, "iso-b-" + suffix + "@example.test");

        Map<String, Object> before = managerRow(managerA.getPublicId());

        // 수정: 전화·주소 변경 시도 -> 404 USER_NOT_FOUND
        mockMvc.perform(asManager(patch("/users/" + managerA.getPublicId()), organizationB, managerB)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"phoneEncrypted": "hijacked-phone", "addressEncrypted": "hijacked-address"}
                                """))
                .andExpect(status().isNotFound());

        // 삭제 시도 -> 404
        mockMvc.perform(asManager(delete("/users/" + managerA.getPublicId()), organizationB, managerB))
                .andExpect(status().isNotFound());

        // 이메일/userId 조회 -> 404, 응답에 대상 정보가 없어야 한다.
        mockMvc.perform(asManager(get("/users/email/" + managerA.getEmail()), organizationB, managerB))
                .andExpect(status().isNotFound());
        mockMvc.perform(asManager(get("/users/user-id/" + managerA.getUserId()), organizationB, managerB))
                .andExpect(status().isNotFound());

        // a의 행은 한 글자도 변하지 않았고 삭제되지 않았다.
        assertThat(managerRow(managerA.getPublicId())).isEqualTo(before);
        assertThat(managerRow(managerA.getPublicId()).get("deleted_at")).isNull();

        // 대조군 1: 자기 조직 자신 조회는 성공한다(테스트 구성이 전부 404를 내는 것이 아님을 증명).
        mockMvc.perform(asManager(get("/users/email/" + managerB.getEmail()), organizationB, managerB))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.publicId").value(managerB.getPublicId().toString()));
        mockMvc.perform(asManager(get("/users/user-id/" + managerB.getUserId()), organizationB, managerB))
                .andExpect(status().isOk());

        // 대조군 2: 같은 조직의 a 본인 요청은 수정이 실제로 반영된다.
        mockMvc.perform(asManager(patch("/users/" + managerA.getPublicId()), organizationA, managerA)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"phoneEncrypted": "own-phone"}
                                """))
                .andExpect(status().isOk());
        assertThat(managerRow(managerA.getPublicId()).get("phone_encrypted")).isEqualTo("own-phone");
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
