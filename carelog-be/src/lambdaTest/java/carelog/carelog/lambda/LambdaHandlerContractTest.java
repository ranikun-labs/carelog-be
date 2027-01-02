package carelog.carelog.lambda;

import carelog.carelog.common.config.TenantContext;
import com.amazonaws.services.lambda.runtime.Context;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.security.core.context.SecurityContextHolder;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * API Gateway REST 프록시 이벤트로 {@link StreamLambdaHandler}를 직접 호출하는 계약 시험(RPL-638).
 *
 * <p>DB는 Testcontainers PostgreSQL을 쓴다(Docker 필요, PR CI에서 실행). Lambda 프로필은 기동 때 Flyway를 돌리지
 * 않으므로, 이 시험이 시작 전에 같은 V 파일을 직접 적용한다. 값은 모두 시험용 가짜다.
 */
class LambdaHandlerContractTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String GATEWAY_SECRET = "lambda-test-gateway-secret";
    private static final String ALLOWED_ORIGIN = "https://lambda-contract-test.invalid";
    private static final String DB_REF = "arn:aws:secretsmanager:ap-northeast-2:123456789012:secret:contract/db-AbCdEf";
    private static final String JWT_REF = "arn:aws:secretsmanager:ap-northeast-2:123456789012:secret:contract/jwt-AbCdEf";
    private static final String GW_REF = "arn:aws:secretsmanager:ap-northeast-2:123456789012:secret:contract/gw-AbCdEf";
    /** 시험용 CA와 서버 인증서(실행할 때 만든다). 개인키는 저장소에 없다. */
    private static final TestTlsFixture TLS = createTls();
    /**
     * TLS를 켠 시험 DB. 서버 인증서는 시험 CA가 서명했고, 주소는 DatasourceGuard가 verify-full로 확정한다.
     * 신뢰 CA 경로만 시험 seam으로 바꾼다. 평문 연결이나 TLS 끄기 설정은 쓰지 않는다.
     */
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withCopyFileToContainer(MountableFile.forHostPath(TLS.serverCert(), 0644), "/etc/carelog-test/server.crt")
            .withCopyFileToContainer(MountableFile.forHostPath(TLS.serverKey(), 0600), "/etc/carelog-test/server.key")
            // 복사된 파일은 root 소유다. 서버 프로세스는 postgres 사용자로 뜨므로, postgres 소유 사본을 만든 뒤 공식 진입점으로 넘긴다.
            .withCommand("sh", "-c",
                    "install -d -o postgres -g postgres -m 700 /var/lib/carelog-test"
                            + " && install -o postgres -g postgres -m 600 /etc/carelog-test/server.key /var/lib/carelog-test/server.key"
                            + " && install -o postgres -g postgres -m 644 /etc/carelog-test/server.crt /var/lib/carelog-test/server.crt"
                            + " && exec /usr/local/bin/docker-entrypoint.sh postgres -c ssl=on"
                            + " -c ssl_cert_file=/var/lib/carelog-test/server.crt"
                            + " -c ssl_key_file=/var/lib/carelog-test/server.key");

    private static TestTlsFixture createTls() {
        try {
            return TestTlsFixture.create();
        } catch (java.io.IOException e) {
            throw new IllegalStateException("시험 TLS 자료를 만들지 못했다", e);
        }
    }

    @BeforeAll
    static void startPostgresAndConfigureLambdaEnvironment() {
        POSTGRES.start();
        // 시험 CA만 신뢰한다. 운영 경로(/var/task/rds-ca.pem)는 바뀌지 않는다.
        DatasourceGuard.trustAnchorPath = TLS.caFile().toString();
        Flyway.configure()
                .dataSource(DatasourceGuard.canonicalUrl(POSTGRES.getJdbcUrl()), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration")
                .load()
                .migrate();
        // 환경 변수 대신 시스템 속성으로 넣는다(Spring placeholder는 둘 다 읽는다). StreamLambdaHandler 초기화 전에 설정한다.
        System.setProperty("SPRING_DATASOURCE_URL", POSTGRES.getJdbcUrl());
        System.setProperty("SPRING_DATASOURCE_USERNAME", POSTGRES.getUsername());
        // 필수 비밀 3개는 참조로만 받는다(RPL-638). 조회 경계는 시험용 가짜이며 값은 시험 내부에서만 쓴다.
        System.setProperty("APP_PROTECTED_VALUE_REFS",
                "{\"spring.datasource.password\":\"" + DB_REF + "\","
                        + "\"jwt.secret-key\":\"" + JWT_REF + "\","
                        + "\"gateway.internal-secret\":\"" + GW_REF + "\"}");
        ProtectedValueEnvironmentPostProcessor.secretFetcherForTesting = (arn, timeout) -> switch (arn) {
            case DB_REF -> POSTGRES.getPassword();
            case JWT_REF -> "lambda-contract-test-signing-key-at-least-32-bytes";
            case GW_REF -> GATEWAY_SECRET;
            default -> throw new IllegalStateException("unexpected test reference");
        };
        System.setProperty("REDIS_HOST", "localhost");
        System.setProperty("REDIS_PORT", "6379");
        System.setProperty("VALKEY_TLS_ENABLED", "false");
        System.setProperty("JWT_ACCESS_TOKEN_VALIDITY", "3600000");
        System.setProperty("JWT_REFRESH_TOKEN_VALIDITY", "86400000");
        System.setProperty("CARELOG_CORS_ALLOWED_ORIGINS", ALLOWED_ORIGIN);
    }

    @AfterAll
    static void restoreSeams() {
        DatasourceGuard.trustAnchorPath = DatasourceGuard.CA_PATH;
        ProtectedValueEnvironmentPostProcessor.secretFetcherForTesting = null;
    }

    /** 서버 인증서를 서명하지 않은 CA로는 연결이 실패해야 한다(검증 경계가 실제로 막는지 확인). */
    @Test
    void untrustedCaIsRefusedAtConnect() throws Exception {
        DatasourceGuard.trustAnchorPath = TLS.wrongCaFile().toString();
        try {
            String url = DatasourceGuard.canonicalUrl(POSTGRES.getJdbcUrl());
            assertThatThrownBy(() -> {
                try (Connection ignored = DriverManager.getConnection(url, POSTGRES.getUsername(), POSTGRES.getPassword())) {
                    // 여기 도달하면 신뢰하지 않는 CA가 통과한 것이다.
                }
            }).isInstanceOf(java.sql.SQLException.class);
        } finally {
            DatasourceGuard.trustAnchorPath = TLS.caFile().toString();
        }
    }

    @Test
    void startsAndRefusesUnauthenticatedBusinessRequestsLikeEcs() throws Exception {
        // 첫 호출이 컨텍스트 기동을 겸한다. 인증 헤더가 없는 업무 요청은 ECS와 같은 401이어야 한다.
        JsonNode response = invoke(event("GET", "/api/v1/users/customers", headers(), null, "203.0.113.7"));
        assertThat(response.get("statusCode").asInt()).isEqualTo(401);
    }

    @Test
    void customerCreateAndListKeepTheExistingContractAndUtf8() throws Exception {
        Map<String, String> manager = managerHeaders(UUID.randomUUID(), UUID.randomUUID());
        String name = "한글 고객 " + UUID.randomUUID().toString().substring(0, 8);
        JsonNode created = invoke(event("POST", "/api/v1/users/customers", withJson(manager),
                "{\"displayName\":\"" + name + "\",\"customerMemo\":\"메모 한글\"}", "198.51.100.2"));
        assertThat(created.get("statusCode").asInt()).as("POST customer: %s", created.get("body")).isEqualTo(201);
        assertThat(body(created).at("/data/displayName").asText()).isEqualTo(name);

        JsonNode listed = invoke(event("GET", "/api/v1/users/customers", headers(manager), null, "198.51.100.2"));
        assertThat(listed.get("statusCode").asInt()).isEqualTo(200);
        assertThat(body(listed).get("data").toString()).contains(name);
        assertThat(TenantContext.get()).as("요청이 끝나면 TenantContext는 비어 있어야 한다").isNull();
    }

    @Test
    void wrongGatewaySecretAndMissingUserAreRefusedAsBefore() throws Exception {
        Map<String, String> wrongSecret = managerHeaders(UUID.randomUUID(), UUID.randomUUID());
        wrongSecret.put("X-Gateway-Secret", "wrong");
        JsonNode forbidden = invoke(event("GET", "/api/v1/users/customers", headers(wrongSecret), null, "198.51.100.2"));
        assertThat(forbidden.get("statusCode").asInt()).isEqualTo(403);
        assertRequestContextCleared();

        Map<String, String> noUser = new LinkedHashMap<>();
        noUser.put("X-Gateway-Secret", GATEWAY_SECRET);
        noUser.put("X-Role", "MANAGER");
        JsonNode unauthorized = invoke(event("GET", "/api/v1/users/customers", headers(noUser), null, "198.51.100.2"));
        assertThat(unauthorized.get("statusCode").asInt()).isEqualTo(401);
        assertRequestContextCleared();
    }

    @Test
    void organizationBIsolatedFromOrganizationA() throws Exception {
        Map<String, String> managerA = managerHeaders(UUID.randomUUID(), UUID.randomUUID());
        Map<String, String> managerB = managerHeaders(UUID.randomUUID(), UUID.randomUUID());
        String nameA = "조직A 고객 " + UUID.randomUUID();
        JsonNode created = invoke(event("POST", "/api/v1/users/customers", withJson(managerA),
                "{\"displayName\":\"" + nameA + "\"}", "198.51.100.2"));
        assertThat(created.get("statusCode").asInt()).as("POST customer A: %s", created.get("body")).isEqualTo(201);
        String publicId = body(created).at("/data/publicId").asText();

        JsonNode listB = invoke(event("GET", "/api/v1/users/customers", headers(managerB), null, "198.51.100.2"));
        assertThat(body(listB).get("data").toString()).doesNotContain(nameA);
        JsonNode detailB = invoke(event("GET", "/api/v1/users/customers/" + publicId, headers(managerB), null, "198.51.100.2"));
        assertThat(detailB.get("statusCode").asInt()).isNotEqualTo(200);
        assertThat(TenantContext.get()).isNull();
    }

    @Test
    void internalPathsStayClosedWhateverTheSourceIp() throws Exception {
        String claimsPath = "/api/v1/internal/identity/claims/" + UUID.randomUUID();
        String enrollmentPath = "/api/v1/internal/v1/identity/carelog/enrollments/" + UUID.randomUUID();
        // 127.0.0.1은 loopback 흉내, 10.x는 내부망 흉내, 203.0.113.9는 외부 주소다.
        for (String sourceIp : new String[] {"127.0.0.1", "10.0.0.5", "203.0.113.9"}) {
            JsonNode claims = invoke(event("GET", claimsPath, managerHeaders(UUID.randomUUID(), UUID.randomUUID()), null, sourceIp));
            assertThat(claims.get("statusCode").asInt()).as("claims from %s: %s", sourceIp, claims.get("body")).isEqualTo(403);
            JsonNode enrollment = invoke(event("PUT", enrollmentPath, headers(), "{}", sourceIp));
            assertThat(enrollment.get("statusCode").asInt()).as("enrollment from " + sourceIp).isEqualTo(403);
        }
    }

    @Test
    void missingOrMalformedEventPathReturnsNotFound() throws Exception {
        for (String eventJson : new String[] {"", "   ", "null", "{}", "{\"path\":123}", "{"}) {
            JsonNode response = invoke(eventJson);
            assertThat(response.get("statusCode").asInt()).as("event: %s", eventJson).isEqualTo(404);
        }
    }

    @Test
    void prefixBoundaryAndInternalBypassVariantsAreClosed() throws Exception {
        // 접두사 경계: /api/v10 같은 글자만 겹치는 주소는 404로 닫는다(컨트롤러에 도달하지 않는다).
        String[] boundary = {"/api/v10/users/customers", "/api/v1x/users/customers", "/API/v1/users/customers"};
        for (String path : boundary) {
            JsonNode response = invoke(event("GET", path, managerHeaders(UUID.randomUUID(), UUID.randomUUID()), null, "203.0.113.9"));
            assertThat(response.get("statusCode").asInt()).as(path).isEqualTo(404);
        }
        // 내부 경로 우회 형태와 기대 상태. 닫힘의 위치가 다르다:
        //  - 400: 컨테이너가 잘못된 인코딩(%2e%2e 정규화 실패)을 가드 전에 거절한다.
        //  - 502: 컨테이너가 잘못된 퍼센트 인코딩(%zz)을 응답 변환 단계에서 실패시킨다.
        //  - 403: 가드(LambdaInternalPathGuard)가 내부 경로로 판정해 막는다.
        Map<String, Integer> bypass = new LinkedHashMap<>();
        bypass.put("/api/v1/api/v1/internal/identity/claims/1", 403);
        bypass.put("/api/v1//internal/identity/claims/1", 403);
        bypass.put("/api/v1/%2e%2e/internal/identity/claims/1", 400);
        bypass.put("/api/v1/%2Finternal/identity/claims/1", 403);
        bypass.put("/api/v1/%69nternal/identity/claims/1", 403);
        bypass.put("/api/v1/INTERNAL/identity/claims/1", 403);
        bypass.put("/api/v1/internal;jsessionid=1/identity/claims/1", 403);
        bypass.put("/api/v1/users/customers/../../internal/identity/claims/1", 403);
        bypass.put("/api/v1/%zz/internal/identity/claims/1", 502);
        for (Map.Entry<String, Integer> entry : bypass.entrySet()) {
            JsonNode response = invoke(event("GET", entry.getKey(), managerHeaders(UUID.randomUUID(), UUID.randomUUID()), null, "203.0.113.9"));
            assertThat(response.get("statusCode").asInt()).as(entry.getKey()).isEqualTo(entry.getValue());
            assertRequestContextCleared();
        }
    }

    /** 거절·오류 응답 뒤에도 같은 스레드에 요청 문맥이 남지 않아야 한다(다음 요청의 권한·테넌트 누수 방지). */
    static void assertRequestContextCleared() {
        assertThat(TenantContext.get()).as("TenantContext").isNull();
        assertThat(SecurityContextHolder.getContext().getAuthentication()).as("SecurityContext").isNull();
    }

    // --- 이벤트 조립 도우미: API Gateway REST(v1) 프록시 이벤트 모양을 그대로 만든다 ---

    static Map<String, String> headers() {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("X-Gateway-Secret", GATEWAY_SECRET);
        return headers;
    }

    static Map<String, String> headers(Map<String, String> base) {
        return new LinkedHashMap<>(base);
    }

    static Map<String, String> managerHeaders(UUID organizationId, UUID accountId) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("X-Gateway-Secret", GATEWAY_SECRET);
        headers.put("X-Role", "MANAGER");
        headers.put("X-User-Id", accountId.toString());
        headers.put("X-Organization-Id", organizationId.toString());
        headers.put("X-Public-Id", UUID.randomUUID().toString());
        headers.put("Idempotency-Key", UUID.randomUUID().toString());
        return headers;
    }

    static Map<String, String> withJson(Map<String, String> base) {
        Map<String, String> headers = new LinkedHashMap<>(base);
        headers.put("Content-Type", "application/json; charset=UTF-8");
        return headers;
    }

    static String event(String method, String path, Map<String, String> headers, String body, String sourceIp) throws Exception {
        ObjectNode event = MAPPER.createObjectNode();
        event.put("resource", "/{proxy+}");
        event.put("path", path);
        event.put("httpMethod", method);
        ObjectNode single = event.putObject("headers");
        ObjectNode multi = event.putObject("multiValueHeaders");
        headers.forEach((key, value) -> {
            single.put(key, value);
            multi.putArray(key).add(value);
        });
        event.putNull("queryStringParameters");
        event.putNull("multiValueQueryStringParameters");
        event.putNull("pathParameters");
        event.putNull("stageVariables");
        if (body != null) {
            event.put("body", body);
        } else {
            event.putNull("body");
        }
        event.put("isBase64Encoded", false);
        ObjectNode requestContext = event.putObject("requestContext");
        requestContext.put("path", path);
        requestContext.put("httpMethod", method);
        requestContext.put("resourcePath", "/{proxy+}");
        // 실제 API Gateway REST 이벤트는 identity를 항상 가진다. identity가 없는 이벤트는 컨테이너가 502로 거절한다(CI 확인).
        requestContext.putObject("identity").put("sourceIp", sourceIp);
        return MAPPER.writeValueAsString(event);
    }

    static JsonNode invoke(String eventJson) throws Exception {
        Context context = Mockito.mock(Context.class);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        new StreamLambdaHandler().handleRequest(
                new ByteArrayInputStream(eventJson.getBytes(StandardCharsets.UTF_8)), out, context);
        return MAPPER.readTree(out.toByteArray());
    }

    static JsonNode body(JsonNode response) throws Exception {
        return MAPPER.readTree(response.get("body").asText());
    }
}
