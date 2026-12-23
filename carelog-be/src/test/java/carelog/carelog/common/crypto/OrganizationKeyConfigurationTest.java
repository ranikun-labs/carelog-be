package carelog.carelog.common.crypto;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.context.PropertyPlaceholderAutoConfiguration;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import java.security.SecureRandom;
import java.time.Clock;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** 켜고 끄는 규칙과 프로필 제한을 고정한다. AWS에 연결하지 않는다. */
class OrganizationKeyConfigurationTest {

    private static final String WRAPPING_KEY = randomKey();

    /** 실제 시작 때 SpringApplication이 넣는 변환기를 같게 넣는다(5m 같은 기간 값을 읽는 데 필요하다). */
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withInitializer(context -> context.getBeanFactory()
                    .setConversionService(ApplicationConversionService.getSharedInstance()))
            .withConfiguration(AutoConfigurations.of(PropertyPlaceholderAutoConfiguration.class))
            .withUserConfiguration(OrganizationKeyConfiguration.class)
            .withBean(Clock.class, Clock::systemUTC);

    private final ApplicationContextRunner enabled = runner.withPropertyValues(
            "carelog.organization-key.store=dynamodb",
            "carelog.organization.store=dynamodb",
            "carelog.customer.store=dynamodb",
            "carelog.relation.store=dynamodb",
            "carelog.customer-event.store=dynamodb",
            "carelog.journal.store=dynamodb",
            "carelog.journal-template.store=dynamodb",
            "carelog.organization-key.dynamodb.table-name=carelog-organization-key-test",
            "carelog.organization-key.dynamodb.region=ap-northeast-2",
            "carelog.organization-key.dynamodb.endpoint=http://localhost:8000",
            "carelog.organization-key.local.wrapping-key=" + WRAPPING_KEY);

    @Test
    void 설정이_없으면_아무_빈도_만들지_않는다() {
        runner.run(context -> assertThat(context).hasNotFailed()
                .doesNotHaveBean(OrganizationKeys.class)
                .doesNotHaveBean(DataKeyWrapper.class)
                .doesNotHaveBean(DynamoDbClient.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"local", "test", "LOCAL", "local,test"})
    void local과_test_프로필에서만_켜진다(String profiles) {
        enabled.withPropertyValues("spring.profiles.active=" + profiles).run(context ->
                assertThat(context).hasNotFailed().hasSingleBean(OrganizationKeys.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"prod", "dev", "test,prod", "local,dev"})
    void 다른_프로필이_있으면_시작에_실패하고_키를_드러내지_않는다(String profiles) {
        enabled.withPropertyValues("spring.profiles.active=" + profiles).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasRootCauseInstanceOf(IllegalStateException.class)
                    .hasStackTraceContaining("local 또는 test 프로필에서만");
            assertThat(context.getStartupFailure().toString()).doesNotContain(WRAPPING_KEY);
        });
    }

    @Test
    void 활성_프로필이_없으면_시작에_실패한다() {
        enabled.run(context -> assertThat(context).getFailure()
                .hasStackTraceContaining("local 또는 test 프로필에서만"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"endpoint", "table-name"})
    void 접속_주소나_테이블_이름이_비면_시작에_실패한다(String setting) {
        enabled.withPropertyValues(
                        "spring.profiles.active=test", "carelog.organization-key.dynamodb." + setting + "=")
                .run(context -> assertThat(context).getFailure()
                        .hasStackTraceContaining("조직 키 DynamoDB 저장소의 " + setting + " 설정이 비어 있다"));
    }

    @Test
    void 조직_저장소가_꺼져_있으면_시작에_실패한다() {
        enabled.withPropertyValues("spring.profiles.active=test", "carelog.organization.store=jpa")
                .run(context -> assertThat(context).getFailure()
                        .hasStackTraceContaining("켜지지 않은 저장소: [organization]"));
    }

    @Test
    void 감싸는_키가_없으면_시작에_실패한다() {
        runner.withPropertyValues(
                "spring.profiles.active=test",
                "carelog.organization-key.store=dynamodb",
                "carelog.organization.store=dynamodb",
                "carelog.customer.store=dynamodb",
                "carelog.relation.store=dynamodb",
                "carelog.customer-event.store=dynamodb",
                "carelog.journal.store=dynamodb",
                "carelog.journal-template.store=dynamodb",
                "carelog.organization-key.dynamodb.table-name=t",
                "carelog.organization-key.dynamodb.region=ap-northeast-2",
                "carelog.organization-key.dynamodb.endpoint=http://localhost:8000"
        ).run(context -> assertThat(context).getFailure()
                .hasStackTraceContaining("carelog.organization-key.local.wrapping-key"));
    }

    /** 다른 저장소는 타입만으로 DynamoDbClient를 주입받는다. 키 표용 클라이언트가 그 자리에 끼어들면 안 된다. */
    @Test
    void 다른_저장소의_DynamoDbClient_주입을_방해하지_않는다() {
        DynamoDbClient other = mock(DynamoDbClient.class);
        enabled.withPropertyValues("spring.profiles.active=test")
                .withBean("otherClient", DynamoDbClient.class, () -> other)
                .withBean(ClientUser.class)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(ClientUser.class).client()).isSameAs(other);
                });
    }

    record ClientUser(DynamoDbClient client) {
    }

    private static String randomKey() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return Base64.getEncoder().encodeToString(key);
    }
}
