package carelog.carelog.user.infra;

import carelog.carelog.CarelogApplication;
import carelog.carelog.PostgreSqlTestContainerConfiguration;
import carelog.carelog.user.app.projection.ExternalManagerProjectionService;
import carelog.carelog.user.app.projection.ExternalManagerProjectionService.ProjectionConflictException;
import carelog.carelog.user.app.projection.ExternalManagerProjectionStore;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 저장소를 DynamoDB로 바꾼 애플리케이션이 실제 설정으로 뜨고, 투영이 PostgreSQL에 아무것도 쓰지 않는지 확인한다. */
@SpringBootTest(classes = CarelogApplication.class, properties = {
        "carelog.internal.identity-claims.enabled=true",
        "carelog.internal.identity-claims.service-secret="
                + ExternalManagerProjectionDynamoStoreWiringIntegrationTest.SERVICE_SECRET})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(PostgreSqlTestContainerConfiguration.class)
@DirtiesContext
class ExternalManagerProjectionDynamoStoreWiringIntegrationTest {

    static final String SERVICE_SECRET = "test-platform-identity-service-secret-0123456789";
    private static final LocalOrganizationTables TABLES = new LocalOrganizationTables();

    @Autowired private ExternalManagerProjectionService service;
    @Autowired private ExternalManagerProjectionStore store;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private MockMvc mockMvc;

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

    private ResultActions claims(UUID account) throws Exception {
        return mockMvc.perform(get("/internal/identity/claims/{accountId}", account)
                .header("X-Service-Id", "platform-identity")
                .header("X-Service-Secret", SERVICE_SECRET));
    }
}
