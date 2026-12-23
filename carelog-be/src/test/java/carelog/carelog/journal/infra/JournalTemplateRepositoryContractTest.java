package carelog.carelog.journal.infra;

import carelog.carelog.journal.domain.JournalTemplate;
import carelog.carelog.journal.domain.JournalTemplateRepository;
import carelog.carelog.journal.domain.JournalTemplateStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * JournalTemplateRepository 포트 계약 테스트.
 * 구현체(JPA 어댑터, DynamoDB 어댑터)는 이 추상 클래스를 상속하고 저장소·조직 컨텍스트 훅만 제공한다.
 * 모든 구현은 같은 테스트를 통과해야 저장소 교체가 동작 변경 없이 가능하다.
 *
 * <p>조직 컨텍스트 훅: 서비스 계층은 TenantAspect로 조직을 건다. 계약 테스트는 저장소를 직접 호출하므로
 * 구현마다 같은 방식으로 조직을 설정하는 훅을 쓴다(JPA는 TenantContext + organizationFilter, DynamoDB는 TenantContext).
 * 포트 시그니처에 조직 인자를 추가하지 않기 위한 선택이다.
 */
// 상속된 @Test 메서드는 서브클래스의 클래스 레벨 @Transactional이 적용되지 않으므로 여기에도 선언한다.
@Transactional
public abstract class JournalTemplateRepositoryContractTest {

    protected abstract JournalTemplateRepository repository();

    /** 1차 캐시를 비워 다음 조회가 저장소에서 다시 읽히도록 한다(JPA 구현은 flush+clear, 비-JPA 구현은 no-op). */
    protected abstract void flushAndClear();

    /** 이 스레드의 현재 조직을 설정한다. 구현마다 필요한 방식(TenantContext 등)으로 채운다. */
    protected abstract void enterOrganization(UUID organizationId);

    /** 조직 컨텍스트를 해제한다. 스레드 로컬 누수를 막으려고 매 테스트 뒤에 호출된다. */
    protected abstract void exitOrganization();

    @AfterEach
    void clearOrganizationContext() {
        exitOrganization();
    }

    protected static JournalTemplate newTemplate(String name, UUID organizationId) {
        JournalTemplate template = JournalTemplate.create(name, List.of(Map.of("key", "value")));
        template.assignOrganization(organizationId);
        return template;
    }

