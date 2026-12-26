package carelog.carelog.lambda;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * SSM Parameter Store 참조 시험(RPL-636). Docker와 AWS 없이 가짜 경계로 돈다.
 * 값·ARN·계정은 모두 시험용 가짜다. 실패 메시지에는 속성 이름만 있어야 한다.
 */
class ProtectedValueSsmTest {

    private static final String SECRET_ARN = "arn:aws:secretsmanager:ap-northeast-2:123456789012:secret:carelog/app-AbCdEf";
    private static final String SSM_DB = "arn:aws:ssm:ap-northeast-2:123456789012:parameter/ranikun/dev/carelog/db-password";
    private static final String SSM_JWT = "arn:aws:ssm:ap-northeast-2:123456789012:parameter/ranikun/dev/carelog/jwt-key";
    private static final String REGION = "ap-northeast-2";
    private static final Duration LONG = Duration.ofSeconds(5);
    private static final SecretFetcherUnsupported NO_SECRETS = new SecretFetcherUnsupported();

    static final class SecretFetcherUnsupported implements ProtectedValueLoader.SecretFetcher {
        @Override
        public String fetch(String secretArn, Duration timeout) {
            throw new AssertionError("Secrets Manager 조회가 없어야 한다");
        }
    }

    /** 이름 → 값을 가진 가짜 Parameter Store. 호출 기록을 남긴다. */
    static final class FakeSsm implements ProtectedValueLoader.ParameterFetcher {
        final Map<String, String> store = new HashMap<>();
        final Map<String, String> typeOverride = new HashMap<>();
        final List<List<String>> calls = new ArrayList<>();
        RuntimeException failure;

        @Override
        public ProtectedValueLoader.SsmBatch fetch(String region, List<String> names, Duration timeout) {
            calls.add(List.copyOf(names));
            if (failure != null) {
                throw failure;
            }
            Map<String, ProtectedValueLoader.SsmFound> found = new LinkedHashMap<>();
            List<String> invalid = new ArrayList<>();
            for (String name : names) {
                if (!store.containsKey(name)) {
                    invalid.add(name);
                    continue;
                }
                String arn = "arn:aws:ssm:" + region + ":123456789012:parameter" + name;
                found.put(name, new ProtectedValueLoader.SsmFound(arn,
                        typeOverride.getOrDefault(name, "SecureString"), store.get(name)));
            }
            return new ProtectedValueLoader.SsmBatch(found, invalid);
        }
    }

    private static ProtectedValueLoader loader(FakeSsm ssm, Duration budget) {
        return new ProtectedValueLoader(NO_SECRETS, ssm, budget, REGION);
    }

    @Test
    void mixedSecretsManagerAndSsmReferencesResolve() {
        FakeSsm ssm = new FakeSsm();
        ssm.store.put("/ranikun/dev/carelog/db-password", "pw-ssm");
        ssm.store.put("/ranikun/dev/carelog/jwt-key", "jwt-ssm");
        ProtectedValueLoader.SecretFetcher sm = (arn, t) -> "{\"user\":\"app\"}";
        String refs = "{\"spring.datasource.password\":\"" + SSM_DB + "\","
                + "\"jwt.secret-key\":\"" + SSM_JWT + "\","
                + "\"spring.datasource.username\":\"" + SECRET_ARN + "#user\"}";

        Map<String, String> values = new ProtectedValueLoader(sm, ssm, LONG, REGION).load(refs);

        assertThat(values).containsExactlyInAnyOrderEntriesOf(Map.of(
                "spring.datasource.password", "pw-ssm",
                "jwt.secret-key", "jwt-ssm",
                "spring.datasource.username", "app"));
    }

    @Test
    void splitsParametersIntoBatchesOfTen() {
        FakeSsm ssm = new FakeSsm();
        StringBuilder refs = new StringBuilder("{");
        for (int i = 0; i < 11; i++) {
            String name = "/ranikun/dev/carelog/k" + i;
            ssm.store.put(name, "v" + i);
            refs.append(i == 0 ? "" : ",").append("\"p.k").append(i).append("\":\"")
                    .append("arn:aws:ssm:ap-northeast-2:123456789012:parameter").append(name).append("\"");
        }
        refs.append("}");

        Map<String, String> values = loader(ssm, LONG).load(refs.toString());

        assertThat(values).hasSize(11);
        assertThat(ssm.calls).hasSize(2);
        assertThat(ssm.calls.get(0)).hasSize(10);
        assertThat(ssm.calls.get(1)).hasSize(1);
    }

