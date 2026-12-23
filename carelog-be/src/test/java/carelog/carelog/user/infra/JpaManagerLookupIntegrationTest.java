package carelog.carelog.user.infra;

import carelog.carelog.CarelogApplication;
import carelog.carelog.PostgreSqlTestContainerConfiguration;
import carelog.carelog.user.app.projection.ExternalManagerProjectionService.Projection;
import carelog.carelog.user.app.projection.ExternalManagerProjectionStore;
import carelog.carelog.user.domain.ManagerType;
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

    /** 로그인 조회는 역할로 거르지 않고 저장된 역할을 그대로 돌려준다. */
    @Test
    void 로컬_계정도_저장된_역할_그대로_로그인_조회로_찾는다() {
        for (UserRole role : UserRole.values()) {
            UUID account = UUID.randomUUID();
            jdbc.update("INSERT INTO platform_accounts (id, status, created_at, updated_at)"
                    + " VALUES (?, 'ACTIVE', now(), now())", account);
            User local = User.builder().name("로컬").role(role).managerType(ManagerType.PHYSICAL_THERAPIST)
                    .userId("local-" + account).email(account + "@example.test").password("encoded").build();
            local.assignOrganization(UUID.randomUUID());
            local.assignAccountId(account);
            users.saveAndFlush(local);

            assertThat(store.findForSignIn(account)).get().satisfies(found -> {
                assertThat(found.getPublicId()).isEqualTo(local.getPublicId());
                assertThat(found.getOrganizationId()).isEqualTo(local.getOrganizationId());
                assertThat(found.getRole()).isEqualTo(role);
            });
        }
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
