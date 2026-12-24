package carelog.carelog.lambda;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 비밀 로더 시험(RPL-638). Docker와 AWS 없이 가짜 조회 경계로 돈다.
 *
 * <p>모든 값·ARN·본문은 시험용 가짜다. 실패 메시지에는 속성 이름만 있어야 하며, 값·ARN·응답 본문이 없어야 한다.
 */
class ProtectedValueLoaderTest {

    private static final String ARN_A = "arn:aws:secretsmanager:ap-northeast-2:123456789012:secret:carelog/app-AbCdEf";
    private static final String ARN_B = "arn:aws:secretsmanager:ap-northeast-2:123456789012:secret:carelog/db-GhIjKl";
    private static final Duration LONG = Duration.ofSeconds(5);

    /** 호출 횟수를 세고, 정해진 응답을 돌려주는 가짜 조회 경계. */
    static final class FakeFetcher implements ProtectedValueLoader.SecretFetcher {
        final Map<String, String> responses = new HashMap<>();
        final Map<String, RuntimeException> failures = new HashMap<>();
        final List<String> calls = new ArrayList<>();
        final List<Duration> timeouts = new ArrayList<>();

        @Override
        public String fetch(String secretArn, Duration timeout) {
            calls.add(secretArn);
            timeouts.add(timeout);
            if (failures.containsKey(secretArn)) {
                throw failures.get(secretArn);
            }
            return responses.get(secretArn);
        }
    }

    @Test
    void loadsEachPropertyAndFetchesSameSecretOnce() {
        FakeFetcher fetcher = new FakeFetcher();
        fetcher.responses.put(ARN_A, "{\"password\":\"pw-from-json\",\"user\":\"app\"}");
        fetcher.responses.put(ARN_B, "plain-secret-value");
        String refs = "{\"spring.datasource.password\":\"" + ARN_A + "#password\","
                + "\"spring.datasource.username\":\"" + ARN_A + "#user\","
                + "\"gateway.internal-secret\":\"" + ARN_B + "\"}";

        Map<String, String> values = new ProtectedValueLoader(fetcher, LONG).load(refs);

        assertThat(values).containsExactlyInAnyOrderEntriesOf(Map.of(
                "spring.datasource.password", "pw-from-json",
                "spring.datasource.username", "app",
                "gateway.internal-secret", "plain-secret-value"));
        assertThat(fetcher.calls).as("같은 ARN은 한 번만 조회").containsExactlyInAnyOrder(ARN_A, ARN_B);
    }

