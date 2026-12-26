package carelog.carelog.lambda;

import carelog.carelog.CarelogApplication;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Docker 없이 도는 기동 시험(RPL-638). lambda 프로필의 모든 필수 플레이스홀더가 해석되는지 확인한다.
 *
 * <p>DB에는 접속하지 않는다(ddl-auto=none, 닿지 않는 주소). 그래서 스키마 검증과 실제 쿼리는 검사하지 않고,
 * 빈 생성 단계의 플레이스홀더·설정 바인딩 실패만 잡는다. 실제 DB 계약은 LambdaHandlerContractTest가 본다.
 */
class LambdaPlaceholderStartupTest {

    // 가짜 참조. 실제 계정·ARN이 아니다.
    private static final String DB_REF = "arn:aws:secretsmanager:ap-northeast-2:123456789012:secret:placeholder/db-AbCdEf";
    private static final String JWT_REF = "arn:aws:secretsmanager:ap-northeast-2:123456789012:secret:placeholder/jwt-AbCdEf";
    private static final String GW_REF = "arn:aws:secretsmanager:ap-northeast-2:123456789012:secret:placeholder/gw-AbCdEf";

    @org.junit.jupiter.api.AfterAll
    static void resetFetcher() {
        ProtectedValueEnvironmentPostProcessor.secretFetcherForTesting = null;
    }

    @BeforeAll
    static void setLambdaEnvironment() {
        // 값은 모두 시험용 가짜다. 실제 Lambda는 같은 이름을 환경 변수로 주입한다.
        String[] pairs = {
                "SPRING_DATASOURCE_URL", "jdbc:postgresql://127.0.0.1:1/placeholder",
                "SPRING_DATASOURCE_USERNAME", "placeholder",
                "REDIS_HOST", "localhost",
                "REDIS_PORT", "6379",
                "VALKEY_TLS_ENABLED", "false",
                "JWT_ACCESS_TOKEN_VALIDITY", "3600000",
                "JWT_REFRESH_TOKEN_VALIDITY", "86400000",
                "CARELOG_CORS_ALLOWED_ORIGINS", "https://lambda-placeholder-test.invalid"
        };
        for (int i = 0; i < pairs.length; i += 2) {
            System.setProperty(pairs[i], pairs[i + 1]);
        }
        // 필수 비밀 3개는 평문이 아니라 참조로만 받는다(RPL-638). 조회 경계는 시험용 가짜다.
        System.setProperty("APP_PROTECTED_VALUE_REFS",
                "{\"spring.datasource.password\":\"" + DB_REF + "\","
                        + "\"jwt.secret-key\":\"" + JWT_REF + "\","
                        + "\"gateway.internal-secret\":\"" + GW_REF + "\"}");
        ProtectedValueEnvironmentPostProcessor.secretFetcherForTesting = (arn, timeout) -> switch (arn) {
            case DB_REF -> "lambda-placeholder-db-password";
            case JWT_REF -> "lambda-placeholder-test-signing-key-at-least-32-bytes";
            case GW_REF -> "lambda-placeholder-gateway-secret";
            default -> throw new IllegalStateException("unexpected test reference");
        };
        // application.yml(validate)보다 우선해야 하므로 기본 속성이 아니라 시스템 속성으로 넣는다.
        // spring.jpa.properties.* 는 Lambda에서 거절되므로 여기서 넣지 않는다(RPL-638). 기동 때 DB 접속은 실패해도 Hibernate가 기록만 하고 넘어간다.
        System.setProperty("spring.jpa.hibernate.ddl-auto", "none");
    }

    @Test
    void lambdaProfileContextStartsWithAllRequiredPlaceholdersResolved() {
        SpringApplication application = new SpringApplication(CarelogApplication.class);
        application.setAdditionalProfiles(StreamLambdaHandler.LAMBDA_PROFILE);
        application.setDefaultProperties(Map.of(
                "spring.datasource.hikari.initialization-fail-timeout", "-1",
                "server.port", "0",
                "spring.main.banner-mode", "off"));
        try (ConfigurableApplicationContext context = application.run()) {
            assertThat(context.isActive()).isTrue();
            assertThat(context.getEnvironment().getActiveProfiles()).contains(StreamLambdaHandler.LAMBDA_PROFILE);
            assertThat(context.getEnvironment().getProperty("gateway.internal-secret")).isNotBlank();
            assertThat(context.getEnvironment().getProperty("spring.flyway.enabled")).isEqualTo("false");
        }
    }
}
