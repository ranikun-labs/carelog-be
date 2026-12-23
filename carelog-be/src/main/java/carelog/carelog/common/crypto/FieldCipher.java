package carelog.carelog.common.crypto;

import carelog.carelog.common.crypto.FieldEncryptionException.Reason;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * 필드 값 하나를 조직 키로 암호화한다. 형식은 다음과 같다.
 *
 * <pre>ce1:&lt;키 ID&gt;:&lt;base64url(nonce 12 | 암호문 | tag 16), 패딩 없음&gt;</pre>
 *
 * <ul>
 *   <li>암호문은 형식, 키 ID, 조직, 상위 항목, 행, 필드에 묶인다. 다른 자리로 옮기면 풀리지 않는다.</li>
 *   <li>같은 값도 암호화할 때마다 결과가 다르다. 변경 여부는 평문끼리 비교해야 한다.</li>
 *   <li>{@code null}은 {@code null}로 두고 빈 문자열은 암호화한다.</li>
 *   <li>암호문이 아닌 값은 거부한다. 원문으로 여기고 돌려주지 않는다.</li>
 * </ul>
 */
public final class FieldCipher {

    private static final String FORMAT = "ce1";
    private static final String PREFIX = FORMAT + ":";
    private static final int BODY_START = PREFIX.length() + KeyId.LENGTH + 1;
    private static final String CONTEXT = "carelog-field";

    private final SecureRandom random = new SecureRandom();

    public String encrypt(OrganizationKey key, FieldLocation location, String plaintext) {
        requireSameOrganization(key, location);
        if (plaintext == null) {
            return null;
        }
        byte[] sealed = AesGcm.seal(
                key.fieldEncryptionKey(), encodeUtf8(plaintext), aad(key.keyId(), location), random);
        return PREFIX + key.keyId().value() + ":" + Base64.getUrlEncoder().withoutPadding().encodeToString(sealed);
    }

    public String decrypt(OrganizationKey key, FieldLocation location, String ciphertext) {
        requireSameOrganization(key, location);
        if (ciphertext == null) {
            return null;
        }
        if (!keyIdOf(ciphertext).equals(key.keyId())) {
            throw new FieldEncryptionException(Reason.KEY_MISMATCH);
        }
        byte[] plaintext = AesGcm.open(key.fieldEncryptionKey(), decodeBody(ciphertext),
                aad(key.keyId(), location), Reason.AUTHENTICATION_FAILED);
        return new String(plaintext, StandardCharsets.UTF_8);
    }

    /** 어떤 키로 풀어야 하는지 알려 준다. 형식만 보며, 값이 진짜인지는 복호화해야 알 수 있다. */
    public static KeyId keyIdOf(String ciphertext) {
        if (ciphertext == null || !ciphertext.startsWith(PREFIX) || ciphertext.length() <= BODY_START
                || ciphertext.charAt(BODY_START - 1) != ':') {
            throw new FieldEncryptionException(Reason.MALFORMED_CIPHERTEXT);
        }
        try {
            return new KeyId(ciphertext.substring(PREFIX.length(), BODY_START - 1));
        } catch (IllegalArgumentException e) {
            throw new FieldEncryptionException(Reason.MALFORMED_CIPHERTEXT);
        }
    }

    /** 같은 바이트를 다르게 적은 값(패딩, 남는 비트)은 거부해 암호문의 표기를 하나로 유지한다. */
    private static byte[] decodeBody(String ciphertext) {
        String body = ciphertext.substring(BODY_START);
        byte[] sealed;
        try {
            sealed = Base64.getUrlDecoder().decode(body);
        } catch (IllegalArgumentException e) {
            throw new FieldEncryptionException(Reason.MALFORMED_CIPHERTEXT);
        }
        if (sealed.length < AesGcm.OVERHEAD_BYTES
                || !Base64.getUrlEncoder().withoutPadding().encodeToString(sealed).equals(body)) {
            throw new FieldEncryptionException(Reason.MALFORMED_CIPHERTEXT);
        }
        return sealed;
    }

    private static byte[] encodeUtf8(String plaintext) {
        try {
            ByteBuffer encoded = StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(plaintext));
            byte[] bytes = new byte[encoded.remaining()];
            encoded.get(bytes);
            return bytes;
        } catch (CharacterCodingException e) {
            throw new FieldEncryptionException(Reason.INVALID_TEXT);
        }
    }

    private static byte[] aad(KeyId keyId, FieldLocation location) {
        return LengthPrefixed.join(CONTEXT, FORMAT, keyId.value(), location.organizationId().toString(),
                location.owner(), location.kind().entity(), location.rowPublicId().toString(), location.kind().field());
    }

    /** 다른 조직의 키로 암호화하면 그 값은 다시 읽을 수 없다. 저장하기 전에 막는다. */
    private static void requireSameOrganization(OrganizationKey key, FieldLocation location) {
        if (!key.organizationId().equals(location.organizationId())) {
            throw new IllegalArgumentException("다른 조직의 키로는 처리할 수 없다");
        }
    }
}
