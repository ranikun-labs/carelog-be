package carelog.carelog.customerevent.infra;

import carelog.carelog.CarelogApplication;
import carelog.carelog.PostgreSqlTestContainerConfiguration;
import carelog.carelog.customerevent.domain.CustomerEventRepository;
import carelog.carelog.user.domain.User;
import carelog.carelog.user.domain.UserRepository;
import carelog.carelog.user.domain.UserRole;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;
import java.util.function.Supplier;

/** JPA 어댑터에 고객 이벤트 저장소 계약 테스트를 적용한다. Testcontainers(Docker)가 필요하다. */
@SpringBootTest(classes = CarelogApplication.class)
@ActiveProfiles("test")
@Import(PostgreSqlTestContainerConfiguration.class)
class JpaCustomerEventRepositoryAdapterIntegrationTest extends CustomerEventRepositoryContractTest {

    @Autowired private CustomerEventRepository repository;
    @Autowired private UserRepository userRepository;
    @Autowired private TransactionTemplate transactionTemplate;

    @Override
    protected CustomerEventRepository repository() {
        return repository;
    }

    @Override
    protected User newCustomer(UUID organizationId) {
        User customer = User.builder().name("고객").role(UserRole.CUSTOMER).build();
        customer.assignOrganization(organizationId);
        return userRepository.saveAndFlush(customer);
    }

    @Override
    protected void deleteCustomer(User customer) {
        userRepository.delete(customer);
    }

    @Override
    protected <T> T committed(Supplier<T> work) {
        return transactionTemplate.execute(status -> work.get());
    }
}
