package carelog.carelog.customer.infra;

import carelog.carelog.common.crypto.FieldCipher;
import carelog.carelog.common.crypto.FieldKind;
import carelog.carelog.common.crypto.FieldLocation;
import carelog.carelog.common.crypto.OrganizationKey;
import carelog.carelog.common.crypto.OrganizationKeys;
import carelog.carelog.common.idempotency.IdempotencyScope;
import carelog.carelog.user.domain.User;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * 고객과 DynamoDB 아이템 사이의 변환. 이름과 메모는 암호문으로만 아이템에 들어간다.
 *
 * <pre>
 * 고객       pk = ORG#조직 ID                            sk = CUSTOMER#고객 ID
 * 멱등 기록  pk = ORG#조직 ID#IDEMPOTENCY#매니저 계정 ID  sk = 작업#키
 * </pre>
 *
 * <p>암호문은 조직, 고객, 필드에 묶인다. 그 조직과 고객은 아이템의 pk와 sk에서 가져온다.
 * 그래서 암호문이나 아이템이 다른 자리로 옮겨지면 읽기가 실패한다.
 */
final class CustomerDynamoMapper {

    static final String SK_PREFIX = "CUSTOMER#";
    static final String NAME = "name";
    static final String MEMO = "memo";
    static final String VERSION = "version";
    static final String REQUEST_FINGERPRINT = "requestFingerprint";
    static final String RESOURCE_PUBLIC_ID = "resourcePublicId";

    /** 숫자 속성 하나의 최대 크기. */
    private static final int MAX_NUMBER_BYTES = 21;

    private final OrganizationKeys keys;
    private final FieldCipher cipher = new FieldCipher();

    CustomerDynamoMapper(OrganizationKeys keys) {
        this.keys = keys;
    }

    static String partitionKey(UUID organizationId) {
        return "ORG#" + organizationId;
    }

    static Map<String, AttributeValue> customerKey(UUID organizationId, UUID publicId) {
        return Map.of("pk", s(partitionKey(organizationId)), "sk", s(SK_PREFIX + publicId));
    }

    static Map<String, AttributeValue> idempotencyKey(IdempotencyScope scope) {
        return Map.of(
                "pk", s(partitionKey(scope.organizationId()) + "#IDEMPOTENCY#" + scope.managerAccountId()),
                "sk", s(scope.operation() + "#" + scope.key()));
    }

    static Map<String, AttributeValue> idempotencyItem(
            IdempotencyScope scope, String keyedFingerprint, UUID resourcePublicId, OffsetDateTime createdAt) {
        Map<String, AttributeValue> item = new HashMap<>(idempotencyKey(scope));
        item.put(REQUEST_FINGERPRINT, s(keyedFingerprint));
        item.put(RESOURCE_PUBLIC_ID, s(resourcePublicId.toString()));
        putText(item, "createdAt", utcMicros(createdAt));
        return item;
    }

    Map<String, AttributeValue> newItem(User customer) {
        OrganizationKey key = keys.active(customer.getOrganizationId());
        Map<String, AttributeValue> item = plainAttributes(customer, 1);
        putText(item, NAME, encrypt(key, customer, FieldKind.CUSTOMER_NAME, customer.getName()));
        putText(item, MEMO, encrypt(key, customer, FieldKind.CUSTOMER_MEMO, customer.getCustomerMemo()));
        return item;
    }

    /** 바뀌지 않은 필드는 저장된 암호문을 그대로 쓴다. */
    Map<String, AttributeValue> changedItem(User before, User after, Map<String, AttributeValue> current) {
        OrganizationKey key = keys.active(after.getOrganizationId());
        Map<String, AttributeValue> item = plainAttributes(after, version(current) + 1);
        putText(item, NAME, Objects.equals(before.getName(), after.getName()) ? text(current, NAME)
                : encrypt(key, after, FieldKind.CUSTOMER_NAME, after.getName()));
        putText(item, MEMO, Objects.equals(before.getCustomerMemo(), after.getCustomerMemo()) ? text(current, MEMO)
                : encrypt(key, after, FieldKind.CUSTOMER_MEMO, after.getCustomerMemo()));
        return item;
    }

