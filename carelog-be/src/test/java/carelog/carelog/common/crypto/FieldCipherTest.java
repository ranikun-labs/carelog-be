package carelog.carelog.common.crypto;

import carelog.carelog.common.crypto.FieldEncryptionException.Reason;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FieldCipherTest {

    private static final UUID ORGANIZATION = UUID.randomUUID();
    private static final UUID OWNER = UUID.randomUUID();
    private static final UUID ROW = UUID.randomUUID();
    private static final FieldLocation NAME = FieldLocation.topLevel(ORGANIZATION, ROW, FieldKind.CUSTOMER_NAME);
    private static final String PLAINTEXT = "가나다 시험값";

    private final FieldCipher cipher = new FieldCipher();
    private final byte[] dataKey = randomBytes(32);
    private final KeyId keyId = KeyId.random(new SecureRandom());
    private final OrganizationKey key = OrganizationKey.derive(ORGANIZATION, keyId, dataKey);

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "가나다", "이모지 \uD83D\uDE00", "줄\n바꿈\u0000", "ce1:", "{\"a\":1.10,\"b\":[null]}"})
    void 암호화했다가_풀면_원래_값이_나온다(String plaintext) {
        String ciphertext = cipher.encrypt(key, NAME, plaintext);

        assertThat(ciphertext).startsWith("ce1:" + keyId.value() + ":");
        assertThat(cipher.decrypt(key, NAME, ciphertext)).isEqualTo(plaintext);
    }

    @ParameterizedTest
    @EnumSource(FieldKind.class)
    void 모든_필드_종류를_왕복한다(FieldKind kind) {
        FieldLocation location = at(kind);

        assertThat(cipher.decrypt(key, location, cipher.encrypt(key, location, PLAINTEXT))).isEqualTo(PLAINTEXT);
    }

    @Test
    void 긴_값의_암호문_길이는_정해진_식과_같다() {
        int plaintextBytes = 30_000;
        String ciphertext = cipher.encrypt(key, NAME, "가".repeat(10_000));

        assertThat(ciphertext).hasSize(27 + (int) Math.ceil(4 * (plaintextBytes + 28) / 3.0));
        assertThat(cipher.decrypt(key, NAME, ciphertext)).hasSize(10_000);
    }

    @Test
    void null은_null로_두고_빈_문자열은_암호화한다() {
        assertThat(cipher.encrypt(key, NAME, null)).isNull();
        assertThat(cipher.decrypt(key, NAME, null)).isNull();
        assertThat(cipher.encrypt(key, NAME, "")).isNotEmpty();
    }

    @Test
    void 같은_값도_매번_다른_암호문이_되고_평문이_보이지_않는다() {
        String first = cipher.encrypt(key, NAME, "plain-value");
        String second = cipher.encrypt(key, NAME, "plain-value");

        assertThat(first).isNotEqualTo(second);
        assertThat(new String(body(first), StandardCharsets.ISO_8859_1)).doesNotContain("plain-value");
    }

    /** 형식과 묶는 값을 이 시험이 따로 적어 고정한다. 구현이 바뀌어 저장된 값을 못 읽게 되면 여기서 실패한다. */
    @ParameterizedTest
    @CsvSource({"CUSTOMER_NAME, none, customer, name", "CUSTOMER_EVENT_NOTE, customer, customer-event, note",
            "JOURNAL_CASE_DATA, relation, journal, caseData"})
    void 약속한_형식으로_만든_암호문을_읽는다(FieldKind kind, String owner, String entity, String field)
            throws Exception {
        byte[] aad = LengthPrefixed.join("carelog-field", "ce1", keyId.value(),
                ORGANIZATION.toString(), owner.equals("none") ? owner : owner + ":" + OWNER,
                entity, ROW.toString(), field);
        byte[] fieldKey = derived("carelog/field-encryption/v1");
        byte[] nonce = randomBytes(12);
        Cipher gcm = Cipher.getInstance("AES/GCM/NoPadding");
        gcm.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(fieldKey, "AES"), new GCMParameterSpec(128, nonce));
        gcm.updateAAD(aad);
        byte[] sealed = gcm.doFinal(PLAINTEXT.getBytes(StandardCharsets.UTF_8));
        byte[] body = Arrays.copyOf(nonce, 12 + sealed.length);
        System.arraycopy(sealed, 0, body, 12, sealed.length);

        assertThat(cipher.decrypt(key, at(kind), compose(keyId, body))).isEqualTo(PLAINTEXT);
    }

    @Test
    void 필드_이름은_한_번_정하면_바뀌지_않는다() {
        assertThat(Arrays.stream(FieldKind.values()).map(kind -> kind.owner().label() + "/" + kind.entity() + "/" + kind.field()))
                .containsExactly("none/customer/name", "none/customer/memo",
                        "customer/customer-event/descriptor", "customer/customer-event/note",
                        "relation/journal/title", "relation/journal/caseData", "relation/journal/privateData",
                        "none/manager/name", "none/manager/email", "none/manager/enrollmentReceipt");
    }

    @Test
    void 값의_경계가_다르면_묶는_정보도_다르다() {
        assertThat(LengthPrefixed.join("ab", "c")).isNotEqualTo(LengthPrefixed.join("a", "bc"));
        assertThat(LengthPrefixed.join("가")).containsExactly(0, 0, 0, 3, 0xEA, 0xB0, 0x80);
    }

    @Test
    void 다른_행으로_옮기면_풀리지_않는다() {
        String ciphertext = cipher.encrypt(key, NAME, PLAINTEXT);

        assertFails(key, FieldLocation.topLevel(ORGANIZATION, UUID.randomUUID(), FieldKind.CUSTOMER_NAME),
                ciphertext, Reason.AUTHENTICATION_FAILED);
    }

    @ParameterizedTest
    @EnumSource(value = FieldKind.class, names = "CUSTOMER_NAME", mode = EnumSource.Mode.EXCLUDE)
    void 다른_필드나_다른_종류로_옮기면_풀리지_않는다(FieldKind other) {
        String ciphertext = cipher.encrypt(key, NAME, PLAINTEXT);

        assertFails(key, at(other), ciphertext, Reason.AUTHENTICATION_FAILED);
    }

    @ParameterizedTest
    @EnumSource(value = FieldKind.class, names = "CUSTOMER_NAME|CUSTOMER_MEMO|MANAGER_.*", mode = EnumSource.Mode.MATCH_NONE)
    void 상위_항목만_바뀌어도_풀리지_않는다(FieldKind kind) {
        String ciphertext = cipher.encrypt(key, at(kind), PLAINTEXT);
        FieldLocation otherOwner = FieldLocation.ownedBy(ORGANIZATION, UUID.randomUUID(), ROW, kind);

        assertFails(key, otherOwner, ciphertext, Reason.AUTHENTICATION_FAILED);
    }

    @Test
    void 상위_항목은_없음과_있음을_다르게_적는다() {
        assertThat(NAME.owner()).isEqualTo("none");
        assertThat(at(FieldKind.CUSTOMER_EVENT_NOTE).owner()).isEqualTo("customer:" + OWNER);
        assertThat(at(FieldKind.JOURNAL_TITLE).owner()).isEqualTo("relation:" + OWNER);
    }

    @Test
    void 상위_항목이_빠지거나_남으면_자리를_만들_수_없다() {
        assertThatThrownBy(() -> FieldLocation.topLevel(ORGANIZATION, ROW, FieldKind.JOURNAL_TITLE))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> FieldLocation.ownedBy(ORGANIZATION, OWNER, ROW, FieldKind.CUSTOMER_NAME))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> FieldLocation.ownedBy(ORGANIZATION, null, ROW, FieldKind.JOURNAL_TITLE))
                .isInstanceOf(NullPointerException.class).hasMessage("ownerPublicId");
    }

    /** 키 바이트와 키 ID까지 같게 만들어, 조직만 달라도 묶는 정보 때문에 실패하는지 본다. */
    @Test
    void 조직만_다르면_풀리지_않는다() {
        UUID otherOrganization = UUID.randomUUID();
        OrganizationKey sameBytes = OrganizationKey.derive(otherOrganization, keyId, dataKey);
        String ciphertext = cipher.encrypt(key, NAME, PLAINTEXT);

        assertFails(sameBytes, FieldLocation.topLevel(otherOrganization, ROW, FieldKind.CUSTOMER_NAME),
                ciphertext, Reason.AUTHENTICATION_FAILED);
    }

    @Test
    void 조직이_맞지_않는_키로는_암호화도_복호화도_하지_않는다() {
        FieldLocation otherOrganization = FieldLocation.topLevel(UUID.randomUUID(), ROW, FieldKind.CUSTOMER_NAME);

        assertThatThrownBy(() -> cipher.encrypt(key, otherOrganization, PLAINTEXT))
                .isInstanceOf(IllegalArgumentException.class).hasMessageNotContaining(PLAINTEXT);
        assertThatThrownBy(() -> cipher.decrypt(key, otherOrganization, cipher.encrypt(key, NAME, PLAINTEXT)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void 키_ID가_다르면_풀지_않는다() {
        OrganizationKey rotated = OrganizationKey.derive(ORGANIZATION, KeyId.random(new SecureRandom()), dataKey);

        assertFails(rotated, NAME, cipher.encrypt(key, NAME, PLAINTEXT), Reason.KEY_MISMATCH);
    }

    /** 키 바이트가 같아도 암호문에 적힌 키 ID를 바꿔치기하면 실패해야 한다. */
    @Test
    void 적힌_키_ID를_바꾸면_풀리지_않는다() {
        OrganizationKey rotated = OrganizationKey.derive(ORGANIZATION, KeyId.random(new SecureRandom()), dataKey);
        String relabeled = compose(rotated.keyId(), body(cipher.encrypt(key, NAME, PLAINTEXT)));

        assertFails(rotated, NAME, relabeled, Reason.AUTHENTICATION_FAILED);
    }

    @Test
    void 키_ID가_같아도_키가_다르면_풀리지_않는다() {
        OrganizationKey other = OrganizationKey.derive(ORGANIZATION, keyId, randomBytes(32));

        assertFails(other, NAME, cipher.encrypt(key, NAME, PLAINTEXT), Reason.AUTHENTICATION_FAILED);
    }

    @Test
    void 어느_바이트가_바뀌어도_풀리지_않는다() {
        byte[] body = body(cipher.encrypt(key, NAME, PLAINTEXT));

        for (int i = 0; i < body.length; i++) {
            byte[] tampered = body.clone();
            tampered[i] ^= 1;
            assertFails(key, NAME, compose(keyId, tampered), Reason.AUTHENTICATION_FAILED);
        }
    }

    @Test
    void 잘린_암호문은_풀리지_않는다() {
        byte[] body = body(cipher.encrypt(key, NAME, PLAINTEXT));

        assertFails(key, NAME, compose(keyId, Arrays.copyOf(body, body.length - 1)), Reason.AUTHENTICATION_FAILED);
        assertFails(key, NAME, compose(keyId, Arrays.copyOf(body, 27)), Reason.MALFORMED_CIPHERTEXT);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "", "평문 값", "ce1", "ce1:", "ce1:short:AAAA", "ce1:AAAAAAAAAAAAAAAAAAAAAA:", "ce1:AAAAAAAAAAAAAAAAAAAAAA",
            // 키 ID의 남는 비트가 0이 아닌 표기
            "ce1:AAAAAAAAAAAAAAAAAAAAAB:AAAA",
            "ce1:!!!!!!!!!!!!!!!!!!!!!!:AAAA", "ce1:AAAAAAAAAAAAAAAAAAAAAA-AAAA"
    })
    void 형식이_아닌_값은_원문으로_여기지_않고_거부한다(String value) {
        assertFails(key, NAME, value, Reason.MALFORMED_CIPHERTEXT);
    }

    @Test
    void 다른_버전이나_다른_표기의_암호문은_거부한다() {
        String ciphertext = cipher.encrypt(key, NAME, "ab");

        assertFails(key, NAME, ciphertext.replaceFirst("ce1:", "ce2:"), Reason.MALFORMED_CIPHERTEXT);
        assertFails(key, NAME, ciphertext.replaceFirst("ce1:", "CE1:"), Reason.MALFORMED_CIPHERTEXT);
        assertFails(key, NAME, ciphertext + "=", Reason.MALFORMED_CIPHERTEXT);
        assertFails(key, NAME, ciphertext + "\n", Reason.MALFORMED_CIPHERTEXT);
    }

    @Test
    void UTF_8로_바꿀_수_없는_글자는_바꿔_저장하지_않고_거부한다() {
        assertThatThrownBy(() -> cipher.encrypt(key, NAME, "깨진 글자 \uD83D"))
                .isInstanceOfSatisfying(FieldEncryptionException.class,
                        e -> assertThat(e.reason()).isEqualTo(Reason.INVALID_TEXT))
                .hasNoCause();
    }

    @Test
    void 키_ID를_물을_때_값이_없으면_형식_오류로_답한다() {
        assertThatThrownBy(() -> FieldCipher.keyIdOf(null))
                .isInstanceOfSatisfying(FieldEncryptionException.class,
                        e -> assertThat(e.reason()).isEqualTo(Reason.MALFORMED_CIPHERTEXT));
    }

    /** 용도 이름이 바뀌면 다른 키가 나와 저장된 값을 읽거나 비교할 수 없다. */
    @Test
    void 용도_이름은_한_번_정하면_바뀌지_않는다() {
        assertThat(key.fieldEncryptionKey().getEncoded()).isEqualTo(derived("carelog/field-encryption/v1"));
        assertThat(key.fingerprintKey().getEncoded()).isEqualTo(derived("carelog/idempotency/v2"));
    }

    @Test
    void 조직_키는_256비트만_받는다() {
        assertThatThrownBy(() -> OrganizationKey.derive(ORGANIZATION, keyId, new byte[16]))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /** 메시지를 정해진 문구와 통째로 비교하므로 평문·암호문·키가 섞이면 실패한다. */
    private void assertFails(OrganizationKey key, FieldLocation location, String ciphertext, Reason reason) {
        assertThatThrownBy(() -> cipher.decrypt(key, location, ciphertext))
                .isInstanceOfSatisfying(FieldEncryptionException.class,
                        e -> assertThat(e.reason()).isEqualTo(reason))
                .hasNoCause()
                .hasMessage("필드 암호화 처리 실패: " + reason);
    }

    private static FieldLocation at(FieldKind kind) {
        return kind.owner() == FieldKind.Owner.NONE
                ? FieldLocation.topLevel(ORGANIZATION, ROW, kind)
                : FieldLocation.ownedBy(ORGANIZATION, OWNER, ROW, kind);
    }

    private byte[] derived(String purpose) {
        return HkdfSha256.derive(dataKey, new byte[0], purpose.getBytes(StandardCharsets.UTF_8), 32);
    }

    private static byte[] body(String ciphertext) {
        return Base64.getUrlDecoder().decode(ciphertext.substring(27));
    }

    private static String compose(KeyId keyId, byte[] body) {
        return "ce1:" + keyId.value() + ":" + Base64.getUrlEncoder().withoutPadding().encodeToString(body);
    }

    private static byte[] randomBytes(int length) {
        byte[] bytes = new byte[length];
        new SecureRandom().nextBytes(bytes);
        return bytes;
    }
}
