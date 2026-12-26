package carelog.carelog.lambda;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;

import java.util.List;
import java.util.Map;

/**
 * Lambda 필수 비밀이 비어 있으면 기동을 멈춘다(RPL-638).
 *
 * <p>값이 환경 변수에서 왔든 보호값 로더에서 왔든 같은 검사를 한다. 설정 파일(application-lambda.yml)을
 * 읽은 뒤에 실행되도록 가장 늦은 순서로 등록한다. 오류 메시지에는 속성 이름만 남는다.
 * ECS 프로필에는 등록되지 않으므로 ECS 동작은 바뀌지 않는다.
 *
 * <p>검사는 빈 값·공백과 placeholder 미해결만 본다. 최소 길이는 platform-infra 구성에서 근거를 찾지 못해 넣지 않았다.
 */
public class RequiredLambdaPropertiesPostProcessor implements EnvironmentPostProcessor, Ordered {

    static final String URL_PROPERTY = "spring.datasource.url";
    static final String URL_SOURCE_NAME = "lambdaDatasourceUrl";

    static final List<String> REQUIRED = List.of(
            "gateway.internal-secret",
            "jwt.secret-key",
            "spring.datasource.password");

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        check(environment);
    }

    static void check(ConfigurableEnvironment environment) {
        for (String name : REQUIRED) {
            String value;
            try {
                value = environment.getProperty(name);
            } catch (IllegalArgumentException e) {
                // placeholder가 풀리지 않았다. 원인 변수 이름은 메시지에 넣지 않는다.
                throw new IllegalStateException("필수 속성을 해석할 수 없다: 속성 " + name);
            }
            if (value == null || value.isBlank()) {
                throw new IllegalStateException("필수 속성이 비어 있다: 속성 " + name);
            }
            // 필수 비밀은 참조(보호값 로더)로만 받는다. 같은 이름의 평문 환경 변수·설정이 이기면 거절한다.
            if (!fromProtectedSource(environment, name)) {
                throw new IllegalStateException("필수 비밀이 참조가 아닌 평문으로 주어졌다: 속성 " + name);
            }
        }
        rejectHikariOverrides(environment);
        applyCanonicalUrl(environment);
    }

    private static boolean fromProtectedSource(ConfigurableEnvironment environment, String name) {
        for (PropertySource<?> source : environment.getPropertySources()) {
            if (source.containsProperty(name)) {
                return ProtectedValueEnvironmentPostProcessor.SOURCE_NAME.equals(source.getName());
            }
        }
        return false;
    }

    /** 연결 풀·드라이버 설정을 덮어쓰는 이름이 어느 소스에든 있으면 거절한다(환경 변수·시스템 속성·JSON·비밀 참조 포함). */
    private static void rejectHikariOverrides(ConfigurableEnvironment environment) {
        for (PropertySource<?> source : environment.getPropertySources()) {
            if (!(source instanceof EnumerablePropertySource<?> enumerable)) {
                continue;
            }
            for (String name : enumerable.getPropertyNames()) {
                boolean connectionLike = DatasourceGuard.isForbiddenConnectionName(name)
                        || DatasourceGuard.isForbiddenJpaName(name);
                if (DatasourceGuard.isForbiddenHikariName(name)
                        || (connectionLike && !isAllowedConnectionSetting(environment, name))) {
                    throw new IllegalStateException("연결 설정을 덮어쓸 수 없다: 속성 " + name);
                }
            }
        }
    }

    /**
     * 예외로 허용하는 두 값만 통과한다. 해석된 최종 값을 본다.
     * flyway.enabled=false(lambda 설정), driver-class-name=org.postgresql.Driver(공통 설정의 기본값),
     * JPA 기본값(dialect, default_batch_fetch_size: yml에 묶인 이름). 그 밖의 드라이버·데이터소스 종류·Flyway·Hibernate 연결 설정은 거절한다.
     */
    private static boolean isAllowedConnectionSetting(ConfigurableEnvironment environment, String name) {
        String normalized = name.toLowerCase(java.util.Locale.ROOT).replaceAll("[-_.\\[\\]]", "");
        if (normalized.equals("springflywayenabled")) {
            return "false".equalsIgnoreCase(environment.getProperty("spring.flyway.enabled"));
        }
        if (normalized.equals("springdatasourcedriverclassname")) {
            return "org.postgresql.Driver".equals(environment.getProperty("spring.datasource.driver-class-name"));
        }
        return DatasourceGuard.isAllowedJpaDefault(name);
    }

    /** 주소를 검사하고 verify-full·고정 CA를 확정한 값을 최우선 소스로 넣는다. */
    private static void applyCanonicalUrl(ConfigurableEnvironment environment) {
        String url;
        try {
            url = environment.getProperty(URL_PROPERTY);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("필수 속성을 해석할 수 없다: 속성 " + URL_PROPERTY);
        }
        if (url == null || url.isBlank()) {
            throw new IllegalStateException("필수 속성이 비어 있다: 속성 " + URL_PROPERTY);
        }
        String canonical = DatasourceGuard.canonicalUrl(url);
        environment.getPropertySources().addFirst(new MapPropertySource(URL_SOURCE_NAME, Map.of(URL_PROPERTY, canonical)));
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }
}
