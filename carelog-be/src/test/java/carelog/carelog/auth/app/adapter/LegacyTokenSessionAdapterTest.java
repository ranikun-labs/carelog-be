package carelog.carelog.auth.app.adapter;

import carelog.carelog.auth.app.RefreshTokenHasher;
import carelog.carelog.auth.app.port.RefreshSession;
import carelog.carelog.auth.domain.RefreshToken;
import carelog.carelog.auth.domain.RefreshTokenRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * RPL-452 이후 LegacyTokenSessionAdapter 계약: 원문 미저장(해시만), 회전은 새 행 + consumed 표시,
 * 재사용 시 family 폐기, 예외·상태에 원문 미노출.
 */
@ExtendWith(MockitoExtension.class)
class LegacyTokenSessionAdapterTest {

    private static final UUID ACCOUNT_ID = UUID.fromString("33333333-3333-3333-3333-333333333333");
    private static final UUID FAMILY_ID = UUID.fromString("66666666-6666-6666-6666-666666666666");
    private static final String RAW_OLD = "raw-old-token-SECRET-MARKER";
    private static final String RAW_NEW = "raw-new-token-SECRET-MARKER";

    @Mock private RefreshTokenRepository refreshTokenRepository;

    private LegacyTokenSessionAdapter adapter;

    @BeforeEach
    void setUp() {
        adapter = new LegacyTokenSessionAdapter(refreshTokenRepository);
    }

    // 실제 활성 행의 상태: 평문(구 코드 호환)과 해시가 함께 있다. 평문은 NOT NULL이다.
    private RefreshToken newRefreshToken(String rawToken, OffsetDateTime expiresAt) {
        return RefreshToken.builder()
                .refreshToken(rawToken)
                .tokenHash(RefreshTokenHasher.sha256Hex(rawToken))
                .familyId(FAMILY_ID)
                .accountId(ACCOUNT_ID)
                .tokenExpiresAt(expiresAt)
                .build();
    }

    @DisplayName("replaceForAccount는 기존 토큰을 삭제한 뒤 신규 토큰을 '해시로만' 새 family에 저장한다")
    @Test
    void replaceForAccount_deletesThenSavesHashNotRawToken() {
        OffsetDateTime expiresAt = OffsetDateTime.parse("2026-08-01T00:00:00Z");

        adapter.replaceForAccount(ACCOUNT_ID, RAW_NEW, expiresAt);

        InOrder inOrder = inOrder(refreshTokenRepository);
        inOrder.verify(refreshTokenRepository).deleteByAccountId(ACCOUNT_ID);
        ArgumentCaptor<RefreshToken> captor = ArgumentCaptor.forClass(RefreshToken.class);
        inOrder.verify(refreshTokenRepository).save(captor.capture());

        RefreshToken saved = captor.getValue();
        assertThat(saved.getAccountId()).isEqualTo(ACCOUNT_ID);
        assertThat(saved.getTokenHash()).isEqualTo(RefreshTokenHasher.sha256Hex(RAW_NEW));
        // 저장값은 원문과 달라야 한다
        assertThat(saved.getTokenHash()).isNotEqualTo(RAW_NEW);
        assertThat(saved.getFamilyId()).isNotNull();
        assertThat(saved.getTokenExpiresAt()).isEqualTo(expiresAt);
        assertThat(saved.isUsed()).isFalse();
        // 1단계 호환: 구 코드 롤백을 위해 유효 토큰의 평문도 함께 쓴다(2단계에서 제거)
        assertThat(saved.getRefreshToken()).isEqualTo(RAW_NEW);
    }

