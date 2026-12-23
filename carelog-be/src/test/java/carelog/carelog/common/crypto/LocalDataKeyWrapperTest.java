package carelog.carelog.common.crypto;

import carelog.carelog.common.crypto.FieldEncryptionException.Reason;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LocalDataKeyWrapperTest {

    private static final String[] TEST_PROFILE = {"test"};
    private static final UUID ORGANIZATION = UUID.randomUUID();

    private final LocalDataKeyWrapper wrapper = new LocalDataKeyWrapper(TEST_PROFILE, randomKey(32));

    @Test
    void 감싼_키를_풀면_같은_키가_나온다() {
        WrappedDataKey wrapped = wrapper.create(ORGANIZATION);

        OrganizationKey first = wrapper.unwrap(wrapped);
        OrganizationKey second = wrapper.unwrap(wrapped);

        assertThat(first.organizationId()).isEqualTo(ORGANIZATION);
        assertThat(first.keyId()).isEqualTo(wrapped.keyId());
        assertThat(first.fieldEncryptionKey().getEncoded()).isEqualTo(second.fieldEncryptionKey().getEncoded());
        assertThat(first.fingerprintKey().getEncoded()).isEqualTo(second.fingerprintKey().getEncoded());
    }

    @Test
    void 용도마다_다른_키를_쓴다() {
        OrganizationKey key = wrapper.unwrap(wrapper.create(ORGANIZATION));

        assertThat(key.fieldEncryptionKey().getEncoded()).hasSize(32)
                .isNotEqualTo(key.fingerprintKey().getEncoded());
    }

    @Test
    void 부를_때마다_새_키와_새_키_ID를_만든다() {
        WrappedDataKey first = wrapper.create(ORGANIZATION);
        WrappedDataKey second = wrapper.create(ORGANIZATION);

        assertThat(first.keyId()).isNotEqualTo(second.keyId());
        assertThat(wrapper.unwrap(first).fieldEncryptionKey().getEncoded())
                .isNotEqualTo(wrapper.unwrap(second).fieldEncryptionKey().getEncoded());
    }

    @Test
    void 다른_조직이나_다른_키_ID로는_풀리지_않는다() {
        WrappedDataKey wrapped = wrapper.create(ORGANIZATION);

        assertUnwrapFails(wrapper, new WrappedDataKey(UUID.randomUUID(), wrapped.keyId(), wrapped.wrapped()));
        assertUnwrapFails(wrapper,
                new WrappedDataKey(ORGANIZATION, KeyId.random(new SecureRandom()), wrapped.wrapped()));
    }

    @Test
    void 다른_감싸는_키나_망가진_값으로는_풀리지_않는다() {
        WrappedDataKey wrapped = wrapper.create(ORGANIZATION);

        assertUnwrapFails(new LocalDataKeyWrapper(TEST_PROFILE, randomKey(32)), wrapped);
        assertUnwrapFails(wrapper, new WrappedDataKey(ORGANIZATION, wrapped.keyId(), "AAAA"));
        assertUnwrapFails(wrapper, new WrappedDataKey(ORGANIZATION, wrapped.keyId(), "base64가 아님"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"local", "test", "local,test", "TEST"})
    void local과_test_프로필에서만_만들_수_있다(String profiles) {
        assertThatCode(() -> new LocalDataKeyWrapper(profiles.split(","), randomKey(32))).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"prod", "dev", "test,prod", "local,dev", "testing", ""})
    void 다른_프로필이_하나라도_있으면_거부한다(String profiles) {
        assertThatThrownBy(() -> new LocalDataKeyWrapper(profiles.split(","), randomKey(32)))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void 활성_프로필이_없으면_거부한다() {
        assertThatThrownBy(() -> new LocalDataKeyWrapper(new String[0], randomKey(32)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new LocalDataKeyWrapper(null, randomKey(32)))
                .isInstanceOf(IllegalStateException.class);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "c2hvcnQ=", "base64가 아닌 비밀값"})
    void 감싸는_키가_없거나_틀리면_시작하지_않고_값을_드러내지_않는다(String wrappingKey) {
        assertThatThrownBy(() -> new LocalDataKeyWrapper(TEST_PROFILE, wrappingKey))
                .isInstanceOf(IllegalStateException.class)
                .hasNoCause()
                .hasMessage("로컬 키 감싸기에는 base64로 적은 256비트 키가 필요하다");
    }

    @Test
    void 문자열로_바꿔도_키가_나오지_않는다() {
        WrappedDataKey wrapped = wrapper.create(ORGANIZATION);
        OrganizationKey key = wrapper.unwrap(wrapped);

        assertThat(wrapped.toString()).doesNotContain(wrapped.wrapped());
        assertThat(key.toString()).isEqualTo(
                "OrganizationKey[organizationId=" + ORGANIZATION + ", keyId=" + wrapped.keyId().value() + "]");
    }

    private static void assertUnwrapFails(LocalDataKeyWrapper wrapper, WrappedDataKey wrapped) {
        assertThatThrownBy(() -> wrapper.unwrap(wrapped))
                .isInstanceOfSatisfying(FieldEncryptionException.class, e -> {
                    assertThat(e.reason()).isEqualTo(Reason.UNWRAP_FAILED);
                    assertThat(e).hasNoCause().hasMessage("필드 암호화 처리 실패: UNWRAP_FAILED");
                });
    }

    private static String randomKey(int bytes) {
        byte[] key = new byte[bytes];
        new SecureRandom().nextBytes(key);
        return Base64.getEncoder().encodeToString(key);
    }
}
