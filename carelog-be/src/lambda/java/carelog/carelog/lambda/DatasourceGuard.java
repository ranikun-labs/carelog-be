package carelog.carelog.lambda;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;

/**
 * Lambda DB 연결 주소의 TLS 설정을 확정하고, 연결 설정을 덮어쓰는 입력을 거절한다(RPL-638, 검수 MAJOR).
 *
 * <p>pgjdbc는 주소의 파라미터를 연결 속성보다 우선하므로, 주소에 sslmode가 있으면 속성의 verify-full은 무력하다.
 * 그래서 주소에서 sslmode·sslrootcert를 검사하고 verify-full과 고정 CA 경로를 확정해 붙인다.
 * 그 밖의 ssl 계열·소켓 팩토리 옵션은 거절한다. 오류 메시지에는 옵션 값과 비밀을 남기지 않는다.
 */
final class DatasourceGuard {

    /** 고정 CA 경로. 환경 변수로 바꿀 수 없다. zip 루트의 rds-ca.pem이 여기에 놓인다. */
    static final String CA_PATH = "/var/task/rds-ca.pem";
    static final String SSL_MODE = "verify-full";

    /**
     * 주소에 확정해 넣을 CA 경로. 운영에서는 항상 {@link #CA_PATH}다.
     * 패키지 전용 시험 seam이며 환경 변수·시스템 속성으로는 바꿀 수 없다(RPL-638). 시험이 끝나면 되돌린다.
     */
    static volatile String trustAnchorPath = CA_PATH;

    private static final String PREFIX = "jdbc:postgresql://";
    private static final String PROPERTY = "spring.datasource.url";

    private DatasourceGuard() {
    }

    /** 주소를 검사하고 verify-full·고정 CA를 확정한 주소를 돌려준다. */
    static String canonicalUrl(String url) {
        if (url == null || !url.startsWith(PREFIX)) {
            throw fail("PostgreSQL JDBC 주소 형식이 아니다");
        }
        // 치환 문자가 남아 있으면 Spring이 나중에 다시 풀어 다른 주소가 된다. 이스케이프된 형태도 같이 거절한다.
        if (url.indexOf('$') >= 0 || url.indexOf('{') >= 0 || url.indexOf('}') >= 0 || url.indexOf('\\') >= 0) {
            throw fail("주소에 치환 문자를 쓸 수 없다");
        }
        String rest = url.substring(PREFIX.length());
        int question = rest.indexOf('?');
        String authority = question < 0 ? rest : rest.substring(0, question);
        String query = question < 0 ? "" : rest.substring(question + 1);
        if (authority.isBlank() || authority.indexOf('/') < 0) {
            throw fail("데이터베이스 이름이 없다");
        }
        List<String> kept = new ArrayList<>();
        Set<String> seenKeys = new HashSet<>();
        if (!query.isEmpty()) {
            for (String pair : query.split("&", -1)) {
                if (pair.isEmpty()) {
                    continue;
                }
                int eq = pair.indexOf('=');
                String rawKey = eq < 0 ? pair : pair.substring(0, eq);
                String rawValue = eq < 0 ? "" : pair.substring(eq + 1);
                List<String> keys = keyVariants(rawKey);
                for (String key : keys) {
                    if (!seenKeys.add(key)) {
                        throw fail("같은 연결 옵션이 두 번 있다");
                    }
                }
                if (keys.stream().anyMatch(k -> k.equals("sslmode"))) {
                    for (String value : variants(rawValue)) {
                        if (!value.toLowerCase(Locale.ROOT).equals(SSL_MODE)) {
                            throw fail("sslmode는 " + SSL_MODE + "이어야 한다");
                        }
                    }
                    continue;
                }
                if (keys.stream().anyMatch(k -> k.equals("sslrootcert"))) {
                    for (String value : variants(rawValue)) {
                        if (!value.equals(trustAnchorPath)) {
                            throw fail("sslrootcert는 고정 CA 경로만 허용한다");
                        }
                    }
                    continue;
                }
                if (keys.stream().anyMatch(DatasourceGuard::isForbiddenUrlOption)) {
                    throw fail("허용되지 않은 연결 옵션이 있다(ssl 계열 또는 소켓 팩토리)");
                }
                kept.add(pair);
            }
        }
        kept.add("sslmode=" + SSL_MODE);
        kept.add("sslrootcert=" + trustAnchorPath);
        return PREFIX + authority + "?" + String.join("&", kept);
    }

    /** Hikari가 만든 최종 DataSource의 주소와 연결 속성을 한 번 더 검사한다. */
    static void verifyBuilt(String jdbcUrl, Properties dataSourceProperties) {
        if (!canonicalUrl(jdbcUrl).equals(jdbcUrl)) {
            throw fail("실제 연결 주소가 확정된 TLS 설정과 다르다");
        }
        if (dataSourceProperties != null) {
            for (String name : dataSourceProperties.stringPropertyNames()) {
                String lower = name.toLowerCase(Locale.ROOT);
                if (isForbiddenUrlOption(lower) || lower.equals("password") || lower.equals("user")) {
                    throw fail("데이터소스 연결 속성에 허용되지 않은 항목이 있다: 속성 " + name);
                }
            }
        }
    }

