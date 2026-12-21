package carelog.carelog.journal.infra;

import carelog.carelog.journal.domain.JournalTemplate;
import carelog.carelog.journal.domain.JournalTemplateRepository;
import carelog.carelog.journal.domain.JournalTemplateStatus;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * JournalTemplateRepository 포트 계약 테스트.
 * 구현체(현재 JPA 어댑터, 추후 DynamoDB 어댑터)는 이 추상 클래스를 상속하고 {@link #repository()}만 제공한다.
 * 모든 구현은 같은 테스트를 통과해야 저장소 교체가 동작 변경 없이 가능하다.
 */
// 상속된 @Test 메서드는 서브클래스의 클래스 레벨 @Transactional이 적용되지 않으므로 여기에도 선언한다.
@Transactional
public abstract class JournalTemplateRepositoryContractTest {

    protected abstract JournalTemplateRepository repository();

    /** 1차 캐시를 비워 다음 조회가 저장소에서 다시 읽히도록 한다(JPA 구현은 flush+clear, 비-JPA 구현은 no-op). */
    protected abstract void flushAndClear();

    protected static JournalTemplate newTemplate(String name, UUID organizationId) {
        JournalTemplate template = JournalTemplate.create(name, List.of(Map.of("key", "value")));
        template.assignOrganization(organizationId);
        return template;
    }

    @Test
    void 저장한_템플릿은_publicId로_다시_조회된다() {
        UUID organizationId = UUID.randomUUID();
        JournalTemplate saved = repository().save(newTemplate("초진 기록", organizationId));
        flushAndClear();

        assertThat(repository().findByPublicId(saved.getPublicId()))
                .isPresent()
                .get()
                .satisfies(found -> {
                    assertThat(found.getName()).isEqualTo("초진 기록");
                    assertThat(found.getStatus()).isEqualTo(JournalTemplateStatus.ACTIVE);
                    assertThat(found.getFields()).isEqualTo(List.of(Map.of("key", "value")));
                    assertThat(found.getOrganizationId()).isEqualTo(organizationId);
                });
    }

    @Test
    void 존재하지_않는_publicId는_빈_결과를_반환한다() {
        assertThat(repository().findByPublicId(UUID.randomUUID())).isEmpty();
    }

    @Test
    void findAllByStatus는_요청한_상태의_템플릿만_반환한다() {
        UUID organizationId = UUID.randomUUID();
        repository().save(newTemplate("활성", organizationId));
        JournalTemplate inactive = newTemplate("비활성", organizationId);
        inactive.deactivate();
        repository().save(inactive);
        flushAndClear();

        List<JournalTemplate> active = repository().findAllByStatus(JournalTemplateStatus.ACTIVE);
        List<JournalTemplate> inactives = repository().findAllByStatus(JournalTemplateStatus.INACTIVE);

        assertThat(active).extracting(JournalTemplate::getName).contains("활성").doesNotContain("비활성");
        assertThat(inactives).extracting(JournalTemplate::getName).contains("비활성").doesNotContain("활성");
    }
}