    private static Map<String, AttributeValue> plainAttributes(User customer, long version) {
        if (customer.getPhoneEncrypted() != null || customer.getAddressEncrypted() != null) {
            // 이 저장소는 두 값을 다루지 않는다. 조용히 잃지 않도록 거부한다.
            throw new IllegalArgumentException("이 저장소가 다루지 않는 고객 값이 있어 저장을 거부했다");
        }
        Map<String, AttributeValue> item =
                new HashMap<>(customerKey(customer.getOrganizationId(), customer.getPublicId()));
        putText(item, "createdAt", utcMicros(customer.getCreatedAt()));
        putText(item, "updatedAt", utcMicros(customer.getUpdatedAt()));
        putText(item, "createdBy", customer.getCreatedBy());
        putText(item, "updatedBy", customer.getUpdatedBy());
        item.put(VERSION, AttributeValue.builder().n(Long.toString(version)).build());
        return item;
    }

    /** 하나라도 풀리지 않으면 실패한다. 빈 값이나 일부만 채운 고객을 돌려주지 않는다. */
    User fromItem(UUID organizationId, Map<String, AttributeValue> item) {
        String sortKey = required(item, "sk");
        if (!required(item, "pk").equals(partitionKey(organizationId)) || !sortKey.startsWith(SK_PREFIX)) {
            throw new IllegalStateException("조회 결과가 요청한 조직의 고객이 아니다");
        }
        UUID publicId = UUID.fromString(sortKey.substring(SK_PREFIX.length()));
        return User.restoreCustomer(
                publicId,
                organizationId,
                decrypt(organizationId, publicId, FieldKind.CUSTOMER_NAME, required(item, NAME)),
                decrypt(organizationId, publicId, FieldKind.CUSTOMER_MEMO, text(item, MEMO)),
                OffsetDateTime.parse(required(item, "createdAt")),
                OffsetDateTime.parse(required(item, "updatedAt")),
                text(item, "createdBy"),
                text(item, "updatedBy"));
    }

    private String encrypt(OrganizationKey key, User customer, FieldKind kind, String plaintext) {
        return cipher.encrypt(key,
                FieldLocation.topLevel(customer.getOrganizationId(), customer.getPublicId(), kind), plaintext);
    }

    private String decrypt(UUID organizationId, UUID publicId, FieldKind kind, String ciphertext) {
        if (ciphertext == null) {
            return null;
        }
        OrganizationKey key = keys.byId(organizationId, FieldCipher.keyIdOf(ciphertext));
        return cipher.decrypt(key, FieldLocation.topLevel(organizationId, publicId, kind), ciphertext);
    }

    /** DynamoDB가 세는 방식의 아이템 크기(속성 이름 + 값). 숫자는 가장 클 때로 센다. */
    static int sizeOf(Map<String, AttributeValue> item) {
        return item.entrySet().stream()
                .mapToInt(entry -> utf8Length(entry.getKey())
                        + (entry.getValue().s() == null ? MAX_NUMBER_BYTES : utf8Length(entry.getValue().s())))
                .sum();
    }

    private static int utf8Length(String value) {
        return value.getBytes(StandardCharsets.UTF_8).length;
    }

    static long version(Map<String, AttributeValue> item) {
        return Long.parseLong(item.get(VERSION).n());
    }

    static String required(Map<String, AttributeValue> item, String name) {
        String value = text(item, name);
        if (value == null) {
            throw new IllegalStateException("저장된 고객 아이템에 필수 속성이 없다: " + name);
        }
        return value;
    }

    private static String text(Map<String, AttributeValue> item, String name) {
        AttributeValue value = item.get(name);
        return value == null ? null : value.s();
    }

    private static void putText(Map<String, AttributeValue> item, String name, String value) {
        if (value != null) {
            item.put(name, s(value));
        }
    }

    /** PostgreSQL 드라이버처럼 마이크로초로 반올림한다. */
    private static String utcMicros(OffsetDateTime time) {
        return time.withOffsetSameInstant(ZoneOffset.UTC).plusNanos(500).truncatedTo(ChronoUnit.MICROS).toString();
    }

    static AttributeValue s(String value) {
        return AttributeValue.builder().s(value).build();
    }
}
