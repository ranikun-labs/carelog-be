package carelog.carelog.journal.infra;

import carelog.carelog.common.web.exception.CustomException;
import carelog.carelog.common.web.exception.ExceptionStatus;
import carelog.carelog.journal.domain.JournalStatus;
import carelog.carelog.journal.domain.RelationJournal;
import carelog.carelog.journal.infra.RelationJournalJpaRepository.PublicIdOnly;
import carelog.carelog.relation.domain.Relation;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/** 교체 순서(잠금 → 상태 확인 → 개정본 생성 → 저장)와 위임을 확인하는 단위 테스트(Docker 불필요). */
class JpaRelationJournalRepositoryAdapterTest {

    private final RelationJournalJpaRepository jpa = mock(RelationJournalJpaRepository.class);
    private final JpaRelationJournalRepositoryAdapter adapter = new JpaRelationJournalRepositoryAdapter(jpa);
    private final Relation relation = mock(Relation.class);

    @SuppressWarnings("unchecked")
    private final UnaryOperator<RelationJournal> factory = mock(UnaryOperator.class);

    private RelationJournal journal(String title) {
        return RelationJournal.create(relation, null, title, LocalDate.of(2026, 12, 1), Map.of("memo", "case"), null);
    }

    /** DB에서 읽은 상태처럼 숫자 ID만 이어지고 공개 ID는 비어 있는 개정본. */
    private RelationJournal revisionOf(RelationJournal previous, long previousId, String title) {
        ReflectionTestUtils.setField(previous, "id", previousId);
        RelationJournal revision = RelationJournal.createAsRevision(relation, null, title, LocalDate.of(2026, 12, 1),
                Map.of("memo", "case"), null, previous);
        revision.identifyPrevious(null);
        return revision;
    }

    private static PublicIdOnly publicId(long id, UUID publicId) {
        PublicIdOnly row = mock(PublicIdOnly.class);
        when(row.getId()).thenReturn(id);
        when(row.getPublicId()).thenReturn(publicId);
        return row;
    }

    @Test
    void 저장과_조회는_JPA에_그대로_위임한다() {
        RelationJournal journal = journal("v1");
        UUID publicId = journal.getPublicId();
        when(jpa.save(journal)).thenReturn(journal);
        when(jpa.findAllByRelationAndStatus(relation, JournalStatus.ACTIVE)).thenReturn(List.of(journal));
        when(jpa.findByPublicIdAndRelationAndStatus(publicId, relation, JournalStatus.ACTIVE))
                .thenReturn(Optional.of(journal));

        assertThat(adapter.save(journal)).isSameAs(journal);
        assertThat(adapter.findAllByRelationAndStatus(relation, JournalStatus.ACTIVE)).containsExactly(journal);
        assertThat(adapter.findByPublicIdAndRelationAndStatus(publicId, relation, JournalStatus.ACTIVE)).contains(journal);
    }

    @Test
    void 이전_개정본은_previousId가_있을_때만_조회한다() {
        RelationJournal previous = journal("v1");
        RelationJournal revision = revisionOf(previous, 1L, "v2");
        when(jpa.findById(1L)).thenReturn(Optional.of(previous));

        assertThat(adapter.findPreviousRevision(revision)).contains(previous);
        assertThat(adapter.findPreviousRevision(previous)).isEmpty();
        verify(jpa).findById(1L);
        verifyNoMoreInteractions(jpa);
    }

    @Test
    void 목록의_이전_공개_ID는_개정본이_여럿이어도_한_번에_읽고_첫_일지만_있으면_읽지_않는다() {
        RelationJournal first = journal("첫 일지");
        RelationJournal a1 = journal("a1");
        RelationJournal b1 = journal("b1");
        RelationJournal a2 = revisionOf(a1, 1L, "a2");
        RelationJournal b2 = revisionOf(b1, 2L, "b2");
        List<PublicIdOnly> rows = List.of(publicId(1L, a1.getPublicId()), publicId(2L, b1.getPublicId()));
        when(jpa.findPublicIdsByIdIn(Set.of(1L, 2L))).thenReturn(rows);
        when(jpa.findAllByRelationAndStatus(relation, JournalStatus.ACTIVE))
                .thenReturn(List.of(first, a2, b2)).thenReturn(List.of(first));

        assertThat(adapter.findAllByRelationAndStatus(relation, JournalStatus.ACTIVE))
                .extracting(RelationJournal::getPreviousPublicId)
                .containsExactly(null, a1.getPublicId(), b1.getPublicId());
        adapter.findAllByRelationAndStatus(relation, JournalStatus.ACTIVE);

        verify(jpa, times(1)).findPublicIdsByIdIn(any());
    }

    @Test
    void 교체는_잠금_조회_후_개정본을_만들고_기존을_대체한_뒤_새_개정본만_저장한다() {
        RelationJournal existing = journal("v1");
        RelationJournal revision = revisionOf(existing, 1L, "v2");
        when(jpa.findByPublicIdAndRelationForUpdate(existing.getPublicId(), relation)).thenReturn(Optional.of(existing));
        when(factory.apply(existing)).thenAnswer(invocation -> {
            // 개정본 생성이 실패할 수 있으므로 이 시점에는 기존 일지가 아직 ACTIVE여야 한다
            assertThat(existing.getStatus()).isEqualTo(JournalStatus.ACTIVE);
            return revision;
        });
        when(jpa.save(revision)).thenAnswer(invocation -> {
            assertThat(existing.getStatus()).isEqualTo(JournalStatus.SUPERSEDED);
            return revision;
        });

        assertThat(adapter.replaceActiveRevision(existing.getPublicId(), relation, factory)).containsSame(revision);

        InOrder order = inOrder(jpa, factory);
        order.verify(jpa).findByPublicIdAndRelationForUpdate(existing.getPublicId(), relation);
        order.verify(factory).apply(existing);
        order.verify(jpa).save(revision);
        verifyNoMoreInteractions(jpa);
    }

    @Test
    void 대상이_없으면_빈_결과이고_개정본을_만들지_않는다() {
        UUID publicId = UUID.randomUUID();
        when(jpa.findByPublicIdAndRelationForUpdate(publicId, relation)).thenReturn(Optional.empty());

        assertThat(adapter.replaceActiveRevision(publicId, relation, factory)).isEmpty();
        verifyNoInteractions(factory);
        verify(jpa, never()).save(any());
    }

    @Test
    void 이미_대체된_일지는_개정본을_만들기_전에_충돌로_거부한다() {
        RelationJournal existing = journal("v1");
        existing.supersede();
        when(jpa.findByPublicIdAndRelationForUpdate(existing.getPublicId(), relation)).thenReturn(Optional.of(existing));

        assertThatThrownBy(() -> adapter.replaceActiveRevision(existing.getPublicId(), relation, factory))
                .isInstanceOfSatisfying(CustomException.class, e ->
                        assertThat(e.getExceptionStatus()).isEqualTo(ExceptionStatus.JOURNAL_REVISION_CONFLICT));
        verifyNoInteractions(factory);
        verify(jpa, never()).save(any());
    }
}
