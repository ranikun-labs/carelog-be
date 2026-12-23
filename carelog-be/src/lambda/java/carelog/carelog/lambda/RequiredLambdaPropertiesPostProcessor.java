package carelog.carelog.lambda;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;

import java.util.List;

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
        }
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }
}
