package carelog.carelog.common.crypto;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class KeyedFingerprintTest {

    private final InMemoryOrganizationKeys keys = new InMemoryOrganizationKeys();
    private final OrganizationKey key = newKey();

    private OrganizationKey newKey() {
        UUID organizationId = UUID.randomUUID();
        keys.rotate(organizationId);
        return keys.open().active(organizationId);
    }

    @Test
    void 같은_키와_요청이면_같은_값이고_요청이나_키가_다르면_다르다() {
        String stored = KeyedFingerprint.calculate(key, "요청");

        assertThat(stored).hasSize(96).startsWith("v2:hs256:" + key.keyId().value() + ":");
        assertThat(KeyedFingerprint.keyIdOf(stored)).isEqualTo(key.keyId());
        assertThat(KeyedFingerprint.matches(key, "요청", stored)).isTrue();
        assertThat(KeyedFingerprint.matches(key, "다른 요청", stored)).isFalse();
        assertThat(KeyedFingerprint.calculate(newKey(), "요청").substring(32)).isNotEqualTo(stored.substring(32));
    }

    @Test
    void 저장된_키와_다른_키로는_비교하지_않는다() {
        String stored = KeyedFingerprint.calculate(key, "요청");

        assertThatThrownBy(() -> KeyedFingerprint.matches(newKey(), "요청", stored))
                .isInstanceOf(FieldEncryptionException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "v1:sha256:00", "v2:hs256:짧음", "v2:hs256:!!!!!!!!!!!!!!!!!!!!!!:00"})
    void 형식이_다른_지문은_거부한다(String stored) {
        assertThatThrownBy(() -> KeyedFingerprint.keyIdOf(stored)).isInstanceOf(FieldEncryptionException.class);
    }
}
