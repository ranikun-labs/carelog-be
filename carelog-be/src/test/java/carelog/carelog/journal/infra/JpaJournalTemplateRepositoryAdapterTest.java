package carelog.carelog.journal.infra;

import carelog.carelog.journal.domain.JournalTemplate;
import carelog.carelog.journal.domain.JournalTemplateStatus;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 어댑터가 JPA 리포지토리에 그대로 위임하는지 확인하는 단위 테스트(Docker 불필요). */
class JpaJournalTemplateRepositoryAdapterTest {

    private final JournalTemplateJpaRepository jpa = mock(JournalTemplateJpaRepository.class);
    private final JpaJournalTemplateRepositoryAdapter adapter = new JpaJournalTemplateRepositoryAdapter(jpa);

    @Test
    void save는_JPA_save에_위임하고_결과를_그대로_반환한다() {
        JournalTemplate template = JournalTemplate.create("초진", List.of(Map.of("k", "v")));
        when(jpa.save(any(JournalTemplate.class))).thenReturn(template);

        assertThat(adapter.save(template)).isSameAs(template);
        verify(jpa).save(template);
    }

    @Test
    void findByPublicId와_findAllByStatus는_JPA에_위임한다() {
        UUID publicId = UUID.randomUUID();
        JournalTemplate template = JournalTemplate.create("초진", List.of());
        when(jpa.findByPublicId(publicId)).thenReturn(Optional.of(template));
        when(jpa.findAllByStatus(JournalTemplateStatus.ACTIVE)).thenReturn(List.of(template));

        assertThat(adapter.findByPublicId(publicId)).contains(template);
        assertThat(adapter.findAllByStatus(JournalTemplateStatus.ACTIVE)).containsExactly(template);
        verify(jpa).findByPublicId(publicId);
        verify(jpa).findAllByStatus(JournalTemplateStatus.ACTIVE);
    }
}
