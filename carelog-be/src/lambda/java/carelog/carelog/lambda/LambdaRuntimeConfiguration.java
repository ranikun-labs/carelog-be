package carelog.carelog.lambda;

import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.Ordered;

/**
 * Lambda 프로필 전용 구성(RPL-638). ECS에는 이 프로필이 없어 빈이 만들어지지 않는다.
 *
 * <p>{@link LambdaInternalPathGuard}를 Spring Security 체인보다 앞에 등록한다. 인증 경계(Security 체인)는 바꾸지 않는다.
 * 상태 확인 전용 인증 예외는 만들지 않는다. Lambda 기동 성공은 인증 없는 업무 요청이 ECS와 같은 401을 받는 것으로 확인한다.
 */
@Configuration(proxyBeanMethods = false)
@Profile(StreamLambdaHandler.LAMBDA_PROFILE)
public class LambdaRuntimeConfiguration {

    @Bean
    FilterRegistrationBean<LambdaInternalPathGuard> lambdaInternalPathGuardRegistration() {
        FilterRegistrationBean<LambdaInternalPathGuard> registration =
                new FilterRegistrationBean<>(new LambdaInternalPathGuard());
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
        registration.addUrlPatterns("/*");
        return registration;
    }
}
