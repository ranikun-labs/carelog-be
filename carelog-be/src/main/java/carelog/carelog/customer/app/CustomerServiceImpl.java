package carelog.carelog.customer.app;

import carelog.carelog.common.idempotency.IdempotencyFingerprint;
import carelog.carelog.common.idempotency.IdempotencyOperation;
import carelog.carelog.common.idempotency.IdempotencyScope;
import carelog.carelog.common.idempotency.IdempotentCreateExecutor;
import carelog.carelog.common.web.exception.CustomException;
import carelog.carelog.common.web.exception.ExceptionStatus;
import carelog.carelog.customer.web.dto.CustomerCreateRequest;
import carelog.carelog.customer.web.dto.CustomerResponse;
import carelog.carelog.customer.web.dto.CustomerUpdateRequest;
import carelog.carelog.user.domain.User;
import carelog.carelog.user.domain.UserRepository;
import carelog.carelog.user.domain.UserRole;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class CustomerServiceImpl implements CustomerService {

    private final UserRepository userRepository;
    private final IdempotentCreateExecutor idempotentCreateExecutor;

    /**
     * 고객 생성은 Idempotency-Key 범위 안에서 한 번만 실제 생성된다.
     * 검증 실패는 쓰기 전에 던져지므로 키가 남지 않는다.
     */
    // 클래스 기본 readOnly 트랜잭션에 합류하면 INSERT가 거부된다. 쓰기 트랜잭션은 실행기가 직접 연다.
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    @Override
    public CustomerResponse create(CustomerCreateRequest request, IdempotencyScope scope) {
        // 주의: 조직 필터(TenantAspect)는 멱등 실행기 트랜잭션에 적용되지 않으므로, 이 경로는 organizationId 명시 조건에 의존한다.
        UUID organizationId = scope.organizationId();
        requireOrganizationId(organizationId);
        validateDisplayName(request.displayName());
        String fingerprint = IdempotencyFingerprint.calculate(
                IdempotencyOperation.CUSTOMER_CREATE, request.displayName(), request.customerMemo());

        return idempotentCreateExecutor.execute(
                scope,
                fingerprint,
                () -> {
                    User customer = User.builder()
                            .name(request.displayName())
                            .customerMemo(request.customerMemo())
                            .role(UserRole.CUSTOMER)
                            .build();
                    customer.assignOrganization(organizationId);
                    User saved = userRepository.save(customer);
                    return new IdempotentCreateExecutor.Created<>(
                            saved.getPublicId(), CustomerResponse.from(saved));
                },
                publicId -> CustomerResponse.from(findCustomer(organizationId, publicId)));
    }

    @Override
    public List<CustomerResponse> findAll(UUID organizationId, String name) {
        requireOrganizationId(organizationId);

        List<User> customers = name != null && !name.isBlank()
                ? userRepository.findAllByOrganizationIdAndRoleAndNameContaining(
                        organizationId, UserRole.CUSTOMER, name)
                : userRepository.findAllByOrganizationIdAndRole(organizationId, UserRole.CUSTOMER);

        return customers.stream().map(CustomerResponse::from).toList();
    }

    @Override
    public CustomerResponse findByPublicId(UUID organizationId, UUID publicId) {
        return CustomerResponse.from(findCustomer(organizationId, publicId));
    }

    @Override
    @Transactional
    public CustomerResponse update(UUID organizationId, UUID publicId, CustomerUpdateRequest request) {
        User customer = findCustomer(organizationId, publicId);

        if (request.displayName() != null) {
            validateDisplayName(request.displayName());
            customer.updateName(request.displayName());
        }
        if (request.customerMemo() != null) {
            customer.updateCustomerMemo(request.customerMemo());
        }

        return CustomerResponse.from(customer);
    }

    private User findCustomer(UUID organizationId, UUID publicId) {
        if (organizationId == null || publicId == null) {
            throw new CustomException(ExceptionStatus.CUSTOMER_NOT_FOUND);
        }

        return userRepository.findByOrganizationIdAndRoleAndPublicId(
                        organizationId, UserRole.CUSTOMER, publicId)
                .orElseThrow(() -> new CustomException(ExceptionStatus.CUSTOMER_NOT_FOUND));
    }

    private void requireOrganizationId(UUID organizationId) {
        if (organizationId == null) {
            throw new CustomException(ExceptionStatus.ACCESS_DENIED);
        }
    }

    private void validateDisplayName(String displayName) {
        if (displayName == null || displayName.isBlank()) {
            throw new CustomException(ExceptionStatus.INVALID_CUSTOMER_DISPLAY_NAME);
        }
    }
}
