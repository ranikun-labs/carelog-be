package carelog.carelog.organization.infra;

import carelog.carelog.organization.app.OrganizationKeyProvisioner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.context.PropertyPlaceholderAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import java.time.Clock;

import static org.assertj.core.api.Assertions.assertThat;

/** 켜고 끄는 규칙과 프로필 제한을 고정한다. AWS에 연결하지 않는다. */
class OrganizationDynamoDbConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(PropertyPlaceholderAutoConfiguration.class))
            .withUserConfiguration(OrganizationDynamoDbConfiguration.class, DynamoOrganizationRepository.class)
            .withBean(Clock.class, Clock::systemUTC);

    private final ApplicationContextRunner enabled = runner.withPropertyValues(
            "carelog.organization.store=dynamodb",
            "carelog.organization-key.store=dynamodb",
            "carelog.customer.store=dynamodb",
            "carelog.relation.store=dynamodb",
            "carelog.customer-event.store=dynamodb",
            "carelog.journal.store=dynamodb",
            "carelog.journal-template.store=dynamodb",
            "carelog.organization.dynamodb.table-name=carelog-organization-test",
            "carelog.organization.dynamodb.region=ap-northeast-2",
            "carelog.organization.dynamodb.endpoint=http://localhost:8000");

    @ParameterizedTest
    @ValueSource(strings = {"", "jpa"})
    void 켜지_않으면_아무_빈도_만들지_않는다(String store) {
        ApplicationContextRunner off = store.isEmpty()
                ? runner : runner.withPropertyValues("carelog.organization.store=" + store);
        off.withUserConfiguration(OrganizationKeyProvisioner.class).run(context ->
                assertThat(context).hasNotFailed()
                        .doesNotHaveBean(DynamoDbClient.class)
                        .doesNotHaveBean(DynamoOrganizationRepository.class)
                        .doesNotHaveBean(OrganizationKeyProvisioner.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"local", "test"})
    void local과_test_프로필에서만_켜진다(String profile) {
        enabled.withPropertyValues("spring.profiles.active=" + profile).run(context ->
                assertThat(context).hasNotFailed().hasSingleBean(DynamoOrganizationRepository.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"prod", "dev", "test,prod"})
    void 다른_프로필이_있으면_시작에_실패한다(String profiles) {
        enabled.withPropertyValues("spring.profiles.active=" + profiles).run(context ->
                assertThat(context).getFailure().hasStackTraceContaining("local 또는 test 프로필에서만"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"endpoint", "table-name"})
    void 접속_주소나_테이블_이름이_비면_시작에_실패한다(String setting) {
        enabled.withPropertyValues("spring.profiles.active=test", "carelog.organization.dynamodb." + setting + "=")
                .run(context -> assertThat(context).getFailure()
                        .hasStackTraceContaining("조직 DynamoDB 저장소의 " + setting + " 설정이 비어 있다"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"organization-key", "customer", "relation", "customer-event", "journal", "journal-template"})
    void 함께_켜야_하는_저장소가_꺼져_있으면_시작에_실패한다(String store) {
        enabled.withPropertyValues("spring.profiles.active=test", "carelog." + store + ".store=jpa")
                .run(context -> assertThat(context).getFailure()
                        .hasStackTraceContaining("켜지지 않은 저장소: [" + store + "]"));
    }

    @Test
    void 조직_키를_꺼낼_수_없으면_시작에_실패한다() {
        enabled.withPropertyValues("spring.profiles.active=test")
                .withUserConfiguration(OrganizationKeyProvisioner.class)
                .run(context -> assertThat(context).getFailure().hasStackTraceContaining("OrganizationKeys"));
    }
}
