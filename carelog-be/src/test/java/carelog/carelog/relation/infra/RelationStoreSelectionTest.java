package carelog.carelog.relation.infra;

import carelog.carelog.common.config.audit.AuditorAwareImpl;
import carelog.carelog.customer.domain.CustomerRepository;
import carelog.carelog.relation.domain.RelationRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.data.domain.AuditorAware;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import java.time.Clock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** 관계 저장소 선택과 시작 차단 규칙. 기본은 JPA다. */
class RelationStoreSelectionTest {

    private static final String[] DYNAMO_SETTINGS = {
            "carelog.relation.store=dynamodb",
            "carelog.customer.store=dynamodb",
            "carelog.organization-key.store=dynamodb",
            "carelog.organization.store=dynamodb",
            "carelog.customer-event.store=dynamodb",
            "carelog.journal.store=dynamodb",
            "carelog.journal-template.store=dynamodb",
            "carelog.customer.dynamodb.table-name=carelog-customer-test",
            "carelog.customer.dynamodb.region=ap-northeast-2",
            "carelog.customer.dynamodb.endpoint=http://localhost:8000"
    };

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(
                    JpaRelationRepositoryAdapter.class,
                    DynamoRelationRepositoryAdapter.class,
                    RelationDynamoDbConfiguration.class,
                    RepositoryConsumer.class)
            .withBean(RelationJpaRepository.class, () -> mock(RelationJpaRepository.class))
            .withBean(CustomerRepository.class, () -> mock(CustomerRepository.class))
            .withBean(Clock.class, Clock::systemDefaultZone)
            .withBean("auditorAware", AuditorAware.class, AuditorAwareImpl::new);

    static class RepositoryConsumer {
        @Bean
        Object consumer(RelationRepository repository) {
            return new Object();
        }
    }

    @Test
    void 설정이_없거나_jpa면_JPA_어댑터만_뜬다() {
        for (String[] properties : new String[][]{{}, {"carelog.relation.store=jpa"}}) {
            runner.withPropertyValues(properties).run(context -> {
                assertThat(context).hasNotFailed().doesNotHaveBean(DynamoDbClient.class);
                assertThat(context.getBean(RelationRepository.class)).isInstanceOf(JpaRelationRepositoryAdapter.class);
            });
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"test", "LOCAL"})
    void 허용_프로필에서는_DynamoDB_어댑터만_뜬다(String profile) {
        runner.withPropertyValues(DYNAMO_SETTINGS).withPropertyValues("spring.profiles.active=" + profile)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(RelationRepository.class))
                            .isInstanceOf(DynamoRelationRepositoryAdapter.class);
                });
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "dev", "prod", "test,prod"})
    void 그_밖의_프로필에서는_시작에서_실패한다(String profiles) {
        runner.withPropertyValues(DYNAMO_SETTINGS).withPropertyValues("spring.profiles.active=" + profiles)
                .run(context -> assertThat(context).hasFailed());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "carelog.relation.store=dynamo",
            "carelog.customer.store=jpa",
            "carelog.organization.store=jpa",
            "carelog.customer.dynamodb.endpoint= ",
            "carelog.customer.dynamodb.table-name= "})
    void 설정이_맞지_않으면_시작에서_실패한다(String override) {
        runner.withPropertyValues(DYNAMO_SETTINGS).withPropertyValues("spring.profiles.active=test", override)
                .run(context -> assertThat(context).hasFailed());
    }
}
