package carelog.carelog.lambda;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Lambda 시작 시 비밀값을 Secrets Manager에서 읽어 Spring 속성 값으로 만든다(RPL-638).
 *
 * <p>입력: 환경 변수 {@value #REFS_VARIABLE}의 JSON 객체. 키는 Spring 속성 이름, 값은 {@code <ARN>} 또는
 * {@code <ARN>#<JSON 키>}(비밀이 JSON 문서이고 그 안의 한 키만 쓸 때)다.
 *
 * <p>규칙:
 * <ul>
 *   <li>같은 ARN은 한 번만 조회한다.</li>
 *   <li>오류(JSON 형식, 잘못된 ARN, 빈 값, 키 없음, 조회 실패, 제한 시간 초과)는 시작을 멈춘다.</li>
 *   <li>오류 메시지에는 속성 이름만 남긴다. 값, ARN, JSON 키, 응답 본문, SDK 메시지는 남기지 않는다.</li>
 *   <li>전체 제한 시간을 넘으면 남은 조회를 하지 않고 실패한다.</li>
 * </ul>
 */
final class ProtectedValueLoader {

    static final String REFS_VARIABLE = "APP_PROTECTED_VALUE_REFS";

    /** Secrets Manager 비밀 ARN 모양. 파티션, 리전, 계정 12자리, secret: 뒤 이름을 요구한다. */
    private static final Pattern SECRET_ARN = Pattern.compile(
            "^arn:aws[a-zA-Z-]*:secretsmanager:[a-z0-9-]+:[0-9]{12}:secret:[A-Za-z0-9/_+=.@-]+(-[A-Za-z0-9]{6})?$");

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ObjectMapper STRICT_MAPPER = new ObjectMapper()
            .configure(JsonParser.Feature.STRICT_DUPLICATE_DETECTION, true);

    /** 조회 한 번의 상한. 전체 제한 시간이 남아 있으면 그보다 짧게 잘라 보낸다. */
    static final Duration CALL_LIMIT = Duration.ofSeconds(3);

    /** 비밀 한 개를 가져오는 경계. 운영은 Secrets Manager SDK, 시험은 가짜 구현을 넣는다. */
    interface SecretFetcher {
        /**
         * 비밀 문자열을 돌려준다. {@code timeout}을 넘기면 실패해야 한다.
         * 실패하면 예외를 던진다(예외 메시지는 로더가 버리므로 내용에 의존하지 않는다).
         */
        String fetch(String secretArn, Duration timeout);
    }

    private final SecretFetcher fetcher;
    private final Duration budget;

    ProtectedValueLoader(SecretFetcher fetcher, Duration budget) {
        this.fetcher = fetcher;
        this.budget = budget;
    }

    /** 속성 이름 → 값. 입력이 비어 있으면 빈 맵이다. */
    Map<String, String> load(String refsJson) {
        if (refsJson == null || refsJson.isBlank()) {
            return Map.of();
        }
        Map<String, String> refs = parseRefs(refsJson);
        Map<String, String> fetched = new HashMap<>();
        Map<String, String> values = new LinkedHashMap<>();
        long deadline = System.nanoTime() + budget.toNanos();
        for (Map.Entry<String, String> entry : refs.entrySet()) {
            String name = entry.getKey();
            ParsedRef ref = parseRef(name, entry.getValue());
            String secret = fetched.get(ref.arn());
            if (secret == null) {
                Duration remaining = Duration.ofNanos(deadline - System.nanoTime());
                if (remaining.isNegative() || remaining.isZero()) {
                    throw new IllegalStateException("비밀 조회 제한 시간 초과: 속성 " + name);
                }
                Duration timeout = remaining.compareTo(CALL_LIMIT) < 0 ? remaining : CALL_LIMIT;
                secret = fetchOnce(name, ref.arn(), timeout);
                fetched.put(ref.arn(), secret);
            }
            values.put(name, extract(name, secret, ref.key()));
        }
        return values;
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

    private record ParsedRef(String arn, String key) {
    }

    private static ParsedRef parseRef(String name, String raw) {
        int hash = raw.indexOf('#');
        String arn = hash < 0 ? raw : raw.substring(0, hash);
        String key = hash < 0 ? null : raw.substring(hash + 1);
        if (!SECRET_ARN.matcher(arn).matches() || (key != null && key.isBlank())) {
            throw new IllegalStateException("비밀 ARN 형식이 잘못되었다: 속성 " + name);
        }
        return new ParsedRef(arn, key);
    }

    private String fetchOnce(String name, String arn, Duration timeout) {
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