    @DisplayName("구 코드가 만든 행(해시·family NULL)은 평문 일치로 찾고, 그 자리에서 해시와 family를 채운다")
    @Test
    void findByToken_legacyRowWithNullHash_adoptsHashAndFamily() {
        RefreshToken legacy = RefreshToken.builder()
                .refreshToken(RAW_OLD)
                .accountId(ACCOUNT_ID)
                .tokenExpiresAt(OffsetDateTime.parse("2026-08-01T00:00:00Z"))
                .build();
        when(refreshTokenRepository.findByTokenHash(RefreshTokenHasher.sha256Hex(RAW_OLD)))
                .thenReturn(Optional.empty());
        when(refreshTokenRepository.findByRefreshToken(RAW_OLD)).thenReturn(Optional.of(legacy));

        RefreshSession session = adapter.findByToken(RAW_OLD).orElseThrow();

        assertThat(legacy.getTokenHash()).isEqualTo(RefreshTokenHasher.sha256Hex(RAW_OLD));
        assertThat(legacy.getFamilyId()).isNotNull();
        assertThat(session.tokenHash()).isEqualTo(RefreshTokenHasher.sha256Hex(RAW_OLD));
        assertThat(session.familyId()).isEqualTo(legacy.getFamilyId());
    }

    @DisplayName("구 코드 회전으로 해시가 낡은 행도 평문이 제시 토큰과 같으면 현재 토큰 기준으로 해시를 고친다")
    @Test
    void findByToken_staleHashRowMatchedByPlaintext_repairsHash() {
        RefreshToken stale = RefreshToken.builder()
                .refreshToken(RAW_NEW)
                .tokenHash(RefreshTokenHasher.sha256Hex(RAW_OLD))
                .familyId(FAMILY_ID)
                .accountId(ACCOUNT_ID)
                .tokenExpiresAt(OffsetDateTime.parse("2026-08-15T00:00:00Z"))
                .build();
        when(refreshTokenRepository.findByTokenHash(RefreshTokenHasher.sha256Hex(RAW_NEW)))
                .thenReturn(Optional.empty());
        when(refreshTokenRepository.findByRefreshToken(RAW_NEW)).thenReturn(Optional.of(stale));

        RefreshSession session = adapter.findByToken(RAW_NEW).orElseThrow();

        assertThat(stale.getTokenHash()).isEqualTo(RefreshTokenHasher.sha256Hex(RAW_NEW));
        assertThat(session.familyId()).isEqualTo(FAMILY_ID);
    }

    @DisplayName("findByToken은 원문을 해시로 조회해 RefreshSession(원문 없음)으로 매핑한다")
    @Test
    void findByToken_lookupsByHashAndMapsWithoutRawToken() {
        OffsetDateTime expiresAt = OffsetDateTime.parse("2026-08-01T00:00:00Z");
        RefreshToken entity = newRefreshToken(RAW_OLD, expiresAt);
        when(refreshTokenRepository.findByTokenHash(RefreshTokenHasher.sha256Hex(RAW_OLD)))
                .thenReturn(Optional.of(entity));

        Optional<RefreshSession> result = adapter.findByToken(RAW_OLD);

        assertThat(result).isPresent();
        assertThat(result.get().tokenHash()).isEqualTo(RefreshTokenHasher.sha256Hex(RAW_OLD));
        assertThat(result.get().toString()).doesNotContain(RAW_OLD);
        assertThat(result.get().accountId()).isEqualTo(ACCOUNT_ID);
        assertThat(result.get().familyId()).isEqualTo(FAMILY_ID);
        assertThat(result.get().expiresAt()).isEqualTo(expiresAt);
        assertThat(result.get().used()).isFalse();
    }

    @DisplayName("findByToken은 저장된 해시가 없으면 빈 Optional을 반환한다")
    @Test
    void findByToken_missing_returnsEmpty() {
        when(refreshTokenRepository.findByTokenHash(RefreshTokenHasher.sha256Hex("missing-token")))
                .thenReturn(Optional.empty());

        assertThat(adapter.findByToken("missing-token")).isEmpty();
    }

