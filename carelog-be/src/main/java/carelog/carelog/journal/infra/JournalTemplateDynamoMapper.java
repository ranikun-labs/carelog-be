package carelog.carelog.journal.infra;

import carelog.carelog.journal.domain.JournalTemplate;
import carelog.carelog.journal.domain.JournalTemplateStatus;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * JournalTemplate ↔ DynamoDB 아이템 변환기.
 *
 * <p>키 설계: PK = {@code ORG#<organizationId>}, SK = {@code JOURNAL_TEMPLATE#<publicId>}.
 * PK에 조직 ID를 넣어 한 조직의 아이템이 다른 조직과 같은 파티션에 섞이지 않게 한다.
 *
 * <p>{@code fields}는 자유 형식 JSON이라 DynamoDB 속성 타입(Map/List/N)으로 펼치지 않고 JSON 문자열 하나로 저장한다.
 * 숫자 타입 손실과 빈 Map·null 표현 차이를 피하려고 PostgreSQL JSONB 어댑터(Jackson)와 같은 규칙을 쓴다.
 * 한계: DynamoDB 아이템 한도(400KB)를 넘는 템플릿은 저장에 실패한다. 이 경우 조용히 자르지 않고 오류로 끝난다.
 */
final class JournalTemplateDynamoMapper {

    static final String ORGANIZATION_PREFIX = "ORG#";
    static final String TEMPLATE_PREFIX = "JOURNAL_TEMPLATE#";

    private static final TypeReference<List<Map<String, Object>>> FIELDS_TYPE = new TypeReference<>() {
    };

    private final ObjectMapper objectMapper;

    JournalTemplateDynamoMapper(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    static String partitionKey(UUID organizationId) {
        return ORGANIZATION_PREFIX + organizationId;
    }

    static String sortKey(UUID publicId) {
        return TEMPLATE_PREFIX + publicId;
    }

    Map<String, AttributeValue> toItem(JournalTemplate template) {
        Map<String, AttributeValue> item = new HashMap<>();
        item.put("pk", s(partitionKey(template.getOrganizationId())));
        item.put("sk", s(sortKey(template.getPublicId())));
        item.put("organizationId", s(template.getOrganizationId().toString()));
        item.put("publicId", s(template.getPublicId().toString()));
        item.put("name", s(template.getName()));
        item.put("status", s(template.getStatus().name()));
        item.put("fields", s(writeFields(template.getFields())));
        item.put("createdAt", nullableS(template.getCreatedAt() == null ? null : template.getCreatedAt().toString()));
        item.put("updatedAt", nullableS(template.getUpdatedAt() == null ? null : template.getUpdatedAt().toString()));
        item.put("createdBy", nullableS(template.getCreatedBy()));
        item.put("updatedBy", nullableS(template.getUpdatedBy()));
        return item;
    }

    JournalTemplate fromItem(Map<String, AttributeValue> item) {
        UUID organizationId = UUID.fromString(requiredString(item, "organizationId"));
        UUID publicId = UUID.fromString(requiredString(item, "publicId"));
        return JournalTemplate.restore(
                publicId,
                organizationId,
                requiredString(item, "name"),
                readFields(publicId, requiredString(item, "fields")),
                JournalTemplateStatus.valueOf(requiredString(item, "status")),
                parseTime(optionalString(item, "createdAt")),
                parseTime(optionalString(item, "updatedAt")),
                optionalString(item, "createdBy"),
                optionalString(item, "updatedBy")
        );
    }

    private String writeFields(List<Map<String, Object>> fields) {
        try {
            return objectMapper.writeValueAsString(fields);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("템플릿 fields를 JSON으로 직렬화할 수 없다", e);
        }
    }

    /** 손상 원인 예외는 체인에 붙이지 않는다(JSON 조각에 민감 값이 섞일 수 있다). publicId만 남긴다. */
    private List<Map<String, Object>> readFields(UUID publicId, String json) {
        try {
            return objectMapper.readValue(json, FIELDS_TYPE);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("저장된 템플릿 fields JSON이 손상되었다. publicId=" + publicId);
        }
    }

    private static OffsetDateTime parseTime(String value) {
        return value == null ? null : OffsetDateTime.parse(value);
    }

    private static String requiredString(Map<String, AttributeValue> item, String key) {
        String value = optionalString(item, key);
        if (value == null) {
            throw new IllegalStateException("저장된 템플릿 아이템에 필수 속성이 없다: " + key);
        }
        return value;
    }

    /** NUL(null) 속성과 속성 자체가 없는 경우를 모두 null로 본다. */
    private static String optionalString(Map<String, AttributeValue> item, String key) {
        AttributeValue value = item.get(key);
        return value == null ? null : value.s();
    }

    private static AttributeValue s(String value) {
        return AttributeValue.builder().s(value).build();
    }

    private static AttributeValue nullableS(String value) {
        return value == null ? AttributeValue.builder().nul(true).build() : s(value);
    }
}
