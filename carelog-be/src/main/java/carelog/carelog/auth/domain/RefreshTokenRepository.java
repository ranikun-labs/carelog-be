package carelog.carelog.auth.domain;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;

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

    /** 잠그지 않는 조회. 트랜잭션 밖의 검증 코드(테스트 등)에서만 쓴다. 회전 경로는 위 잠금 조회를 쓴다. */
    Optional<RefreshToken> findFirstByTokenHash(String tokenHash);

    List<RefreshToken> findByFamilyId(UUID familyId);

    void deleteByAccountId(UUID accountId);
}
