package carelog.carelog.common.crypto;

import java.util.Objects;
import java.util.UUID;

/** 저장해도 되는 형태의 조직 키. {@code wrapped}는 감싼 키이며 감싼 쪽만 풀 수 있다. */
public record WrappedDataKey(UUID organizationId, KeyId keyId, String wrapped) {

    public WrappedDataKey {
        Objects.requireNonNull(organizationId, "organizationId");
        Objects.requireNonNull(keyId, "keyId");
        Objects.requireNonNull(wrapped, "wrapped");
    }

    @Override
    public String toString() {
        return "WrappedDataKey[organizationId=" + organizationId + ", keyId=" + keyId.value() + "]";
    }
}
