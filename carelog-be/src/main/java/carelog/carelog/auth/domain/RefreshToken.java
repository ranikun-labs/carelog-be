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
 * <p>RPL-452 1단계(Expand): 신 코드는 원문의 SHA-256 해시({@code token_hash})로 조회하고, 같은 로그인의 회전은
 * {@code family_id}로 묶는다. 구 코드(롤백 포함) 호환을 위해 평문 {@code refresh_token}도 함께 쓴다.
 * 2단계(Contract)에서 평문 저장을 제거한다.
 *
 * <p>회전은 기존 행을 덮어쓰지 않고 새 행을 추가한 뒤 기존 행에 {@code consumed_at}을 찍는다.
 * 소모·폐기된 행의 평문은 {@link #retire()}로 비운 자리표(placeholder)로 바꾼다. 그래야 구 코드가 그 토큰을
 * 다시 찾아 회전하는 우회가 막힌다.
 */
@Entity
@Table(name = "refresh_token")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class RefreshToken extends BaseEntity {

    /** 소모·폐기된 행의 평문 자리표 접두사. 실제 토큰 문자열과 겹치지 않는 값이다. */
    static final String RETIRED_PREFIX = "retired:";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "refresh_token_id")
    private Long id;

    // 구 코드 호환용 평문. 1단계에서는 유효 토큰의 평문을 계속 저장한다(DB 컬럼은 NOT NULL 유지). 2단계에서 제거한다.
    @Column(name = "refresh_token", nullable = false, length = 500)
    private String refreshToken;

    // 원문 토큰의 SHA-256 hex(64자). 구 코드가 만든 행은 NULL이며, 신 코드가 평문 일치로 처음 만날 때 채운다.
    @Column(name = "token_hash", length = 64)
    private String tokenHash;

    // 같은 로그인에서 회전으로 이어진 행들의 묶음. 구 코드 행은 NULL이며 해시 채울 때 함께 채운다.
    @Column(name = "family_id")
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
    public RefreshToken(String refreshToken, String tokenHash, UUID familyId, UUID accountId,
                        OffsetDateTime tokenExpiresAt) {
        this.refreshToken = refreshToken;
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

    /**
     * 구 코드가 만든 행(해시·family가 NULL)을 평문 일치로 찾았을 때 해시와 family를 채운다.
     * 평문이 제시된 토큰과 같다는 사실을 이미 확인한 뒤에만 호출한다. 해시가 낡은 값이면 현재 평문 기준으로 바꾼다.
     */
    public void adoptHash(String presentedTokenHash) {
        this.tokenHash = presentedTokenHash;
        if (this.familyId == null) {
            this.familyId = UUID.randomUUID();
        }
    }

    /**
     * 소모·폐기된 행의 평문을 자리표로 바꾼다. 구 코드가 이 토큰으로 회전하지 못하게 한다.
     * 해시 기반 조회에는 영향이 없다(해시는 그대로다).
     */
    public void retire() {
        String key = this.tokenHash != null ? this.tokenHash : String.valueOf(this.id);
        this.refreshToken = RETIRED_PREFIX + key;
    }
}
