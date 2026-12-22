package carelog.carelog.relation.infra;

import carelog.carelog.CarelogApplication;
import carelog.carelog.PostgreSqlTestContainerConfiguration;
import carelog.carelog.common.config.TenantContext;
import carelog.carelog.relation.domain.RelationRepository;
import carelog.carelog.user.domain.User;
import carelog.carelog.user.domain.UserRepository;
import carelog.carelog.user.domain.UserRole;
import jakarta.persistence.EntityManager;
import org.hibernate.Session;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;
import java.util.function.Supplier;

/** JPA 어댑터에 관계 저장소 계약 테스트를 적용한다. Testcontainers(Docker)가 필요하다. */
@SpringBootTest(classes = CarelogApplication.class)
@ActiveProfiles("test")
@Import(PostgreSqlTestContainerConfiguration.class)
class JpaRelationRepositoryAdapterIntegrationTest extends RelationRepositoryContractTest {

    @Autowired private RelationRepository repository;
    @Autowired private UserRepository userRepository;
    @Autowired private EntityManager entityManager;
    @Autowired private PlatformTransactionManager transactionManager;

    @Override
    protected RelationRepository repository() {
        return repository;
    }

    @Override
    protected User newManager(UUID organizationId) {
        UUID accountId = UUID.randomUUID();
        return userRepository.saveAndFlush(User.externalManager(accountId,
                accountId.toString(), accountId + "@example.test", "담당자", organizationId));
    }

    @Override
    protected User newCustomer(UUID organizationId) {
        User customer = User.builder().name("고객").role(UserRole.CUSTOMER).build();
        customer.assignOrganization(organizationId);
        return userRepository.saveAndFlush(customer);
    }

    @Override
    protected void deleteCustomer(User customer) {
        userRepository.delete(customer);
    }

    /** 서비스의 트랜잭션 + TenantAspect와 같은 방식으로 조직 필터를 걸고 커밋한다. */
    @Override
    protected <T> T inOrganization(UUID organizationId, Supplier<T> work) {
        TenantContext.set(organizationId);
        try {
            return new TransactionTemplate(transactionManager).execute(status -> {
                entityManager.unwrap(Session.class).enableFilter("organizationFilter")
                        .setParameter("organizationId", organizationId);
                return work.get();
            });
        } finally {
            TenantContext.clear();
        }
    }
}