    /**
     * 설정 이름이 Hikari 연결을 덮어쓰는지 본다. 느슨한 이름(대소문자, 하이픈, 밑줄, 점)과
     * 환경 변수 형태(SPRING_DATASOURCE_HIKARI_...)를 같은 규칙으로 읽는다.
     */
    /** 데이터소스 종류·드라이버, Flyway·Liquibase 별도 연결, Hibernate 연결 설정은 Lambda에서 바꿀 수 없다(RPL-636 보강). */
    static boolean isForbiddenConnectionName(String name) {
        String n = name.toLowerCase(Locale.ROOT).replaceAll("[-_.\\[\\]]", "");
        if (n.startsWith("springflyway")) {
            // 별도 연결·기동 실행을 만드는 키만 본다(locations 등 마이그레이션 위치는 공통 설정이 쓴다).
            String rest = n.substring("springflyway".length());
            return rest.equals("url") || rest.equals("user") || rest.equals("password")
                    || rest.equals("driverclassname") || rest.equals("enabled");
        }
        // connection-fetch=lazy는 DataSource를 프록시로 감싸 최종 연결 검사를 빠지게 하므로 거절한다(RPL-638).
        return n.startsWith("springdatasourcetype")
                || n.startsWith("springdatasourcedriverclassname")
                || n.startsWith("springdatasourceconnectionfetch")
                || n.startsWith("springliquibase");
    }

    /**
     * JPA·Hibernate 쪽 연결 설정. spring.jpa.properties.*, hibernate.*, jakarta/javax.persistence.jdbc.*,
     * 그리고 JPA 이름에 connection 또는 datasource가 들어간 키는 모두 거절한다(RPL-638).
     * 연결을 만들지 않는 기본값은 {@link #isAllowedJpaDefault(String)}에서만 예외로 둔다.
     */
    static boolean isForbiddenJpaName(String name) {
        String n = normalizeName(name);
        if (n.startsWith("springjpaproperties") || n.startsWith("hibernate")
                || n.startsWith("jakartapersistencejdbc") || n.startsWith("javaxpersistencejdbc")) {
            return true;
        }
        boolean jpa = n.startsWith("springjpa") || n.startsWith("jakartapersistence") || n.startsWith("javaxpersistence");
        return jpa && (n.contains("connection") || n.contains("datasource"));
    }

    /**
     * 연결을 만들지 않는 앱 기본값으로 yml에 묶인 이름만 허용한다. 이름 기준이며 값은 보지 않는다.
     * hibernate.dialect: application-lambda.yml, Dialect를 명시해 메타데이터 탐지를 막는다. 연결 주소를 만들지 않는다.
     * hibernate.default_batch_fetch_size: application.yml, 배치 조회 크기(풀·주소와 무관).
     */
    static boolean isAllowedJpaDefault(String name) {
        String n = normalizeName(name);
        return n.equals("springjpapropertieshibernatedialect")
                || n.equals("springjpapropertieshibernatedefaultbatchfetchsize");
    }

    /** 거절 대상 이름 전체. 비밀 참조의 속성 이름처럼 예외 없이 막아야 하는 곳에서 쓴다. */
    static boolean isForbiddenPropertyName(String name) {
        return isForbiddenHikariName(name) || isForbiddenConnectionName(name) || isForbiddenJpaName(name);
    }

    /** 대소문자·하이픈·밑줄·점·대괄호를 무시한 같은 이름 키(환경 변수 표기 포함). */
    private static String normalizeName(String name) {
        return name.toLowerCase(Locale.ROOT).replaceAll("[-_.\\[\\]]", "");
    }

    static boolean isForbiddenHikariName(String name) {
        String normalized = name.toLowerCase(Locale.ROOT).replaceAll("[-_.\\[\\]]", "");
        String prefix = "springdatasourcehikari";
        if (!normalized.startsWith(prefix)) {
            return false;
        }
        String rest = normalized.substring(prefix.length());
        if (rest.equals("jdbcurl") || rest.equals("password") || rest.equals("username")
                || rest.equals("datasourceclassname") || rest.equals("datasourcejndi")
                || rest.equals("driverclassname")) {
            return true;
        }
        if (rest.startsWith("datasourceproperties")) {
            String sub = rest.substring("datasourceproperties".length());
            return sub.startsWith("ssl") || sub.startsWith("socketfactory")
                    || sub.equals("password") || sub.equals("user");
        }
        return false;
    }

    /** 옵션 이름 후보: 원문과 디코딩 결과(+를 공백으로 본 것, 문자로 본 것). 소문자로 맞춘다. */
    static List<String> keyVariants(String raw) {
        Set<String> out = new HashSet<>();
        for (String v : variants(raw)) {
            out.add(v.toLowerCase(Locale.ROOT));
        }
        return new ArrayList<>(out);
    }

    /** 값 후보: 어느 해석으로 읽혀도 검사할 수 있게 모두 돌려준다. */
    static List<String> variants(String raw) {
        Set<String> out = new HashSet<>();
        out.add(raw);
        out.add(decode(raw, true));
        out.add(decode(raw, false));
        return new ArrayList<>(out);
    }

    /** sslmode·sslrootcert를 뺀 ssl 계열과 소켓 팩토리 옵션. 소문자 이름을 받는다. */
    static boolean isForbiddenUrlOption(String lowerKey) {
        return lowerKey.startsWith("ssl") || lowerKey.startsWith("socketfactory");
    }

    private static String decode(String raw, boolean plusAsSpace) {
        String input = plusAsSpace ? raw : raw.replace("+", "%2B");
        try {
            return URLDecoder.decode(input, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            // 잘못된 퍼센트 인코딩은 원문 그대로 검사한다(입력 내용은 메시지에 넣지 않는다).
            return raw;
        }
    }

    private static IllegalStateException fail(String reason) {
        return new IllegalStateException(PROPERTY + ": " + reason);
    }
}
