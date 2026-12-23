package carelog.carelog.journal.infra;

import carelog.carelog.common.crypto.FieldCipher;
import carelog.carelog.common.crypto.FieldKind;
import carelog.carelog.common.crypto.FieldLocation;
import carelog.carelog.common.crypto.OrganizationKey;
import carelog.carelog.common.crypto.OrganizationKeys;
import lombok.RequiredArgsConstructor;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 일지 항목의 제목, 업무 데이터, 개인정보를 저장 직전에 암호화하고 읽은 직후에 푼다.
 *
 * <ul>
 *   <li>세 필드는 따로 암호화한다. 암호문은 조직, 관계, 일지, 필드에 묶인다.</li>
 *   <li>조직 키가 없으면 저장하지 않는다.</li>
 *   <li>풀 수 없는 값은 빈 값이나 원문으로 대신하지 않고 요청을 실패시킨다.</li>
 * </ul>
 */
@RequiredArgsConstructor
final class JournalItemCipher {

    private static final Map<String, FieldKind> FIELDS = Map.of(
            JournalDynamoMapper.TITLE, FieldKind.JOURNAL_TITLE,
            JournalDynamoMapper.CASE_DATA, FieldKind.JOURNAL_CASE_DATA,
            JournalDynamoMapper.PRIVATE_DATA, FieldKind.JOURNAL_PRIVATE_DATA);

    private final OrganizationKeys keys;
    private final FieldCipher cipher = new FieldCipher();

    Map<String, AttributeValue> seal(Map<String, AttributeValue> plain) {
        OrganizationKey key = keys.active(JournalDynamoMapper.uuid(plain, "organizationId"));
        Map<String, AttributeValue> sealed = new HashMap<>(plain);
        FIELDS.forEach((name, kind) -> sealed.computeIfPresent(name, (ignored, value) ->
                JournalDynamoMapper.s(cipher.encrypt(key, location(plain, kind), value.s()))));
        return sealed;
    }

    Map<String, AttributeValue> open(Map<String, AttributeValue> sealed) {
        UUID organizationId = JournalDynamoMapper.uuid(sealed, "organizationId");
        Map<String, AttributeValue> key = JournalDynamoMapper.key(organizationId,
                JournalDynamoMapper.uuid(sealed, "relationId"), JournalDynamoMapper.uuid(sealed, "publicId"));
        if (!key.get("pk").equals(sealed.get("pk")) || !key.get("sk").equals(sealed.get("sk"))) {
            throw new IllegalStateException("일지 항목의 내용이 키와 다르다");
        }
        Map<String, AttributeValue> plain = new HashMap<>(sealed);
        FIELDS.forEach((name, kind) -> plain.computeIfPresent(name, (ignored, value) -> {
            OrganizationKey organizationKey = keys.byId(organizationId, FieldCipher.keyIdOf(value.s()));
            return JournalDynamoMapper.s(cipher.decrypt(organizationKey, location(sealed, kind), value.s()));
        }));
        return plain;
    }

    private static FieldLocation location(Map<String, AttributeValue> item, FieldKind kind) {
        return FieldLocation.ownedBy(JournalDynamoMapper.uuid(item, "organizationId"),
                JournalDynamoMapper.uuid(item, "relationId"), JournalDynamoMapper.uuid(item, "publicId"), kind);
    }
}
