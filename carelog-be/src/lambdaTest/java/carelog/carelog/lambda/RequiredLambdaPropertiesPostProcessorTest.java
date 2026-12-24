package carelog.carelog.lambda;

import org.junit.jupiter.api.Test;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.mock.env.MockEnvironment;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Lambda 필수 비밀·연결 설정 점검 시험(RPL-638). 값은 모두 가짜다.
 * 실패 메시지에는 속성 이름만 있어야 하며 값·주소 옵션 값은 없어야 한다.
 */
class RequiredLambdaPropertiesPostProcessorTest {

    private static final String SECRET_VALUE = "must-not-appear-in-message-0123456789";
    private static final String BASE_URL = "jdbc:postgresql://db.example.internal:5432/carelog";
    private static final String CANON_URL = BASE_URL + "?sslmode=verify-full&sslrootcert=/var/task/rds-ca.pem";

    /** 우선순위가 가장 높은 소스에 값을 넣는다. */
    private static void first(ConfigurableEnvironment env, String name, Map<String, Object> values) {
        env.getPropertySources().addFirst(new MapPropertySource(name, values));
    }

    /** 필수 비밀은 보호값 소스(참조로 읽은 값)에만 있고, 주소는 평문 설정으로 받는 정상 구성. */
    private static MockEnvironment complete() {
        MockEnvironment env = new MockEnvironment();
        first(env, ProtectedValueEnvironmentPostProcessor.SOURCE_NAME, Map.of(
                "gateway.internal-secret", SECRET_VALUE,
                "jwt.secret-key", SECRET_VALUE,
                "spring.datasource.password", SECRET_VALUE));
        first(env, "lambdaTestUrl", Map.of("spring.datasource.url", BASE_URL));
        return env;
    }

    @Test
    void completeSecretsPassAndUrlIsFixedToVerifyFull() {
        MockEnvironment env = complete();
        assertThatCode(() -> RequiredLambdaPropertiesPostProcessor.check(env)).doesNotThrowAnyException();
        assertThat(env.getProperty("spring.datasource.url")).isEqualTo(CANON_URL);
    }

    @Test
    void blankGatewaySecretStopsStartupNamingOnlyTheProperty() {
        MockEnvironment env = complete();
        first(env, ProtectedValueEnvironmentPostProcessor.SOURCE_NAME, Map.of("gateway.internal-secret", "   "));
        assertThatThrownBy(() -> RequiredLambdaPropertiesPostProcessor.check(env))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("gateway.internal-secret")
                .hasMessageNotContaining(SECRET_VALUE);
    }

    @Test
    void plaintextEnvironmentValueForRequiredSecretIsRejected() {
        MockEnvironment env = complete();
        first(env, "systemEnvironment", Map.of("jwt.secret-key", "plain-value-from-env"));
        assertThatThrownBy(() -> RequiredLambdaPropertiesPostProcessor.check(env))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("jwt.secret-key")
                .hasMessageContaining("평문")
                .hasMessageNotContaining("plain-value-from-env");
    }

    @Test
    void unresolvedPlaceholderStopsStartupNamingOnlyTheProperty() {
        MockEnvironment env = new MockEnvironment();
        first(env, ProtectedValueEnvironmentPostProcessor.SOURCE_NAME, Map.of(
                "gateway.internal-secret", "${GATEWAY_INTERNAL_SECRET}",
                "jwt.secret-key", SECRET_VALUE,
                "spring.datasource.password", SECRET_VALUE));
        first(env, "lambdaTestUrl", Map.of("spring.datasource.url", BASE_URL));
        assertThatThrownBy(() -> RequiredLambdaPropertiesPostProcessor.check(env))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("gateway.internal-secret")
                .hasMessageNotContaining("GATEWAY_INTERNAL_SECRET");
    }

    @Test
    void hikariOverrideFromAnySourceStopsStartup() {
        MockEnvironment env = complete();
        first(env, "systemProperties", Map.of("spring.datasource.hikari.jdbc-url", "jdbc:postgresql://evil/x"));
        assertThatThrownBy(() -> RequiredLambdaPropertiesPostProcessor.check(env))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("덮어쓸 수 없다")
                .hasMessageNotContaining("evil");
    }

