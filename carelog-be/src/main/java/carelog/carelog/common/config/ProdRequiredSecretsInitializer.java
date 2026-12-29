package carelog.carelog.common.config;

import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Profiles;

import java.util.List;

/**
 * 배포(prod) 프로필에서 필수 비밀이 없거나 비었거나 자리표시 값이면 기동을 멈춘다(RPL-653).
 *
 * <p>설정 파일과 외부 비밀 파일을 모두 읽은 뒤(환경이 준비된 뒤) 실행된다. 다른 프로필에서는 아무 일도 하지 않는다.
 * 오류 메시지에는 속성 이름만 남는다. 값은 남기지 않는다.
 * 점검 대상 속성 이름은 Lambda 쪽 점검(RPL-638)과 같다. 자리표시 값 거절은 이 점검만의 규칙이다.
 * 두 점검은 프로필이 달라 같은 기동에서 함께 실행되지 않는다(Lambda는 main()을 거치지 않는다).
 */
public final class ProdRequiredSecretsInitializer implements ApplicationContextInitializer<ConfigurableApplicationContext> {

    static final String PROD_PROFILE = "prod";

    /** 배포에서 반드시 값이 있어야 하는 비밀 속성. 게이트웨이 비밀은 빈 값이면 헤더 비교가 통과할 수 있어 특히 필수다. */
    static final List<String> REQUIRED = List.of(
            "spring.datasource.password",
            "jwt.secret-key",
            "gateway.internal-secret");

    @Override
    public void initialize(ConfigurableApplicationContext context) {
        ConfigurableEnvironment environment = context.getEnvironment();
        if (!environment.acceptsProfiles(Profiles.of(PROD_PROFILE))) {
            return;
        }
        check(environment);
    }

    static void check(ConfigurableEnvironment environment) {
        for (String name : REQUIRED) {
            String value;
            try {
                value = environment.getProperty(name);
            } catch (IllegalArgumentException e) {
                // placeholder가 풀리지 않았다. 원인 변수 이름은 메시지에 넣지 않는다.
                throw new IllegalStateException("배포 필수 비밀을 해석할 수 없다: 속성 " + name);
            }
            if (value == null || value.isBlank()) {
                throw new IllegalStateException("배포 필수 비밀이 없거나 비어 있다: 속성 " + name);
            }
            if (value.startsWith("PLACEHOLDER") || value.equals("REPLACE_ME")) {
                throw new IllegalStateException("배포 필수 비밀이 자리표시 값이다: 속성 " + name);
            }
        }
    }
}