    @Test
    void duplicateReferenceKeyIsRejectedNotOverwritten() {
        FakeFetcher fetcher = new FakeFetcher();
        fetcher.responses.put(ARN_A, "first");
        fetcher.responses.put(ARN_B, "second");
        assertThatThrownBy(() -> new ProtectedValueLoader(fetcher, LONG).load(
                "{\"gateway.internal-secret\":\"" + ARN_A + "\",\"gateway.internal-secret\":\"" + ARN_B + "\"}"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(ProtectedValueLoader.REFS_VARIABLE)
                .hasMessageNotContaining(ARN_B);
        assertThat(fetcher.calls).isEmpty();
    }

    @Test
    void absentOrBlankInputLoadsNothing() {
        FakeFetcher fetcher = new FakeFetcher();
        assertThat(new ProtectedValueLoader(fetcher, LONG).load(null)).isEmpty();
        assertThat(new ProtectedValueLoader(fetcher, LONG).load("  ")).isEmpty();
        assertThat(fetcher.calls).isEmpty();
    }

    @Test
    void invalidJsonStopsWithoutEchoingInput() {
        assertThatThrownBy(() -> new ProtectedValueLoader(new FakeFetcher(), LONG).load("{\"a\": " + ARN_A))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(ProtectedValueLoader.REFS_VARIABLE)
                .hasMessageNotContaining(ARN_A);
    }

    @Test
    void nonObjectOrEmptyJsonStops() {
        assertThatThrownBy(() -> new ProtectedValueLoader(new FakeFetcher(), LONG).load("[\"" + ARN_A + "\"]"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(ProtectedValueLoader.REFS_VARIABLE);
        assertThatThrownBy(() -> new ProtectedValueLoader(new FakeFetcher(), LONG).load("{}"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(ProtectedValueLoader.REFS_VARIABLE);
    }

    @Test
    void emptyReferenceNamesOnlyTheProperty() {
        assertThatThrownBy(() -> new ProtectedValueLoader(new FakeFetcher(), LONG)
                .load("{\"spring.datasource.password\":\"  \"}"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.datasource.password");
    }

    @Test
    void invalidArnNamesOnlyTheProperty() {
        String bad = "arn:aws:s3:::not-a-secret#key";
        assertThatThrownBy(() -> new ProtectedValueLoader(new FakeFetcher(), LONG)
                .load("{\"gateway.internal-secret\":\"" + bad + "\"}"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("gateway.internal-secret")
                .hasMessageNotContaining(bad)
                .hasMessageNotContaining("not-a-secret");
    }

    @Test
    void fetchFailureDoesNotExposeSdkMessageOrArn() {
        FakeFetcher fetcher = new FakeFetcher();
        fetcher.failures.put(ARN_A, new IllegalArgumentException("denied for " + ARN_A + " body={\"SecretString\":\"leak\"}"));

        assertThatThrownBy(() -> new ProtectedValueLoader(fetcher, LONG)
                .load("{\"spring.datasource.password\":\"" + ARN_A + "#password\"}"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.datasource.password")
                .hasMessageContaining("IllegalArgumentException")
                .hasMessageNotContaining(ARN_A)
                .hasMessageNotContaining("leak")
                .hasMessageNotContaining("denied");
    }

    @Test
    void emptySecretNamesOnlyTheProperty() {
        FakeFetcher fetcher = new FakeFetcher();
        fetcher.responses.put(ARN_A, "   ");
        assertThatThrownBy(() -> new ProtectedValueLoader(fetcher, LONG)
                .load("{\"gateway.internal-secret\":\"" + ARN_A + "\"}"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("gateway.internal-secret")
                .hasMessageNotContaining(ARN_A);
    }

    @Test
    void missingJsonKeyNamesOnlyTheProperty() {
        FakeFetcher fetcher = new FakeFetcher();
        fetcher.responses.put(ARN_A, "{\"other\":\"secret-value-xyz\"}");
        assertThatThrownBy(() -> new ProtectedValueLoader(fetcher, LONG)
                .load("{\"spring.datasource.password\":\"" + ARN_A + "#password\"}"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.datasource.password")
                .hasMessageNotContaining("password\"")
                .hasMessageNotContaining("secret-value-xyz");
    }

    @Test
    void keyRequestedFromNonJsonSecretNamesOnlyTheProperty() {
        FakeFetcher fetcher = new FakeFetcher();
        fetcher.responses.put(ARN_A, "not-json-secret-body");
        assertThatThrownBy(() -> new ProtectedValueLoader(fetcher, LONG)
                .load("{\"spring.datasource.password\":\"" + ARN_A + "#password\"}"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.datasource.password")
                .hasMessageNotContaining("not-json-secret-body");
    }

    @Test
    void eachCallIsCappedByRemainingBudget() {
        FakeFetcher fetcher = new FakeFetcher();
        fetcher.responses.put(ARN_A, "a");
        fetcher.responses.put(ARN_B, "b");
        new ProtectedValueLoader(fetcher, LONG).load(
                "{\"x.a\":\"" + ARN_A + "\",\"x.b\":\"" + ARN_B + "\"}");
        assertThat(fetcher.timeouts).hasSize(2).allSatisfy(t ->
                assertThat(t).isLessThanOrEqualTo(ProtectedValueLoader.CALL_LIMIT).isPositive());
    }

    @Test
    void expiredBudgetStopsBeforeAnyFetch() {
        // 음수 제한 시간은 조회 전에 이미 지난 것으로 본다(시각 비교를 시험에서 결정적으로 만든다).
        FakeFetcher fetcher = new FakeFetcher();
        fetcher.responses.put(ARN_A, "value");
        assertThatThrownBy(() -> new ProtectedValueLoader(fetcher, Duration.ofSeconds(-1))
                .load("{\"gateway.internal-secret\":\"" + ARN_A + "\"}"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("제한 시간")
                .hasMessageContaining("gateway.internal-secret")
                .hasMessageNotContaining(ARN_A);
        assertThat(fetcher.calls).isEmpty();
    }
}
