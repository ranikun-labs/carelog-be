package carelog.carelog.journal.infra;

import carelog.carelog.journal.domain.JournalStatus;
import carelog.carelog.journal.domain.JournalTemplate;
import carelog.carelog.journal.domain.RelationJournal;
import carelog.carelog.relation.domain.Relation;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 일지 ↔ DynamoDB 항목 변환기. 여기서 만든 항목은 원문이므로 {@link JournalItemCipher}를 거쳐야 저장할 수 있다.
 *
 * <pre>
 * 일지  pk = ORG#조직#RELATION#관계  sk = JOURNAL#일지
 * 목록  {@value #LIST_INDEX}(로컬 보조 인덱스, KEYS_ONLY)  listKey = 상태#방문일#만든 시각#일지
 * </pre>
 *
 * <p>로컬 보조 인덱스는 표를 만들 때만 추가할 수 있다. 저장 직후 목록에 보여야 하므로 강한 일관성으로 읽는다.
 * 키와 인덱스에는 식별자, 상태, 날짜만 넣는다.
 *
 * <p>PostgreSQL 열이 막던 값(필수 값 없음, 255자를 넘는 제목, NUL 문자)은 여기서 같은 종류의 예외로 막는다.
 */
@RequiredArgsConstructor
final class JournalDynamoMapper {

    static final String LIST_INDEX = "journal-list-index";
    static final String LIST_KEY = "listKey";
    static final String TITLE = "title";
    static final String CASE_DATA = "caseData";
    static final String PRIVATE_DATA = "privateData";

    /** PostgreSQL {@code relation_journals.title varchar(255)}와 같은 한도(코드 포인트 수). */
    private static final int MAX_TITLE_LENGTH = 255;

    /** JSON 문자열 안의 NUL 이스케이프. 앞의 역슬래시가 짝수 개일 때만 NUL이다. */
    private static final Pattern JSON_NUL = Pattern.compile("(?<!\\\\)(?:\\\\\\\\)*\\\\u0000");

    /** 표현할 수 있는 가장 이른 날짜와 시각도 양수가 되게 더해 문자열 순서와 시간 순서를 맞춘다. */
    private static final long EPOCH_DAY_OFFSET = 1_000_000_000_000L;
    private static final long EPOCH_SECOND_OFFSET = 100_000_000_000_000_000L;

    /** 마이크로초까지 있는 시각과 계정 ID. 저장되는 값 가운데 가장 길다. */
    private static final String LONGEST_TIME = "2026-12-01T01:02:03.123456Z";
    private static final String LONGEST_AUDITOR = new UUID(0, 0).toString();

    private static final TypeReference<Map<String, Object>> JSON_OBJECT = new TypeReference<>() {
    };

    private final ObjectMapper objectMapper;

    static String partitionKey(UUID organizationId, UUID relationId) {
        return "ORG#" + organizationId + "#RELATION#" + relationId;
    }

    static Map<String, AttributeValue> key(UUID organizationId, UUID relationId, UUID publicId) {
        return Map.of("pk", s(partitionKey(organizationId, relationId)), "sk", s("JOURNAL#" + publicId));
    }

    Map<String, AttributeValue> toItem(RelationJournal journal) {
        UUID organizationId = journal.getOrganizationId();
        UUID relationId = journal.getRelation().getPublicId();
        Map<String, AttributeValue> item = new HashMap<>(key(organizationId, relationId, journal.getPublicId()));
        item.put("organizationId", s(organizationId.toString()));
        item.put("relationId", s(relationId.toString()));
        item.put("publicId", s(journal.getPublicId().toString()));
        if (journal.getTemplate() != null) {
            item.put("templateId", s(journal.getTemplate().getPublicId().toString()));
        }
        if (journal.getPreviousPublicId() != null) {
            item.put("previousPublicId", s(journal.getPreviousPublicId().toString()));
        }
        item.put("status", s(journal.getStatus().name()));
        item.put("visitDate", s(required(journal.getVisitDate(), "방문일").toString()));
        item.put(LIST_KEY, s(listKey(journal.getStatus(), journal)));
        item.put(TITLE, s(title(journal)));
        item.put(CASE_DATA, s(writeJson(required(journal.getCaseData(), "업무 데이터"))));
        if (journal.getPrivateData() != null) {
            item.put(PRIVATE_DATA, s(writeJson(journal.getPrivateData())));
        }
        item.put("createdAt", s(utcMicros(journal.getCreatedAt()).toString()));
        item.put("updatedAt", s(utcMicros(journal.getUpdatedAt()).toString()));
        item.put("createdBy", s(journal.getCreatedBy()));
        item.put("updatedBy", s(journal.getUpdatedBy()));
        return item;
    }

    /** @param relation 이 일지를 찾은 관계. 항목이 이 관계의 것인지는 부르는 쪽이 확인한다 */
    RelationJournal fromItem(Map<String, AttributeValue> item, Relation relation) {
        UUID organizationId = uuid(item, "organizationId");
        return RelationJournal.restore(
                uuid(item, "publicId"),
                organizationId,
                relation,
                item.containsKey("templateId")
                        ? JournalTemplate.reference(uuid(item, "templateId"), organizationId) : null,
                text(item, TITLE),
                LocalDate.parse(text(item, "visitDate")),
                readJson(item, CASE_DATA),
                item.containsKey(PRIVATE_DATA) ? readJson(item, PRIVATE_DATA) : null,
                JournalStatus.valueOf(text(item, "status")),
                item.containsKey("previousPublicId") ? uuid(item, "previousPublicId") : null,
                OffsetDateTime.parse(text(item, "createdAt")),
                OffsetDateTime.parse(text(item, "updatedAt")),
                text(item, "createdBy"),
                text(item, "updatedBy"));
    }

    /** 자릿수가 고정된 숫자라 문자열 순서가 방문일, 만든 시각 순서와 같다. */
    static String listKey(JournalStatus status, RelationJournal journal) {
        Instant created = utcMicros(journal.getCreatedAt()).toInstant();
        return String.format("%s#%013d#%018d%06d#%s", status, journal.getVisitDate().toEpochDay() + EPOCH_DAY_OFFSET,
                created.getEpochSecond() + EPOCH_SECOND_OFFSET, created.getNano() / 1_000, journal.getPublicId());
    }

    /**
     * DynamoDB가 항목 크기를 재는 방식(속성 이름과 값의 UTF-8 바이트). 모든 속성이 문자열이다.
     * 로컬 보조 인덱스에 복제되는 키도 항목 한도에 함께 들어간다.
     */
    static int sizeOf(Map<String, AttributeValue> item) {
        return item.keySet().stream().mapToInt(name -> attributeSize(item, name)).sum()
                + Stream.of("pk", "sk", LIST_KEY).mapToInt(name -> attributeSize(item, name)).sum();
    }

    /**
     * 이 일지가 대체됐을 때 가장 커질 수 있는 크기. 대체하면 상태와 목록 키가 길어지고 수정한 시각과 사람이 바뀐다.
     * 저장할 때 이 크기로 확인해야 저장된 일지를 언제나 수정할 수 있다.
     */
    static int largestSizeOf(Map<String, AttributeValue> item) {
        Map<String, AttributeValue> superseded = new HashMap<>(item);
        superseded.put("status", s(JournalStatus.SUPERSEDED.name()));
        superseded.put(LIST_KEY, s(text(item, LIST_KEY)
                .replaceFirst("^" + JournalStatus.ACTIVE, JournalStatus.SUPERSEDED.name())));
        superseded.put("updatedAt", s(LONGEST_TIME));
        if (text(item, "updatedBy").length() < LONGEST_AUDITOR.length()) {
            superseded.put("updatedBy", s(LONGEST_AUDITOR));
        }
        return Math.max(sizeOf(item), sizeOf(superseded));
    }

    private static int attributeSize(Map<String, AttributeValue> item, String name) {
        return utf8Length(name) + utf8Length(item.get(name).s());
    }

    private static int utf8Length(String value) {
        return value.getBytes(StandardCharsets.UTF_8).length;
    }

    /** PostgreSQL {@code timestamptz(6)}과 같게 UTC·마이크로초로 맞춘다. */
    static OffsetDateTime utcMicros(OffsetDateTime time) {
        return time.withOffsetSameInstant(ZoneOffset.UTC).plusNanos(500).truncatedTo(ChronoUnit.MICROS);
    }

    private static String title(RelationJournal journal) {
        String title = required(journal.getTitle(), "제목");
        if (title.codePointCount(0, title.length()) > MAX_TITLE_LENGTH || title.indexOf('\0') >= 0) {
            throw new DataIntegrityViolationException("일지 제목이 저장할 수 없는 값이라 저장을 거부했다");
        }
        return title;
    }

    private static <T> T required(T value, String name) {
        if (value == null) {
            throw new DataIntegrityViolationException("일지의 필수 값이 없어 저장을 거부했다: " + name);
        }
        return value;
    }

    /** 원인 예외는 붙이지 않는다. 메시지에 본문 조각이 들어 있을 수 있다. */
    private String writeJson(Map<String, Object> value) {
        String json;
        try {
            json = objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("일지 본문을 JSON으로 바꿀 수 없다");
        }
        if (JSON_NUL.matcher(json).find()) {
            throw new DataIntegrityViolationException("일지 본문에 저장할 수 없는 문자가 있어 저장을 거부했다");
        }
        return json;
    }

    private Map<String, Object> readJson(Map<String, AttributeValue> item, String name) {
        try {
            return objectMapper.readValue(text(item, name), JSON_OBJECT);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("저장된 일지 본문을 읽을 수 없다: " + name);
        }
    }

    static UUID uuid(Map<String, AttributeValue> item, String name) {
        return UUID.fromString(text(item, name));
    }

    static String text(Map<String, AttributeValue> item, String name) {
        AttributeValue value = item.get(name);
        if (value == null || value.s() == null) {
            throw new IllegalStateException("저장된 일지 항목에 필수 속성이 없다: " + name);
        }
        return value.s();
    }

    static AttributeValue s(String value) {
        return AttributeValue.fromS(value);
    }
}
