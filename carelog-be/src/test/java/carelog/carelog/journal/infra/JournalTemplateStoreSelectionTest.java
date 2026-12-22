package carelog.carelog.journal.infra;

import carelog.carelog.common.config.audit.AuditorAwareImpl;
import carelog.carelog.journal.domain.JournalTemplateRepository;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.domain.AuditorAware;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import java.time.Clock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * carelog.journal-template.store 선택 규칙을 고정한다. Docker와 AWS 자격 증명 없이 컨텍스트 조건만 확인한다.
 * 플래그를 끄면(기본값) DynamoDbClient 빈이 없어야 하고, 리전·자격 증명 없이도 컨텍스트가 떠야 한다.
 */
class JournalTemplateStoreSelectionTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(
                    JpaJournalTemplateRepositoryAdapter.class,
                    DynamoJournalTemplateRepositoryAdapter.class,
                    JournalTemplateDynamoDbConfiguration.class)
            .withBean(JournalTemplateJpaRepository.class, () -> mock(JournalTemplateJpaRepository.class))
            .withBean(Clock.class, Clock::systemDefaultZone)
            .withBean("auditorAware", AuditorAware.class, AuditorAwareImpl::new);

    @Test
    void 플래그가_없으면_JPA_어댑터만_뜨고_DynamoDB_빈은_없다() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(JournalTemplateRepository.class);
            assertThat(context.getBean(JournalTemplateRepository.class)).isInstanceOf(JpaJournalTemplateRepositoryAdapter.class);
            assertThat(context).doesNotHaveBean(DynamoDbClient.class);
            assertThat(context).doesNotHaveBean(DynamoJournalTemplateRepositoryAdapter.class);
        });
    }

    @Test
    void 플래그가_jpa면_DynamoDB_빈은_없다() {
        runner.withPropertyValues("carelog.journal-template.store=jpa").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(JournalTemplateRepository.class)).isInstanceOf(JpaJournalTemplateRepositoryAdapter.class);
            assertThat(context).doesNotHaveBean(DynamoDbClient.class);
        });
    }

    @Test
    void 플래그가_dynamodb면_DynamoDB_어댑터만_뜬다() {
        runner.withPropertyValues(
                "carelog.journal-template.store=dynamodb",
                "carelog.journal-template.dynamodb.table-name=carelog-journal-template-test",
                "carelog.journal-template.dynamodb.region=ap-northeast-2",
                "carelog.journal-template.dynamodb.endpoint=http://localhost:8000"
        ).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(DynamoDbClient.class);
            assertThat(context.getBean(JournalTemplateRepository.class)).isInstanceOf(DynamoJournalTemplateRepositoryAdapter.class);
            assertThat(context).doesNotHaveBean(JpaJournalTemplateRepositoryAdapter.class);
        });
    }

    @Test
    void 플래그가_dynamodb인데_리전이_없으면_시작에서_실패한다() {
        runner.withPropertyValues(
                "carelog.journal-template.store=dynamodb",
                "carelog.journal-template.dynamodb.table-name=carelog-journal-template-test"
        ).run(context -> assertThat(context).hasFailed());
    }
}
