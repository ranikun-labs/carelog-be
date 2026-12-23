package carelog.carelog.lambda;

import org.junit.jupiter.api.Test;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Lambda 필수 비밀 점검 시험(RPL-638). 값이 어디서 들어왔는지(환경 변수, 보호값 로더)와 무관하게 같은 검사를 한다.
 * 실패 메시지에는 속성 이름만 있어야 하며 값은 없어야 한다.
 */
class RequiredLambdaPropertiesPostProcessorTest {

    private static final String SECRET_VALUE = "must-not-appear-in-message-0123456789";

    private static MockEnvironment complete() {
        return new MockEnvironment()
                .withProperty("gateway.internal-secret", SECRET_VALUE)
                .withProperty("jwt.secret-key", SECRET_VALUE)
                .withProperty("spring.datasource.password", SECRET_VALUE);
    }

    @Test
    void completeSecretsPass() {
        assertThatCode(() -> RequiredLambdaPropertiesPostProcessor.check(complete())).doesNotThrowAnyException();
    }

    @Test
    void blankGatewaySecretStopsStartupNamingOnlyTheProperty() {
        ConfigurableEnvironment env = complete().withProperty("gateway.internal-secret", "   ");
        assertThatThrownBy(() -> RequiredLambdaPropertiesPostProcessor.check(env))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("gateway.internal-secret")
                .hasMessageNotContaining(SECRET_VALUE);
    }

    @Test
    void emptyJwtKeyStopsStartup() {
        ConfigurableEnvironment env = complete().withProperty("jwt.secret-key", "");
        assertThatThrownBy(() -> RequiredLambdaPropertiesPostProcessor.check(env))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("jwt.secret-key");
    }

    @Test
    void emptyDatabasePasswordStopsStartup() {
        ConfigurableEnvironment env = complete().withProperty("spring.datasource.password", "");
        assertThatThrownBy(() -> RequiredLambdaPropertiesPostProcessor.check(env))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.datasource.password");
    }

    @Test
    void unresolvedPlaceholderStopsStartupNamingOnlyTheProperty() {
        // 환경 변수가 없으면 placeholder가 그대로 남는다. 어떤 환경 변수 이름인지는 메시지에 넣지 않는다.
        ConfigurableEnvironment env = complete().withProperty("gateway.internal-secret", "${GATEWAY_INTERNAL_SECRET}");
        assertThatThrownBy(() -> RequiredLambdaPropertiesPostProcessor.check(env))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("gateway.internal-secret")
                .hasMessageNotContaining("GATEWAY_INTERNAL_SECRET");
    }
}
