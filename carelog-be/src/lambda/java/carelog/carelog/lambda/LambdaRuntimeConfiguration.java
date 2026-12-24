package carelog.carelog.lambda;

import com.zaxxer.hikari.HikariDataSource;
import javax.sql.DataSource;
import java.sql.SQLException;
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
                if (!(bean instanceof DataSource dataSource)) {
                    return bean;
                }
                HikariDataSource hikari = hikariOf(dataSource);
                if (hikari == null) {
                    // Hikari가 아니면 연결 속성을 검사할 방법이 없다. 연결 종류가 바뀐 것으로 보고 멈춘다.
                    throw new IllegalStateException("Lambda DataSource는 HikariDataSource여야 한다: 빈 " + beanName);
                }
                DatasourceGuard.verifyBuilt(hikari.getJdbcUrl(), hikari.getDataSourceProperties());
                return bean;
            }
        };
    }

    /** 원본 HikariDataSource를 찾는다. 감싼 프록시는 unwrap으로 풀고, 찾지 못하면 null. */
    static HikariDataSource hikariOf(DataSource dataSource) {
        if (dataSource instanceof HikariDataSource hikari) {
            return hikari;
        }
        try {
            if (dataSource.isWrapperFor(HikariDataSource.class)) {
                return dataSource.unwrap(HikariDataSource.class);
            }
        } catch (SQLException e) {
            // SQL 예외 메시지에는 연결 정보가 섞일 수 있어 종류만 남긴다.
            throw new IllegalStateException("DataSource 확인 실패: " + e.getClass().getSimpleName());
        }
        return null;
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
