package carelog.carelog.common.crypto;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/** 다른 패키지의 저장소 시험이 쓰는 조직 키. 감싸기와 풀기는 실제 코드를 쓰고 보관만 메모리에 한다. */
public final class InMemoryOrganizationKeys {

    private final Map<UUID, WrappedDataKey> active = new ConcurrentHashMap<>();
    private final Map<KeyId, WrappedDataKey> all = new ConcurrentHashMap<>();
    private final DataKeyWrapper wrapper = new LocalDataKeyWrapper(
            new String[]{"test"}, Base64.getEncoder().encodeToString(randomBytes()));

    private final OrganizationKeyStore store = new OrganizationKeyStore() {
        @Override
        public WrappedDataKey getActive(UUID organizationId) {
            return found(active.get(organizationId), OrganizationKeyException.Reason.NO_KEY_ITEMS);
        }

        @Override
        public WrappedDataKey get(UUID organizationId, KeyId keyId) {
            WrappedDataKey key = all.get(keyId);
            return found(key != null && key.organizationId().equals(organizationId) ? key : null,
                    OrganizationKeyException.Reason.KEY_NOT_FOUND);
        }

        @Override
        public WrappedDataKey getOrCreateFirst(UUID organizationId, Supplier<WrappedDataKey> newKey) {
            throw new AssertionError("업무 저장소는 조직 키를 만들지 않는다");
        }
    };

    /** 조직의 활성 키를 새로 만든다. 이미 있으면 교체하며 이전 키도 남는다. */
    public KeyId rotate(UUID organizationId) {
        WrappedDataKey key = wrapper.create(organizationId);
        all.put(key.keyId(), key);
        active.put(organizationId, key);
        return key.keyId();
    }

    /** 캐시가 비어 있는 새 입구. */
    public OrganizationKeys open() {
        return new OrganizationKeys(store, wrapper, Duration.ofMinutes(1), 100);
    }

    private static WrappedDataKey found(WrappedDataKey key, OrganizationKeyException.Reason reason) {
        if (key == null) {
            throw new OrganizationKeyException(reason);
        }
        return key;
    }

    private static byte[] randomBytes() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return bytes;
    }
}
