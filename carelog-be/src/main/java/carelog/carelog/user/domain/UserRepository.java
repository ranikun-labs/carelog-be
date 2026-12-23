package carelog.carelog.user.domain;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface UserRepository extends JpaRepository<User, Long> {

    Optional<User> findByPublicId(UUID publicId);

    Optional<User> findByEmail(String email);

    boolean existsByEmail(String email);

    Optional<User> findByUserId(String userId);

    boolean existsByUserId(String userId);

    Optional<User> findByAccountId(UUID accountId);

    Optional<User> findByExternalAccountId(UUID externalAccountId);

    @Query(value = "SELECT EXISTS (SELECT 1 FROM users WHERE external_account_id = :externalId)", nativeQuery = true)
    boolean externalAccountExistsIncludingDeleted(@Param("externalId") UUID externalId);

    @Query(value = "SELECT EXISTS (SELECT 1 FROM users WHERE account_id = :accountId)", nativeQuery = true)
    boolean localAccountExistsIncludingDeleted(@Param("accountId") UUID accountId);

    /** 유일성 제약({@code users_user_id_key}, {@code users_email_key})처럼 삭제된 행까지 글자 그대로 비교한다. */
    @Query(value = "SELECT EXISTS (SELECT 1 FROM users WHERE user_id = :userId OR email = :email)", nativeQuery = true)
    boolean userIdOrEmailExistsIncludingDeleted(@Param("userId") String userId, @Param("email") String email);

    // --- Step B: Customer 조회 ---
    List<User> findAllByRole(UserRole role);

    List<User> findAllByRoleAndNameContaining(UserRole role, String name);

    // Product Customer API는 Hibernate Tenant Filter와 별개로 모든 조회 조건에 조직 범위를 포함한다.
    List<User> findAllByOrganizationIdAndRole(UUID organizationId, UserRole role);

    List<User> findAllByOrganizationIdAndRoleAndNameContaining(
            UUID organizationId, UserRole role, String name);

    List<User> findAllByOrganizationIdAndRoleAndPublicIdIn(
            UUID organizationId, UserRole role, Collection<UUID> publicIds);

    Optional<User> findByOrganizationIdAndRoleAndPublicId(
            UUID organizationId, UserRole role, UUID publicId);
}
