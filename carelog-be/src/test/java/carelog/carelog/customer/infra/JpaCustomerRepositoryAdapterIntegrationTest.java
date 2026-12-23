package carelog.carelog.customer.infra;

import carelog.carelog.CarelogApplication;
import carelog.carelog.PostgreSqlTestContainerConfiguration;
import carelog.carelog.customer.domain.CustomerRepository;
import carelog.carelog.user.domain.User;
import carelog.carelog.user.domain.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** JPA 어댑터에 고객 저장소 계약 테스트를 적용한다. Testcontainers(Docker)가 필요하다. */
@SpringBootTest(classes = CarelogApplication.class)
@ActiveProfiles("test")
@Import(PostgreSqlTestContainerConfiguration.class)
class JpaCustomerRepositoryAdapterIntegrationTest extends CustomerRepositoryContractTest {

    @Autowired private CustomerRepository repository;
    @Autowired private UserRepository userRepository;

    @Override
    protected CustomerRepository repository() {
        return repository;
    }

    @Override
    protected UUID newOrganization() {
        return UUID.randomUUID();
    }

    @Test
    void 매니저와_삭제된_고객은_고객으로_보이지_않는다() {
        UUID account = UUID.randomUUID();
        UUID manager = userRepository.saveAndFlush(User.externalManager(account,
                account.toString(), account + "@example.test", "담당자", org)).getPublicId();
        UUID deleted = create(org, "key-1", "고객", null).orElseThrow().getPublicId();
        userRepository.delete(userRepository.findByPublicId(deleted).orElseThrow());

        assertThat(repository.findByOrganizationIdAndPublicId(org, manager)).isEmpty();
        assertThat(repository.update(org, manager, user -> user.updateName("변경"))).isEmpty();
        assertThat(repository.findByOrganizationIdAndPublicId(org, deleted)).isEmpty();
        assertThat(repository.findAllByOrganizationId(org)).isEmpty();
        // 같은 키를 다시 보내도 삭제된 고객을 되살리거나 새로 만들지 않는다.
        assertThat(create(org, "key-1", "고객", null)).isEmpty();
    }
}
