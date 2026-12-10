package carelog.carelog.auth.app.adapter;

import carelog.carelog.auth.app.RefreshTokenHasher;
import carelog.carelog.auth.app.port.RefreshSession;
import carelog.carelog.auth.app.port.TokenSessionPort;
import carelog.carelog.auth.domain.RefreshToken;
import carelog.carelog.auth.domain.RefreshTokenRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

/**
 * {@link TokenSessionPort}의 구현. 원문 토큰은 저장·로그·예외 메시지에 남기지 않고 SHA-256 해시로만 다룬다(RPL-452).
 *
 * <p>로그인은 기존 행을 지우고 새 family를 만든다. 회전은 새 행을 추가하고 기존 행을 consumed로 표시한다.
 * 재사용 감지 시 family의 모든 행을 revoked로 표시한다(행은 남겨 재제출도 재사용으로 판정되게 한다).
 */
@Component
@RequiredArgsConstructor
public class LegacyTokenSessionAdapter implements TokenSessionPort {

    private final RefreshTokenRepository refreshTokenRepository;

    @Override
    public void replaceForAccount(UUID accountId, String newToken, OffsetDateTime expiresAt) {
        refreshTokenRepository.deleteByAccountId(accountId);
        refreshTokenRepository.save(RefreshToken.builder()
                .tokenHash(RefreshTokenHasher.sha256Hex(newToken))
                .familyId(UUID.randomUUID())
                .accountId(accountId)
                .tokenExpiresAt(expiresAt)
                .build());
    }

    @Override
    public Optional<RefreshSession> findByToken(String rawToken) {
        String hash = RefreshTokenHasher.sha256Hex(rawToken);
        return refreshTokenRepository.findByTokenHash(hash)
                // 조회 키는 인덱스 조회지만, 저장값과의 일치도 상수 시간 비교로 한 번 더 확인한다.
                .filter(entity -> MessageDigest.isEqual(
                        entity.getTokenHash().getBytes(StandardCharsets.UTF_8),
                        hash.getBytes(StandardCharsets.UTF_8)))
                .map(this::toSession);
    }

    @Override
    public void rotate(RefreshSession session, String newToken, OffsetDateTime newExpiresAt) {
        RefreshToken current = refreshTokenRepository.findByTokenHash(session.tokenHash())
                // 메시지에 해시·토큰 값을 넣지 않는다.
                .orElseThrow(() -> new IllegalStateException("rotate 대상 RefreshToken을 찾을 수 없습니다."));
        current.markConsumed(OffsetDateTime.now());
        refreshTokenRepository.save(RefreshToken.builder()
                .tokenHash(RefreshTokenHasher.sha256Hex(newToken))
                .familyId(current.getFamilyId())
                .accountId(current.getAccountId())
                .tokenExpiresAt(newExpiresAt)
                .build());
    }

    @Override
    public void revokeFamily(RefreshSession session) {
        OffsetDateTime now = OffsetDateTime.now();
        refreshTokenRepository.findByFamilyId(session.familyId())
                .forEach(entity -> entity.revoke(now));
    }

    @Override
    public void deleteForAccount(UUID accountId) {
        refreshTokenRepository.deleteByAccountId(accountId);
    }

    @Override
    public void delete(RefreshSession session) {
        refreshTokenRepository.findByTokenHash(session.tokenHash())
                .ifPresent(refreshTokenRepository::delete);
    }

    private RefreshSession toSession(RefreshToken entity) {
        return new RefreshSession(
                entity.getTokenHash(),
                entity.getAccountId(),
                entity.getFamilyId(),
                entity.getTokenExpiresAt(),
                entity.isUsed());
    }
}
