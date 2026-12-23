package carelog.carelog.user.infra;

import carelog.carelog.CarelogApplication;
import carelog.carelog.PostgreSqlTestContainerConfiguration;
import carelog.carelog.user.app.projection.ExternalManagerProjectionService;
import carelog.carelog.user.app.projection.ExternalManagerProjectionService.ProjectionConflictException;
import carelog.carelog.user.app.projection.ExternalManagerProjectionStore;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 저장소를 DynamoDB로 바꾼 애플리케이션이 실제 설정으로 뜨고, 투영이 PostgreSQL에 아무것도 쓰지 않는지 확인한다. */
@SpringBootTest(classes = CarelogApplication.class)
@ActiveProfiles("test")
@Import(PostgreSqlTestContainerConfiguration.class)
@DirtiesContext
class ExternalManagerProjectionDynamoStoreWiringIntegrationTest {

    private static final LocalOrganizationTables TABLES = new LocalOrganizationTables();

    @Autowired private ExternalManagerProjectionService service;
    @Autowired private ExternalManagerProjectionStore store;
    @Autowired private JdbcTemplate jdbc;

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
}
