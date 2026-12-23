package carelog.carelog.user.infra;

import carelog.carelog.CarelogApplication;
import carelog.carelog.PostgreSqlTestContainerConfiguration;
import carelog.carelog.user.app.projection.ExternalManagerProjectionService.Projection;
import carelog.carelog.user.app.projection.ExternalManagerProjectionStore;
import carelog.carelog.user.domain.User;
import carelog.carelog.user.domain.UserRepository;
import carelog.carelog.user.domain.UserRole;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** PostgreSQL 구현에 매니저 조회 계약 테스트를 적용한다. Testcontainers(Docker)가 필요하다. */
@SpringBootTest(classes = CarelogApplication.class)
@ActiveProfiles("test")
@Import(PostgreSqlTestContainerConfiguration.class)
class JpaManagerLookupIntegrationTest extends ManagerLookupContractTest {

    @Autowired private ExternalManagerProjectionStore store;
    @Autowired private UserRepository users;
    @Autowired private JdbcTemplate jdbc;

    @Override
    protected ExternalManagerProjectionStore store() {
        return store;
    }

    @Override
    protected void delete(Projection manager) {
        jdbc.update("UPDATE users SET deleted_at = now() WHERE public_id = ?", manager.publicId());
    }

    @Test
    void 같은_조직의_고객은_매니저로_찾지_않는다() {
        UUID org = signUp().organizationId();
        User customer = User.builder().name("고객").role(UserRole.CUSTOMER).build();
        customer.assignOrganization(org);
        users.saveAndFlush(customer);

        assertThat(store.findManagerByPublicId(org, customer.getPublicId())).isEmpty();
    }
}
