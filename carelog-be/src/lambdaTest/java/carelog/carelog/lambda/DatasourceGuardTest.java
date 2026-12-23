package carelog.carelog.lambda;

import org.junit.jupiter.api.Test;

import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Lambda DB 연결 주소·풀 덮어쓰기 점검 시험(RPL-638, 검수 MAJOR).
 * 주소에 sslmode 등이 있으면 연결 속성의 verify-full이 무력화되므로, 주소를 확정하고 나머지는 거절한다.
 * 시험 값은 모두 가짜다. 오류 메시지에는 옵션 값과 비밀이 없어야 한다.
 */
class DatasourceGuardTest {

    private static final String BASE = "jdbc:postgresql://db.example.internal:5432/carelog";
    private static final String CANON = BASE + "?sslmode=verify-full&sslrootcert=/var/task/rds-ca.pem";

    @Test
    void plainUrlGetsFixedTlsParameters() {
        assertThat(DatasourceGuard.canonicalUrl(BASE)).isEqualTo(CANON);
    }

    @Test
    void exactFixedParametersAreAccepted() {
        assertThat(DatasourceGuard.canonicalUrl(CANON)).isEqualTo(CANON);
    }

    @Test
    void otherParametersArePreservedAndTlsIsAppendedOnce() {
        String url = BASE + "?applicationName=carelog&sslmode=verify-full";
        assertThat(DatasourceGuard.canonicalUrl(url))
                .isEqualTo(BASE + "?applicationName=carelog&sslmode=verify-full&sslrootcert=/var/task/rds-ca.pem");
    }

    @Test
    void multipleHostsAreAccepted() {
        String url = "jdbc:postgresql://h1.example.internal:5432,h2.example.internal:5432/carelog";
        assertThat(DatasourceGuard.canonicalUrl(url))
                .startsWith("jdbc:postgresql://h1.example.internal:5432,h2.example.internal:5432/carelog?")
                .endsWith("sslmode=verify-full&sslrootcert=/var/task/rds-ca.pem");
    }

    @Test
    void weakSslModeIsRejectedWithoutEchoingValue() {
        assertThatThrownBy(() -> DatasourceGuard.canonicalUrl(BASE + "?sslmode=require"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.datasource.url")
                .hasMessageNotContaining("require");
    }

    @Test
    void uppercaseSslModeKeyIsRejected() {
        assertThatThrownBy(() -> DatasourceGuard.canonicalUrl(BASE + "?SSLMODE=require"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void percentEncodedKeyIsDecodedAndRejected() {
        assertThatThrownBy(() -> DatasourceGuard.canonicalUrl(BASE + "?%73slmode=require"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> DatasourceGuard.canonicalUrl(BASE + "?ssl%6Dode=disable"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void otherRootCertPathIsRejected() {
        assertThatThrownBy(() -> DatasourceGuard.canonicalUrl(BASE + "?sslrootcert=/tmp/other.pem"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageNotContaining("/tmp/other.pem");
    }

    @Test
    void sslFamilyAndSocketFactoryParametersAreRejected() {
        String[] forbidden = {
                "ssl=false", "sslfactory=com.example.Factory", "sslhostnameverifier=com.example.V",
                "sslfactoryarg=/tmp/x", "sslpasswordcallback=com.example.C", "socketFactory=com.example.S",
                "SocketFactoryArg=/tmp/x", "sslcert=/tmp/c.pem", "sslkey=/tmp/k.pk8"
        };
        for (String param : forbidden) {
            assertThatThrownBy(() -> DatasourceGuard.canonicalUrl(BASE + "?" + param))
                    .as(param)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageNotContaining("example.com");
        }
    }

    @Test
    void duplicateParameterIsRejectedEvenWhenBothAreAllowedValues() {
        assertThatThrownBy(() -> DatasourceGuard.canonicalUrl(
                BASE + "?sslmode=verify-full&sslmode=verify-full"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void nonPostgresUrlIsRejected() {
        assertThatThrownBy(() -> DatasourceGuard.canonicalUrl("jdbc:mysql://db.example.internal:3306/carelog"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> DatasourceGuard.canonicalUrl("jdbc:postgresql:carelog"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void builtDataSourceWithWeakTlsOrOverridesIsRejected() {
        Properties weak = new Properties();
        weak.setProperty("sslmode", "require");
        assertThatThrownBy(() -> DatasourceGuard.verifyBuilt(CANON, weak))
                .isInstanceOf(IllegalStateException.class);

        Properties password = new Properties();
        password.setProperty("password", "synthetic");
        assertThatThrownBy(() -> DatasourceGuard.verifyBuilt(CANON, password))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageNotContaining("synthetic");

        assertThatThrownBy(() -> DatasourceGuard.verifyBuilt(BASE + "?sslmode=require", new Properties()))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void builtDataSourceWithCanonicalUrlPasses() {
        Properties props = new Properties();
        props.setProperty("applicationName", "carelog");
        assertThatCode(() -> DatasourceGuard.verifyBuilt(CANON, props)).doesNotThrowAnyException();
    }

    @Test
    void hikariNameOverridesAreDetectedInAnyRelaxedForm() {
        String[] forbidden = {
                "SPRING_DATASOURCE_HIKARI_JDBCURL",
                "spring.datasource.hikari.jdbc-url",
                "spring.datasource.hikari.data-source-class-name",
                "spring.datasource.hikari.data-source-j-n-d-i",
                "spring.datasource.hikari.driver-class-name",
                "spring.datasource.hikari.password",
                "spring.datasource.hikari.username",
                "spring.datasource.hikari.data-source-properties.sslmode",
                "SPRING_DATASOURCE_HIKARI_DATASOURCEPROPERTIES_SSLROOTCERT",
                "spring.datasource.hikari.data-source-properties.password",
                "spring.datasource.hikari.data-source-properties.user",
                "spring.datasource.hikari.data-source-properties.socketFactory",
        };
        for (String name : forbidden) {
            assertThat(DatasourceGuard.isForbiddenHikariName(name)).as(name).isTrue();
        }
    }

    @Test
    void ordinaryHikariSettingsAreAllowed() {
        String[] allowed = {
                "spring.datasource.hikari.maximum-pool-size",
                "DB_POOL_MAX_SIZE",
                "spring.datasource.hikari.idle-timeout",
                "spring.datasource.hikari.connection-timeout",
                "spring.datasource.hikari.minimum-idle",
        };
        for (String name : allowed) {
            assertThat(DatasourceGuard.isForbiddenHikariName(name)).as(name).isFalse();
        }
    }
}
