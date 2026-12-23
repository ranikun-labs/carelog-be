package carelog.carelog.common.crypto;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;
import java.util.UUID;

/**
 * 조직 키에서 용도별로 갈라낸 키 묶음. 조직 키 원본은 보관하지 않는다.
 * record가 아닌 이유는 {@code toString}과 접근자로 키가 새지 않게 하기 위해서다.
 */
public final class OrganizationKey {

    private static final byte[] NO_SALT = new byte[0];
    private static final String FIELD_ENCRYPTION = "carelog/field-encryption/v1";
    private static final String IDEMPOTENCY = "carelog/idempotency/v2";

    private final UUID organizationId;
    private final KeyId keyId;
    private final SecretKey fieldEncryptionKey;
    private final SecretKey fingerprintKey;

    private OrganizationKey(UUID organizationId, KeyId keyId, SecretKey fieldEncryptionKey, SecretKey fingerprintKey) {
        this.organizationId = organizationId;
        this.keyId = keyId;
        this.fieldEncryptionKey = fieldEncryptionKey;
        this.fingerprintKey = fingerprintKey;
    }

    /** 넘겨받은 배열은 호출자 소유다. 여기서 지우거나 보관하지 않는다. */
    static OrganizationKey derive(UUID organizationId, KeyId keyId, byte[] dataKey) {
        Objects.requireNonNull(organizationId, "organizationId");
        Objects.requireNonNull(keyId, "keyId");
        if (dataKey.length != AesGcm.KEY_BYTES) {
            throw new IllegalArgumentException("조직 키는 256비트여야 한다");
        }
        return new OrganizationKey(organizationId, keyId,
                subKey(dataKey, FIELD_ENCRYPTION, "AES"), subKey(dataKey, IDEMPOTENCY, "HmacSHA256"));
    }

    private static SecretKey subKey(byte[] dataKey, String purpose, String algorithm) {
        byte[] derived = HkdfSha256.derive(
                dataKey, NO_SALT, purpose.getBytes(StandardCharsets.UTF_8), AesGcm.KEY_BYTES);
        try {
            return new SecretKeySpec(derived, algorithm);
        } finally {
            Arrays.fill(derived, (byte) 0);
        }
    }

    public UUID organizationId() {
        return organizationId;
    }

    public KeyId keyId() {
        return keyId;
    }

    SecretKey fieldEncryptionKey() {
        return fieldEncryptionKey;
    }

    SecretKey fingerprintKey() {
        return fingerprintKey;
    }

    @Override
    public String toString() {
        return "OrganizationKey[organizationId=" + organizationId + ", keyId=" + keyId.value() + "]";
    }
}
