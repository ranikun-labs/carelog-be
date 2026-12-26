package carelog.carelog.lambda;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.secretsmanager.model.GetSecretValueRequest;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.GetParametersRequest;
import software.amazon.awssdk.services.ssm.model.GetParametersResponse;
import software.amazon.awssdk.services.ssm.model.Parameter;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Lambda 기동 때 {@code APP_PROTECTED_VALUE_REFS}에 적힌 비밀을 Secrets Manager 또는 SSM Parameter Store에서 읽어
 * 최우선 속성으로 넣는다(RPL-638, RPL-636).
 *
 * <p>이 클래스는 lambda source set의 META-INF/spring.factories로만 등록된다. ECS bootJar와 main classpath에는 없다.
 * 오류는 시작을 멈추며, 메시지에는 속성 이름과 예외 종류만 남는다(값·ARN·계정·응답 본문은 남기지 않는다).
 * SDK 엔드포인트는 코드에 고정하지 않는다. IPv6·듀얼스택은 SDK 표준 설정(AWS_USE_DUALSTACK_ENDPOINT)을 따른다.
 */
public class ProtectedValueEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    static final String SOURCE_NAME = "lambdaProtectedValues";

    /** 비밀 조회 전체 제한 시간. Secrets Manager와 SSM이 이 예산을 함께 쓴다. */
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
                    .build()).secretString(), ProtectedValueEnvironmentPostProcessor::fetchParameters);
        } catch (IllegalStateException e) {
            throw e;
        } catch (RuntimeException e) {
            // SDK 초기화 실패 메시지에 설정 값이 섞일 수 있으므로 예외 종류만 남긴다.
            throw new IllegalStateException("비밀 클라이언트 준비 실패: " + e.getClass().getSimpleName());
        }
    }

    /**
     * SSM 묶음 조회(WithDecryption). 리전은 참조 ARN에서 온다. 응답은 로더가 검사한다.
     * 호출마다 클라이언트를 만들고 닫는다(기동 한 번에 최대 수 회).
     */
    static ProtectedValueLoader.SsmBatch fetchParameters(String region, List<String> names, Duration timeout) {
        try (SsmClient ssm = SsmClient.builder().region(Region.of(region)).build()) {
            GetParametersResponse response = ssm.getParameters(GetParametersRequest.builder()
                    .names(names)
                    .withDecryption(true)
                    .overrideConfiguration(o -> o.apiCallTimeout(timeout))
                    .build());
            Map<String, ProtectedValueLoader.SsmFound> found = new HashMap<>();
            for (Parameter parameter : response.parameters()) {
                found.put(parameter.name(), new ProtectedValueLoader.SsmFound(
                        parameter.arn(), parameter.typeAsString(), parameter.value()));
            }
            return new ProtectedValueLoader.SsmBatch(found, response.invalidParameters());
        }
    }

    /** Secrets Manager 경계만 받는 시험용 진입점. SSM 참조가 있으면 실패한다. */
    static void applyRefs(ConfigurableEnvironment environment, ProtectedValueLoader.SecretFetcher fetcher) {
        applyRefs(environment, fetcher, (region, names, timeout) -> {
            throw new IllegalStateException("SSM 조회 경계가 없다");
        });
    }

    /** 시험과 실제 경로가 같은 로직을 쓰도록 두 조회 경계를 받는다. */
    static void applyRefs(ConfigurableEnvironment environment,
                          ProtectedValueLoader.SecretFetcher fetcher,
                          ProtectedValueLoader.ParameterFetcher parameterFetcher) {
        String refs = environment.getProperty(ProtectedValueLoader.REFS_VARIABLE);
        if (refs == null || refs.isBlank()) {
            return;
        }
        // 실행 리전은 Lambda가 주는 AWS_REGION(환경 변수 또는 시스템 속성)으로 읽는다.
        String runRegion = environment.getProperty("AWS_REGION");
        Map<String, String> values = new ProtectedValueLoader(fetcher, parameterFetcher, BUDGET, runRegion).load(refs);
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