    @DisplayName("이미 회전된 행을 조회하면 used=true로 매핑되어 재사용을 알 수 있다")
    @Test
    void findByToken_consumedRow_isMappedAsUsed() {
        RefreshToken entity = newRefreshToken(RAW_OLD, OffsetDateTime.parse("2026-08-01T00:00:00Z"));
        entity.markConsumed(OffsetDateTime.parse("2026-07-21T00:00:00Z"));
        entity.retire(); // 소모된 행의 평문은 자리표로 바뀐 상태가 실제 상태다
        when(refreshTokenRepository.findByTokenHash(RefreshTokenHasher.sha256Hex(RAW_OLD)))
                .thenReturn(Optional.of(entity));

        assertThat(adapter.findByToken(RAW_OLD).orElseThrow().used()).isTrue();
    }

    @DisplayName("rotate는 기존 행을 consumed로 표시하고 같은 family에 신규 해시 행을 추가한다(기존 행 덮어쓰기 없음)")
    @Test
    void rotate_marksOldConsumedAndInsertsNewRowInSameFamily() {
        OffsetDateTime oldExpiry = OffsetDateTime.parse("2026-08-01T00:00:00Z");
        OffsetDateTime newExpiry = OffsetDateTime.parse("2026-08-15T00:00:00Z");
        RefreshToken current = newRefreshToken(RAW_OLD, oldExpiry);
        RefreshSession session = new RefreshSession(
                RefreshTokenHasher.sha256Hex(RAW_OLD), ACCOUNT_ID, FAMILY_ID, oldExpiry, false);
        when(refreshTokenRepository.findByTokenHash(RefreshTokenHasher.sha256Hex(RAW_OLD)))
                .thenReturn(Optional.of(current));

        adapter.rotate(session, RAW_NEW, newExpiry);

        assertThat(current.getConsumedAt()).isNotNull();
        assertThat(current.getTokenHash()).isEqualTo(RefreshTokenHasher.sha256Hex(RAW_OLD));
        ArgumentCaptor<RefreshToken> captor = ArgumentCaptor.forClass(RefreshToken.class);
        verify(refreshTokenRepository).save(captor.capture());
        RefreshToken inserted = captor.getValue();
        assertThat(inserted).isNotSameAs(current);
        assertThat(inserted.getTokenHash()).isEqualTo(RefreshTokenHasher.sha256Hex(RAW_NEW));
        assertThat(inserted.getFamilyId()).isEqualTo(FAMILY_ID);
        assertThat(inserted.getAccountId()).isEqualTo(ACCOUNT_ID);
        assertThat(inserted.getTokenExpiresAt()).isEqualTo(newExpiry);
        assertThat(inserted.isUsed()).isFalse();
        // 소모된 행의 평문은 자리표로 바뀌어 구 코드가 이 토큰으로 회전할 수 없다. 새 행은 평문을 가진다.
        assertThat(current.getRefreshToken()).startsWith("retired:").doesNotContain(RAW_OLD);
        assertThat(inserted.getRefreshToken()).isEqualTo(RAW_NEW);
    }

    @DisplayName("rotate 대상 행이 없으면 예외 메시지에 원문 토큰이나 해시를 넣지 않는다")
    @Test
    void rotate_missingRow_messageHasNoTokenText() {
        RefreshSession session = new RefreshSession(
                RefreshTokenHasher.sha256Hex(RAW_OLD), ACCOUNT_ID, FAMILY_ID, OffsetDateTime.now(), false);
        when(refreshTokenRepository.findByTokenHash(RefreshTokenHasher.sha256Hex(RAW_OLD)))
                .thenReturn(Optional.empty());

        assertThatThrownBy(() -> adapter.rotate(session, RAW_NEW, OffsetDateTime.now()))
                .isInstanceOf(IllegalStateException.class)
                .satisfies(e -> {
                    assertThat(e.getMessage()).doesNotContain(RAW_OLD).doesNotContain(RAW_NEW);
                    assertThat(e.getMessage()).doesNotContain(RefreshTokenHasher.sha256Hex(RAW_OLD));
                });
    }

