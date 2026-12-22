package carelog.carelog.journal.infra;

import carelog.carelog.CarelogApplication;
import carelog.carelog.PostgreSqlTestContainerConfiguration;
import carelog.carelog.common.config.TenantContext;
import carelog.carelog.journal.domain.JournalTemplate;
import carelog.carelog.journal.domain.JournalTemplateRepository;
import carelog.carelog.journal.domain.JournalTemplateStatus;
import jakarta.persistence.EntityManager;
import org.hibernate.Session;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * JPA 어댑터에 계약 테스트를 적용하고, 조직 필터(organizationFilter)가 어댑터 경로에서도 유지되는지 고정한다.
 * Testcontainers(Docker)가 필요하다.
 */
@SpringBootTest(classes = CarelogApplication.class)
@ActiveProfiles("test")
@Import(PostgreSqlTestContainerConfiguration.class)
@Transactional
class JpaJournalTemplateRepositoryAdapterIntegrationTest extends JournalTemplateRepositoryContractTest {

    @Autowired
    private JournalTemplateRepository repository;

    @Autowired
    private EntityManager entityManager;

    @Override
    protected JournalTemplateRepository repository() {
        return repository;
    }

    @Override
    protected void flushAndClear() {
        entityManager.flush();
        entityManager.clear();
    }

    /** 서비스의 TenantAspect와 같은 방식으로 조직 필터를 건다. */
    @Override
    protected void enterOrganization(UUID organizationId) {
        TenantContext.set(organizationId);
        entityManager.unwrap(Session.class).enableFilter("organizationFilter")
                .setParameter("organizationId", organizationId);
    }

    @Override
    protected void exitOrganization() {
        TenantContext.clear();
        entityManager.unwrap(Session.class).disableFilter("organizationFilter");
    }

    @Test
    void 조직_필터가_켜지면_다른_조직의_템플릿은_어댑터_조회에서_보이지_않는다() {
        UUID orgA = UUID.randomUUID();
        UUID orgB = UUID.randomUUID();
        repository.save(newTemplate("A 조직", orgA));
        repository.save(newTemplate("B 조직", orgB));
        entityManager.flush();

        entityManager.unwrap(Session.class).enableFilter("organizationFilter")
                .setParameter("organizationId", orgA);
        try {
            assertThat(repository.findAllByStatus(JournalTemplateStatus.ACTIVE))
                    .extracting(JournalTemplate::getName)
                    .contains("A 조직")
                    .doesNotContain("B 조직");
        } finally {
            entityManager.unwrap(Session.class).disableFilter("organizationFilter");
        }
    }
}
