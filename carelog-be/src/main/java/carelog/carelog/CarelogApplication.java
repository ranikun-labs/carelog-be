package carelog.carelog;

import org.springframework.boot.SpringApplication;
import carelog.carelog.common.config.ProdRequiredSecretsInitializer;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;
import org.springframework.data.jpa.repository.config.EnableJpaAuditing;

//@EnableJpaAuditing // JPA Auditing 활성화
// 로그인은 CredentialPort로만 한다. 끄지 않으면 Spring Boot가 임시 비밀번호를 가진 기본 사용자를 만든다.
@SpringBootApplication(exclude = UserDetailsServiceAutoConfiguration.class)
public class CarelogApplication {

	public static void main(String[] args) {
		// RPL-653: 배포 프로필의 필수 비밀 점검. 설정이 준비된 뒤, 빈 생성 전에 실행된다.
		SpringApplication application = new SpringApplication(CarelogApplication.class);
		application.addInitializers(new ProdRequiredSecretsInitializer());
		application.run(args);
	}

}
