package carelog.carelog.auth.app.port;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

/**
 * Refresh Token 저장/조회/삭제/갱신/폐기 경계.
 *
 * <p>RPL-452: 원문 토큰은 저장하지 않고 SHA-256 해시로만 찾는다. 조회는 행을 잠근다(FOR UPDATE).
 * 회전은 새 행을 추가하고 기존 행을 consumed로 표시한다. 재사용은 family 전체 폐기로 처리한다.
 */
public interface TokenSessionPort {

    /**
     * 로그인 경로: 해당 Account의 기존 토큰을 삭제한 뒤 새 family로 신규 토큰을 저장한다.
     */
    void replaceForAccount(UUID accountId, String newToken, OffsetDateTime expiresAt);

    /**
     * 원문 refresh token의 해시로 세션을 조회하고 행을 잠근다. 같은 트랜잭션 안에서만 유효하다.
     */
    Optional<RefreshSession> findByToken(String rawToken);

    /**
     * refresh 경로: 기존 세션을 consumed로 표시하고 같은 family에 신규 토큰 행을 추가한다.
     */
    void rotate(RefreshSession session, String newToken, OffsetDateTime newExpiresAt);

    /**
     * 재사용 감지: 세션이 속한 family의 모든 행을 폐기한다.
     */
    void revokeFamily(RefreshSession session);

    /**
     * 로그아웃 경로: 해당 Account의 refresh 세션을 삭제한다. 자체 트랜잭션으로 커밋까지 끝낸다(RPL-427).
     */
    void deleteForAccount(UUID accountId);

    /**
     * 같은 Account의 세션 변경(회전·로그아웃 삭제)을 현재 트랜잭션 끝까지 직렬화한다(RPL-427).
     * 반드시 트랜잭션 안에서 호출한다. 잠금은 커밋 또는 롤백 때 풀린다.
     */
    void lockAccountSessions(UUID accountId);

    /**
     * 만료 삭제 경로: 특정 세션 하나를 삭제한다.
     */
    void delete(RefreshSession session);
}
