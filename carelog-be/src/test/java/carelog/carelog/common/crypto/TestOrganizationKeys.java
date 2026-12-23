package carelog.carelog.common.crypto;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/** 다른 패키지의 시험이 쓰는 메모리 조직 키. 실제 감싸기와 캐시를 그대로 쓴다. */
public final class TestOrganizationKeys {

    private TestOrganizationKeys() {
    }

    /** 처음 쓰는 조직에도 키가 이미 있는 것처럼 동작한다. */
    public static OrganizationKeys forAnyOrganization() {
        return create(true);
    }

    /** 어떤 조직에도 키가 없다. */
    public static OrganizationKeys withoutKeys() {
        return create(false);
    }

    private static OrganizationKeys create(boolean provisioned) {
        byte[] wrappingKey = new byte[32];
        new SecureRandom().nextBytes(wrappingKey);
        DataKeyWrapper wrapper = new LocalDataKeyWrapper(
                new String[]{"test"}, Base64.getEncoder().encodeToString(wrappingKey));
        Map<UUID, WrappedDataKey> stored = new ConcurrentHashMap<>();
        OrganizationKeyStore store = new OrganizationKeyStore() {
            @Override
            public WrappedDataKey getActive(UUID organizationId) {
                if (!provisioned) {
                    throw new OrganizationKeyException(OrganizationKeyException.Reason.NO_KEY_ITEMS);
                }
                return stored.computeIfAbsent(organizationId, wrapper::create);
            }

            @Override
            public WrappedDataKey get(UUID organizationId, KeyId keyId) {
                WrappedDataKey key = stored.get(organizationId);
                if (key == null || !key.keyId().equals(keyId)) {
                    throw new OrganizationKeyException(OrganizationKeyException.Reason.KEY_NOT_FOUND);
                }
                return key;
            }

            @Override
            public WrappedDataKey getOrCreateFirst(UUID organizationId, Supplier<WrappedDataKey> newKey) {
                throw new AssertionError("일정 저장소는 키를 만들지 않는다");
            }
        };
        return new OrganizationKeys(store, wrapper, Duration.ofMinutes(5), 100);
    }
}
