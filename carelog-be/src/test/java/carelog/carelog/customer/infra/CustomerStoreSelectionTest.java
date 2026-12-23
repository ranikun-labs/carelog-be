package carelog.carelog.customer.infra;

import carelog.carelog.common.config.audit.AuditorAwareImpl;
import carelog.carelog.common.crypto.InMemoryOrganizationKeys;
import carelog.carelog.common.crypto.OrganizationKeys;
import carelog.carelog.common.idempotency.IdempotentCreateExecutor;
import carelog.carelog.customer.domain.CustomerRepository;
import carelog.carelog.user.domain.UserRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.data.domain.AuditorAware;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import java.time.Clock;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** 고객 저장소 선택과 시작 차단 규칙. 기본은 JPA다. */
class CustomerStoreSelectionTest {

    private static final String[] DYNAMO_SETTINGS = {
            "carelog.customer.store=dynamodb",
            "carelog.customer-event.store=dynamodb",
            "carelog.journal.store=dynamodb",
            "carelog.journal-template.store=dynamodb",
            "carelog.relation.store=dynamodb",
            "carelog.organization.store=dynamodb",
            "carelog.organization-key.store=dynamodb",
            "carelog.customer.dynamodb.table-name=carelog-customer-test",
            "carelog.customer.dynamodb.region=ap-northeast-2",
            "carelog.customer.dynamodb.endpoint=http://localhost:8000"
    };

    private final ApplicationContextRunner withoutKeys = new ApplicationContextRunner()
            .withUserConfiguration(
                    JpaCustomerRepositoryAdapter.class,
                    DynamoCustomerRepositoryAdapter.class,
                    CustomerDynamoDbConfiguration.class,
                    RepositoryConsumer.class)
            .withBean(UserRepository.class, () -> mock(UserRepository.class))
            .withBean(IdempotentCreateExecutor.class, () -> mock(IdempotentCreateExecutor.class))
            .withBean(Clock.class, Clock::systemDefaultZone)
            .withBean("auditorAware", AuditorAware.class, AuditorAwareImpl::new);

    private final ApplicationContextRunner runner = withoutKeys
            .withBean(OrganizationKeys.class, () -> new InMemoryOrganizationKeys().open());

    static class RepositoryConsumer {
        @Bean
        Object consumer(CustomerRepository repository) {
            return new Object();
        }
    }

    @Test
    void 설정이_없거나_jpa면_조직_키_없이도_JPA_어댑터만_뜬다() {
        for (String[] properties : new String[][]{{}, {"carelog.customer.store=jpa"}}) {
            withoutKeys.withPropertyValues(properties).run(context -> {
                assertThat(context).hasNotFailed().doesNotHaveBean(DynamoDbClient.class);
                assertThat(context.getBean(CustomerRepository.class)).isInstanceOf(JpaCustomerRepositoryAdapter.class);
            });
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"test", "LOCAL"})
    void 허용_프로필에서는_DynamoDB_어댑터만_뜬다(String profile) {
        runner.withPropertyValues(DYNAMO_SETTINGS).withPropertyValues("spring.profiles.active=" + profile)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(CustomerRepository.class))
                            .isInstanceOf(DynamoCustomerRepositoryAdapter.class);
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
            "carelog.customer.store=dynamo",
            "carelog.customer-event.store=jpa",
            "carelog.relation.store=jpa",
            "carelog.organization.store=jpa",
            "carelog.customer.dynamodb.endpoint= ",
            "carelog.customer.dynamodb.table-name= "})
    void 설정이_맞지_않으면_시작에서_실패한다(String override) {
        runner.withPropertyValues(DYNAMO_SETTINGS).withPropertyValues("spring.profiles.active=test", override)
                .run(context -> assertThat(context).hasFailed());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "customer-event", "relation", "organization", "organization-key", "journal", "journal-template"})
    void 함께_켜야_하는_저장소_설정이_아예_없어도_이유를_알리며_실패한다(String store) {
        String[] withoutStore = Arrays.stream(DYNAMO_SETTINGS)
                .filter(setting -> !setting.startsWith("carelog." + store + ".store")).toArray(String[]::new);

        runner.withPropertyValues(withoutStore).withPropertyValues("spring.profiles.active=test")
                .run(context -> assertThat(context).getFailure().rootCause()
                        .hasMessageContaining("함께 켜야 한다"));
    }

    @Test
    void 조직_키를_꺼낼_수_없으면_시작에서_실패한다() {
        withoutKeys.withPropertyValues(DYNAMO_SETTINGS).withPropertyValues("spring.profiles.active=test")
                .run(context -> assertThat(context).hasFailed());
    }
}
