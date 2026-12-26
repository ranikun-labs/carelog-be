package carelog.carelog.lambda;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lambda 시작 시 비밀값을 읽어 Spring 속성 값으로 만든다(RPL-638, RPL-636).
 *
 * <p>입력: 환경 변수 {@value #REFS_VARIABLE}의 JSON 객체. 키는 Spring 속성 이름, 값은 참조다.
 * <ul>
 *   <li>Secrets Manager: {@code <ARN>} 또는 {@code <ARN>#<JSON 키>}</li>
 *   <li>SSM Parameter Store: {@code arn:aws:ssm:<리전>:<계정 12자리>:parameter/ranikun/<env>/carelog/<key>}.
 *       리전은 실행 리전(AWS_REGION)과 같아야 하고, 서비스 경로는 carelog여야 한다(RPL-638).
 *       {@code #key}는 허용하지 않는다. 값 하나당 파라미터 하나다.</li>
 * </ul>
 *
 * <p>규칙:
 * <ul>
 *   <li>같은 참조는 한 번만 조회한다. SSM은 리전별로 묶어 한 번에 최대 {@value #SSM_BATCH_SIZE}개씩 읽는다.</li>
 *   <li>SSM 응답은 WithDecryption으로 읽고, 누락·잘못된 이름·응답 ARN 불일치·빈 값·자리표시 값·SecureString 아닌 형식은 시작을 멈춘다.</li>
 *   <li>오류 메시지에는 속성 이름과 예외 종류만 남긴다. 값, ARN, 계정, JSON 키, 응답 본문, SDK 메시지는 남기지 않는다.</li>
 *   <li>Secrets Manager와 SSM은 같은 전체 시간 예산과 같은 호출별 상한({@value #CALL_LIMIT_SECONDS}초)을 공유한다.</li>
 * </ul>
 */
final class ProtectedValueLoader {

    static final String REFS_VARIABLE = "APP_PROTECTED_VALUE_REFS";

    /** SSM GetParameters 한 번에 읽는 최대 개수. */
    static final int SSM_BATCH_SIZE = 10;
    private static final long CALL_LIMIT_SECONDS = 3;

    /** Secrets Manager 비밀 ARN 모양. 파티션, 리전, 계정 12자리, secret: 뒤 이름을 요구한다. */
    private static final Pattern SECRET_ARN = Pattern.compile(
            "^arn:aws[a-zA-Z-]*:secretsmanager:[a-z0-9-]+:[0-9]{12}:secret:[A-Za-z0-9/_+=.@-]+(-[A-Za-z0-9]{6})?$");

    /** SSM 파라미터 ARN. 경로는 ranikun/<env>/<service>/<key> 네 단계만 허용한다. 리전과 계정을 잡는다. */
    private static final Pattern SSM_ARN = Pattern.compile(
            "^arn:aws:ssm:([a-z0-9-]+):([0-9]{12}):parameter/(ranikun/[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+)$");

    private static final String SSM_PREFIX = "arn:aws:ssm:";
    /** 이 Lambda가 읽는 SSM 서비스 경로(ranikun/<env>/carelog/<key>). */
    static final String SSM_SERVICE = "carelog";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ObjectMapper STRICT_MAPPER = new ObjectMapper()
            .configure(JsonParser.Feature.STRICT_DUPLICATE_DETECTION, true);

    /** 조회 한 번의 상한. 전체 제한 시간이 남아 있으면 그보다 짧게 잘라 보낸다. */
    static final Duration CALL_LIMIT = Duration.ofSeconds(CALL_LIMIT_SECONDS);

    /** 비밀 한 개를 가져오는 경계. 운영은 Secrets Manager SDK, 시험은 가짜 구현을 넣는다. */
    interface SecretFetcher {
        /**
         * 비밀 문자열을 돌려준다. {@code timeout}을 넘기면 실패해야 한다.
         * 실패하면 예외를 던진다(예외 메시지는 로더가 버리므로 내용에 의존하지 않는다).
         */
        String fetch(String secretArn, Duration timeout);
    }

    /** SSM 파라미터 하나의 응답. 형식은 SDK 문자열 그대로(예: SecureString). */
    record SsmFound(String arn, String type, String value) {
    }

    /** GetParameters 한 번의 응답: 찾은 것(이름→값), 잘못된 이름 목록. */
    record SsmBatch(Map<String, SsmFound> found, List<String> invalid) {
    }

    /** SSM 파라미터 묶음을 WithDecryption으로 읽는 경계. names는 같은 리전의 최대 10개다. */
    interface ParameterFetcher {
        SsmBatch fetch(String region, List<String> names, Duration timeout);
    }

    private final SecretFetcher fetcher;
    private final ParameterFetcher parameters;
    private final Duration budget;
    /** 실행 리전(AWS_REGION). SSM 참조의 리전은 이것과 같아야 한다. null이면 SSM 참조를 거절한다. */
    private final String runRegion;

    ProtectedValueLoader(SecretFetcher fetcher, Duration budget) {
        this(fetcher, (region, names, timeout) -> {
            throw new IllegalStateException("SSM 조회 경계가 없다");
        }, budget, null);
    }

    ProtectedValueLoader(SecretFetcher fetcher, ParameterFetcher parameters, Duration budget, String runRegion) {
        this.fetcher = fetcher;
        this.parameters = parameters;
        this.budget = budget;
        this.runRegion = runRegion;
    }

    /** 속성 이름 → 값. 입력이 비어 있으면 빈 맵이다. */
    Map<String, String> load(String refsJson) {
        if (refsJson == null || refsJson.isBlank()) {
            return Map.of();
        }
        Map<String, String> refs = parseRefs(refsJson);
        List<ParsedRef> parsed = new ArrayList<>();
        for (Map.Entry<String, String> entry : refs.entrySet()) {
            parsed.add(parseRef(entry.getKey(), entry.getValue()));
        }

        long deadline = System.nanoTime() + budget.toNanos();
        Map<String, String> secretCache = new HashMap<>();
        for (ParsedRef ref : parsed) {
            if (ref.ssm() == null && !secretCache.containsKey(ref.arn())) {
                Duration timeout = timeoutOrFail(deadline, ref.name());
                secretCache.put(ref.arn(), fetchSecret(ref.name(), ref.arn(), timeout));
            }
        }
        Map<String, String> ssmValues = fetchSsm(parsed, deadline);

        Map<String, String> values = new LinkedHashMap<>();
        for (ParsedRef ref : parsed) {
            if (ref.ssm() != null) {
                values.put(ref.name(), ssmValues.get(ref.arn()));
            } else {
                values.put(ref.name(), extract(ref.name(), secretCache.get(ref.arn()), ref.key()));
            }
        }
        return values;
    }

    private Duration timeoutOrFail(long deadline, String name) {
        Duration remaining = Duration.ofNanos(deadline - System.nanoTime());
        if (remaining.isNegative() || remaining.isZero()) {
            throw new IllegalStateException("비밀 조회 제한 시간 초과: 속성 " + name);
        }
        return remaining.compareTo(CALL_LIMIT) < 0 ? remaining : CALL_LIMIT;
    }

    /** SSM 참조를 리전별 중복 없는 이름 묶음(최대 10개)으로 읽고, 응답을 검사해 ARN→값을 만든다. */
    private Map<String, String> fetchSsm(List<ParsedRef> parsed, long deadline) {
        // 리전 → (ARN → 대표 속성 이름). 같은 ARN은 한 번만 조회한다.
        Map<String, Map<String, String>> byRegion = new LinkedHashMap<>();
        for (ParsedRef ref : parsed) {
            if (ref.ssm() != null) {
                byRegion.computeIfAbsent(ref.ssm().region(), r -> new LinkedHashMap<>())
                        .putIfAbsent(ref.arn(), ref.name());
            }
        }
        Map<String, String> values = new HashMap<>();
        for (Map.Entry<String, Map<String, String>> regionEntry : byRegion.entrySet()) {
            List<String> arns = new ArrayList<>(regionEntry.getValue().keySet());
            for (int from = 0; from < arns.size(); from += SSM_BATCH_SIZE) {
                List<String> chunk = arns.subList(from, Math.min(from + SSM_BATCH_SIZE, arns.size()));
                List<String> names = new ArrayList<>();
                for (String arn : chunk) {
                    names.add(ssmName(arn));
                }
                String firstProperty = regionEntry.getValue().get(chunk.get(0));
                Duration timeout = timeoutOrFail(deadline, firstProperty);
                SsmBatch batch = callParameters(regionEntry.getKey(), names, timeout, firstProperty);
                if (batch == null) {
                    throw new IllegalStateException("비밀 조회 실패: 속성 " + firstProperty);
                }
                for (String arn : chunk) {
                    String property = regionEntry.getValue().get(arn);
                    values.put(arn, checkParameter(property, arn, ssmName(arn), batch));
                }
            }
        }
        return values;
    }

    private SsmBatch callParameters(String region, List<String> names, Duration timeout, String property) {
        try {
            return parameters.fetch(region, names, timeout);
        } catch (RuntimeException e) {
            // SDK 메시지에는 이름·계정·응답 일부가 들어갈 수 있으므로 예외 종류 이름만 남긴다.
            throw new IllegalStateException("비밀 조회 실패: 속성 " + property + " (" + e.getClass().getSimpleName() + ")");
        }
    }

    private static String checkParameter(String property, String arn, String name, SsmBatch batch) {
        for (String invalid : batch.invalid() == null ? List.<String>of() : batch.invalid()) {
            if (name.equals(invalid)) {
                throw new IllegalStateException("SSM 파라미터를 읽을 수 없다: 속성 " + property);
            }
        }
        SsmFound found = batch.found() == null ? null : batch.found().get(name);
        if (found == null) {
            throw new IllegalStateException("SSM 응답에 파라미터가 없다: 속성 " + property);
        }
        if (!arn.equals(found.arn())) {
            throw new IllegalStateException("SSM 응답 ARN이 요청과 다르다: 속성 " + property);
        }
        if (!"SecureString".equals(found.type())) {
            throw new IllegalStateException("SSM 파라미터가 SecureString이 아니다: 속성 " + property);
        }
        String value = found.value();
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("SSM 값이 비어 있다: 속성 " + property);
        }
        if (value.startsWith("PLACEHOLDER") || value.equals("REPLACE_ME")) {
            throw new IllegalStateException("SSM 값이 자리표시 값이다: 속성 " + property);
        }
        return value;
    }

    private Map<String, String> parseRefs(String refsJson) {
        JsonNode root;
        try {
            // 같은 키가 두 번 있으면 뒤 값이 이기는 것을 막으려고 STRICT 파서를 쓴다.
            root = STRICT_MAPPER.readTree(refsJson);
        } catch (JsonProcessingException e) {
            // 입력 내용은 남기지 않는다.
            throw new IllegalStateException(REFS_VARIABLE + " 형식이 JSON 객체가 아니거나 같은 키가 중복되었다");
        }
        if (root == null || !root.isObject() || root.isEmpty()) {
            throw new IllegalStateException(REFS_VARIABLE + " 형식이 JSON 객체가 아니거나 비어 있다");
        }
        Map<String, String> refs = new LinkedHashMap<>();
        for (Iterator<Map.Entry<String, JsonNode>> it = root.fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> field = it.next();
            if (!field.getValue().isTextual() || field.getValue().asText().isBlank()) {
                throw new IllegalStateException("비밀 참조가 비어 있다: 속성 " + field.getKey());
            }
            refs.put(field.getKey(), field.getValue().asText());
        }
        return refs;
    }

    private record SsmRef(String region) {
    }

    /** name: 속성 이름. arn: 조회 키(Secrets Manager ARN 또는 SSM ARN). ssm: SSM 참조면 값이 있다. */
    private record ParsedRef(String name, String arn, String key, SsmRef ssm) {
    }

    private ParsedRef parseRef(String name, String raw) {
        // 연결 설정 이름은 비밀 참조로도 넣을 수 없다. 값과 무관하게 속성 이름만 남긴다(RPL-638).
        if (DatasourceGuard.isForbiddenPropertyName(name)) {
            throw new IllegalStateException("비밀 참조로 쓸 수 없는 속성이다: 속성 " + name);
        }
        if (raw.startsWith(SSM_PREFIX)) {
            Matcher m = SSM_ARN.matcher(raw);
            if (!m.matches()) {
                throw new IllegalStateException("SSM 파라미터 ARN 형식이 잘못되었다: 속성 " + name);
            }
            // 리전은 실행 리전과 같아야 하고, 서비스 경로는 carelog여야 한다. 둘 다 호출 전에 거절한다(RPL-638).
            if (runRegion == null || runRegion.isBlank()) {
                throw new IllegalStateException("실행 리전을 알 수 없어 SSM 참조를 검사할 수 없다: 속성 " + name);
            }
            if (!runRegion.equals(m.group(1))) {
                throw new IllegalStateException("SSM 파라미터 리전이 실행 리전과 다르다: 속성 " + name);
            }
            if (!SSM_SERVICE.equals(m.group(3).split("/")[2])) {
                throw new IllegalStateException("SSM 파라미터 서비스 경로가 carelog가 아니다: 속성 " + name);
            }
            return new ParsedRef(name, raw, null, new SsmRef(m.group(1)));
        }
        int hash = raw.indexOf('#');
        String arn = hash < 0 ? raw : raw.substring(0, hash);
        String key = hash < 0 ? null : raw.substring(hash + 1);
        if (!SECRET_ARN.matcher(arn).matches() || (key != null && key.isBlank())) {
            throw new IllegalStateException("비밀 ARN 형식이 잘못되었다: 속성 " + name);
        }
        return new ParsedRef(name, arn, key, null);
    }

    /** SSM ARN에서 파라미터 이름을 만든다. 예: parameter/ranikun/dev/svc/key → /ranikun/dev/svc/key */
    private static String ssmName(String arn) {
        Matcher m = SSM_ARN.matcher(arn);
        if (!m.matches()) {
            throw new IllegalStateException("SSM 파라미터 ARN 형식이 잘못되었다");
        }
        return "/" + m.group(3);
    }

    private String fetchSecret(String name, String arn, Duration timeout) {
        String secret;
        try {
            secret = fetcher.fetch(arn, timeout);
        } catch (RuntimeException e) {
            // SDK 메시지에는 ARN과 응답 일부가 들어갈 수 있으므로 예외 종류 이름만 남긴다.
            throw new IllegalStateException("비밀 조회 실패: 속성 " + name + " (" + e.getClass().getSimpleName() + ")");
        }
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException("비밀 값이 비어 있다: 속성 " + name);
        }
        return secret;
    }

    private static String extract(String name, String secret, String key) {
        if (key == null) {
            return secret;
        }
        JsonNode document;
        try {
            document = MAPPER.readTree(secret);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("비밀이 JSON 문서가 아니라 키를 고를 수 없다: 속성 " + name);
        }
        JsonNode value = document == null ? null : document.get(key);
        if (value == null || !value.isTextual() || value.asText().isBlank()) {
            throw new IllegalStateException("비밀 JSON에 값이 없다: 속성 " + name);
        }
        return value.asText();
    }
}
