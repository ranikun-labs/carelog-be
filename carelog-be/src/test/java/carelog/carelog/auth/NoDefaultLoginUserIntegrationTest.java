package carelog.carelog.auth;

import carelog.carelog.CarelogApplication;
import carelog.carelog.PostgreSqlTestContainerConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;

/** 실제 애플리케이션에 Spring Security 기본 사용자나 별도 로그인 경로가 생기지 않는지 확인한다. */
@SpringBootTest(classes = CarelogApplication.class)
@ActiveProfiles("test")
@Import(PostgreSqlTestContainerConfiguration.class)
class NoDefaultLoginUserIntegrationTest {

    @Autowired private ApplicationContext context;

    @Test
    void 기본_사용자와_별도_로그인_경로가_없다() {
        // InMemoryUserDetailsManager도 UserDetailsService라 함께 걸린다.
        assertThat(context.getBeansOfType(UserDetailsService.class)).isEmpty();
        assertThat(context.getBeansOfType(AuthenticationProvider.class)).isEmpty();
        assertThat(context.getBeansOfType(AuthenticationManager.class)).isEmpty();
    }
}
