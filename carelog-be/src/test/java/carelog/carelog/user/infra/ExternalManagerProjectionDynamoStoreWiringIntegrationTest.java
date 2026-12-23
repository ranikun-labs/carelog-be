package carelog.carelog.user.infra;

import carelog.carelog.CarelogApplication;
import carelog.carelog.PostgreSqlTestContainerConfiguration;
import carelog.carelog.auth.app.AuthService;
import carelog.carelog.auth.app.JwtTokenProvider;
import carelog.carelog.auth.app.port.TokenSessionPort;
import carelog.carelog.auth.web.dto.request.TokenRefreshRequest;
import carelog.carelog.common.web.exception.CustomException;
import carelog.carelog.common.web.exception.ExceptionStatus;
import carelog.carelog.user.app.UserService;
import carelog.carelog.user.app.projection.ExternalManagerProjectionService;
import carelog.carelog.user.app.projection.ExternalManagerProjectionService.Projection;
import carelog.carelog.user.app.projection.ExternalManagerProjectionService.ProjectionConflictException;
import carelog.carelog.user.app.projection.ExternalManagerProjectionStore;
import carelog.carelog.user.domain.ManagerType;
import carelog.carelog.user.domain.User;
import carelog.carelog.user.domain.UserRepository;
import carelog.carelog.user.web.dto.ManagerCreateRequest;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 저장소를 DynamoDB로 바꾼 애플리케이션이 실제 설정으로 뜨고, 투영이 PostgreSQL에 아무것도 쓰지 않는지 확인한다. */
@SpringBootTest(classes = CarelogApplication.class, properties = {
        "carelog.identity.enrollment.enabled=true",
        "carelog.identity.enrollment.service-secret="
                + ExternalManagerProjectionDynamoStoreWiringIntegrationTest.ENROLLMENT_SECRET,
        "carelog.internal.identity-claims.enabled=true",
        "carelog.internal.identity-claims.service-secret="
                + ExternalManagerProjectionDynamoStoreWiringIntegrationTest.SERVICE_SECRET})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(PostgreSqlTestContainerConfiguration.class)
@DirtiesContext
@ExtendWith(OutputCaptureExtension.class)
class ExternalManagerProjectionDynamoStoreWiringIntegrationTest {

    static final String SERVICE_SECRET = "test-platform-identity-service-secret-0123456789";
    static final String ENROLLMENT_SECRET = "test-write-credential-01234567890123456789";
    private static final LocalOrganizationTables TABLES = new LocalOrganizationTables();

    @Autowired private ExternalManagerProjectionService service;
    @Autowired private ExternalManagerProjectionStore store;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private UserRepository users;
    @Autowired private UserService userService;
    @Autowired private MockMvc mockMvc;
    @Autowired private AuthService auth;
    @Autowired private JwtTokenProvider tokens;
    @Autowired private TokenSessionPort sessions;
    @Autowired private TransactionTemplate transactions;

    @DynamicPropertySource
    static void dynamoDbStore(DynamicPropertyRegistry registry) {
        System.setProperty("aws.accessKeyId", "local");
        System.setProperty("aws.secretAccessKey", "local");
        TABLES.properties().forEach((name, value) -> registry.add(name, () -> value));
    }

    @AfterAll
    static void stop() {
        System.clearProperty("aws.accessKeyId");
        System.clearProperty("aws.secretAccessKey");
        TABLES.close();
    }

