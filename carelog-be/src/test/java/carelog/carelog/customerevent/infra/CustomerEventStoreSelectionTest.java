package carelog.carelog.customerevent.infra;

import carelog.carelog.common.config.audit.AuditorAwareImpl;
import carelog.carelog.common.crypto.OrganizationKeys;
import carelog.carelog.common.crypto.InMemoryOrganizationKeys;
import carelog.carelog.common.idempotency.IdempotentCreateExecutor;
import carelog.carelog.customer.domain.CustomerRepository;
import carelog.carelog.customerevent.domain.CustomerEventRepository;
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

/** carelog.customer-event.store 선택 규칙을 고정한다. Docker와 AWS 자격 증명 없이 컨텍스트 조건만 확인한다. */
class CustomerEventStoreSelectionTest {

    private static final String[] DYNAMO_SETTINGS = {
            "carelog.customer-event.store=dynamodb",
            "carelog.journal.store=dynamodb",
            "carelog.journal-template.store=dynamodb",
            "carelog.organization-key.store=dynamodb",
            "carelog.organization.store=dynamodb",
            "carelog.customer.store=dynamodb",
            "carelog.relation.store=dynamodb",
            "carelog.customer-event.dynamodb.table-name=carelog-customer-event-test",
            "carelog.customer-event.dynamodb.region=ap-northeast-2",
            "carelog.customer-event.dynamodb.endpoint=http://localhost:8000"
    };

    private final ApplicationContextRunner withoutKeys = new ApplicationContextRunner()
            .withUserConfiguration(
                    JpaCustomerEventRepositoryAdapter.class,
                    DynamoCustomerEventRepositoryAdapter.class,
                    CustomerEventDynamoDbConfiguration.class,
                    RepositoryConsumer.class)
            .withBean(CustomerEventJpaRepository.class, () -> mock(CustomerEventJpaRepository.class))
            .withBean(IdempotentCreateExecutor.class, () -> mock(IdempotentCreateExecutor.class))
            .withBean(CustomerRepository.class, () -> mock(CustomerRepository.class))
            .withBean(Clock.class, Clock::systemDefaultZone)
            .withBean("auditorAware", AuditorAware.class, AuditorAwareImpl::new);

    private final ApplicationContextRunner runner = withoutKeys
            .withBean(OrganizationKeys.class, () -> new InMemoryOrganizationKeys().open());

    /** 서비스처럼 저장소를 반드시 필요로 하는 빈. 저장소가 하나로 정해지지 않으면 시작이 실패한다. */
    static class RepositoryConsumer {
        @Bean
        Object consumer(CustomerEventRepository repository) {
            return new Object();
        }
    }

    @Test
    void 플래그가_없거나_jpa면_JPA_어댑터만_뜬다() {
        for (String[] properties : new String[][]{{}, {"carelog.customer-event.store=jpa"}}) {
            runner.withPropertyValues(properties).run(context -> {
                assertThat(context).hasNotFailed();
                assertThat(context.getBean(CustomerEventRepository.class))
                        .isInstanceOf(JpaCustomerEventRepositoryAdapter.class);
                assertThat(context).doesNotHaveBean(DynamoDbClient.class);
            });
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"test", "LOCAL"})
    void 허용_프로필에서는_DynamoDB_어댑터만_뜬다(String profile) {
        runner.withPropertyValues(DYNAMO_SETTINGS).withPropertyValues("spring.profiles.active=" + profile)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(CustomerEventRepository.class))
                            .isInstanceOf(DynamoCustomerEventRepositoryAdapter.class);
                });
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "dev", "prod", "test,prod"})
    void 그_밖의_프로필에서는_시작에서_실패한다(String profiles) {
        runner.withPropertyValues(DYNAMO_SETTINGS).withPropertyValues("spring.profiles.active=" + profiles)
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void 조직_키_보관을_함께_켜지_않으면_시작에서_실패한다() {
        withoutKeys.withPropertyValues(DYNAMO_SETTINGS).withPropertyValues("spring.profiles.active=test")
                .run(context -> assertThat(context).getFailure().hasStackTraceContaining("OrganizationKeys"));
    }

    @Test
    void 조직_저장소가_꺼져_있으면_이유를_알리며_시작에서_실패한다() {
        runner.withPropertyValues(DYNAMO_SETTINGS)
                .withPropertyValues("spring.profiles.active=test", "carelog.organization.store=jpa")
                .run(context -> assertThat(context).getFailure().rootCause()
                        .hasMessageContaining("함께 켜야 한다"));
    }

    @Test
    void 알_수_없는_저장소_값이면_시작에서_실패한다() {
        runner.withPropertyValues("carelog.customer-event.store=dynamo")
                .run(context -> assertThat(context).hasFailed());
    }

    @ParameterizedTest
    @ValueSource(strings = {"endpoint", "table-name"})
    void 접속_주소나_테이블_이름이_비면_시작에서_실패한다(String setting) {
        runner.withPropertyValues(DYNAMO_SETTINGS).withPropertyValues(
                "spring.profiles.active=test", "carelog.customer-event.dynamodb." + setting + "= ")
                .run(context -> assertThat(context).hasFailed());
    }
}
