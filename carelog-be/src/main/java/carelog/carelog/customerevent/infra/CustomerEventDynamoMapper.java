package carelog.carelog.customerevent.infra;

import carelog.carelog.common.idempotency.IdempotencyScope;
import carelog.carelog.customerevent.domain.CustomerEvent;
import carelog.carelog.customerevent.domain.CustomerEventStatus;
import carelog.carelog.user.domain.User;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * CustomerEvent와 생성 멱등 기록 ↔ DynamoDB 아이템 변환기.
 *
 * <p>키 설계(모든 PK가 조직 ID로 시작한다)
 * <ul>
 *   <li>일정: PK {@code ORG#<조직>}, SK {@code CUSTOMER_EVENT#<publicId>}</li>
 *   <li>생성 멱등 기록: PK {@code ORG#<조직>#IDEMPOTENCY#<매니저 계정>}, SK {@code <operation>#<key>}. 만료를 두지 않는다.</li>
 *   <li>목록은 로컬 보조 인덱스(LSI) 3개로 읽는다. 지금 API는 저장 직후 목록에 보이므로 강한 일관성이 필요하다.
 *       인덱스 키는 일정 아이템의 속성이라 시각이 바뀌면 같은 쓰기에서 함께 갱신된다.
 *       키만 복제(KEYS_ONLY)해 메모가 인덱스에 다시 저장되지 않게 한다.</li>
 * </ul>
 * 키와 인덱스에는 식별자와 시각만 넣는다. 메모·제목·고객 이름은 넣지 않는다.
 *
 * <p>시각은 PostgreSQL {@code timestamptz(6)}과 같게 UTC·마이크로초로 맞춘다.
 */
final class CustomerEventDynamoMapper {

    static final String SCHEDULE_INDEX = "schedule-index";
    static final String SCHEDULE_KEY = "scheduleKey";
    static final String CUSTOMER_SCHEDULE_INDEX = "customer-schedule-index";
    static final String CUSTOMER_SCHEDULE_KEY = "customerScheduleKey";
    static final String CUSTOMER_HISTORY_INDEX = "customer-history-index";
    static final String CUSTOMER_HISTORY_KEY = "customerHistoryKey";
    static final String VERSION = "version";
    static final String REQUEST_FINGERPRINT = "requestFingerprint";
    static final String RESOURCE_PUBLIC_ID = "resourcePublicId";

    /** PostgreSQL {@code customer_events.descriptor varchar(200)}과 같은 한도(코드 포인트 수). */
    private static final int MAX_DESCRIPTOR_LENGTH = 200;

    /** OffsetDateTime이 표현하는 가장 이른 시각도 양수가 되게 더해 문자열 순서와 시간 순서를 맞춘다. */
    private static final long EPOCH_SECOND_OFFSET = 100_000_000_000_000_000L;

    private CustomerEventDynamoMapper() {
    }

    static String partitionKey(UUID organizationId) {
        return "ORG#" + organizationId;
    }

    static Map<String, AttributeValue> eventKey(UUID organizationId, UUID publicId) {
        return Map.of("pk", s(partitionKey(organizationId)), "sk", s("CUSTOMER_EVENT#" + publicId));
    }

    static Map<String, AttributeValue> idempotencyKey(IdempotencyScope scope) {
        return Map.of(
                "pk", s(partitionKey(scope.organizationId()) + "#IDEMPOTENCY#" + scope.managerAccountId()),
                "sk", s(scope.operation() + "#" + scope.key()));
    }

    /** 요청 본문은 넣지 않는다. PostgreSQL {@code idempotency_records}와 같은 값만 저장한다. */
    static Map<String, AttributeValue> idempotencyItem(
            IdempotencyScope scope, String requestFingerprint, UUID resourcePublicId, OffsetDateTime createdAt) {
        Map<String, AttributeValue> item = new HashMap<>(idempotencyKey(scope));
        item.put(REQUEST_FINGERPRINT, s(requestFingerprint));
        item.put(RESOURCE_PUBLIC_ID, s(resourcePublicId.toString()));
        putTime(item, "createdAt", createdAt);
        return item;
    }

    static Map<String, AttributeValue> toItem(CustomerEvent event, long version) {
        String descriptor = event.getDescriptor();
        if (descriptor != null && descriptor.codePointCount(0, descriptor.length()) > MAX_DESCRIPTOR_LENGTH) {
            throw new IllegalArgumentException("일정 제목이 저장 한도를 넘어 저장을 거부했다");
        }

        UUID customerId = event.getCustomer().getPublicId();
        String eventId = event.getPublicId().toString();
        OffsetDateTime baseTime = event.getOccurredAt() != null ? event.getOccurredAt() : event.getScheduledAt();

        Map<String, AttributeValue> item = new HashMap<>(eventKey(event.getOrganizationId(), event.getPublicId()));
        item.put("organizationId", s(event.getOrganizationId().toString()));
        item.put("publicId", s(eventId));
        item.put("customerId", s(customerId.toString()));
        item.put("status", s(event.getStatus().name()));
        putTime(item, "scheduledAt", event.getScheduledAt());
        putTime(item, "occurredAt", event.getOccurredAt());
        putText(item, "descriptor", descriptor);
        putText(item, "note", event.getNote());
        putTime(item, "createdAt", event.getCreatedAt());
        putTime(item, "updatedAt", event.getUpdatedAt());
        putText(item, "createdBy", event.getCreatedBy());
        putText(item, "updatedBy", event.getUpdatedBy());
        item.put(VERSION, AttributeValue.builder().n(Long.toString(version)).build());
        item.put(SCHEDULE_KEY, s(sortableTime(baseTime) + "#" + eventId));
        item.put(CUSTOMER_SCHEDULE_KEY, s(customerPrefix(customerId) + sortableTime(baseTime) + "#" + eventId));
        item.put(CUSTOMER_HISTORY_KEY,
                s(customerPrefix(customerId) + sortableTime(event.getCreatedAt()) + "#" + eventId));
        return item;
    }

    /** 고객은 아직 PostgreSQL에 있으므로 공개 ID만 가진 참조로 복원한다. */
    static CustomerEvent fromItem(Map<String, AttributeValue> item) {
        UUID organizationId = UUID.fromString(required(item, "organizationId"));
        return CustomerEvent.restore(
                UUID.fromString(required(item, "publicId")),
                organizationId,
                User.customerReference(UUID.fromString(required(item, "customerId")), organizationId),
                CustomerEventStatus.valueOf(required(item, "status")),
                time(item, "scheduledAt"),
                time(item, "occurredAt"),
                text(item, "descriptor"),
                text(item, "note"),
                time(item, "createdAt"),
                time(item, "updatedAt"),
                text(item, "createdBy"),
                text(item, "updatedBy"));
    }

    static long version(Map<String, AttributeValue> item) {
        return Long.parseLong(item.get(VERSION).n());
    }

    static String customerPrefix(UUID customerId) {
        return customerId + "#";
    }

    /** 자릿수가 고정된 시각 문자열. 문자열 비교가 시간 순서와 같다. */
    static String sortableTime(OffsetDateTime time) {
        Instant instant = utcMicros(time).toInstant();
        return String.format("%018d%06d", instant.getEpochSecond() + EPOCH_SECOND_OFFSET, instant.getNano() / 1_000);
    }

    /** PostgreSQL 드라이버처럼 마이크로초로 반올림한다. */
    private static OffsetDateTime utcMicros(OffsetDateTime time) {
        return time.withOffsetSameInstant(ZoneOffset.UTC).plusNanos(500).truncatedTo(ChronoUnit.MICROS);
    }

    static String required(Map<String, AttributeValue> item, String name) {
        String value = text(item, name);
        if (value == null) {
            throw new IllegalStateException("저장된 일정 아이템에 필수 속성이 없다: " + name);
        }
        return value;
    }

    private static String text(Map<String, AttributeValue> item, String name) {
        AttributeValue value = item.get(name);
        return value == null ? null : value.s();
    }

    private static OffsetDateTime time(Map<String, AttributeValue> item, String name) {
        String value = text(item, name);
        return value == null ? null : OffsetDateTime.parse(value);
    }

    private static void putText(Map<String, AttributeValue> item, String name, String value) {
        if (value != null) {
            item.put(name, s(value));
        }
    }

    private static void putTime(Map<String, AttributeValue> item, String name, OffsetDateTime value) {
        if (value != null) {
            item.put(name, s(utcMicros(value).toString()));
        }
    }

    static AttributeValue s(String value) {
        return AttributeValue.builder().s(value).build();
    }
}
