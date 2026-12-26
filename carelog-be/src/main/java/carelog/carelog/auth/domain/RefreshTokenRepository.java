package carelog.carelog.auth.domain;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface RefreshTokenRepository extends JpaRepository<RefreshToken, Long> {

    /**
     * 회전 경로의 조회. {@code SELECT ... FOR UPDATE}로 행을 잠가 같은 토큰의 동시 refresh 중 하나만
     * 회전에 성공하도록 직렬화한다. 나머지 요청은 잠금 해제 후 consumed 상태를 보고 재사용으로 처리된다.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<RefreshToken> findByTokenHash(String tokenHash);

    /**
     * 구 코드 호환 경로: 해시가 없는 행(구 코드가 만든 행)을 평문으로 찾는다. 찾은 뒤 해시를 채우는 동작까지
     * 같은 트랜잭션에서 잠긴 채로 이루어져야 하므로 잠금 조회를 쓴다.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<RefreshToken> findByRefreshToken(String refreshToken);

    /** 잠그지 않는 조회. 트랜잭션 밖의 검증 코드(테스트 등)에서만 쓴다. 회전 경로는 위 잠금 조회를 쓴다. */
    Optional<RefreshToken> findFirstByTokenHash(String tokenHash);

    List<RefreshToken> findByFamilyId(UUID familyId);

    void deleteByAccountId(UUID accountId);

    /**
     * 계정 단위 세션 잠금(RPL-427). 트랜잭션 종료 때 자동 해제되는 advisory lock을 잡는다.
     * 행 잠금만으로는 회전이 삽입한 새 행을 로그아웃이 보지 못하므로 계정 키로 직렬화한다.
     */
    @Query(value = "SELECT pg_advisory_xact_lock(hashtextextended(CAST(:accountKey AS text), 0))", nativeQuery = true)
    Object lockAccountSessions(@Param("accountKey") String accountKey);
}
