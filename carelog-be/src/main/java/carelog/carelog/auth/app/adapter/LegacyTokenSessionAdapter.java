package carelog.carelog.auth.app.adapter;

import carelog.carelog.auth.app.RefreshTokenHasher;
import carelog.carelog.auth.app.port.RefreshSession;
import carelog.carelog.auth.app.port.TokenSessionPort;
import carelog.carelog.auth.domain.RefreshToken;
import carelog.carelog.auth.domain.RefreshTokenRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

/**
 * {@link TokenSessionPort}의 구현 (RPL-452 1단계 Expand).
 *
 * <p>조회는 해시 우선이다. 해시 행이 없으면 평문 일치로 한 번 더 찾는다. 구 코드가 만든 행(해시 NULL)이거나
 * 구 코드 회전으로 해시가 낡은 행이 여기에 해당하며, 평문이 제시 토큰과 같음을 확인한 뒤 해시·family를 채운다.
 * 쓰기는 해시와 평문을 함께 쓴다(구 코드 롤백 호환). 소모·폐기된 행의 평문은 자리표로 바꾼다.
 */
@Component
@RequiredArgsConstructor
public class LegacyTokenSessionAdapter implements TokenSessionPort {

    private final RefreshTokenRepository refreshTokenRepository;

    @Override
    public void replaceForAccount(UUID accountId, String newToken, OffsetDateTime expiresAt) {
        refreshTokenRepository.deleteByAccountId(accountId);
        refreshTokenRepository.save(RefreshToken.builder()
                .refreshToken(newToken)
                .tokenHash(RefreshTokenHasher.sha256Hex(newToken))
                .familyId(UUID.randomUUID())
                .accountId(accountId)
                .tokenExpiresAt(expiresAt)
                .build());
    }

    @Override
    public Optional<RefreshSession> findByToken(String rawToken) {
        String hash = RefreshTokenHasher.sha256Hex(rawToken);

        Optional<RefreshToken> byHash = refreshTokenRepository.findByTokenHash(hash)
                // 조회 키는 인덱스 조회지만, 저장값과의 일치도 상수 시간 비교로 한 번 더 확인한다.
                .filter(entity -> MessageDigest.isEqual(
                        entity.getTokenHash().getBytes(StandardCharsets.UTF_8),
                        hash.getBytes(StandardCharsets.UTF_8)));
        if (byHash.isPresent()) {
            RefreshToken entity = byHash.get();
            // 구 코드 회전은 평문만 바꾸고 해시는 이전 토큰을 가리킨 채 둔다. 해시로 찾은 행의 현재 평문이
            // 제시 토큰과 다르면 제시 토큰은 이미 넘어간 토큰이다. 회전 대상이 아니라 재사용으로 판정한다.
            // 비교는 상수 시간으로 한다. 소모·폐기 행은 평문이 자리표라서 여기서도 재사용으로 잡힌다.
            boolean currentPlaintextMatches = MessageDigest.isEqual(
                    entity.getRefreshToken().getBytes(StandardCharsets.UTF_8),
                    rawToken.getBytes(StandardCharsets.UTF_8));
            RefreshSession session = toSession(entity);
            if (!currentPlaintextMatches) {
                return Optional.of(new RefreshSession(
                        session.tokenHash(), session.accountId(), session.familyId(), session.expiresAt(), true));
            }
            return Optional.of(session);
        }

        // 구 코드 호환: 해시가 없거나 낡은 행을 평문으로 찾는다. 소모·폐기 행은 평문이 자리표라서 여기서 잡히지 않는다.
        return refreshTokenRepository.findByRefreshToken(rawToken)
                .map(entity -> {
                    entity.adoptHash(hash);
                    return toSession(entity);
                });
    }

    @Override
    public void rotate(RefreshSession session, String newToken, OffsetDateTime newExpiresAt) {
        RefreshToken current = refreshTokenRepository.findByTokenHash(session.tokenHash())
                // 메시지에 해시·토큰 값을 넣지 않는다.
                .orElseThrow(() -> new IllegalStateException("rotate 대상 RefreshToken을 찾을 수 없습니다."));
        current.markConsumed(OffsetDateTime.now());
        // 구 코드가 이 토큰으로 다시 회전하지 못하도록 평문을 자리표로 바꾼다.
        current.retire();
        refreshTokenRepository.save(RefreshToken.builder()
                .refreshToken(newToken)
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
                .forEach(entity -> {
                    entity.revoke(now);
                    entity.retire();
                });
    }

    @Override
    @Transactional
    public void deleteForAccount(UUID accountId) {
        lockAccountSessions(accountId);
        refreshTokenRepository.deleteByAccountId(accountId);
    }

    @Override
    public void lockAccountSessions(UUID accountId) {
        // 계정 단위 transaction-level advisory lock. 회전 경로와 같은 키를 쓰므로 순서가 직렬화된다.
        refreshTokenRepository.lockAccountSessions(accountId.toString());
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
