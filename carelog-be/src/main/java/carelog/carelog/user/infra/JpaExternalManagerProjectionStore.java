package carelog.carelog.user.infra;

import carelog.carelog.user.app.projection.ExternalManagerProjectionService.Projection;
import carelog.carelog.user.app.projection.ExternalManagerProjectionService.ProjectionConflictException;
import carelog.carelog.user.app.projection.ExternalManagerProjectionStore;
import carelog.carelog.user.domain.User;
import carelog.carelog.user.domain.UserRepository;
import carelog.carelog.user.domain.UserRole;
import lombok.RequiredArgsConstructor;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.Set;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** PostgreSQL 구현. {@code carelog.organization.store}가 없거나 {@code jpa}일 때 쓴다. */
@Component
@ConditionalOnProperty(prefix = "carelog.organization", name = "store", havingValue = "jpa", matchIfMissing = true)
@RequiredArgsConstructor
public class JpaExternalManagerProjectionStore implements ExternalManagerProjectionStore {
    private final UserRepository users;
    private final JdbcTemplate jdbc;

    @Override
    @Transactional
    public Projection project(UUID externalAccountId, String userId, String email, String name) {
        // 동일 외부 계정의 병렬 최초 요청을 트랜잭션 종료까지 직렬화한다.
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", rs -> null, externalAccountId.toString());
        var existing = users.findByExternalAccountId(externalAccountId);
        if (existing.isPresent()) {
            var receipts = jdbc.query("SELECT initial_user_id, initial_email, initial_name FROM external_manager_projection_receipts WHERE external_account_id = ?",
                    (rs, row) -> new Receipt(rs.getString(1), rs.getString(2), rs.getString(3)), externalAccountId);
            if (receipts.size() != 1 || !receipts.get(0).equals(new Receipt(userId, email, name))) {
                throw new ProjectionConflictException();
            }
            return toProjection(existing.get());
        }
        if (users.externalAccountExistsIncludingDeleted(externalAccountId)
                || users.localAccountExistsIncludingDeleted(externalAccountId)
                || users.existsByUserId(userId) || users.existsByEmail(email)) {
            throw new ProjectionConflictException();
        }
        try {
            // 기존 FK는 null로 유지하고 외부 계정과 별도 연결한다.
            User user = User.externalManager(externalAccountId, userId, email, name, UUID.randomUUID());
            User saved = users.saveAndFlush(user);
            jdbc.update("INSERT INTO external_manager_projection_receipts (external_account_id, initial_user_id, initial_email, initial_name) VALUES (?, ?, ?, ?)",
                    externalAccountId, userId, email, name);
            return toProjection(saved);
        } catch (DataIntegrityViolationException conflict) {
            // 알려진 유일성 경합만 최종 충돌로 분류한다. 다른 무결성 오류는 재시도 가능하게 전파한다.
            if (isKnownDuplicate(conflict)) throw new ProjectionConflictException();
            throw conflict;
        }
    }

    @Override
    public Optional<User> findManagerByAccountId(UUID organizationId, UUID accountId) {
        return findForSignIn(accountId).filter(user -> isManagerOf(organizationId, user));
    }

    @Override
    public Optional<User> findForSignIn(UUID accountId) {
        Optional<User> external = users.findByExternalAccountId(accountId);
        if (external.isPresent()) {
            return external;
        }
        // 삭제된 외부 계정이 같은 ID의 로컬 계정으로 이어지지 않게 한다.
        return users.externalAccountExistsIncludingDeleted(accountId)
                ? Optional.empty() : users.findByAccountId(accountId);
    }

    @Override
    public Optional<User> findManagerByPublicId(UUID organizationId, UUID publicId) {
        return users.findByPublicId(publicId).filter(user -> isManagerOf(organizationId, user));
    }

    // 조회와 탈퇴는 UserServiceImpl의 트랜잭션과 테넌트 필터 안에서 실행된다.
    @Override
    public Optional<User> findOwnProfileByUserId(Requester requester, String userId) {
        return users.findByUserId(userId).filter(user -> isSelf(requester, user));
    }

    @Override
    public Optional<User> findOwnProfileByEmail(Requester requester, String email) {
        return users.findByEmail(email).filter(user -> isSelf(requester, user));
    }

    @Override
    public Optional<User> findOwnProfile(Requester requester, UUID publicId) {
        return users.findByPublicId(publicId).filter(user -> isSelf(requester, user));
    }

    @Override
    public Withdrawal withdraw(Requester requester, UUID publicId) {
        Optional<User> target = users.findByPublicId(publicId);
        if (target.isPresent() && target.get().getRole() == UserRole.CUSTOMER) {
            return Withdrawal.NOT_A_MANAGER;
        }
        if (target.filter(user -> isSelf(requester, user)).isEmpty()) {
            return Withdrawal.NOT_FOUND;
        }
        users.delete(target.get());
        return Withdrawal.WITHDRAWN;
    }

    private static boolean isSelf(Requester requester, User user) {
        return requester.publicId() != null && requester.publicId().equals(user.getPublicId());
    }

    private static boolean isManagerOf(UUID organizationId, User user) {
        return user.getRole() == UserRole.MANAGER && Objects.equals(user.getOrganizationId(), organizationId);
    }

    static boolean isKnownDuplicate(Throwable error) {
        Set<String> known = Set.of("users_user_id_key", "users_email_key", "users_external_account_id_key");
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof ConstraintViolationException violation
                    && "23505".equals(violation.getSQLState())
                    && violation.getConstraintName() != null
                    && known.contains(violation.getConstraintName())) return true;
        }
        return false;
    }

    private Projection toProjection(User user) {
        return new Projection(user.getExternalAccountId(), user.getPublicId(), user.getOrganizationId());
    }

    private record Receipt(String userId, String email, String name) {}
}
