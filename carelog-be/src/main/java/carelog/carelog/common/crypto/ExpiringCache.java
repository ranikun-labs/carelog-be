package carelog.carelog.common.crypto;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * 수명과 개수에 상한이 있는 작은 캐시. 수명은 넣은 때부터 세며, 읽어도 늘어나지 않는다.
 * 개수를 넘으면 가장 오래 쓰지 않은 값을 뺀다.
 *
 * <p>값을 불러오는 동안 잠그지 않으므로 같은 값을 동시에 두 번 불러올 수 있다. 불러오기가 실패하면 아무것도 남기지 않는다.
 *
 * <p>수명이 지난 값은 돌려주지 않는다. 메모리에서는 다음에 값을 찾거나 넣을 때 함께 지운다. 주기 작업이 없으므로
 * 요청이 끊기면 수명이 지난 값도 다음 요청까지 남는다. 지운 값도 GC가 치울 때까지 메모리에 남을 수 있다.
 */
final class ExpiringCache<K, V> {

    private record Entry<V>(V value, long storedAt) {
    }

    private final long ttlNanos;
    private final LongSupplier nanoTime;
    private final Map<K, Entry<V>> entries;

    ExpiringCache(Duration ttl, int maxEntries, LongSupplier nanoTime) {
        if (ttl.isNegative() || ttl.isZero() || maxEntries < 1) {
            throw new IllegalArgumentException("캐시 수명과 개수는 0보다 커야 한다");
        }
        this.ttlNanos = ttl.toNanos();
        this.nanoTime = nanoTime;
        this.entries = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<K, Entry<V>> eldest) {
                return size() > maxEntries;
            }
        };
    }

    V get(K key, Supplier<V> loader) {
        synchronized (entries) {
            removeExpired();
            Entry<V> entry = entries.get(key);
            if (entry != null) {
                return entry.value();
            }
        }
        // 불러오기가 오래 걸려도 수명이 늘지 않도록 시작한 때를 기준으로 센다
        long startedAt = nanoTime.getAsLong();
        V loaded = loader.get();
        synchronized (entries) {
            entries.put(key, new Entry<>(loaded, startedAt));
            removeExpired();
        }
        return loaded;
    }

    private void removeExpired() {
        long now = nanoTime.getAsLong();
        entries.values().removeIf(entry -> now - entry.storedAt() >= ttlNanos);
    }

    int size() {
        synchronized (entries) {
            return entries.size();
        }
    }
}
