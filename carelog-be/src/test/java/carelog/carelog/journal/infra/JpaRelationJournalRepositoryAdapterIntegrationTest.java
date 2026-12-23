package carelog.carelog.journal.infra;

import carelog.carelog.CarelogApplication;
import carelog.carelog.PostgreSqlTestContainerConfiguration;
import carelog.carelog.common.config.TenantContext;
import carelog.carelog.journal.domain.JournalStatus;
import carelog.carelog.journal.domain.RelationJournal;
import carelog.carelog.journal.domain.RelationJournalRepository;
import carelog.carelog.relation.domain.Relation;
import carelog.carelog.relation.domain.RelationRepository;
import carelog.carelog.user.domain.User;
import carelog.carelog.user.domain.UserRepository;
import carelog.carelog.user.domain.UserRole;
import jakarta.persistence.EntityManager;
import org.hibernate.Session;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** JPA 어댑터에 진료 일지 저장소 계약 테스트를 적용한다. Testcontainers(Docker)가 필요하다. */
@SpringBootTest(classes = CarelogApplication.class)
@ActiveProfiles("test")
@Import(PostgreSqlTestContainerConfiguration.class)
class JpaRelationJournalRepositoryAdapterIntegrationTest extends RelationJournalRepositoryContractTest {

    @Autowired private RelationJournalRepository repository;
    @Autowired private UserRepository userRepository;
    @Autowired private RelationRepository relationRepository;
    @Autowired private EntityManager entityManager;
    @Autowired private PlatformTransactionManager transactionManager;

    @Override
    protected RelationJournalRepository repository() {
        return repository;
    }

    @Override
    protected Relation newRelation(UUID organizationId) {
        UUID accountId = UUID.randomUUID();
        User manager = userRepository.saveAndFlush(User.externalManager(accountId,
                accountId.toString(), accountId + "@example.test", "담당자", organizationId));
        User customer = User.builder().name("고객").role(UserRole.CUSTOMER).build();
        customer.assignOrganization(organizationId);
        userRepository.saveAndFlush(customer);
        Relation relation = Relation.create(manager, customer);
        relation.assignOrganization(organizationId);
        return relationRepository.createIfAbsent(relation).orElseThrow();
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

    @Test
    void 새_개정본_저장이_DB_제약으로_실패하면_기존_일지의_대체도_함께_되돌아간다() {
        UUID org = UUID.randomUUID();
        Relation relation = newRelation(org);
        RelationJournal v1 = saveJournal(relation, org, "v1");

        // 제목은 필수 컬럼이라 null이면 저장이 거부된다
        assertThatThrownBy(() -> replace(org, v1.getPublicId(), relation, null))
                .isInstanceOf(DataIntegrityViolationException.class);

        assertThat(list(org, relation, JournalStatus.ACTIVE))
                .extracting(RelationJournal::getTitle).containsExactly("v1");
        assertThat(list(org, relation, JournalStatus.SUPERSEDED)).isEmpty();
    }
}
