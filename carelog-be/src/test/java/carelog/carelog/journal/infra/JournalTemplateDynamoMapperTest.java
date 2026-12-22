package carelog.carelog.journal.infra;

import carelog.carelog.journal.domain.JournalTemplate;
import carelog.carelog.journal.domain.JournalTemplateStatus;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** fields의 숫자·null·빈 값·중첩이 DynamoDB 아이템 왕복에서 그대로 남는지 Docker 없이 고정한다. */
class JournalTemplateDynamoMapperTest {

    private final JournalTemplateDynamoMapper mapper = new JournalTemplateDynamoMapper(new ObjectMapper());

    @Test
    void 아이템으로_바꿨다가_다시_읽어도_필드와_감사_값이_같다() {
        UUID org = UUID.fromString("11111111-2222-3333-4444-555555555555");
        Map<String, Object> withNull = new LinkedHashMap<>();
        withNull.put("placeholder", null);
        withNull.put("empty", "");
        List<Map<String, Object>> fields = List.of(
                Map.of("min", 0, "max", 100, "step", 0.5, "big", 12345678901L),
                withNull,
                Map.of("options", List.of(Map.of("label", "예", "value", 1)), "tags", List.of(), "meta", Map.of())
        );
        OffsetDateTime created = OffsetDateTime.of(2026, 12, 22, 9, 0, 0, 123456000, ZoneOffset.ofHours(9));
        JournalTemplate original = JournalTemplate.restore(
                UUID.randomUUID(), org, "왕복", fields, JournalTemplateStatus.INACTIVE,
                created, created.plusMinutes(5), "SYSTEM", "manager-1");

        JournalTemplate restored = mapper.fromItem(mapper.toItem(original));

        assertThat(restored.getPublicId()).isEqualTo(original.getPublicId());
        assertThat(restored.getOrganizationId()).isEqualTo(org);
        assertThat(restored.getName()).isEqualTo("왕복");
        assertThat(restored.getStatus()).isEqualTo(JournalTemplateStatus.INACTIVE);
        assertThat(restored.getFields()).isEqualTo(fields);
        assertThat(restored.getCreatedAt()).isEqualTo(created);
        assertThat(restored.getUpdatedAt()).isEqualTo(created.plusMinutes(5));
        assertThat(restored.getCreatedBy()).isEqualTo("SYSTEM");
        assertThat(restored.getUpdatedBy()).isEqualTo("manager-1");
    }

    @Test
    void 키는_조직_PK와_템플릿_SK이고_계정_식별자_예시도_그대로_쓴다() {
        UUID org = UUID.fromString("11111111-2222-3333-4444-555555555555");
        UUID publicId = UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee");
        JournalTemplate template = JournalTemplate.restore(
                publicId, org, "키", List.of(), JournalTemplateStatus.ACTIVE, null, null, null, null);

        Map<String, AttributeValue> item = mapper.toItem(template);

        assertThat(item.get("pk").s()).isEqualTo("ORG#11111111-2222-3333-4444-555555555555");
        assertThat(item.get("sk").s()).isEqualTo("JOURNAL_TEMPLATE#aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee");
        assertThat(item.get("createdAt").nul()).isTrue();
    }

    @Test
    void 필수_속성이_없는_아이템은_조용히_넘기지_않고_실패한다() {
        Map<String, AttributeValue> broken = new LinkedHashMap<>(mapper.toItem(JournalTemplate.restore(
                UUID.randomUUID(), UUID.randomUUID(), "깨짐", List.of(), JournalTemplateStatus.ACTIVE,
                null, null, null, null)));
        broken.remove("fields");

        assertThatThrownBy(() -> mapper.fromItem(broken)).isInstanceOf(IllegalStateException.class);
    }
}
