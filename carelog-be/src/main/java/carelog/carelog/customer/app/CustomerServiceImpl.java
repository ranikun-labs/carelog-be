package carelog.carelog.customer.app;

import carelog.carelog.common.idempotency.IdempotencyFingerprint;
import carelog.carelog.common.idempotency.IdempotencyOperation;
import carelog.carelog.common.idempotency.IdempotencyScope;
import carelog.carelog.common.web.exception.CustomException;
import carelog.carelog.common.web.exception.ExceptionStatus;
import carelog.carelog.customer.domain.CustomerRepository;
import carelog.carelog.customer.web.dto.CustomerCreateRequest;
import carelog.carelog.customer.web.dto.CustomerResponse;
import carelog.carelog.customer.web.dto.CustomerUpdateRequest;
import carelog.carelog.user.domain.User;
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

    private final CustomerRepository customerRepository;

    /**
     * 고객 생성은 Idempotency-Key 범위 안에서 한 번만 실제 생성된다.
     * 검증 실패는 쓰기 전에 던져지므로 키가 남지 않는다.
     */
    // 클래스 기본 readOnly 트랜잭션에 합류하면 INSERT가 거부된다. 확정은 저장소 포트가 책임진다.
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    @Override
    public CustomerResponse create(CustomerCreateRequest request, IdempotencyScope scope) {
        // 주의: 조직 필터(TenantAspect)는 멱등 실행기 트랜잭션에 적용되지 않으므로, 이 경로는 organizationId 명시 조건에 의존한다.
        UUID organizationId = scope.organizationId();
        requireOrganizationId(organizationId);
        validateDisplayName(request.displayName());
        String fingerprint = IdempotencyFingerprint.calculate(
                IdempotencyOperation.CUSTOMER_CREATE, request.displayName(), request.customerMemo());

        return customerRepository.create(
                scope,
                fingerprint,
                () -> {
                    User customer = User.builder()
                            .name(request.displayName())
                            .customerMemo(request.customerMemo())
                            .role(UserRole.CUSTOMER)
                            .build();
                    customer.assignOrganization(organizationId);
                    return customer;
                })
                .map(CustomerResponse::from)
                .orElseThrow(CustomerServiceImpl::customerNotFound);
    }

    @Override
    public List<CustomerResponse> findAll(UUID organizationId, String name) {
        requireOrganizationId(organizationId);

        List<User> customers = name != null && !name.isBlank()
                ? customerRepository.findAllByOrganizationIdAndNameContaining(organizationId, name)
                : customerRepository.findAllByOrganizationId(organizationId);

        return customers.stream().map(CustomerResponse::from).toList();
    }

    @Override
    public CustomerResponse findByPublicId(UUID organizationId, UUID publicId) {
        return CustomerResponse.from(findCustomer(organizationId, publicId));
    }

    @Override
    @Transactional
    public CustomerResponse update(UUID organizationId, UUID publicId, CustomerUpdateRequest request) {
        if (organizationId == null || publicId == null) {
            throw customerNotFound();
        }

        // 본문 검증은 대상 확인(404) 뒤에 한다. 콜백은 대상이 있을 때만 실행된다.
        return customerRepository.update(organizationId, publicId, customer -> {
                    if (request.displayName() != null) {
                        validateDisplayName(request.displayName());
                        customer.updateName(request.displayName());
                    }
                    if (request.customerMemo() != null) {
                        customer.updateCustomerMemo(request.customerMemo());
                    }
                })
                .map(CustomerResponse::from)
                .orElseThrow(CustomerServiceImpl::customerNotFound);
    }

    private User findCustomer(UUID organizationId, UUID publicId) {
        if (organizationId == null || publicId == null) {
            throw customerNotFound();
        }

        return customerRepository.findByOrganizationIdAndPublicId(organizationId, publicId)
                .orElseThrow(CustomerServiceImpl::customerNotFound);
    }

    private static CustomException customerNotFound() {
        return new CustomException(ExceptionStatus.CUSTOMER_NOT_FOUND);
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
