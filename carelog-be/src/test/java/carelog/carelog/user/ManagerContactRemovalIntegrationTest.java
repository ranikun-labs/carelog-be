package carelog.carelog.user;

import carelog.carelog.CarelogApplication;
import carelog.carelog.PostgreSqlTestContainerConfiguration;
import carelog.carelog.user.app.UserService;
import carelog.carelog.user.domain.ManagerType;
import carelog.carelog.user.domain.User;
import carelog.carelog.user.domain.UserRepository;
import carelog.carelog.user.domain.UserRole;
import carelog.carelog.user.web.dto.ManagerCreateRequest;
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

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 매니저의 전화·주소를 받지 않으면서도, 이미 저장된 값과 고객의 값은 건드리지 않는지 PostgreSQL에서 확인한다. */
@SpringBootTest(classes = CarelogApplication.class)
@ActiveProfiles("test")
@Import(PostgreSqlTestContainerConfiguration.class)
@AutoConfigureMockMvc
class ManagerContactRemovalIntegrationTest {

    private static final String CONTACT = """
            {"phoneEncrypted": "new-phone", "addressEncrypted": "new-address"}""";
    private static final String PASSWORD_AND_CONTACT = """
            {"password": "NewPassw0rd!", "phoneEncrypted": "new-phone", "addressEncrypted": "new-address"}""";

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private UserService userService;
    @Autowired private UserRepository users;

    @Test
    void 옛_클라이언트가_보낸_전화와_주소는_무시되고_저장된_값은_수정과_탈퇴_뒤에도_남는다() throws Exception {
        User manager = localManager();
        storeContact(manager);

        for (String body : List.of(CONTACT, PASSWORD_AND_CONTACT)) {
            mockMvc.perform(update(manager, body)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.publicId").value(manager.getPublicId().toString()))
                    .andExpect(jsonPath("$.data.phoneEncrypted").doesNotExist())
                    .andExpect(jsonPath("$.data.addressEncrypted").doesNotExist());
            assertStoredContact(manager, "old-phone", "old-address");
        }
        // 전체 열을 쓰는 UPDATE가 실제로 일어났는지 함께 본다.
        assertThat(row(manager).get("password")).isNotEqualTo(manager.getPassword());

        mockMvc.perform(as(delete("/users/" + manager.getPublicId()), manager)).andExpect(status().isNoContent());
        assertThat(row(manager).get("deleted_at")).isNotNull();
        assertStoredContact(manager, "old-phone", "old-address");
    }

    @Test
    void 새로_저장되는_매니저의_전화와_주소는_비어_있다() throws Exception {
        User manager = localManager();

        mockMvc.perform(update(manager, CONTACT)).andExpect(status().isOk());

        assertStoredContact(manager, null, null);
    }

    @Test
    void 플랫폼으로_가입한_매니저의_비밀번호_요청은_403이고_전화와_주소만_보내면_무시한다() throws Exception {
        UUID account = UUID.randomUUID();
        User manager = users.saveAndFlush(User.externalManager(
                account, "login-" + account, account + "@example.test", "담당자", UUID.randomUUID()));

        mockMvc.perform(update(manager, PASSWORD_AND_CONTACT)).andExpect(status().isForbidden());
        mockMvc.perform(update(manager, CONTACT)).andExpect(status().isOk());

        assertStoredContact(manager, null, null);
        assertThat(row(manager).get("password")).isNull();
    }

    /** 고객은 이번 제거의 범위가 아니다. 매니저와 같은 표를 쓰므로 고객의 값과 매핑이 그대로인지 고정한다. */
    @Test
    void 고객의_전화와_주소는_그대로_저장되고_읽히며_고객_수정에도_남는다() throws Exception {
        User manager = localManager();
        User customer = User.builder().name("고객").role(UserRole.CUSTOMER)
                .phoneEncrypted("customer-phone").addressEncrypted("customer-address").build();
        customer.assignOrganization(manager.getOrganizationId());
        users.saveAndFlush(customer);

        mockMvc.perform(as(patch("/users/customers/" + customer.getPublicId()), manager)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"displayName\": \"새이름\"}"))
                .andExpect(status().isOk());

        assertThat(row(customer).get("name")).isEqualTo("새이름");
        assertStoredContact(customer, "customer-phone", "customer-address");
        User read = users.findByPublicId(customer.getPublicId()).orElseThrow();
        assertThat(read.getPhoneEncrypted()).isEqualTo("customer-phone");
        assertThat(read.getAddressEncrypted()).isEqualTo("customer-address");
    }

    private User localManager() {
        String login = "mc-" + UUID.randomUUID().toString().substring(0, 12);
        UUID publicId = userService.createManager(new ManagerCreateRequest(
                login, login + "@example.test", "password123!", "담당자", ManagerType.PHYSICAL_THERAPIST)).publicId();
        return users.findByPublicId(publicId).orElseThrow();
    }

    /** 제거 전에 저장된 값을 흉내 낸다. */
    private void storeContact(User manager) {
        jdbc.update("UPDATE users SET phone_encrypted = 'old-phone', address_encrypted = 'old-address' WHERE public_id = ?",
                manager.getPublicId());
    }

    private void assertStoredContact(User user, String phone, String address) {
        assertThat(row(user)).containsEntry("phone_encrypted", phone).containsEntry("address_encrypted", address);
    }

    private Map<String, Object> row(User user) {
        return jdbc.queryForMap("SELECT name, password, phone_encrypted, address_encrypted, deleted_at"
                + " FROM users WHERE public_id = ?", user.getPublicId());
    }

    private static MockHttpServletRequestBuilder update(User manager, String body) {
        return as(patch("/users/" + manager.getPublicId()), manager)
                .contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private static MockHttpServletRequestBuilder as(MockHttpServletRequestBuilder request, User manager) {
        UUID account = manager.getAccountId() != null ? manager.getAccountId() : manager.getExternalAccountId();
        return request
                .header("X-Gateway-Secret", "test-gateway-internal-secret")
                .header("X-User-Id", account.toString())
                .header("X-Organization-Id", manager.getOrganizationId().toString())
                .header("X-Role", "MANAGER")
                .header("X-Public-Id", manager.getPublicId().toString());
    }
}
