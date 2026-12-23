package carelog.carelog.lambda;

import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanPostProcessor;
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

    /**
     * 만들어진 DataSource(HikariDataSource)의 실제 주소와 연결 속성을 검사한다(RPL-638, 검수 MAJOR).
     * 환경 설정 검사를 빠져나간 길이 있어도 연결 객체 단계에서 기동이 멈춘다. static이라 다른 빈보다 먼저 등록된다.
     */
    @Bean
    static BeanPostProcessor lambdaDataSourceVerifier() {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String beanName) throws BeansException {
                if (bean instanceof HikariDataSource hikari) {
                    DatasourceGuard.verifyBuilt(hikari.getJdbcUrl(), hikari.getDataSourceProperties());
                }
                return bean;
            }
        };
    }

    @Bean
    FilterRegistrationBean<LambdaInternalPathGuard> lambdaInternalPathGuardRegistration() {
        FilterRegistrationBean<LambdaInternalPathGuard> registration =
                new FilterRegistrationBean<>(new LambdaInternalPathGuard());
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
        registration.addUrlPatterns("/*");
        return registration;
    }
}
