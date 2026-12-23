package carelog.carelog.common.crypto;

import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * 조직 키를 꺼내 쓰는 입구. 푼 키를 정해진 시간과 개수만큼만 메모리에 둔다.
 *
 * <p>{@link #active}와 {@link #byId}는 키를 만들지 않는다. 키를 만드는 것은 {@link #createFirst}뿐이며,
 * 키를 만든 적이 없다고 확인한 조직에만 부른다.
 * 실패는 캐시에 남기지 않으므로 다음 요청이 저장소를 다시 본다.
 */
@Slf4j
public final class OrganizationKeys {

    /** 수명이 길면 교체 뒤에도 이전 키를 오래 쓰고, 푼 키가 메모리에 오래 남는다. */
    static final Duration MAX_TTL = Duration.ofMinutes(15);

    /** {@code keyId}가 null이면 "지금 쓰는 키"를 뜻한다. */
    private record CacheKey(UUID organizationId, KeyId keyId) {
    }

    private final OrganizationKeyStore store;
    private final DataKeyWrapper wrapper;
    private final ExpiringCache<CacheKey, OrganizationKey> cache;

    OrganizationKeys(OrganizationKeyStore store, DataKeyWrapper wrapper, Duration ttl, int maxEntries) {
        this(store, wrapper, ttl, maxEntries, System::nanoTime);
    }

    OrganizationKeys(OrganizationKeyStore store, DataKeyWrapper wrapper, Duration ttl, int maxEntries,
                     LongSupplier nanoTime) {
        if (ttl.compareTo(MAX_TTL) > 0) {
            throw new IllegalArgumentException("조직 키 캐시 수명은 15분을 넘을 수 없다");
        }
        this.store = store;
        this.wrapper = wrapper;
        this.cache = new ExpiringCache<>(ttl, maxEntries, nanoTime);
    }

    /** 새로 암호화할 때 쓰는 키. 키가 교체되면 캐시 수명 안에는 이전 키가 나올 수 있다. */
    public OrganizationKey active(UUID organizationId) {
        Objects.requireNonNull(organizationId, "organizationId");
        return load(organizationId, null, () -> wrapper.unwrap(store.getActive(organizationId)));
    }

    /** 암호문에 적힌 키 ID의 키. 캐시에 없으면 저장소를 한 번 읽는다. */
    public OrganizationKey byId(UUID organizationId, KeyId keyId) {
        Objects.requireNonNull(organizationId, "organizationId");
        Objects.requireNonNull(keyId, "keyId");
        return load(organizationId, keyId, () -> wrapper.unwrap(store.get(organizationId, keyId)));
    }

    /**
     * 조직의 첫 키를 만든다. 이미 있으면 그 키를 쓴다. 저장된 키가 실제로 풀리는 것까지 확인한 뒤에 돌아온다.
     */
    public OrganizationKey createFirst(UUID organizationId) {
        Objects.requireNonNull(organizationId, "organizationId");
        return logged(organizationId, null, () -> wrapper.unwrap(
                store.getOrCreateFirst(organizationId, () -> wrapper.create(organizationId))));
    }

    int cachedCount() {
        return cache.size();
    }

    private OrganizationKey load(UUID organizationId, KeyId keyId, Supplier<OrganizationKey> loader) {
        return cache.get(new CacheKey(organizationId, keyId), () -> logged(organizationId, keyId, loader));
    }

    /** 공통 예외 처리는 이유를 남기지 않으므로 여기서 조직 ID, 키 ID, 이유만 남긴다. */
    private static OrganizationKey logged(UUID organizationId, KeyId keyId, Supplier<OrganizationKey> action) {
        try {
            return action.get();
        } catch (OrganizationKeyException e) {
            log.error("조직 키 사용 실패: reason={}, organizationId={}, keyId={}",
                    e.reason(), organizationId, keyId == null ? "ACTIVE" : keyId.value());
            throw e;
        } catch (FieldEncryptionException e) {
            log.error("조직 키 풀기 실패: reason={}, organizationId={}, keyId={}",
                    e.reason(), organizationId, keyId == null ? "ACTIVE" : keyId.value());
            throw e;
        }
    }
}