    @Test
    void 저장한_템플릿은_publicId로_다시_조회된다() {
        UUID organizationId = UUID.randomUUID();
        enterOrganization(organizationId);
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
    void 공개_ID만_가진_참조는_상태를_바꿔도_저장할_수_없다() {
        UUID organizationId = UUID.randomUUID();
        enterOrganization(organizationId);
        JournalTemplate reference = JournalTemplate.reference(UUID.randomUUID(), organizationId);
        reference.deactivate();

        assertThatThrownBy(() -> repository().save(reference))
                .hasStackTraceContaining("템플릿 참조는 저장할 수 없다");
    }

    @Test
    void 존재하지_않는_publicId는_빈_결과를_반환한다() {
        enterOrganization(UUID.randomUUID());

        assertThat(repository().findByPublicId(UUID.randomUUID())).isEmpty();
    }

    @Test
    void findAllByStatus는_요청한_상태의_템플릿만_반환한다() {
        UUID organizationId = UUID.randomUUID();
        enterOrganization(organizationId);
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

    @Test
    void 다른_조직의_템플릿은_단건_조회와_목록에서_보이지_않는다() {
        UUID orgA = UUID.randomUUID();
        UUID orgB = UUID.randomUUID();
        enterOrganization(orgA);
        JournalTemplate templateA = repository().save(newTemplate("A 조직", orgA));
        enterOrganization(orgB);
        JournalTemplate templateB = repository().save(newTemplate("B 조직", orgB));
        flushAndClear();

        enterOrganization(orgA);
        assertThat(repository().findByPublicId(templateB.getPublicId())).isEmpty();
        assertThat(repository().findByPublicId(templateA.getPublicId())).isPresent();
        assertThat(repository().findAllByStatus(JournalTemplateStatus.ACTIVE))
                .extracting(JournalTemplate::getName)
                .contains("A 조직")
                .doesNotContain("B 조직");
    }

    @Test
    void 필드의_숫자_null_빈_값_중첩_구조는_저장_후_그대로_복원된다() {
        UUID organizationId = UUID.randomUUID();
        enterOrganization(organizationId);
        Map<String, Object> withNull = new LinkedHashMap<>();
        withNull.put("placeholder", null);
        withNull.put("empty", "");
        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("options", List.of(Map.of("label", "예", "value", 1), Map.of("label", "아니오", "value", 0)));
        nested.put("tags", List.of());
        nested.put("meta", Map.of());
        List<Map<String, Object>> fields = List.of(
                Map.of("min", 0, "max", 100, "step", 0.5, "big", 12345678901L),
                withNull,
                nested
        );
        JournalTemplate template = JournalTemplate.create("숫자·중첩", fields);
        template.assignOrganization(organizationId);
        JournalTemplate saved = repository().save(template);
        flushAndClear();

        assertThat(repository().findByPublicId(saved.getPublicId()))
                .get()
                .extracting(JournalTemplate::getFields)
                .isEqualTo(fields);
    }

    @Test
    void 상태를_비활성으로_바꿔_저장하면_다시_조회할_때_비활성이다() {
        UUID organizationId = UUID.randomUUID();
        enterOrganization(organizationId);
        JournalTemplate template = repository().save(newTemplate("갱신 대상", organizationId));
        flushAndClear();

        JournalTemplate found = repository().findByPublicId(template.getPublicId()).orElseThrow();
        found.deactivate();
        repository().save(found);
        flushAndClear();

        assertThat(repository().findByPublicId(template.getPublicId()))
                .get()
                .extracting(JournalTemplate::getStatus)
                .isEqualTo(JournalTemplateStatus.INACTIVE);
    }

    @Test
    void 저장_후_감사_필드가_채워지고_갱신하면_수정_정보가_남는다() {
        UUID organizationId = UUID.randomUUID();
        enterOrganization(organizationId);
        JournalTemplate template = repository().save(newTemplate("감사", organizationId));
        flushAndClear();

        JournalTemplate created = repository().findByPublicId(template.getPublicId()).orElseThrow();
        assertThat(created.getCreatedAt()).isNotNull();
        assertThat(created.getUpdatedAt()).isNotNull();
        // 테스트에는 인증 정보가 없으므로 두 구현 모두 SYSTEM으로 기록한다.
        assertThat(created.getCreatedBy()).isEqualTo("SYSTEM");
        assertThat(created.getUpdatedBy()).isEqualTo("SYSTEM");

        created.deactivate();
        repository().save(created);
        flushAndClear();

        JournalTemplate updated = repository().findByPublicId(template.getPublicId()).orElseThrow();
        assertThat(updated.getCreatedAt()).isNotNull();
        assertThat(updated.getUpdatedAt()).isNotNull();
        assertThat(updated.getUpdatedAt()).isAfterOrEqualTo(updated.getCreatedAt());
        assertThat(updated.getUpdatedBy()).isEqualTo("SYSTEM");
    }

    @Test
    void 같은_publicId로_새_템플릿을_만들면_거부된다() {
        UUID organizationId = UUID.randomUUID();
        enterOrganization(organizationId);
        JournalTemplate original = repository().save(newTemplate("원본", organizationId));
        flushAndClear();

        // 신규 객체(감사 값 없음)에 같은 publicId를 주면 덮어쓰기가 아니라 생성으로 처리되어 거부되어야 한다.
        JournalTemplate duplicate = JournalTemplate.restore(
                original.getPublicId(), organizationId, "덮어쓰기 시도",
                List.of(Map.of("key", "other")), JournalTemplateStatus.ACTIVE,
                null, null, null, null);

        assertThatThrownBy(() -> {
            repository().save(duplicate);
            flushAndClear();
        }).isInstanceOf(RuntimeException.class);
    }
}
