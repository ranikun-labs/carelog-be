package carelog.carelog.relation.app;

import carelog.carelog.auth.app.UserPrincipal;
import carelog.carelog.common.web.exception.CustomException;
import carelog.carelog.common.web.exception.ExceptionStatus;
import carelog.carelog.customer.domain.CustomerRepository;
import carelog.carelog.relation.domain.Relation;
import carelog.carelog.relation.domain.RelationRepository;
import carelog.carelog.relation.domain.RelationStatus;
import carelog.carelog.relation.web.dto.RelationResponse;
import carelog.carelog.user.app.projection.ExternalManagerProjectionStore;
import carelog.carelog.user.domain.User;
import carelog.carelog.user.domain.UserRole;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 매니저와 고객으로 관계를 찾을 때의 응답과, 저장된 값으로 되살린 관계를 확인한다. */
class RelationCustomerLookupTest {

    private final RelationRepository relations = mock(RelationRepository.class);
    private final ExternalManagerProjectionStore managers = mock(ExternalManagerProjectionStore.class);
    private final CustomerRepository customers = mock(CustomerRepository.class);
    private final RelationServiceImpl service = new RelationServiceImpl(relations, managers, customers);

    private final UUID org = UUID.randomUUID();
    private final UUID account = UUID.randomUUID();
    private final User manager = User.externalManager(
            account, account.toString(), account + "@example.test", "담당자", org);
    private final UserPrincipal principal = mock(UserPrincipal.class);

    @BeforeEach
    void setUp() {
        when(principal.getRole()).thenReturn("MANAGER");
        when(principal.getOrganizationId()).thenReturn(org);
        when(principal.getPublicId()).thenReturn(manager.getPublicId());
        when(managers.findManagerByPublicId(org, manager.getPublicId())).thenReturn(Optional.of(manager));
        when(relations.findByManagerAndCustomer(any(), any())).thenReturn(Optional.empty());
    }

    @Test
    void 없는_고객이면_USER_NOT_FOUND다() {
        assertStatus(UUID.randomUUID(), ExceptionStatus.USER_NOT_FOUND);
    }

    @Test
    void 고객이_아닌_사용자_ID면_RELATION_NOT_FOUND다() {
        assertStatus(manager.getPublicId(), ExceptionStatus.RELATION_NOT_FOUND);
    }

    @Test
    void 저장된_값으로_되살린_관계도_같은_응답을_만든다() {
        User customer = User.builder().name("고객").role(UserRole.CUSTOMER).build();
        customer.assignOrganization(org);
        UUID relationId = UUID.randomUUID();
        OffsetDateTime created = OffsetDateTime.parse("2026-08-20T00:00:00Z");
        Relation relation = Relation.restore(relationId, org, manager, customer, RelationStatus.ACTIVE,
                created, created.plusDays(1), "작성자", "수정자");
        when(customers.findByOrganizationIdAndPublicId(org, customer.getPublicId())).thenReturn(Optional.of(customer));
        when(relations.findByManagerAndCustomer(manager, customer)).thenReturn(Optional.of(relation));

        assertThat(service.findRelationByManagerAndCustomer(
                manager.getPublicId(), customer.getPublicId(), principal))
                .isEqualTo(new RelationResponse(relationId, manager.getPublicId(), customer.getPublicId(),
                        "고객", RelationStatus.ACTIVE));
        assertThat(relation.getOrganizationId()).isEqualTo(org);
        assertThat(relation.getCreatedAt()).isEqualTo(created);
        assertThat(relation.getUpdatedAt()).isEqualTo(created.plusDays(1));
        assertThat(relation.getCreatedBy()).isEqualTo("작성자");
        assertThat(relation.getUpdatedBy()).isEqualTo("수정자");
    }

    private void assertStatus(UUID customerId, ExceptionStatus expected) {
        assertThatThrownBy(() -> service.findRelationByManagerAndCustomer(
                manager.getPublicId(), customerId, principal))
                .isInstanceOf(CustomException.class)
                .hasFieldOrPropertyWithValue("exceptionStatus", expected);
    }
}
