package carelog.carelog.common.crypto;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.security.GeneralSecurityException;
import java.util.Arrays;

/** HKDF-SHA256(RFC 5869). JDK 17에는 공개 API가 없어 표준의 두 단계를 그대로 옮겼다. RFC 시험값으로 확인한다. */
final class HkdfSha256 {

    private static final String HMAC = "HmacSHA256";
    private static final int HASH_BYTES = 32;

    private HkdfSha256() {
    }

    static byte[] derive(byte[] inputKey, byte[] salt, byte[] info, int length) {
        return expand(extract(salt, inputKey), info, length);
    }

    static byte[] extract(byte[] salt, byte[] inputKey) {
        // salt가 없으면 해시 길이만큼의 0을 쓴다(RFC 5869 2.2)
        return hmac(salt.length == 0 ? new byte[HASH_BYTES] : salt).doFinal(inputKey);
    }

    static byte[] expand(byte[] pseudoRandomKey, byte[] info, int length) {
        if (length < 1 || length > 255 * HASH_BYTES) {
            throw new IllegalArgumentException("HKDF 출력 길이가 범위를 벗어났다");
        }
        Mac mac = hmac(pseudoRandomKey);
        byte[] output = new byte[length];
        byte[] block = new byte[0];
        for (int offset = 0, counter = 1; offset < length; offset += HASH_BYTES, counter++) {
            mac.update(block);
            mac.update(info);
            mac.update((byte) counter);
            block = mac.doFinal();
            System.arraycopy(block, 0, output, offset, Math.min(HASH_BYTES, length - offset));
        }
        Arrays.fill(block, (byte) 0);
        return output;
    }

    private static Mac hmac(byte[] key) {
        try {
            Mac mac = Mac.getInstance(HMAC);
            mac.init(new SecretKeySpec(key, HMAC));
            return mac;
        } catch (GeneralSecurityException e) {
            throw new FieldEncryptionException(FieldEncryptionException.Reason.CRYPTO_UNAVAILABLE);
        }
    }
}