    @DisplayName("revokeFamily는 같은 family의 모든 행을 revoked로 표시한다(재사용 감지 시 family 전체 폐기)")
    @Test
    void revokeFamily_revokesEveryRowOfFamily() {
        RefreshToken active = newRefreshToken(RAW_NEW, OffsetDateTime.parse("2026-08-15T00:00:00Z"));
        RefreshToken consumed = newRefreshToken(RAW_OLD, OffsetDateTime.parse("2026-08-01T00:00:00Z"));
        consumed.markConsumed(OffsetDateTime.parse("2026-07-21T00:00:00Z"));
        consumed.retire();
        when(refreshTokenRepository.findByFamilyId(FAMILY_ID)).thenReturn(List.of(consumed, active));
        RefreshSession session = new RefreshSession(
                RefreshTokenHasher.sha256Hex(RAW_OLD), ACCOUNT_ID, FAMILY_ID, OffsetDateTime.now(), true);

        adapter.revokeFamily(session);

        assertThat(active.getRevokedAt()).isNotNull();
        assertThat(active.isUsed()).isTrue();
        assertThat(consumed.getRevokedAt()).isNotNull();
        // 폐기된 행의 평문도 자리표가 되어 구 코드가 쓸 수 없다
        assertThat(active.getRefreshToken()).startsWith("retired:").doesNotContain(RAW_NEW);
        verify(refreshTokenRepository, never()).delete(any());
    }

    @DisplayName("구 코드 회전으로 해시(OLD)와 평문(NEW)이 어긋난 행에 OLD를 제시하면 재사용(used=true)으로 판정한다")
    @Test
    void findByToken_staleHashPresentedOldToken_isTreatedAsUsed() {
        RefreshToken rotatedByOldCode = RefreshToken.builder()
                .refreshToken(RAW_NEW)
                .tokenHash(RefreshTokenHasher.sha256Hex(RAW_OLD))
                .familyId(FAMILY_ID)
                .accountId(ACCOUNT_ID)
                .tokenExpiresAt(OffsetDateTime.parse("2026-08-15T00:00:00Z"))
                .build();
        when(refreshTokenRepository.findByTokenHash(RefreshTokenHasher.sha256Hex(RAW_OLD)))
                .thenReturn(Optional.of(rotatedByOldCode));

        RefreshSession session = adapter.findByToken(RAW_OLD).orElseThrow();

        // 제시 토큰(OLD)은 현재 평문(NEW)과 다르므로 이미 넘어간 토큰이다. 회전 대상이 아니라 재사용이다.
        assertThat(session.used()).isTrue();
        assertThat(session.familyId()).isEqualTo(FAMILY_ID);
    }

    @DisplayName("deleteForAccount는 RefreshTokenRepository.deleteByAccountId에 위임한다")
    @Test
    void deleteForAccount_delegatesToRepository() {
        adapter.deleteForAccount(ACCOUNT_ID);

        verify(refreshTokenRepository).deleteByAccountId(ACCOUNT_ID);
    }

    @DisplayName("delete는 해시로 행을 다시 조회해 Entity 기준으로 삭제한다")
    @Test
    void delete_reloadsByHashThenDeletes() {
        RefreshToken entity = newRefreshToken(RAW_OLD, OffsetDateTime.parse("2026-08-01T00:00:00Z"));
        RefreshSession session = new RefreshSession(
                RefreshTokenHasher.sha256Hex(RAW_OLD), ACCOUNT_ID, FAMILY_ID, OffsetDateTime.now(), false);
        when(refreshTokenRepository.findByTokenHash(RefreshTokenHasher.sha256Hex(RAW_OLD)))
                .thenReturn(Optional.of(entity));

        adapter.delete(session);

        verify(refreshTokenRepository).delete(entity);
    }
}
