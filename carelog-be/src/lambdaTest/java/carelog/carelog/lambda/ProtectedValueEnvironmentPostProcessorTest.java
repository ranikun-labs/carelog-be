package carelog.carelog.lambda;

import org.junit.jupiter.api.Test;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.mock.env.MockEnvironment;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 비밀 로더의 Spring 연결 시험(RPL-638). 실제 Secrets Manager 대신 가짜 조회 경계를 쓴다.
 */
class ProtectedValueEnvironmentPostProcessorTest {

    private static final String ARN = "arn:aws:secretsmanager:ap-northeast-2:123456789012:secret:carelog/gw-AbCdEf";

    @Test
    void fetchedValueWinsOverExistingEnvironmentValue() {
        ConfigurableEnvironment env = new MockEnvironment()
                .withProperty("gateway.internal-secret", "plain-from-env")
                .withProperty(ProtectedValueLoader.REFS_VARIABLE, "{\"gateway.internal-secret\":\"" + ARN + "\"}");

        ProtectedValueEnvironmentPostProcessor.applyRefs(env, (arn, timeout) -> {
            assertThat(arn).isEqualTo(ARN);
            return "fetched-secret";
        });

        assertThat(env.getProperty("gateway.internal-secret")).isEqualTo("fetched-secret");
        assertThat(env.getPropertySources().iterator().next().getName())
                .isEqualTo(ProtectedValueEnvironmentPostProcessor.SOURCE_NAME);
    }

    @Test
    void absentRefsLeavesEnvironmentUntouchedAndDoesNotFetch() {
        ConfigurableEnvironment env = new MockEnvironment().withProperty("gateway.internal-secret", "plain");
        ProtectedValueEnvironmentPostProcessor.applyRefs(env, (arn, timeout) -> {
            throw new AssertionError("조회하면 안 된다");
        });
        assertThat(env.getProperty("gateway.internal-secret")).isEqualTo("plain");
    }

    @Test
    void failureStopsStartupWithPropertyNameOnly() {
        ConfigurableEnvironment env = new MockEnvironment()
                .withProperty(ProtectedValueLoader.REFS_VARIABLE, "{\"gateway.internal-secret\":\"" + ARN + "\"}");

        assertThatThrownBy(() -> ProtectedValueEnvironmentPostProcessor.applyRefs(env, (arn, timeout) -> {
            throw new IllegalStateException("AccessDenied " + arn);
        }))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("gateway.internal-secret")
                .hasMessageNotContaining(ARN)
                .hasMessageNotContaining("AccessDenied");
    }

    @Test
    void sourceIsFirstSoItWinsOverSystemAndFileSources() {
        ConfigurableEnvironment env = new MockEnvironment()
                .withProperty(ProtectedValueLoader.REFS_VARIABLE, "{\"a.b\":\"" + ARN + "\"}");
        env.getPropertySources().addLast(new org.springframework.core.env.MapPropertySource("file", Map.of("a.b", "from-file")));

        ProtectedValueEnvironmentPostProcessor.applyRefs(env, (arn, timeout) -> "from-secret");

        assertThat(env.getProperty("a.b")).isEqualTo("from-secret");
    }
}
