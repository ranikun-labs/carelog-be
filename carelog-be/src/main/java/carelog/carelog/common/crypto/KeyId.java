package carelog.carelog.common.crypto;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.Objects;

/**
 * 데이터 키의 고유 ID. 무작위 128비트를 base64url 22자로 적는다.
 * 순번을 쓰지 않으므로, 키를 잃고 새로 만들어도 같은 ID가 다시 생기지 않는다.
 */
public record KeyId(String value) {

    static final int LENGTH = 22;
    private static final int BYTES = 16;

    public KeyId {
        Objects.requireNonNull(value, "value");
        if (!isCanonical(value)) {
            throw new IllegalArgumentException("키 ID 형식이 아니다");
        }
    }

    static KeyId random(SecureRandom random) {
        byte[] bytes = new byte[BYTES];
        random.nextBytes(bytes);
        return new KeyId(Base64.getUrlEncoder().withoutPadding().encodeToString(bytes));
    }

    /** 같은 바이트를 다르게 적은 값(남는 비트가 0이 아닌 값)은 거부한다. */
    private static boolean isCanonical(String value) {
        if (value.length() != LENGTH) {
            return false;
        }
        try {
            byte[] decoded = Base64.getUrlDecoder().decode(value);
            return decoded.length == BYTES
                    && Base64.getUrlEncoder().withoutPadding().encodeToString(decoded).equals(value);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
