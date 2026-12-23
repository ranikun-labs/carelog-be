package carelog.carelog.lambda;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.secretsmanager.model.GetSecretValueRequest;

import java.time.Duration;
import java.util.Map;

/**
 * Lambda 기동 때 {@code APP_PROTECTED_VALUE_REFS}에 적힌 비밀을 Secrets Manager에서 읽어 최우선 속성으로 넣는다(RPL-638).
 *
 * <p>이 클래스는 lambda source set의 META-INF/spring.factories로만 등록된다. ECS bootJar와 main classpath에는 없다.
 * 오류는 시작을 멈추며, 메시지에는 속성 이름과 예외 종류만 남는다(값·ARN·응답 본문은 남기지 않는다).
 */
public class ProtectedValueEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    static final String SOURCE_NAME = "lambdaProtectedValues";

    /** 비밀 조회 전체 제한 시간. 호출 하나의 제한은 클라이언트 설정이 따로 건다. */
    static final Duration BUDGET = Duration.ofSeconds(5);

    /**
     * 시험 전용 조회 경계. 운영에서는 null이라 실제 Secrets Manager 클라이언트를 쓴다.
     * 패키지 전용이며 환경 변수·설정으로는 바꿀 수 없다(RPL-638).
     */
    static volatile ProtectedValueLoader.SecretFetcher secretFetcherForTesting;

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        if (!hasRefs(environment)) {
            return;
        }
        ProtectedValueLoader.SecretFetcher testFetcher = secretFetcherForTesting;
        if (testFetcher != null) {
            applyRefs(environment, testFetcher);
            return;
        }
        // 재시도는 SDK 기본 정책을 그대로 쓴다. 호출 한 번의 상한(apiCallTimeout)은 로더가 요청마다 넘긴다.
        try (SecretsManagerClient client = SecretsManagerClient.builder().build()) {
            applyRefs(environment, (arn, timeout) -> client.getSecretValue(GetSecretValueRequest.builder()
                    .secretId(arn)
                    .overrideConfiguration(o -> o.apiCallTimeout(timeout))
                    .build()).secretString());
        } catch (IllegalStateException e) {
            throw e;
        } catch (RuntimeException e) {
            // SDK 초기화 실패 메시지에 설정 값이 섞일 수 있으므로 예외 종류만 남긴다.
            throw new IllegalStateException("비밀 클라이언트 준비 실패: " + e.getClass().getSimpleName());
        }
    }

    /** 시험과 실제 경로가 같은 로직을 쓰도록 조회 경계를 받는다. */
    static void applyRefs(ConfigurableEnvironment environment, ProtectedValueLoader.SecretFetcher fetcher) {
        String refs = environment.getProperty(ProtectedValueLoader.REFS_VARIABLE);
        if (refs == null || refs.isBlank()) {
            return;
        }
        Map<String, String> values = new ProtectedValueLoader(fetcher, BUDGET).load(refs);
        if (!values.isEmpty()) {
            environment.getPropertySources().addFirst(new MapPropertySource(SOURCE_NAME, Map.copyOf(values)));
        }
    }

    private static boolean hasRefs(ConfigurableEnvironment environment) {
        String refs = environment.getProperty(ProtectedValueLoader.REFS_VARIABLE);
        return refs != null && !refs.isBlank();
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }
}
