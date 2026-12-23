package carelog.carelog.relation.app;

import carelog.carelog.auth.app.UserPrincipal;
import carelog.carelog.common.web.exception.*;
import carelog.carelog.customer.domain.CustomerRepository;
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
    private final CustomerRepository customerRepository;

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
        User customer = customerRepository.findByOrganizationIdAndPublicId(
                        userDetails.getOrganizationId(), customerPublicId)
                .orElseThrow(() -> new CustomException(ExceptionStatus.USER_NOT_FOUND));

        if (manager.getRole() != UserRole.MANAGER || customer.getRole() != UserRole.CUSTOMER) {
            throw new CustomException(ExceptionStatus.INVALID_USER_ROLE);
        }

        Relation relation = Relation.create(manager, customer);
        relation.assignOrganization(userDetails.getOrganizationId());

        // 같은 쌍의 동시 생성은 저장소가 하나만 통과시킨다(RPL-572)
        RelationResponse response = RelationResponse.from(relationRepository.createIfAbsent(relation)
                .orElseThrow(() -> new CustomException(ExceptionStatus.RELATION_ALREADY_EXISTS)));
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
        // 고객이 아닌 사용자 ID가 오면 "관계 없음"으로 답하던 기존 응답을 지키려고 users도 확인한다.
        User customer = customerRepository.findByOrganizationIdAndPublicId(
                        userDetails.getOrganizationId(), customerPublicId)
                .or(() -> userRepository.findByPublicId(customerPublicId))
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
        User customer = customerRepository.findByOrganizationIdAndPublicId(
                        userDetails.getOrganizationId(), customerPublicId)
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

        RelationResponse response = RelationResponse.from(relationRepository.update(relation));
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