    @Test
    void 투영은_DynamoDB에만_저장되고_같은_계약을_지킨다() {
        UUID external = UUID.randomUUID();

        var first = service.project(external, "login", "manager@example.test", "Initial");

        assertThat(store).isInstanceOf(DynamoExternalManagerProjectionStore.class);
        assertThat(service.project(external, "login", "manager@example.test", "Initial")).isEqualTo(first);
        assertThatThrownBy(() -> service.project(external, "login", "manager@example.test", "Changed"))
                .isInstanceOf(ProjectionConflictException.class);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM users WHERE external_account_id = ?",
                Integer.class, external)).isZero();
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM external_manager_projection_receipts WHERE external_account_id = ?",
                Integer.class, external)).isZero();
    }

    @Test
    void 가입한_매니저는_users_없이_로그인_클레임을_받고_삭제되면_받지_못한다() throws Exception {
        UUID account = UUID.randomUUID();
        var manager = service.project(account, "login-" + account, account + "@example.test", "담당자");

        claims(account).andExpect(status().isOk())
                .andExpect(jsonPath("$.organizationId").value(manager.organizationId().toString()))
                .andExpect(jsonPath("$.role").value("MANAGER"))
                .andExpect(jsonPath("$.publicId").value(manager.publicId().toString()));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM users WHERE organization_id = ?",
                Integer.class, manager.organizationId())).isZero();

        TABLES.items(LocalOrganizationTables.ORGANIZATIONS, "ORG#" + manager.organizationId()).stream()
                .filter(item -> item.get("sk").s().startsWith("MANAGER#"))
                .forEach(item -> TABLES.change(LocalOrganizationTables.ORGANIZATIONS, item,
                        "deletedAt", "2026-08-20T00:00:00Z"));
        claims(account).andExpect(status().isNotFound());
        claims(UUID.randomUUID()).andExpect(status().isNotFound());
    }

    @Test
    void 본인_정보는_본인만_보고_로그에_남지_않는다(CapturedOutput output) throws Exception {
        Projection me = signUp("비밀담당자");
        Projection other = signUp("다른담당자");
        String login = "login-" + me.externalAccountId();
        String email = me.externalAccountId() + "@example.test";

        for (String path : List.of("/users/user-id/" + login, "/users/email/" + email)) {
            mockMvc.perform(as(get(path), me)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.publicId").value(me.publicId().toString()))
                    .andExpect(jsonPath("$.data.email").value(email))
                    .andExpect(jsonPath("$.data.name").value("비밀담당자"))
                    .andExpect(jsonPath("$.data.role").value("MANAGER"))
                    .andExpect(jsonPath("$.data.managerType").value("PHYSICAL_THERAPIST"));
            // 남의 값은 있는 계정이든 없는 계정이든 같은 404다
            mockMvc.perform(as(get(path), other)).andExpect(status().isNotFound());
            mockMvc.perform(as(get(path + "x"), me)).andExpect(status().isNotFound());
        }
        mockMvc.perform(as(get("/users/user-id/" + login), me))
                .andExpect(jsonPath("$.data.userId").value(login));

        assertThat(output.getAll()).doesNotContain("비밀담당자", login, email);
    }

    @Test
    void 탈퇴하면_조회와_클레임과_토큰_갱신과_가입_재시도가_모두_거절된다() throws Exception {
        Projection me = signUp("담당자");
        Projection other = signUp("담당자");
        UUID account = me.externalAccountId();
        jdbc.update("INSERT INTO platform_accounts (id, status, created_at, updated_at)"
                + " VALUES (?, 'ACTIVE', now(), now())", account);
        String first = tokens.generateRefreshToken(account);
        transactions.executeWithoutResult(status ->
                sessions.replaceForAccount(account, first, tokens.getRefreshTokenExpiryDate()));
        String refresh = auth.refreshToken(new TokenRefreshRequest(first)).refreshToken();

        mockMvc.perform(as(delete("/users/" + me.publicId()), other)).andExpect(status().isNotFound());
        claims(account).andExpect(status().isOk());

        mockMvc.perform(as(delete("/users/" + me.publicId()), me)).andExpect(status().isNoContent());
        mockMvc.perform(as(delete("/users/" + me.publicId()), me)).andExpect(status().isNotFound());

        mockMvc.perform(as(get("/users/email/" + account + "@example.test"), me)).andExpect(status().isNotFound());
        claims(account).andExpect(status().isNotFound());
        assertThatThrownBy(() -> auth.refreshToken(new TokenRefreshRequest(refresh)))
                .isInstanceOfSatisfying(CustomException.class,
                        e -> assertThat(e.getExceptionStatus()).isEqualTo(ExceptionStatus.USER_NOT_FOUND));
        assertThatThrownBy(() -> service.project(account, "login-" + account, account + "@example.test", "담당자"))
                .isInstanceOf(ProjectionConflictException.class);
        claims(other.externalAccountId()).andExpect(status().isOk());
    }

    @Test
    void 수정_요청은_비밀번호면_403이고_전화와_주소는_무시한다() throws Exception {
        Projection me = signUp("담당자");
        Projection other = signUp("담당자");
        String path = "/users/" + me.publicId();
        var before = TABLES.items(LocalOrganizationTables.ORGANIZATIONS, "ORG#" + me.organizationId());
        String contact = "{\"phoneEncrypted\": \"p\", \"addressEncrypted\": \"a\"}";
        String password = "{\"password\": \"newPassword1!\", \"phoneEncrypted\": \"p\"}";

        mockMvc.perform(as(json(patch(path), password), me)).andExpect(status().isForbidden());
        mockMvc.perform(as(json(patch(path), contact), me)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.publicId").value(me.publicId().toString()))
                .andExpect(jsonPath("$.data.phoneEncrypted").doesNotExist())
                .andExpect(jsonPath("$.data.addressEncrypted").doesNotExist());
        for (String body : List.of(password, contact)) {
            mockMvc.perform(as(json(patch(path), body), other)).andExpect(status().isNotFound());
        }
        assertThat(TABLES.items(LocalOrganizationTables.ORGANIZATIONS, "ORG#" + me.organizationId())).isEqualTo(before);

        mockMvc.perform(as(delete(path), me)).andExpect(status().isNoContent());
        for (String body : List.of(password, contact)) {
            mockMvc.perform(as(json(patch(path), body), me)).andExpect(status().isNotFound());
        }
    }

    @Test
    void 옛_저장소에만_있는_매니저의_가입_요청은_탈퇴했어도_409이고_새_조직을_만들지_않는다() throws Exception {
        UUID account = UUID.randomUUID();
        users.saveAndFlush(User.externalManager(
                account, "login-" + account, account + "@example.test", "담당자", UUID.randomUUID()));
        var before = TABLES.all(LocalOrganizationTables.ORGANIZATIONS);

        enroll(account).andExpect(status().isConflict()).andExpect(content().string(""));
        jdbc.update("UPDATE users SET deleted_at = now() WHERE external_account_id = ?", account);
        enroll(account).andExpect(status().isConflict()).andExpect(content().string(""));

        assertThat(TABLES.all(LocalOrganizationTables.ORGANIZATIONS)).containsExactlyInAnyOrderElementsOf(before);
        UUID fresh = UUID.randomUUID();
        enroll(fresh).andExpect(status().isCreated());
        enroll(fresh).andExpect(status().isCreated());
    }

    /** 같은 요청을 PostgreSQL 저장소에도 보내 두 저장소의 판정이 같은지 함께 본다. */
    @Test
    void 옛_저장소의_이메일이나_로그인_ID를_다른_계정이_쓰면_탈퇴했어도_두_저장소가_똑같이_거절한다() {
        UUID platform = UUID.randomUUID();
        users.saveAndFlush(User.externalManager(
                platform, "login-" + platform, platform + "@example.test", "담당자", UUID.randomUUID()));
        String local = "l" + UUID.randomUUID().toString().substring(0, 12);
        userService.createManager(new ManagerCreateRequest(
                local, local + "@example.test", "password123!", "담당자", ManagerType.PHYSICAL_THERAPIST));
        var before = TABLES.all(LocalOrganizationTables.ORGANIZATIONS);

        for (boolean withdrawn : new boolean[]{false, true}) {
            if (withdrawn) {
                jdbc.update("UPDATE users SET deleted_at = now() WHERE user_id IN (?, ?)", "login-" + platform, local);
            }
            for (String login : List.of("login-" + platform, local)) {
                String email = login.replace("login-", "") + "@example.test";
                assertBothStores(false, "new-" + UUID.randomUUID(), email);
                assertBothStores(false, login, UUID.randomUUID() + "@example.test");
            }
        }

        assertThat(TABLES.all(LocalOrganizationTables.ORGANIZATIONS)).containsExactlyInAnyOrderElementsOf(before);
        // PostgreSQL의 유일성 제약처럼 대소문자와 공백이 다르면 다른 값이다
        assertBothStores(true, "LOGIN-" + platform, platform + "@EXAMPLE.test");
        assertBothStores(true, " login-" + platform, " " + platform + "@example.test");
    }

    private void assertBothStores(boolean accepted, String login, String email) {
        UUID account = UUID.randomUUID();
        var postgres = new JpaExternalManagerProjectionStore(users, jdbc);
        for (ThrowingCallable signUp : List.<ThrowingCallable>of(
                () -> transactions.executeWithoutResult(status -> {
                    postgres.project(account, login, email, "담당자");
                    status.setRollbackOnly();
                }),
                () -> store.project(account, login, email, "담당자"))) {
            if (accepted) {
                assertThatCode(signUp).doesNotThrowAnyException();
            } else {
                assertThatThrownBy(signUp).isInstanceOf(ProjectionConflictException.class);
            }
        }
    }

    @Test
    void 이미_옮긴_매니저는_옛_행에_같은_이메일과_로그인_ID가_남아_있어도_재시도가_성공한다() {
        Projection moved = signUp("담당자");
        UUID account = moved.externalAccountId();
        users.saveAndFlush(User.externalManager(
                account, "login-" + account, account + "@example.test", "담당자", UUID.randomUUID()));

        assertThat(service.project(account, "login-" + account, account + "@example.test", "담당자")).isEqualTo(moved);
    }

    /** 열 이름을 잠시 바꿔 실제 조회 실패를 만든다. */
    @Test
    void 옛_저장소를_읽지_못한_가입_요청은_500이고_아무것도_만들지_않으며_복구되면_성공한다(CapturedOutput output)
            throws Exception {
        UUID account = UUID.randomUUID();
        var before = TABLES.all(LocalOrganizationTables.ORGANIZATIONS);

        jdbc.execute("ALTER TABLE users RENAME COLUMN external_account_id TO external_account_id_broken");
        try {
            enroll(account).andExpect(status().isInternalServerError()).andExpect(content().string(""));
        } finally {
            jdbc.execute("ALTER TABLE users RENAME COLUMN external_account_id_broken TO external_account_id");
        }

        assertThat(TABLES.all(LocalOrganizationTables.ORGANIZATIONS)).containsExactlyInAnyOrderElementsOf(before);
        assertThat(output.getAll()).doesNotContain(account + "@example.test");
        enroll(account).andExpect(status().isCreated());
    }

    private ResultActions enroll(UUID account) throws Exception {
        return mockMvc.perform(json(put("/internal/v1/identity/carelog/enrollments/" + account), """
                {"userId": "login-%1$s", "email": "%1$s@example.test", "name": "담당자"}""".formatted(account))
                .header("Authorization", "Bearer " + ENROLLMENT_SECRET));
    }

    private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, String body) {
        return request.contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private Projection signUp(String name) {
        UUID account = UUID.randomUUID();
        return service.project(account, "login-" + account, account + "@example.test", name);
    }

    private static MockHttpServletRequestBuilder as(MockHttpServletRequestBuilder request, Projection manager) {
        return request
                .header("X-Gateway-Secret", "test-gateway-internal-secret")
                .header("X-User-Id", manager.externalAccountId().toString())
                .header("X-Organization-Id", manager.organizationId().toString())
                .header("X-Role", "MANAGER")
                .header("X-Public-Id", manager.publicId().toString());
    }

    private ResultActions claims(UUID account) throws Exception {
        return mockMvc.perform(get("/internal/identity/claims/{accountId}", account)
                .header("X-Service-Id", "platform-identity")
                .header("X-Service-Secret", SERVICE_SECRET));
    }
}
