package carelog.carelog.relation.infra;

import carelog.carelog.relation.domain.Relation;
import carelog.carelog.user.domain.User;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Spring Data JPA 구현 세부. 서비스는 이 인터페이스를 직접 참조하지 않고 domain 포트를 통해 접근한다. */
interface RelationJpaRepository extends JpaRepository<Relation, Long> {

    Optional<Relation> findByManagerAndCustomer(User manager, User customer);

    List<Relation> findAllByOrganizationIdAndManager(UUID organizationId, User manager);

    Optional<Relation> findByPublicId(UUID publicId);

    // 관계 생성 직렬화용: 이미 존재하는 고객 행을 잠가 같은 쌍의 동시 생성이 한 건씩 진행되게 한다(RPL-572).
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select u from User u where u = :customer")
    Optional<User> lockCustomer(@Param("customer") User customer);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r FROM Relation r where r.manager = :manager and r.customer = :customer")
    Optional<Relation> findByManagerAndCustomerForUpdate(
            @Param("manager") User manager, @Param("customer") User customer);
}
