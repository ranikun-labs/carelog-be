package carelog.carelog.common.crypto;

import carelog.carelog.common.crypto.OrganizationKeyException.Reason;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(OutputCaptureExtension.class)
class OrganizationKeysTest {

    private static final UUID ORGANIZATION = UUID.randomUUID();
    private static final Duration TTL = Duration.ofMinutes(5);

    private final OrganizationKeyStore store = mock(OrganizationKeyStore.class);
    private final LocalDataKeyWrapper wrapper = new LocalDataKeyWrapper(new String[]{"test"}, randomKey());
    private final AtomicLong now = new AtomicLong(Long.MAX_VALUE - 1000);
    private final OrganizationKeys keys = new OrganizationKeys(store, wrapper, TTL, 2, now::get);
    private final WrappedDataKey first = wrapper.create(ORGANIZATION);
    private final WrappedDataKey second = wrapper.create(ORGANIZATION);

    @Test
    void 수명_안에는_저장소를_다시_읽지_않는다() {
        when(store.getActive(ORGANIZATION)).thenReturn(first);

        OrganizationKey loaded = keys.active(ORGANIZATION);
        now.addAndGet(TTL.toNanos() - 1);

        assertThat(keys.active(ORGANIZATION)).isSameAs(loaded);
        verify(store, times(1)).getActive(ORGANIZATION);
    }

    @Test
    void 자주_읽어도_수명은_늘지_않고_지나면_교체된_키를_쓴다() {
        when(store.getActive(ORGANIZATION)).thenReturn(first, second);

        keys.active(ORGANIZATION);
        now.addAndGet(TTL.toNanos() / 2);
        assertThat(keys.active(ORGANIZATION).keyId()).isEqualTo(first.keyId());
        now.addAndGet(TTL.toNanos() / 2);

        assertThat(keys.active(ORGANIZATION).keyId()).isEqualTo(second.keyId());
    }

    @Test
    void 개수를_넘으면_가장_오래_쓰지_않은_키부터_뺀다() {
        WrappedDataKey third = wrapper.create(ORGANIZATION);
        for (WrappedDataKey key : new WrappedDataKey[]{first, second, third}) {
            when(store.get(ORGANIZATION, key.keyId())).thenReturn(key);
        }

        keys.byId(ORGANIZATION, first.keyId());
        keys.byId(ORGANIZATION, second.keyId());
        keys.byId(ORGANIZATION, first.keyId());
        keys.byId(ORGANIZATION, third.keyId());
        keys.byId(ORGANIZATION, first.keyId());
        keys.byId(ORGANIZATION, second.keyId());

        verify(store, times(1)).get(ORGANIZATION, first.keyId());
        verify(store, times(2)).get(ORGANIZATION, second.keyId());
    }

    @Test
    void 모르는_키_ID는_저장소를_한_번_읽고_실패하며_실패는_남기지_않는다() {
        when(store.get(ORGANIZATION, first.keyId()))
                .thenThrow(new OrganizationKeyException(Reason.KEY_NOT_FOUND))
                .thenReturn(first);

        assertThatThrownBy(() -> keys.byId(ORGANIZATION, first.keyId())).isInstanceOf(OrganizationKeyException.class);
        verify(store, times(1)).get(ORGANIZATION, first.keyId());
        assertThat(keys.byId(ORGANIZATION, first.keyId()).keyId()).isEqualTo(first.keyId());
    }

    @Test
    void 읽기는_키를_만들지_않고_이유와_조직만_기록한다(CapturedOutput output) {
        when(store.getActive(ORGANIZATION)).thenThrow(new OrganizationKeyException(Reason.ACTIVE_MISSING));

        assertThatThrownBy(() -> keys.active(ORGANIZATION))
                .isInstanceOf(OrganizationKeyException.class).hasMessage("조직 키를 쓸 수 없다: ACTIVE_MISSING");

        verify(store, never()).getOrCreateFirst(any(), any());
        assertThat(output).contains("reason=ACTIVE_MISSING", ORGANIZATION.toString());
    }

    @Test
    void 저장된_키가_풀리지_않으면_만들기도_성공으로_답하지_않는다(CapturedOutput output) {
        WrappedDataKey broken = new WrappedDataKey(ORGANIZATION, first.keyId(), second.wrapped());
        when(store.getOrCreateFirst(eq(ORGANIZATION), any())).thenReturn(broken);

        assertThatThrownBy(() -> keys.createFirst(ORGANIZATION)).isInstanceOf(FieldEncryptionException.class);
        assertThat(output).contains("reason=UNWRAP_FAILED").doesNotContain(second.wrapped());
    }

    @Test
    void 두_조직의_활성_키가_섞이지_않는다() {
        UUID other = UUID.randomUUID();
        WrappedDataKey otherKey = wrapper.create(other);
        when(store.getActive(ORGANIZATION)).thenReturn(first);
        when(store.getActive(other)).thenReturn(otherKey);

        for (int i = 0; i < 2; i++) {
            assertThat(keys.active(ORGANIZATION).keyId()).isEqualTo(first.keyId());
            assertThat(keys.active(ORGANIZATION).organizationId()).isEqualTo(ORGANIZATION);
            assertThat(keys.active(other).keyId()).isEqualTo(otherKey.keyId());
            assertThat(keys.active(other).organizationId()).isEqualTo(other);
        }
        verify(store, times(1)).getActive(ORGANIZATION);
        verify(store, times(1)).getActive(other);
    }

    @Test
    void 수명이_지난_키는_다른_키를_찾을_때_함께_지워진다() {
        when(store.getActive(ORGANIZATION)).thenReturn(first);
        when(store.get(ORGANIZATION, second.keyId())).thenReturn(second);
        keys.active(ORGANIZATION);
        assertThat(keys.cachedCount()).isEqualTo(1);

        now.addAndGet(TTL.toNanos());
        keys.byId(ORGANIZATION, second.keyId());

        assertThat(keys.cachedCount()).isEqualTo(1);
    }

    @Test
    void 캐시_수명은_상한을_넘을_수_없다() {
        assertThatCode(() -> new OrganizationKeys(store, wrapper, OrganizationKeys.MAX_TTL, 1))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> new OrganizationKeys(store, wrapper, OrganizationKeys.MAX_TTL.plusNanos(1), 1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void 캐시_수명과_개수는_0보다_커야_한다() {
        assertThatThrownBy(() -> new OrganizationKeys(store, wrapper, Duration.ZERO, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OrganizationKeys(store, wrapper, TTL, 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static String randomKey() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return Base64.getEncoder().encodeToString(key);
    }
}
