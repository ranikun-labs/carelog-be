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

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * RPL-480: 옛 공개 가입 경로 POST /users/managers는 로그인 불가 계정을 인증 없이 만들었다.
 * 가입 창구는 플랫폼 Core의 /api/v1/auth/carelog/registration 하나이므로,
 * 미인증·인증(MANAGER) 어느 쪽 호출로도 users 행이 늘지 않아야 한다.
 */
@SpringBootTest(classes = CarelogApplication.class)
@ActiveProfiles("test")
@Import(PostgreSqlTestContainerConfiguration.class)
@AutoConfigureMockMvc
class LegacyManagerSignupBlockedIntegrationTest {

    private static final String GATEWAY_SECRET = "test-gateway-internal-secret";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private UserRepository userRepository;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("미인증(게이트웨이 시크릿만, 사용자 식별 없음)으로 POST /users/managers를 호출해도 계정이 생기지 않는다")
    void unauthenticatedLegacySignup_createsNoAccount() throws Exception {
        String id = "leg-" + UUID.randomUUID().toString().substring(0, 8);
        int before = userCount();

        int status = mockMvc.perform(post("/users/managers")
                        .header("X-Gateway-Secret", GATEWAY_SECRET)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(id)))
                .andReturn().getResponse().getStatus();

        assertThat(status).isIn(401, 403);
        assertThat(userCount()).isEqualTo(before);
        assertThat(userRepository.findByUserId(id)).isEmpty();
    }

    @Test
    @DisplayName("인증된 MANAGER가 POST /users/managers를 호출해도 새 계정이 생기지 않는다")
    void authenticatedManagerLegacySignup_createsNoAccount() throws Exception {
        UUID organizationId = UUID.randomUUID();
        String callerId = "caller-" + UUID.randomUUID().toString().substring(0, 8);
        User caller = User.builder()
                .userId(callerId)
                .email(callerId + "@example.test")
                .password("encoded-password")
                .name("호출 매니저")
                .role(UserRole.MANAGER)
                .managerType(ManagerType.PHYSICAL_THERAPIST)
                .build();
        caller.assignOrganization(organizationId);
        caller = userRepository.saveAndFlush(caller);
        String id = "leg-" + UUID.randomUUID().toString().substring(0, 8);
        int before = userCount();

        int status = mockMvc.perform(post("/users/managers")
                        .header("X-Gateway-Secret", GATEWAY_SECRET)
                        .header("X-User-Id", caller.getPublicId().toString())
                        .header("X-Organization-Id", organizationId.toString())
                        .header("X-Role", "MANAGER")
                        .header("X-Public-Id", caller.getPublicId().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(id)))
                .andReturn().getResponse().getStatus();

        assertThat(status / 100).isNotEqualTo(2); // 핸들러 없음: 404·405 또는 전역 핸들러의 500 모두 가입 성공이 아니다
        assertThat(userCount()).isEqualTo(before);
        assertThat(userRepository.findByUserId(id)).isEmpty();
    }

    private int userCount() {
        return jdbcTemplate.queryForObject("select count(*) from users", Integer.class);
    }

    private static String body(String userId) {
        return """
                {"userId": "%s", "email": "%s@example.test", "password": "password123!",
                 "name": "옛경로 가입", "managerType": "PHYSICAL_THERAPIST"}
                """.formatted(userId, userId);
    }
}
