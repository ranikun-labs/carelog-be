package carelog.carelog.journal;

import carelog.carelog.journal.domain.JournalStatus;
import carelog.carelog.journal.domain.JournalTemplate;
import carelog.carelog.journal.domain.RelationJournal;
import carelog.carelog.journal.web.dto.JournalResponse;
import carelog.carelog.relation.domain.Relation;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 숫자 ID 없이도 일지가 이전 버전을 가리키고, 그 사이 API 응답은 바뀌지 않는지 확인한다(Docker 불필요). */
class RelationJournalTest {

    private static final LocalDate VISIT = LocalDate.of(2026, 12, 1);
    private static final OffsetDateTime CREATED = OffsetDateTime.parse("2026-12-01T01:02:03.000004Z");
    private static final OffsetDateTime UPDATED = CREATED.plusDays(1);

    private final UUID organizationId = UUID.randomUUID();
    private final Relation relation = mock(Relation.class);

    @Test
    void 저장된_값으로_되살리면_모든_값이_그대로이고_숫자_ID는_없다() {
        UUID publicId = UUID.randomUUID();
        UUID templateId = UUID.randomUUID();
        UUID previous = UUID.randomUUID();

        RelationJournal journal = RelationJournal.restore(publicId, organizationId, relation,
                JournalTemplate.reference(templateId, organizationId), "제목", VISIT, Map.of("a", 1), Map.of("b", 2),
                JournalStatus.SUPERSEDED, previous, CREATED, UPDATED, "작성자", "수정자");

        assertThat(journal.getPublicId()).isEqualTo(publicId);
        assertThat(journal.getOrganizationId()).isEqualTo(organizationId);
        assertThat(journal.getRelation()).isSameAs(relation);
        assertThat(journal.getTemplate().getPublicId()).isEqualTo(templateId);
        assertThat(journal.getTemplate().getOrganizationId()).isEqualTo(organizationId);
        assertThat(journal.getTitle()).isEqualTo("제목");
        assertThat(journal.getVisitDate()).isEqualTo(VISIT);
        assertThat(journal.getCaseData()).isEqualTo(Map.of("a", 1));
        assertThat(journal.getPrivateData()).isEqualTo(Map.of("b", 2));
        assertThat(journal.getStatus()).isEqualTo(JournalStatus.SUPERSEDED);
        assertThat(journal.getPreviousPublicId()).isEqualTo(previous);
        assertThat(journal.getCreatedAt()).isEqualTo(CREATED);
        assertThat(journal.getUpdatedAt()).isEqualTo(UPDATED);
        assertThat(journal.getCreatedBy()).isEqualTo("작성자");
        assertThat(journal.getUpdatedBy()).isEqualTo("수정자");
        assertThat(journal.getId()).isNull();
        assertThat(journal.getPreviousId()).isNull();
    }

    @Test
    void 숫자_ID가_없는_일지의_수정본도_이전_일지를_공개_ID로_가리킨다() {
        RelationJournal previous = RelationJournal.create(relation, null, "v1", VISIT, Map.of(), null);

        RelationJournal revision = RelationJournal.createAsRevision(relation, null, "v2", VISIT, Map.of(), null, previous);

        assertThat(revision.getPreviousPublicId()).isEqualTo(previous.getPublicId());
        assertThat(revision.getPreviousId()).isNull();
        assertThat(revision.getPublicId()).isNotEqualTo(previous.getPublicId());
        assertThat(revision.getStatus()).isEqualTo(JournalStatus.ACTIVE);
        assertThat(previous.getPreviousPublicId()).isNull();
    }

    @Test
    void API_응답의_필드와_숫자_previousId는_그대로다() {
        when(relation.getPublicId()).thenReturn(UUID.randomUUID());
        RelationJournal previous = RelationJournal.create(relation, null, "v1", VISIT, Map.of(), null);
        ReflectionTestUtils.setField(previous, "id", 7L);
        RelationJournal revision = RelationJournal.createAsRevision(relation, null, "v2", VISIT, Map.of(), null, previous);

        JsonNode response = JsonMapper.builder().addModule(new JavaTimeModule()).build()
                .valueToTree(JournalResponse.from(revision));

        assertThat(response.fieldNames()).toIterable().containsExactlyInAnyOrder(
                "publicId", "relationPublicId", "templatePublicId", "title", "visitDate", "caseData", "privateData",
                "status", "previousId", "createdAt");
        assertThat(response.get("previousId").longValue()).isEqualTo(7L);
    }
}