    @Test
    void sameParameterIsFetchedOnlyOnce() {
        FakeSsm ssm = new FakeSsm();
        ssm.store.put("/ranikun/dev/carelog/db-password", "pw-ssm");
        String refs = "{\"a.one\":\"" + SSM_DB + "\",\"a.two\":\"" + SSM_DB + "\"}";

        Map<String, String> values = loader(ssm, LONG).load(refs);

        assertThat(values).containsEntry("a.one", "pw-ssm").containsEntry("a.two", "pw-ssm");
        assertThat(ssm.calls).hasSize(1);
        assertThat(ssm.calls.get(0)).containsExactly("/ranikun/dev/carelog/db-password");
    }

    @Test
    void responseInAnyOrderIsMatchedByNameAndArnNotPosition() {
        // GetParameters 응답은 요청 순서가 아니라 알파벳 순서로 온다. 위치로 짝짓지 않는지 역순 응답으로 확인한다.
        String[] names = {"/ranikun/dev/carelog/c-key", "/ranikun/dev/carelog/a-key", "/ranikun/dev/carelog/b-key"};
        Map<String, String> expected = Map.of(
                "p.c", "value-c", "p.a", "value-a", "p.b", "value-b");
        ProtectedValueLoader.ParameterFetcher reversed = (region, requested, timeout) -> {
            Map<String, ProtectedValueLoader.SsmFound> found = new LinkedHashMap<>();
            List<String> order = new ArrayList<>(List.of(names));
            java.util.Collections.reverse(order);
            for (String name : order) {
                String tag = name.substring(name.length() - 5, name.length() - 4);
                found.put(name, new ProtectedValueLoader.SsmFound(
                        "arn:aws:ssm:" + region + ":123456789012:parameter" + name, "SecureString", "value-" + tag));
            }
            return new ProtectedValueLoader.SsmBatch(found, List.of());
        };
        String refs = "{\"p.c\":\"arn:aws:ssm:ap-northeast-2:123456789012:parameter" + names[0] + "\","
                + "\"p.a\":\"arn:aws:ssm:ap-northeast-2:123456789012:parameter" + names[1] + "\","
                + "\"p.b\":\"arn:aws:ssm:ap-northeast-2:123456789012:parameter" + names[2] + "\"}";

        Map<String, String> values = new ProtectedValueLoader(NO_SECRETS, reversed, LONG, REGION).load(refs);

        assertThat(values).containsExactlyInAnyOrderEntriesOf(expected);
    }

