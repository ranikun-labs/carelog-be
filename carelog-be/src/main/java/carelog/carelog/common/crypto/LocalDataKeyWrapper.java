package carelog.carelog.common.crypto;

import carelog.carelog.common.crypto.FieldEncryptionException.Reason;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * 로컬 개발과 시험용 구현. 감싸는 키를 밖에서 받아 메모리에서 처리한다.
 *
 * <p>활성 프로필이 1개 이상이고 모두 local 또는 test일 때만 만들 수 있다. 기본 키는 없다.
 * 오류 문구에는 프로필 값과 키를 넣지 않는다.
 */
public final class LocalDataKeyWrapper implements DataKeyWrapper {

    private static final Set<String> ALLOWED_PROFILES = Set.of("local", "test");
    private static final String CONTEXT = "carelog-local-data-key";

    private final SecretKey wrappingKey;
    private final SecureRandom random = new SecureRandom();

    /** @param wrappingKeyBase64 표준 base64로 적은 256비트 키 */
    public LocalDataKeyWrapper(String[] activeProfiles, String wrappingKeyBase64) {
        requireAllowedProfiles(activeProfiles);
        this.wrappingKey = parse(wrappingKeyBase64);
    }

    @Override
    public WrappedDataKey create(UUID organizationId) {
        KeyId keyId = KeyId.random(random);
        byte[] dataKey = new byte[AesGcm.KEY_BYTES];
        random.nextBytes(dataKey);
        try {
            byte[] sealed = AesGcm.seal(wrappingKey, dataKey, context(organizationId, keyId), random);
            return new WrappedDataKey(organizationId, keyId, Base64.getEncoder().encodeToString(sealed));
        } finally {
            Arrays.fill(dataKey, (byte) 0);
        }
    }

    @Override
    public OrganizationKey unwrap(WrappedDataKey wrappedKey) {
        byte[] sealed;
        try {
            sealed = Base64.getDecoder().decode(wrappedKey.wrapped());
        } catch (IllegalArgumentException e) {
            throw new FieldEncryptionException(Reason.UNWRAP_FAILED);
        }
        byte[] dataKey = AesGcm.open(wrappingKey, sealed,
                context(wrappedKey.organizationId(), wrappedKey.keyId()), Reason.UNWRAP_FAILED);
        try {
            if (dataKey.length != AesGcm.KEY_BYTES) {
                throw new FieldEncryptionException(Reason.UNWRAP_FAILED);
            }
            return OrganizationKey.derive(wrappedKey.organizationId(), wrappedKey.keyId(), dataKey);
        } finally {
            Arrays.fill(dataKey, (byte) 0);
        }
    }

    private static byte[] context(UUID organizationId, KeyId keyId) {
        return LengthPrefixed.join(CONTEXT, organizationId.toString(), keyId.value());
    }

    private static void requireAllowedProfiles(String[] activeProfiles) {
        boolean allAllowed = activeProfiles != null && activeProfiles.length > 0
                && Arrays.stream(activeProfiles)
                .allMatch(profile -> profile != null && ALLOWED_PROFILES.contains(profile.toLowerCase(Locale.ROOT)));
        if (!allAllowed) {
            throw new IllegalStateException("로컬 키 감싸기는 local 또는 test 프로필에서만 쓸 수 있다");
        }
    }

    private static SecretKey parse(String wrappingKeyBase64) {
        byte[] key = null;
        try {
            key = Base64.getDecoder().decode(wrappingKeyBase64 == null ? "" : wrappingKeyBase64);
        } catch (IllegalArgumentException e) {
            // 디코더 메시지에는 입력 글자가 들어갈 수 있어 원인으로 붙이지 않는다
        }
        if (key == null || key.length != AesGcm.KEY_BYTES) {
            throw new IllegalStateException("로컬 키 감싸기에는 base64로 적은 256비트 키가 필요하다");
        }
        try {
            return new SecretKeySpec(key, "AES");
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }
}
