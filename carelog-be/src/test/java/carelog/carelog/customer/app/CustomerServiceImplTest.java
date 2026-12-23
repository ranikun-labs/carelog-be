package carelog.carelog.customer.app;

import carelog.carelog.common.web.exception.CustomException;
import carelog.carelog.common.web.exception.ExceptionStatus;
import carelog.carelog.common.idempotency.IdempotencyFingerprint;
import carelog.carelog.common.idempotency.IdempotencyOperation;
import carelog.carelog.common.idempotency.IdempotencyScope;
import carelog.carelog.customer.domain.CustomerRepository;
import carelog.carelog.customer.web.dto.CustomerCreateRequest;
import org.junit.jupiter.api.BeforeEach;
import carelog.carelog.customer.web.dto.CustomerResponse;
import carelog.carelog.customer.web.dto.CustomerUpdateRequest;
import carelog.carelog.user.domain.User;
import carelog.carelog.user.domain.UserRole;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class CustomerServiceImplTest {

    @Mock
    private CustomerRepository customerRepository;

    private CustomerServiceImpl customerService;

    @BeforeEach
    void setUp() {
        customerService = new CustomerServiceImpl(customerRepository);
    }

    private static IdempotencyScope scope(UUID organizationId) {
        return IdempotencyScope.of(organizationId, UUID.randomUUID(), IdempotencyOperation.CUSTOMER_CREATE, "unit-key-1");
    }

    @Test
    @DisplayName("고객 생성은 전달받은 organizationId만 소유자로 저장하고 CustomerResponse만 반환한다")
    void create_usesExplicitOrganizationScope() {
        UUID organizationId = UUID.randomUUID();
        AtomicReference<User> stored = new AtomicReference<>();
        when(customerRepository.create(any(), any(), any())).thenAnswer(invocation -> {
            stored.set(invocation.<Supplier<User>>getArgument(2).get());
            return Optional.of(stored.get());
        });
        IdempotencyScope scope = scope(organizationId);

        CustomerResponse response = customerService.create(new CustomerCreateRequest("고객 A", "초기 메모"), scope);

        // 요청 내용의 지문은 기존 기록과 비교되므로 계산 방식이 바뀌면 안 된다.
        verify(customerRepository).create(eq(scope), eq(IdempotencyFingerprint.calculate(
                IdempotencyOperation.CUSTOMER_CREATE, "고객 A", "초기 메모")), any());
        User saved = stored.get();

        assertThat(saved.getOrganizationId()).isEqualTo(organizationId);
        assertThat(saved.getRole()).isEqualTo(UserRole.CUSTOMER);
        assertThat(saved.getName()).isEqualTo("고객 A");
        assertThat(saved.getCustomerMemo()).isEqualTo("초기 메모");
        assertThat(response).isEqualTo(CustomerResponse.from(saved));
    }

    @Test
    @DisplayName("목록은 organizationId가 포함된 scoped repository method만 사용한다")
    void findAll_usesScopedRepositoryMethod() {
        UUID organizationId = UUID.randomUUID();
        User customer = customer(organizationId, "고객 A");
        when(customerRepository.findAllByOrganizationId(organizationId))
                .thenReturn(List.of(customer));

        List<CustomerResponse> result = customerService.findAll(organizationId, null);

        assertThat(result).containsExactly(CustomerResponse.from(customer));
        verify(customerRepository).findAllByOrganizationId(organizationId);
    }

    @Test
    @DisplayName("상세 조회는 organizationId·publicId로 고객 포트를 조회한다")
    void findByPublicId_usesScopedRepositoryMethod() {
        UUID organizationId = UUID.randomUUID();
        User customer = customer(organizationId, "고객 A");
        when(customerRepository.findByOrganizationIdAndPublicId(organizationId, customer.getPublicId()))
                .thenReturn(java.util.Optional.of(customer));

        assertThat(customerService.findByPublicId(organizationId, customer.getPublicId()))
                .isEqualTo(CustomerResponse.from(customer));
    }

    @Test
    @DisplayName("scoped 상세 조회가 없으면 존재 여부를 노출하지 않고 CUSTOMER_NOT_FOUND를 반환한다")
    void findByPublicId_crossOrganization_isConcealed() {
        UUID organizationId = UUID.randomUUID();
        UUID publicId = UUID.randomUUID();
        when(customerRepository.findByOrganizationIdAndPublicId(organizationId, publicId))
                .thenReturn(java.util.Optional.empty());

        assertThatThrownBy(() -> customerService.findByPublicId(organizationId, publicId))
                .isInstanceOf(CustomException.class)
                .hasFieldOrPropertyWithValue("exceptionStatus", ExceptionStatus.CUSTOMER_NOT_FOUND);
    }

    @Test
    @DisplayName("수정은 displayName·customerMemo 외 입력을 받을 수 없고 scoped entity만 변경한다")
    void update_changesBoundedFields() {
        UUID organizationId = UUID.randomUUID();
        User customer = customer(organizationId, "기존 이름");
        stubUpdate(customer);

        CustomerResponse response = customerService.update(
                organizationId, customer.getPublicId(), new CustomerUpdateRequest("새 이름", "새 메모"));

        assertThat(customer.getName()).isEqualTo("새 이름");
        assertThat(customer.getCustomerMemo()).isEqualTo("새 메모");
        assertThat(response.displayName()).isEqualTo("새 이름");
        assertThat(response.customerMemo()).isEqualTo("새 메모");
        assertThat(customer.getOrganizationId()).isEqualTo(organizationId);
        assertThat(customer.getRole()).isEqualTo(UserRole.CUSTOMER);
    }

    @Test
    @DisplayName("displayName이 null·blank이면 생성과 수정 모두 거부한다")
    void displayName_blank_isRejected() {
        UUID organizationId = UUID.randomUUID();

        assertThatThrownBy(() -> customerService.create(
                new CustomerCreateRequest("   ", null), scope(organizationId)))
                .isInstanceOf(CustomException.class)
                .hasFieldOrPropertyWithValue("exceptionStatus", ExceptionStatus.INVALID_CUSTOMER_DISPLAY_NAME);

        User customer = customer(organizationId, "기존 이름");
        stubUpdate(customer);

        assertThatThrownBy(() -> customerService.update(
                organizationId, customer.getPublicId(), new CustomerUpdateRequest("\t", null)))
                .isInstanceOf(CustomException.class)
                .hasFieldOrPropertyWithValue("exceptionStatus", ExceptionStatus.INVALID_CUSTOMER_DISPLAY_NAME);
    }

    @Test
    @DisplayName("수정 대상이 없으면 본문이 잘못됐더라도 CUSTOMER_NOT_FOUND가 먼저다")
    void update_missingCustomer_precedesValidation() {
        when(customerRepository.update(any(), any(), any())).thenReturn(Optional.empty());

        assertThatThrownBy(() -> customerService.update(
                UUID.randomUUID(), UUID.randomUUID(), new CustomerUpdateRequest(" ", null)))
                .isInstanceOf(CustomException.class)
                .hasFieldOrPropertyWithValue("exceptionStatus", ExceptionStatus.CUSTOMER_NOT_FOUND);
    }

    private void stubUpdate(User customer) {
        when(customerRepository.update(eq(customer.getOrganizationId()), eq(customer.getPublicId()), any()))
                .thenAnswer(invocation -> {
                    invocation.<Consumer<User>>getArgument(2).accept(customer);
                    return Optional.of(customer);
                });
    }

    private User customer(UUID organizationId, String name) {
        User user = User.builder().name(name).role(UserRole.CUSTOMER).build();
        user.assignOrganization(organizationId);
        return user;
    }
}