    @Test
    void missingFromResponseNamesOnlyTheProperty() {
        FakeSsm ssm = new FakeSsm();
        ProtectedValueLoader.ParameterFetcher dropsEverything = (r, n, t) ->
                new ProtectedValueLoader.SsmBatch(Map.of(), List.of());
        assertThatThrownBy(() -> new ProtectedValueLoader(NO_SECRETS, dropsEverything, LONG, REGION)
                .load("{\"spring.datasource.password\":\"" + SSM_DB + "\"}"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.datasource.password")
                .hasMessageNotContaining(SSM_DB);
    }

    @Test
    void invalidParametersNameOnlyTheProperty() {
        FakeSsm ssm = new FakeSsm();
        assertThatThrownBy(() -> loader(ssm, LONG).load("{\"spring.datasource.password\":\"" + SSM_DB + "\"}"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.datasource.password")
                .hasMessageNotContaining("db-password");
    }

    @Test
    void emptyValueIsRejected() {
        FakeSsm ssm = new FakeSsm();
        ssm.store.put("/ranikun/dev/carelog/db-password", "  ");
        assertThatThrownBy(() -> loader(ssm, LONG).load("{\"spring.datasource.password\":\"" + SSM_DB + "\"}"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.datasource.password");
    }

    @Test
    void placeholderValuesAreRejected() {
        for (String placeholder : new String[] {"PLACEHOLDER_ME", "REPLACE_ME"}) {
            FakeSsm ssm = new FakeSsm();
            ssm.store.put("/ranikun/dev/carelog/db-password", placeholder);
            assertThatThrownBy(() -> loader(ssm, LONG).load("{\"spring.datasource.password\":\"" + SSM_DB + "\"}"))
                    .as(placeholder)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("spring.datasource.password")
                    .hasMessageNotContaining(placeholder);
        }
    }

    @Test
    void plainStringParameterIsRejected() {
        FakeSsm ssm = new FakeSsm();
        ssm.store.put("/ranikun/dev/carelog/db-password", "pw-plain");
        ssm.typeOverride.put("/ranikun/dev/carelog/db-password", "String");
        assertThatThrownBy(() -> loader(ssm, LONG).load("{\"spring.datasource.password\":\"" + SSM_DB + "\"}"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.datasource.password")
                .hasMessageNotContaining("pw-plain");
    }

    @Test
    void keyFragmentOnSsmReferenceIsRejected() {
        FakeSsm ssm = new FakeSsm();
        assertThatThrownBy(() -> loader(ssm, LONG).load("{\"spring.datasource.password\":\"" + SSM_DB + "#key\"}"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.datasource.password")
                .hasMessageNotContaining(SSM_DB);
        assertThat(ssm.calls).isEmpty();
    }

    @Test
    void responseArnMismatchIsRejected() {
        ProtectedValueLoader.ParameterFetcher otherAccount = (r, names, t) -> new ProtectedValueLoader.SsmBatch(
                Map.of("/ranikun/dev/carelog/db-password", new ProtectedValueLoader.SsmFound(
                        "arn:aws:ssm:ap-northeast-2:999999999999:parameter/ranikun/dev/carelog/db-password",
                        "SecureString", "pw")), List.of());
        assertThatThrownBy(() -> new ProtectedValueLoader(NO_SECRETS, otherAccount, LONG, REGION)
                .load("{\"spring.datasource.password\":\"" + SSM_DB + "\"}"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.datasource.password")
                .hasMessageNotContaining("999999999999");
    }

    @Test
    void permissionDeniedNamesOnlyExceptionClass() {
        FakeSsm ssm = new FakeSsm();
        ssm.failure = new IllegalArgumentException("AccessDenied for " + SSM_DB + " value=leak-me");
        assertThatThrownBy(() -> loader(ssm, LONG).load("{\"spring.datasource.password\":\"" + SSM_DB + "\"}"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.datasource.password")
                .hasMessageContaining("IllegalArgumentException")
                .hasMessageNotContaining(SSM_DB)
                .hasMessageNotContaining("leak-me")
                .hasMessageNotContaining("AccessDenied");
    }

    @Test
    void expiredBudgetStopsBeforeSsmCall() {
        FakeSsm ssm = new FakeSsm();
        ssm.store.put("/ranikun/dev/carelog/db-password", "pw");
        assertThatThrownBy(() -> loader(ssm, Duration.ofSeconds(-1))
                .load("{\"spring.datasource.password\":\"" + SSM_DB + "\"}"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("제한 시간")
                .hasMessageContaining("spring.datasource.password");
        assertThat(ssm.calls).isEmpty();
    }

    @Test
    void wrongAccountOrPathShapeIsRejectedBeforeAnyCall() {
        String[] bad = {
                "arn:aws:ssm:ap-northeast-2:12345:parameter/ranikun/dev/carelog/db-password",
                "arn:aws:ssm:ap-northeast-2:123456789012:parameter/other/dev/carelog/db-password",
                "arn:aws:ssm:ap-northeast-2:123456789012:parameter/ranikun/dev/carelog",
                "arn:aws:ssm:ap-northeast-2:123456789012:parameter/ranikun/dev/carelog/key/extra",
        };
        for (String arn : bad) {
            FakeSsm ssm = new FakeSsm();
            assertThatThrownBy(() -> loader(ssm, LONG).load("{\"spring.datasource.password\":\"" + arn + "\"}"))
                    .as(arn)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("spring.datasource.password")
                    .hasMessageNotContaining(arn);
            assertThat(ssm.calls).isEmpty();
        }
    }

    @Test
    void ssmRegionMustMatchRunRegionBeforeAnyCall() {
        String arn = "arn:aws:ssm:us-east-1:123456789012:parameter/ranikun/dev/carelog/db-password";
        FakeSsm ssm = new FakeSsm();
        assertThatThrownBy(() -> new ProtectedValueLoader(NO_SECRETS, ssm, LONG, REGION)
                .load("{\"spring.datasource.password\":\"" + arn + "\"}"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.datasource.password")
                .hasMessageNotContaining(arn)
                .hasMessageNotContaining("us-east-1");
        assertThat(ssm.calls).isEmpty();
    }

    @Test
    void ssmServiceMustBeCarelogBeforeAnyCall() {
        String[] bad = {
                "arn:aws:ssm:ap-northeast-2:123456789012:parameter/ranikun/dev/other/db-password",
                "arn:aws:ssm:ap-northeast-2:123456789012:parameter/ranikun/dev/CARELOG/db-password",
        };
        for (String arn : bad) {
            FakeSsm ssm = new FakeSsm();
            assertThatThrownBy(() -> new ProtectedValueLoader(NO_SECRETS, ssm, LONG, REGION)
                    .load("{\"spring.datasource.password\":\"" + arn + "\"}"))
                    .as(arn)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("spring.datasource.password")
                    .hasMessageNotContaining(arn);
            assertThat(ssm.calls).isEmpty();
        }
    }

    @Test
    void ssmReferenceWithoutKnownRunRegionIsRejectedBeforeAnyCall() {
        FakeSsm ssm = new FakeSsm();
        assertThatThrownBy(() -> new ProtectedValueLoader(NO_SECRETS, ssm, LONG, null)
                .load("{\"spring.datasource.password\":\"" + SSM_DB + "\"}"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.datasource.password")
                .hasMessageNotContaining(SSM_DB);
        assertThat(ssm.calls).isEmpty();
    }
}
