package carelog.carelog.journal.infra;

import carelog.carelog.CarelogApplication;
import carelog.carelog.PostgreSqlTestContainerConfiguration;
import carelog.carelog.common.config.TenantContext;
import carelog.carelog.journal.domain.JournalStatus;
import carelog.carelog.journal.domain.JournalTemplate;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.util.Map;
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
    @Autowired private JdbcTemplate jdbcTemplate;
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
    void 템플릿_참조를_가진_일지는_저장되지_않고_템플릿도_생기지_않는다() {
        UUID org = UUID.randomUUID();
        Relation relation = newRelation(org);
        RelationJournal journal = RelationJournal.create(relation, JournalTemplate.reference(UUID.randomUUID(), org),
                "제목", LocalDate.of(2026, 12, 1), Map.of(), null);
        journal.assignOrganization(org);

        assertThatThrownBy(() -> inOrganization(org, () -> repository.save(journal))).isInstanceOf(RuntimeException.class);

        assertThat(list(org, relation, JournalStatus.ACTIVE)).isEmpty();
    }

    @Test
    void 이전_개정본의_행을_찾지_못하면_공개_ID는_비고_숫자_ID는_남으며_이력은_거기서_끝난다() {
        UUID org = UUID.randomUUID();
        Relation relation = newRelation(org);
        RelationJournal v1 = saveJournal(relation, org, "v1");
        RelationJournal v2 = replace(org, v1.getPublicId(), relation, "v2").orElseThrow();
        jdbcTemplate.update("DELETE FROM relation_journals WHERE public_id = ?", v1.getPublicId());

        RelationJournal read = find(org, v2.getPublicId(), relation, JournalStatus.ACTIVE).orElseThrow();

        assertThat(read.getPreviousPublicId()).isNull();
        assertThat(read.getPreviousId()).isEqualTo(v1.getId());
        assertThat(inOrganization(org, () -> repository.findPreviousRevision(read))).isEmpty();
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
