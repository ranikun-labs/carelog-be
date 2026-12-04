package carelog.carelog.common.idempotency;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;

import static org.assertj.core.api.Assertions.assertThat;

class IdempotencyFingerprintTest {

    @Test
    @DisplayName("같은 입력은 같은 v1:sha256 fingerprint를 만든다")
    void sameInput_sameFingerprint() {
        String first = IdempotencyFingerprint.calculate("customer.create.v1", "고객", "메모");
        assertThat(first).startsWith("v1:sha256:").hasSize("v1:sha256:".length() + 64);
        assertThat(IdempotencyFingerprint.calculate("customer.create.v1", "고객", "메모")).isEqualTo(first);
    }

    @Test
    @DisplayName("null과 빈 문자열, 필드 경계 이동은 서로 다른 fingerprint를 만든다")
    void nullEmptyAndBoundaries_differ() {
        String nullMemo = IdempotencyFingerprint.calculate("customer.create.v1", "고객", null);
        String emptyMemo = IdempotencyFingerprint.calculate("customer.create.v1", "고객", "");
        assertThat(nullMemo).isNotEqualTo(emptyMemo);

        assertThat(IdempotencyFingerprint.calculate("customer.create.v1", "ab", "c"))
                .isNotEqualTo(IdempotencyFingerprint.calculate("customer.create.v1", "a", "bc"));
        assertThat(IdempotencyFingerprint.calculate("customer.create.v1", "x"))
                .isNotEqualTo(IdempotencyFingerprint.calculate("customer-event.create.v1", "x"));
    }

    @Test
    @DisplayName("같은 순간의 시각은 offset 표기와 무관하게 같은 값이다")
    void canonicalTime_isOffsetIndependent() {
        assertThat(IdempotencyFingerprint.canonicalTime(OffsetDateTime.parse("2026-08-20T10:00:00+09:00")))
                .isEqualTo(IdempotencyFingerprint.canonicalTime(OffsetDateTime.parse("2026-08-20T01:00:00Z")));
        assertThat(IdempotencyFingerprint.canonicalTime(null)).isNull();
    }
}
