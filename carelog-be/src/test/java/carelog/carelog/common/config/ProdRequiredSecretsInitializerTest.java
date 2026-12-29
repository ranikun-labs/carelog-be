package carelog.carelog.common.config;

import org.junit.jupiter.api.Test;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.mock.env.MockEnvironment;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 배포(prod) 프로필의 필수 비밀 점검 시험(RPL-653). 값은 모두 가짜다.
 * 실패 메시지에는 속성 이름만 있어야 하며 값은 없어야 한다.
 */
class ProdRequiredSecretsInitializerTest {

    private static final String SECRET = "synthetic-value-that-must-not-appear-0123456789";

    private static MockEnvironment prod(Map<String, String> secrets) {
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles("prod");
        env.getPropertySources().addFirst(new MapPropertySource("test-secrets", Map.copyOf(secrets)));
        return env;
    }

    private static Map<String, String> valid() {
        return Map.of(
                "spring.datasource.password", SECRET,
                "jwt.secret-key", SECRET,
                "gateway.internal-secret", SECRET);
    }

    @Test
    void validSecretsStartInProd() {
        assertThatCode(() -> ProdRequiredSecretsInitializer.check(prod(valid()))).doesNotThrowAnyException();
    }

    @Test
    void blankGatewaySecretStopsStartupNamingOnlyTheProperty() {
        Map<String, String> secrets = new java.util.HashMap<>(valid());
        secrets.put("gateway.internal-secret", "   ");
        assertThatThrownBy(() -> ProdRequiredSecretsInitializer.check(prod(secrets)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("gateway.internal-secret")
                .hasMessageNotContaining(SECRET);
    }

    @Test
    void emptyDatabasePasswordStopsStartup() {
        Map<String, String> secrets = new java.util.HashMap<>(valid());
        secrets.put("spring.datasource.password", "");
        assertThatThrownBy(() -> ProdRequiredSecretsInitializer.check(prod(secrets)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.datasource.password");
    }

    @Test
    void placeholderValuesStopStartupForEveryRequiredName() {
        for (String name : ProdRequiredSecretsInitializer.REQUIRED) {
            for (String placeholder : new String[] {"PLACEHOLDER_CHANGE_ME", "REPLACE_ME"}) {
                Map<String, String> secrets = new java.util.HashMap<>(valid());
                secrets.put(name, placeholder);
                assertThatThrownBy(() -> ProdRequiredSecretsInitializer.check(prod(secrets)))
                        .as(name + " " + placeholder)
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining(name)
                        .hasMessageNotContaining(placeholder);
            }
        }
    }

    @Test
    void missingSecretStopsStartupNamingOnlyTheProperty() {
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles("prod");
        env.getPropertySources().addFirst(new MapPropertySource("test-secrets", Map.of(
                "spring.datasource.password", SECRET,
                "jwt.secret-key", SECRET,
                "gateway.internal-secret", "${GATEWAY_INTERNAL_SECRET}")));
        assertThatThrownBy(() -> ProdRequiredSecretsInitializer.check(env))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("gateway.internal-secret")
                .hasMessageNotContaining("GATEWAY_INTERNAL_SECRET");
    }

    @Test
    void nonProdProfilesKeepTheirExistingBehavior() {
        MockEnvironment local = new MockEnvironment();
        local.setActiveProfiles("local");
        local.getPropertySources().addFirst(new MapPropertySource("test-secrets",
                Map.of("gateway.internal-secret", "")));
        GenericApplicationContext context = new GenericApplicationContext();
        context.setEnvironment(local);
        assertThatCode(() -> new ProdRequiredSecretsInitializer().initialize(context)).doesNotThrowAnyException();
    }

    @Test
    void prodInitializerRunsTheCheckOnTheContextEnvironment() {
        GenericApplicationContext context = new GenericApplicationContext();
        Map<String, String> secrets = new java.util.HashMap<>(valid());
        secrets.put("jwt.secret-key", "");
        context.setEnvironment(prod(secrets));
        assertThatThrownBy(() -> new ProdRequiredSecretsInitializer().initialize(context))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("jwt.secret-key");
    }
}
