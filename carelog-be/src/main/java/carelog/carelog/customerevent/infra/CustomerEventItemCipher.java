package carelog.carelog.customerevent.infra;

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
 * 일정 아이템의 제목과 메모를 저장 직전에 암호화하고 읽은 직후에 푼다.
 *
 * <ul>
 *   <li>암호문은 조직, 고객, 일정, 필드에 묶인다. 조직과 일정 ID는 아이템의 키에서 얻고 속성과 다르면 실패한다.</li>
 *   <li>조직 키가 없으면 제목과 메모가 비어 있어도 저장하지 않는다.</li>
 *   <li>풀 수 없는 값은 빈 값이나 원문으로 대신하지 않고 요청을 실패시킨다.</li>
 * </ul>
 */
@RequiredArgsConstructor
final class CustomerEventItemCipher {

    private static final Map<String, FieldKind> FIELDS = Map.of(
            "descriptor", FieldKind.CUSTOMER_EVENT_DESCRIPTOR,
            "note", FieldKind.CUSTOMER_EVENT_NOTE);

    private final OrganizationKeys keys;
    private final FieldCipher cipher = new FieldCipher();

    Map<String, AttributeValue> seal(Map<String, AttributeValue> plain) {
        OrganizationKey key = keys.active(id(plain, "organizationId"));
        Map<String, AttributeValue> sealed = new HashMap<>(plain);
        FIELDS.forEach((name, kind) -> sealed.computeIfPresent(name, (ignored, value) ->
                CustomerEventDynamoMapper.s(cipher.encrypt(key, location(plain, kind), value.s()))));
        return sealed;
    }

    Map<String, AttributeValue> open(Map<String, AttributeValue> sealed) {
        UUID organizationId = id(sealed, "organizationId");
        Map<String, AttributeValue> key = CustomerEventDynamoMapper.eventKey(organizationId, id(sealed, "publicId"));
        if (!key.get("pk").equals(sealed.get("pk")) || !key.get("sk").equals(sealed.get("sk"))) {
            throw new IllegalStateException("일정 아이템의 내용이 키와 다르다");
        }
        Map<String, AttributeValue> plain = new HashMap<>(sealed);
        FIELDS.forEach((name, kind) -> plain.computeIfPresent(name, (ignored, value) -> {
            OrganizationKey organizationKey = keys.byId(organizationId, FieldCipher.keyIdOf(value.s()));
            return CustomerEventDynamoMapper.s(cipher.decrypt(organizationKey, location(sealed, kind), value.s()));
        }));
        return plain;
    }

    private static FieldLocation location(Map<String, AttributeValue> item, FieldKind kind) {
        return FieldLocation.ownedBy(
                id(item, "organizationId"), id(item, "customerId"), id(item, "publicId"), kind);
    }

    private static UUID id(Map<String, AttributeValue> item, String name) {
        return UUID.fromString(CustomerEventDynamoMapper.required(item, name));
    }
}
