package carelog.carelog.common.crypto;

import javax.crypto.Mac;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;

/**
 * 요청 지문을 조직 키로 다시 해시한 값. 조직 키가 없으면 저장된 값에서 요청 내용을 맞춰 볼 수 없다.
 *
 * <p>형식은 {@code v2:hs256:<키 ID>:<64자리 hex>}다. 키가 교체돼도 비교할 수 있도록,
 * 저장된 값과 비교할 때는 {@link #keyIdOf}가 알려 주는 키를 쓴다.
 */
public final class KeyedFingerprint {

    private static final String PREFIX = "v2:hs256:";
    private static final int KEY_ID_END = PREFIX.length() + KeyId.LENGTH;

    private KeyedFingerprint() {
    }

    public static String calculate(OrganizationKey key, String requestFingerprint) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key.fingerprintKey());
            byte[] hash = mac.doFinal(requestFingerprint.getBytes(StandardCharsets.UTF_8));
            return PREFIX + key.keyId().value() + ":" + HexFormat.of().formatHex(hash);
        } catch (GeneralSecurityException e) {
            throw new FieldEncryptionException(FieldEncryptionException.Reason.CRYPTO_UNAVAILABLE);
        }
    }

    /** 저장된 지문이 같은 요청의 것인지 본다. key는 저장된 지문에 적힌 키여야 한다. */
    public static boolean matches(OrganizationKey key, String requestFingerprint, String stored) {
        if (!keyIdOf(stored).equals(key.keyId())) {
            throw new FieldEncryptionException(FieldEncryptionException.Reason.KEY_MISMATCH);
        }
        return MessageDigest.isEqual(
                calculate(key, requestFingerprint).getBytes(StandardCharsets.UTF_8),
                stored.getBytes(StandardCharsets.UTF_8));
    }

    public static KeyId keyIdOf(String stored) {
        if (!stored.startsWith(PREFIX) || stored.length() <= KEY_ID_END || stored.charAt(KEY_ID_END) != ':') {
            throw new FieldEncryptionException(FieldEncryptionException.Reason.MALFORMED_CIPHERTEXT);
        }
        try {
            return new KeyId(stored.substring(PREFIX.length(), KEY_ID_END));
        } catch (IllegalArgumentException e) {
            throw new FieldEncryptionException(FieldEncryptionException.Reason.MALFORMED_CIPHERTEXT);
        }
    }
}