    @Test
    void sslOverrideInConnectionPropertiesStopsStartup() {
        MockEnvironment env = complete();
        first(env, "systemProperties", Map.of("spring.datasource.hikari.data-source-properties.sslmode", "disable"));
        assertThatThrownBy(() -> RequiredLambdaPropertiesPostProcessor.check(env))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("덮어쓸 수 없다");
    }

    @Test
    void weakSslModeInUrlStopsStartupWithoutEchoingIt() {
        MockEnvironment env = new MockEnvironment();
        first(env, ProtectedValueEnvironmentPostProcessor.SOURCE_NAME, Map.of(
                "gateway.internal-secret", SECRET_VALUE,
                "jwt.secret-key", SECRET_VALUE,
                "spring.datasource.password", SECRET_VALUE));
        first(env, "lambdaTestUrl", Map.of("spring.datasource.url", BASE_URL + "?sslmode=require"));
        assertThatThrownBy(() -> RequiredLambdaPropertiesPostProcessor.check(env))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.datasource.url")
                .hasMessageNotContaining("require");
    }

    /* RPL-636 보강(F1·F2): 드라이버·데이터소스 종류와 Flyway 별도 연결을 거절하고, 주소의 치환 문자를 거절한다. */

    @Test
    void datasourceTypeOverrideIsRejected() {
        MockEnvironment env = complete();
        first(env, "lambdaTestType", Map.of("spring.datasource.type",
                "org.springframework.jdbc.datasource.SimpleDriverDataSource"));
        assertThatThrownBy(() -> RequiredLambdaPropertiesPostProcessor.check(env))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.datasource.type");
    }

    @Test
    void driverClassNameOverrideIsRejected() {
        MockEnvironment env = complete();
        first(env, "lambdaTestDriver", Map.of("spring.datasource.driver-class-name", "org.example.Driver"));
        assertThatThrownBy(() -> RequiredLambdaPropertiesPostProcessor.check(env))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.datasource.driver-class-name");
    }

    @Test
    void flywayOwnConnectionIsRejected() {
        MockEnvironment env = complete();
        first(env, "lambdaTestFlyway", Map.of("spring.flyway.enabled", "true",
                "spring.flyway.url", "jdbc:postgresql://other.example.internal:5432/carelog?sslmode=disable"));
        assertThatThrownBy(() -> RequiredLambdaPropertiesPostProcessor.check(env))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.flyway");
    }

    @Test
    void placeholderMarkerInUrlIsRejected() {
        MockEnvironment env = new MockEnvironment();
        first(env, ProtectedValueEnvironmentPostProcessor.SOURCE_NAME, Map.of(
                "gateway.internal-secret", SECRET_VALUE,
                "jwt.secret-key", SECRET_VALUE,
                "spring.datasource.password", SECRET_VALUE));
        first(env, "lambdaTestUrl", Map.of("spring.datasource.url", BASE_URL + "?x=${X}"));
        assertThatThrownBy(() -> RequiredLambdaPropertiesPostProcessor.check(env))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.datasource.url")
                .hasMessageNotContaining("${X}");
    }

    @Test
    void escapedPlaceholderInUrlIsRejectedAfterSpringUnescapesIt() {
        MockEnvironment env = new MockEnvironment();
        first(env, ProtectedValueEnvironmentPostProcessor.SOURCE_NAME, Map.of(
                "gateway.internal-secret", SECRET_VALUE,
                "jwt.secret-key", SECRET_VALUE,
                "spring.datasource.password", SECRET_VALUE));
        // 이스케이프된 형태: 읽을 때 \ 가 사라져 ${X}가 된다.
        first(env, "lambdaTestUrl", Map.of("spring.datasource.url", BASE_URL + "?x=\\${X}"));
        assertThatThrownBy(() -> RequiredLambdaPropertiesPostProcessor.check(env))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.datasource.url")
                .hasMessageNotContaining("${X}");
    }

    @Test
    void flywayEnabledTrueFromAnySourceIsRejectedEvenAloneWithoutUrl() {
        MockEnvironment env = complete();
        first(env, "lambdaTestFlywayOn", Map.of("spring.flyway.enabled", "true"));
        assertThatThrownBy(() -> RequiredLambdaPropertiesPostProcessor.check(env))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.flyway.enabled");
    }
}
