package carelog.carelog.relation.app;

import carelog.carelog.auth.app.UserPrincipal;
import carelog.carelog.common.web.exception.*;
import carelog.carelog.relation.domain.*;
import carelog.carelog.relation.web.dto.*;
import carelog.carelog.user.domain.*;
import lombok.*;
import org.springframework.stereotype.*;
import org.springframework.transaction.annotation.*;

import java.util.*;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class RelationServiceImpl implements RelationService {

    private final RelationRepository relationRepository;
    private final UserRepository userRepository;

    private User findUserById(Long userId) {
        return userRepository.findById(userId)
                .orElseThrow(() -> new CustomException(ExceptionStatus.USER_NOT_FOUND));
    }

    private User resolveManager(UserPrincipal principal) {
        UUID accountId = principal.getAccountId();
        Optional<User> external = userRepository.findByExternalAccountId(accountId);
        Optional<User> resolved = external.isPresent() ? external
                : userRepository.externalAccountExistsIncludingDeleted(accountId)
                    ? Optional.empty() : userRepository.findByAccountId(accountId);
        return resolved.filter(user -> user.getRole() == UserRole.MANAGER
                        && Objects.equals(user.getOrganizationId(), principal.getOrganizationId())
                        && Objects.equals(user.getPublicId(), principal.getPublicId()))
                .orElseThrow(() -> new CustomException(ExceptionStatus.USER_NOT_FOUND));
    }

    private void requireManager(UserPrincipal principal) {
        if (!UserRole.MANAGER.name().equals(principal.getRole())) {
            throw new CustomException(ExceptionStatus.ACCESS_DENIED);
        }
    }

    @Override
    @Transactional
    public RelationResponse createRelation(UUID customerPublicId, UserPrincipal userDetails) {
        User manager = resolveManager(userDetails);
        // 빈 결과에 대한 FOR UPDATE는 잠금이 안 되므로, 이미 있는 고객 행을 먼저 잠가 같은 쌍의 생성을 직렬화한다(RPL-572).
        User customer = userRepository.findByOrganizationIdAndRoleAndPublicIdForUpdate(
                        userDetails.getOrganizationId(), UserRole.CUSTOMER, customerPublicId)
                .orElseThrow(() -> new CustomException(ExceptionStatus.USER_NOT_FOUND));

        if (manager.getRole() != UserRole.MANAGER || customer.getRole() != UserRole.CUSTOMER) {
            throw new CustomException(ExceptionStatus.INVALID_USER_ROLE);
        }

        relationRepository.findByManagerAndCustomerForUpdate(manager, customer)
                .ifPresent(r -> { throw new CustomException(ExceptionStatus.RELATION_ALREADY_EXISTS); });

        Relation relation = Relation.create(manager, customer);
        relation.assignOrganization(userDetails.getOrganizationId());

        RelationResponse response = RelationResponse.from(relationRepository.save(relation));
        return response;
    }

    @Override
    public RelationResponse findRelationByPublicId(UUID relationPublicId, UserPrincipal userDetails) {
        requireManager(userDetails);
        Relation relation = relationRepository.findByPublicId(relationPublicId)
                .orElseThrow(() -> new CustomException(ExceptionStatus.RELATION_NOT_FOUND));

        if (!relation.getManager().getPublicId().equals(userDetails.getPublicId())) {
            throw new CustomException(ExceptionStatus.ACCESS_DENIED);
        }

        RelationResponse response = RelationResponse.from(relation);
        return response;
    }

    @Override
    public RelationResponse findRelationByManagerAndCustomer(UUID managerPublicId, UUID customerPublicId, UserPrincipal userDetails) {
        requireManager(userDetails);
        if (!managerPublicId.equals(userDetails.getPublicId())) {
            throw new CustomException(ExceptionStatus.ACCESS_DENIED);
        }

        User manager = userRepository.findByPublicId(managerPublicId)
                .orElseThrow(() -> new CustomException(ExceptionStatus.USER_NOT_FOUND));
        User customer = userRepository.findByPublicId(customerPublicId)
                .orElseThrow(() -> new CustomException(ExceptionStatus.USER_NOT_FOUND));
        Relation relation = relationRepository.findByManagerAndCustomer(manager, customer)
                .orElseThrow(() -> new CustomException(ExceptionStatus.RELATION_NOT_FOUND));

        RelationResponse response = RelationResponse.from(relation);
        return response;
    }

    @Override
    public List<RelationResponse> findAllRelationsByManager(UserPrincipal userDetails) {
        User manager = resolveManager(userDetails);

        List<RelationResponse> responses = relationRepository.findAllByOrganizationIdAndManager(
                        userDetails.getOrganizationId(), manager).stream()
                .map(RelationResponse::from)
                .toList();
        return responses;
    }

    @Override
    public List<RelationResponse> findAllRelationsByCustomer(UUID customerPublicId, UserPrincipal userDetails) {
        requireManager(userDetails);
        User manager = resolveManager(userDetails);
        User customer = userRepository.findByOrganizationIdAndRoleAndPublicId(
                        userDetails.getOrganizationId(), UserRole.CUSTOMER, customerPublicId)
                .orElseThrow(() -> new CustomException(ExceptionStatus.USER_NOT_FOUND));

        return relationRepository.findByManagerAndCustomer(manager, customer).stream()
                .map(RelationResponse::from)
                .toList();
    }

    @Override
    @Transactional
    public RelationResponse updateRelationsStatus(UUID relationPublicId, RelationStatus newStatus, UserPrincipal userDetails) {
        Relation relation = relationRepository.findByPublicId(relationPublicId)
                .orElseThrow(() -> new CustomException(ExceptionStatus.RELATION_NOT_FOUND));

        if (!userDetails.getPublicId().equals(relation.getManager().getPublicId())) {
            throw new CustomException(ExceptionStatus.ACCESS_DENIED);
        }

        relation.updateStatus(newStatus);

        RelationResponse response = RelationResponse.from(relation);
        return response;
    }

    @Override
    @Transactional
    public void deleteRelation(UUID relationPublicId, UserPrincipal userDetails) {
        Relation relation = relationRepository.findByPublicId(relationPublicId)
                .orElseThrow(() -> new CustomException(ExceptionStatus.RELATION_NOT_FOUND));

        if (!userDetails.getPublicId().equals(relation.getManager().getPublicId())) {
            throw new CustomException(ExceptionStatus.ACCESS_DENIED);
        }

        relationRepository.delete(relation);
    }
}
