package carelog.carelog.lambda;

import org.junit.jupiter.api.Test;
import org.springframework.core.env.MapPropertySource;
import org.springframework.mock.env.MockEnvironment;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Lambda에서 DB 연결을 만들거나 바꾸는 설정 이름을 시작 단계에서 거절하는지 본다(RPL-638).
 * 값은 모두 가짜다. 실패 메시지에는 속성 이름만 남고 값·주소는 없어야 한다.
 */
class LambdaForbiddenPropertyNameTest {

    private static final String SECRET_VALUE = "must-not-appear-in-message-0123456789";
    private static final String BASE_URL = "jdbc:postgresql://db.example.internal:5432/carelog";
    private static final String CANON_URL = BASE_URL + "?sslmode=verify-full&sslrootcert=/var/task/rds-ca.pem";

    @Test
    void jpaAndHibernateConnectionNamesAreForbiddenInAnyRelaxedForm() {
        String[] forbidden = {
                "spring.jpa.properties.hibernate.connection.url",
                "SPRING_JPA_PROPERTIES_HIBERNATE_CONNECTION_URL",
                "spring.jpa.properties.hibernate.connection.provider_class",
                "spring.jpa.properties.hibernate.connection.pool_size",
                "spring.jpa.properties.hibernate.jdbc.url",
                "spring.jpa.properties.hibernate.some.new.key",
                "hibernate.connection.url",
                "HIBERNATE_CONNECTION_URL",
                "hibernate.jdbc.time_zone",
                "jakarta.persistence.jdbc.url",
                "JAKARTA_PERSISTENCE_JDBC_URL",
                "javax.persistence.jdbc.url",
                "JAVAX_PERSISTENCE_JDBC_PASSWORD",
                "spring.jpa.hibernate.connection.datasource",
                "spring.datasource.connection-fetch",
                "SPRING_DATASOURCE_CONNECTION_FETCH",
        };
        for (String name : forbidden) {
            assertThat(DatasourceGuard.isForbiddenPropertyName(name)).as(name).isTrue();
        }
    }

    @Test
    void appDefaultsThatOpenNoConnectionStayAllowed() {
        String[] allowed = {
                "spring.jpa.open-in-view",
                "spring.jpa.hibernate.ddl-auto",
                "spring.datasource.hikari.maximum-pool-size",
                "spring.datasource.hikari.application-name",
        };
        for (String name : allowed) {
            assertThat(DatasourceGuard.isForbiddenPropertyName(name)).as(name).isFalse();
        }
    }

    @Test
    void onlyYamlBoundJpaDefaultsAreAllowlisted() {
        String[] allowed = {
                "spring.jpa.properties.hibernate.dialect",
                "SPRING_JPA_PROPERTIES_HIBERNATE_DIALECT",
                "spring.jpa.properties.hibernate.default_batch_fetch_size",
        };
        for (String name : allowed) {
            assertThat(DatasourceGuard.isAllowedJpaDefault(name)).as(name).isTrue();
        }
        assertThat(DatasourceGuard.isAllowedJpaDefault("spring.jpa.properties.hibernate.connection.url")).isFalse();
        assertThat(DatasourceGuard.isAllowedJpaDefault("spring.jpa.properties.hibernate.jdbc.batch_size")).isFalse();
    }

    @Test
    void yamlDefaultsForDialectAndBatchSizeAreAcceptedInEnvironment() {
        MockEnvironment env = requiredSecretsEnv();
        env.getPropertySources().addFirst(new MapPropertySource("applicationConfig", Map.of(
                "spring.jpa.properties.hibernate.dialect", "org.hibernate.dialect.PostgreSQLDialect",
                "spring.jpa.properties.hibernate.default_batch_fetch_size", "100")));
        assertThatCode(() -> RequiredLambdaPropertiesPostProcessor.check(env)).doesNotThrowAnyException();
    }

    @Test
    void jpaConnectionSettingFromAnySourceIsRejectedWithoutValue() {
        MockEnvironment env = requiredSecretsEnv();
        env.getPropertySources().addFirst(new MapPropertySource("systemEnvironment", Map.of(
                "SPRING_JPA_PROPERTIES_HIBERNATE_CONNECTION_URL", SECRET_VALUE)));
        assertThatThrownBy(() -> RequiredLambdaPropertiesPostProcessor.check(env))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("SPRING_JPA_PROPERTIES_HIBERNATE_CONNECTION_URL")
                .hasMessageNotContaining(SECRET_VALUE);
    }

    @Test
    void connectionFetchOverrideIsRejectedBecauseItWrapsTheDataSource() {
        MockEnvironment env = requiredSecretsEnv();
        env.getPropertySources().addFirst(new MapPropertySource("applicationConfig", Map.of(
                "spring.datasource.connection-fetch", "lazy")));
        assertThatThrownBy(() -> RequiredLambdaPropertiesPostProcessor.check(env))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.datasource.connection-fetch")
                .hasMessageNotContaining("lazy");
    }

    @Test
    void referenceNamedAfterForbiddenPropertyIsRejectedAtLoadTime() {
        ProtectedValueLoader.SecretFetcher neverCalled = (arn, timeout) -> {
            throw new AssertionError("비밀 조회가 호출되면 안 된다");
        };
        String refs = "{\"spring.jpa.properties.hibernate.connection.url\":"
                + "\"arn:aws:secretsmanager:ap-northeast-2:123456789012:secret:placeholder/db-AbCdEf\"}";
        assertThatThrownBy(() -> new ProtectedValueLoader(neverCalled, java.time.Duration.ofSeconds(5)).load(refs))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.jpa.properties.hibernate.connection.url")
                .hasMessageNotContaining("placeholder")
                .hasMessageNotContaining("123456789012");
    }

    private static MockEnvironment requiredSecretsEnv() {
        MockEnvironment env = new MockEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource(ProtectedValueEnvironmentPostProcessor.SOURCE_NAME, Map.of(
                "gateway.internal-secret", SECRET_VALUE,
                "jwt.secret-key", SECRET_VALUE,
                "spring.datasource.password", SECRET_VALUE)));
        env.getPropertySources().addFirst(new MapPropertySource("lambdaTestUrl", Map.of(
                "spring.datasource.url", BASE_URL)));
        return env;
    }
}
