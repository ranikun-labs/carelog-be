package carelog.carelog.auth.domain;

import carelog.carelog.common.domain.BaseEntity;
import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Refresh Token 세션의 한 행.
 *
 * <p>RPL-452: 원문 토큰은 저장하지 않는다. {@code token_hash}(SHA-256 hex)만 저장하고 조회 키로 쓴다.
 * 회전(rotation)은 기존 행을 덮어쓰지 않고 새 행을 추가한 뒤 기존 행에 {@code consumed_at}을 찍는다.
 * 그래야 이미 회전된 토큰이 다시 제출되면(재사용) 같은 {@code family_id}의 행을 모두 폐기할 수 있다.
 */
@Entity
@Table(name = "refresh_token")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class RefreshToken extends BaseEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "refresh_token_id")
    private Long id;

    // 원문 토큰의 SHA-256 hex(64자). 원문은 어떤 컬럼·로그·예외에도 남기지 않는다.
    @Column(name = "token_hash", nullable = false, unique = true, length = 64)
    private String tokenHash;

    // 같은 로그인에서 회전으로 이어진 행들의 묶음. 재사용 감지 시 이 묶음 전체를 폐기한다.
    @Column(name = "family_id", nullable = false)
    private UUID familyId;

    // 세션의 공식 조회 키(Identity Foundation B0). loginId가 없는 Principal(향후 OAuth)도 세션을 가질 수 있어야 하므로 nullable.
    @Column(name = "account_id")
    private UUID accountId;

    // Legacy Mirror: 과거 loginId 기반 조회의 흔적. 더 이상 조회 키로 쓰이지 않으며 신규 행에는 채우지 않는다(V5에서 NOT NULL 해제).
    @Column(name = "user_id")
    private String userId;

    @Column(name = "token_expires_at", nullable = false)
    private OffsetDateTime tokenExpiresAt;

    // 회전으로 다음 토큰에 자리를 넘긴 시각. 값이 있으면 이 토큰의 재제출은 재사용이다.
    @Column(name = "consumed_at")
    private OffsetDateTime consumedAt;

    // 재사용 감지 등으로 family가 폐기된 시각. 폐기된 행의 재제출도 재사용으로 취급한다.
    @Column(name = "revoked_at")
    private OffsetDateTime revokedAt;

    @Builder
    public RefreshToken(String tokenHash, UUID familyId, UUID accountId, OffsetDateTime tokenExpiresAt) {
        this.tokenHash = tokenHash;
        this.familyId = familyId;
        this.accountId = accountId;
        this.tokenExpiresAt = tokenExpiresAt;
    }

    public boolean isExpired(OffsetDateTime now) {
        return now.isAfter(this.tokenExpiresAt);
    }

    public boolean isUsed() {
        return consumedAt != null || revokedAt != null;
    }

    public void markConsumed(OffsetDateTime now) {
        if (this.consumedAt == null) {
            this.consumedAt = now;
        }
    }

    public void revoke(OffsetDateTime now) {
        if (this.revokedAt == null) {
            this.revokedAt = now;
        }
    }
}
