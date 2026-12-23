package carelog.carelog.journal.infra;

import carelog.carelog.common.web.exception.CustomException;
import carelog.carelog.common.web.exception.ExceptionStatus;
import carelog.carelog.journal.domain.JournalStatus;
import carelog.carelog.journal.domain.RelationJournal;
import carelog.carelog.journal.domain.RelationJournalRepository;
import carelog.carelog.relation.domain.Relation;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;

import java.math.BigInteger;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

/**
 * RelationJournalRepository 포트 계약 테스트. 저장소 구현은 이 추상 클래스를 상속하고 훅만 제공한다.
 *
 * <p>동시 교체를 검증하려면 데이터가 실제로 확정돼야 하므로 테스트 단위 트랜잭션을 쓰지 않는다.
 * 저장소 호출은 모두 {@link #inOrganization}으로 감싸 매번 확정하고, 테스트마다 새 조직을 써서 서로 섞이지 않게 한다.
 *
 * <p>목록 순서·페이지·추가 필터·삭제는 현재 제품 동작에 없으므로 계약에 넣지 않는다.
 */
public abstract class RelationJournalRepositoryContractTest {

    protected abstract RelationJournalRepository repository();

    /** 해당 조직에 속한 새 관계를 저장해 돌려준다. */
    protected abstract Relation newRelation(UUID organizationId);

    /** 해당 조직으로 작업을 실행하고 결과를 확정한다. 예외가 나면 되돌리고 그대로 던진다. 여러 스레드에서 호출된다. */
    protected abstract <T> T inOrganization(UUID organizationId, Supplier<T> work);

    protected static RelationJournal newJournal(Relation relation, UUID organizationId, String title) {
        RelationJournal journal = RelationJournal.create(relation, null, title, LocalDate.of(2026, 12, 1),
                Map.of("memo", "case"), Map.of("memo", "private"));
        journal.assignOrganization(organizationId);
        return journal;
    }

    protected static RelationJournal revisionOf(RelationJournal existing, UUID organizationId, String title) {
        RelationJournal revision = RelationJournal.createAsRevision(existing.getRelation(), null, title,
                LocalDate.of(2026, 12, 2), Map.of("memo", "case-2"), Map.of("memo", "private-2"), existing);
        revision.assignOrganization(organizationId);
        return revision;
    }

    protected RelationJournal saveJournal(Relation relation, UUID organizationId, String title) {
        return inOrganization(organizationId, () -> repository().save(newJournal(relation, organizationId, title)));
    }

    protected Optional<RelationJournal> find(UUID organizationId, UUID publicId, Relation relation, JournalStatus status) {
        return inOrganization(organizationId,
                () -> repository().findByPublicIdAndRelationAndStatus(publicId, relation, status));
    }

    protected List<RelationJournal> list(UUID organizationId, Relation relation, JournalStatus status) {
        return inOrganization(organizationId, () -> repository().findAllByRelationAndStatus(relation, status));
    }

    protected Optional<RelationJournal> replace(UUID organizationId, UUID publicId, Relation relation, String title) {
        return inOrganization(organizationId, () -> repository().replaceActiveRevision(
                publicId, relation, existing -> revisionOf(existing, organizationId, title)));
    }

    @Test
    void 저장한_일지는_내용과_상태가_그대로_조회된다() {
        UUID org = UUID.randomUUID();
        Relation relation = newRelation(org);
        RelationJournal saved = saveJournal(relation, org, "원본");

        assertThat(find(org, saved.getPublicId(), relation, JournalStatus.ACTIVE)).get().satisfies(found -> {
            assertThat(found.getTitle()).isEqualTo("원본");
            assertThat(found.getVisitDate()).isEqualTo(LocalDate.of(2026, 12, 1));
            assertThat(found.getCaseData()).isEqualTo(Map.of("memo", "case"));
            assertThat(found.getPrivateData()).isEqualTo(Map.of("memo", "private"));
            assertThat(found.getOrganizationId()).isEqualTo(org);
            assertThat(found.getPreviousPublicId()).isNull();
            assertThat(found.getCreatedAt()).isNotNull();
            assertThat(found.getUpdatedAt()).isNotNull();
        });
        assertThat(find(org, saved.getPublicId(), relation, JournalStatus.SUPERSEDED)).isEmpty();
    }

    @Test
    void 없는_일지는_조회와_교체_모두_빈_결과다() {
        UUID org = UUID.randomUUID();
        Relation relation = newRelation(org);

        assertThat(find(org, UUID.randomUUID(), relation, JournalStatus.ACTIVE)).isEmpty();
        assertThat(replace(org, UUID.randomUUID(), relation, "수정")).isEmpty();
        assertThat(list(org, relation, JournalStatus.ACTIVE)).isEmpty();
    }

    @Test
    void 같은_조직이라도_다른_관계의_일지는_조회와_교체가_되지_않는다() {
        UUID org = UUID.randomUUID();
        Relation own = newRelation(org);
        Relation other = newRelation(org);
        RelationJournal journal = saveJournal(own, org, "원본");

        assertThat(find(org, journal.getPublicId(), other, JournalStatus.ACTIVE)).isEmpty();
        assertThat(list(org, other, JournalStatus.ACTIVE)).isEmpty();
        assertThat(replace(org, journal.getPublicId(), other, "수정")).isEmpty();
        assertThat(list(org, own, JournalStatus.ACTIVE))
                .extracting(RelationJournal::getTitle).containsExactly("원본");
    }

    @Test
    void 다른_조직에서는_관계를_알아도_일지를_조회하거나_교체할_수_없다() {
        UUID orgA = UUID.randomUUID();
        UUID orgB = UUID.randomUUID();
        Relation relationA = newRelation(orgA);
        RelationJournal journal = saveJournal(relationA, orgA, "원본");

        assertThat(find(orgB, journal.getPublicId(), relationA, JournalStatus.ACTIVE)).isEmpty();
        assertThat(list(orgB, relationA, JournalStatus.ACTIVE)).isEmpty();
        assertThat(replace(orgB, journal.getPublicId(), relationA, "수정")).isEmpty();
        assertThat(list(orgA, relationA, JournalStatus.ACTIVE))
                .extracting(RelationJournal::getTitle).containsExactly("원본");
    }

    @Test
    void 목록은_관계의_요청한_상태만_모두_반환한다() {
        UUID org = UUID.randomUUID();
        Relation relation = newRelation(org);
        RelationJournal first = saveJournal(relation, org, "첫째");
        saveJournal(relation, org, "둘째");
        saveJournal(relation, org, "셋째");
        replace(org, first.getPublicId(), relation, "첫째 수정");

        assertThat(list(org, relation, JournalStatus.ACTIVE))
                .extracting(RelationJournal::getTitle)
                .containsExactlyInAnyOrder("첫째 수정", "둘째", "셋째");
        assertThat(list(org, relation, JournalStatus.SUPERSEDED))
                .extracting(RelationJournal::getTitle)
                .containsExactly("첫째");
    }

    @Test
    void 교체하면_기존은_대체되고_새_개정본만_ACTIVE이며_이력이_이어진다() {
        UUID org = UUID.randomUUID();
        Relation relation = newRelation(org);
        RelationJournal v1 = saveJournal(relation, org, "v1");
        RelationJournal v2 = replace(org, v1.getPublicId(), relation, "v2").orElseThrow();
        RelationJournal v3 = replace(org, v2.getPublicId(), relation, "v3").orElseThrow();

        assertThat(list(org, relation, JournalStatus.ACTIVE))
                .extracting(RelationJournal::getPublicId).containsExactly(v3.getPublicId());
        // 대체돼도 이전 내용은 바뀌지 않는다
        assertThat(find(org, v1.getPublicId(), relation, JournalStatus.SUPERSEDED)).get().satisfies(old -> {
            assertThat(old.getTitle()).isEqualTo("v1");
            assertThat(old.getCaseData()).isEqualTo(Map.of("memo", "case"));
            assertThat(old.getPrivateData()).isEqualTo(Map.of("memo", "private"));
        });

        List<String> history = inOrganization(org, () -> {
            List<String> titles = new ArrayList<>();
            Optional<RelationJournal> current = repository()
                    .findByPublicIdAndRelationAndStatus(v3.getPublicId(), relation, JournalStatus.ACTIVE);
            while (current.isPresent()) {
                titles.add(current.get().getTitle());
                current = repository().findPreviousRevision(current.get());
            }
            return titles;
        });
        assertThat(history).containsExactly("v3", "v2", "v1");
    }

    @Test
    void 돌려주는_일지는_모두_바로_이전_개정본의_공개_ID를_가진다() {
        UUID org = UUID.randomUUID();
        Relation relation = newRelation(org);
        RelationJournal first = saveJournal(relation, org, "첫 일지");
        RelationJournal v1 = saveJournal(relation, org, "v1");
        RelationJournal v2 = replace(org, v1.getPublicId(), relation, "v2").orElseThrow();
        RelationJournal v3 = replace(org, v2.getPublicId(), relation, "v3").orElseThrow();
        RelationJournal other1 = saveJournal(relation, org, "other1");
        RelationJournal other2 = replace(org, other1.getPublicId(), relation, "other2").orElseThrow();

        assertThat(v3.getPreviousPublicId()).isEqualTo(v2.getPublicId());
        assertThat(find(org, v3.getPublicId(), relation, JournalStatus.ACTIVE)).get()
                .extracting(RelationJournal::getPreviousPublicId).isEqualTo(v2.getPublicId());
        assertThat(list(org, relation, JournalStatus.ACTIVE))
                .extracting(RelationJournal::getPublicId, RelationJournal::getPreviousPublicId)
                .containsExactlyInAnyOrder(tuple(first.getPublicId(), null),
                        tuple(v3.getPublicId(), v2.getPublicId()), tuple(other2.getPublicId(), other1.getPublicId()));
        assertThat(inOrganization(org, () -> repository().findPreviousRevision(v3))).get()
                .extracting(RelationJournal::getPublicId, RelationJournal::getPreviousPublicId)
                .containsExactly(v2.getPublicId(), v1.getPublicId());
    }

    @Test
    void 자유_형식_값은_저장하고_읽어도_같다() {
        UUID org = UUID.randomUUID();
        Relation relation = newRelation(org);
        Map<String, Object> value = new HashMap<>();
        value.put("큰 정수", new BigInteger("123456789012345678901234567890"));
        value.put("정수", 42);
        value.put("소수", 0.1);
        value.put("없음", null);
        value.put("빈 객체", Map.of());
        value.put("빈 목록", List.of());
        value.put("중첩", Map.of("목록", List.of(1, "둘", Map.of("참", true))));
        value.put("글자", "한글 \uD83D\uDE00 \"따옴표\" \\u0000 역슬래시\n줄바꿈");

        RelationJournal saved = inOrganization(org, () -> {
            RelationJournal journal = RelationJournal.create(
                    relation, null, "제목 \uD83D\uDE00", LocalDate.of(1, 1, 1), value, Map.of());
            journal.assignOrganization(org);
            return repository().save(journal);
        });

        assertThat(find(org, saved.getPublicId(), relation, JournalStatus.ACTIVE)).get().satisfies(found -> {
            assertThat(found.getTitle()).isEqualTo("제목 \uD83D\uDE00");
            assertThat(found.getVisitDate()).isEqualTo(LocalDate.of(1, 1, 1));
            assertThat(found.getCaseData()).isEqualTo(value);
            assertThat(found.getPrivateData()).isEqualTo(Map.of());
        });
    }

    @Test
    void 개인정보가_없으면_없는_채로_읽히고_제목은_255자까지_저장된다() {
        UUID org = UUID.randomUUID();
        Relation relation = newRelation(org);
        String title = "\uD83D\uDE00".repeat(255);

        RelationJournal saved = trySave(relation, org, title, LocalDate.of(2026, 12, 1), Map.of(), null);

        assertThat(find(org, saved.getPublicId(), relation, JournalStatus.ACTIVE)).get().satisfies(found -> {
            assertThat(found.getTitle()).isEqualTo(title);
            assertThat(found.getCaseData()).isEmpty();
            assertThat(found.getPrivateData()).isNull();
        });
    }

    @Test
    void 필수_값이_없거나_저장할_수_없는_값이면_아무것도_저장하지_않는다() {
        UUID org = UUID.randomUUID();
        Relation relation = newRelation(org);
        LocalDate visit = LocalDate.of(2026, 12, 1);
        RelationJournal v1 = saveJournal(relation, org, "v1");

        for (Supplier<RelationJournal> invalid : List.<Supplier<RelationJournal>>of(
                () -> trySave(relation, org, null, visit, Map.of(), null),
                () -> trySave(relation, org, "a".repeat(256), visit, Map.of(), null),
                () -> trySave(relation, org, "제목", null, Map.of(), null),
                () -> trySave(relation, org, "제목", visit, null, null),
                () -> replace(org, v1.getPublicId(), relation, null).orElseThrow())) {
            assertThatThrownBy(invalid::get).isInstanceOf(DataIntegrityViolationException.class);
        }
        // NUL 문자의 예외 종류는 저장소마다 다를 수 있다. 저장되지 않는 것만 약속한다.
        for (Supplier<RelationJournal> invalid : List.<Supplier<RelationJournal>>of(
                () -> trySave(relation, org, "제\0목", visit, Map.of(), null),
                () -> trySave(relation, org, "제목", visit, Map.of("a", "\0"), null),
                () -> trySave(relation, org, "제목", visit, Map.of("\0", "a"), null),
                () -> trySave(relation, org, "제목", visit, Map.of(), Map.of("a", List.of("\\\0"))))) {
            assertThatThrownBy(invalid::get).isInstanceOf(RuntimeException.class);
        }

        assertThat(list(org, relation, JournalStatus.ACTIVE))
                .extracting(RelationJournal::getPublicId).containsExactly(v1.getPublicId());
        assertThat(list(org, relation, JournalStatus.SUPERSEDED)).isEmpty();
    }

    private RelationJournal trySave(Relation relation, UUID org, String title, LocalDate visitDate,
                                    Map<String, Object> caseData, Map<String, Object> privateData) {
        return inOrganization(org, () -> {
            RelationJournal journal = RelationJournal.create(relation, null, title, visitDate, caseData, privateData);
            journal.assignOrganization(org);
            return repository().save(journal);
        });
    }

    @Test
    void 같은_관계에_일지를_동시에_써도_모두_저장된다() throws Exception {
        UUID org = UUID.randomUUID();
        Relation relation = newRelation(org);
        ExecutorService pool = Executors.newFixedThreadPool(10);
        try {
            CountDownLatch go = new CountDownLatch(1);
            List<Future<RelationJournal>> saved = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                String title = "일지-" + i;
                saved.add(pool.submit(() -> {
                    go.await();
                    return saveJournal(relation, org, title);
                }));
            }
            go.countDown();
            for (Future<RelationJournal> each : saved) {
                each.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(list(org, relation, JournalStatus.ACTIVE)).hasSize(10);
    }

    @Test
    void 되살린_일지는_새_일지로도_개정본으로도_저장할_수_없다() {
        UUID org = UUID.randomUUID();
        Relation relation = newRelation(org);
        RelationJournal v1 = saveJournal(relation, org, "v1");
        Supplier<RelationJournal> restored = () -> RelationJournal.restore(UUID.randomUUID(), org, relation, null,
                "되살린 일지", v1.getVisitDate(), Map.of(), null, JournalStatus.ACTIVE, v1.getPublicId(),
                v1.getCreatedAt(), v1.getUpdatedAt(), "작성자", "수정자");

        assertThatThrownBy(() -> inOrganization(org, () -> repository().save(restored.get())))
                .hasStackTraceContaining("되살린 일지는 새로 저장할 수 없다");
        assertThatThrownBy(() -> inOrganization(org, () -> repository().replaceActiveRevision(
                v1.getPublicId(), relation, existing -> restored.get())))
                .hasStackTraceContaining("되살린 일지는 새로 저장할 수 없다");

        assertThat(list(org, relation, JournalStatus.ACTIVE))
                .extracting(RelationJournal::getPublicId).containsExactly(v1.getPublicId());
        assertThat(list(org, relation, JournalStatus.SUPERSEDED)).isEmpty();
    }

    @Test
    void 이미_대체된_일지를_교체하면_충돌로_거부되고_개정본을_만들지_않는다() {
        UUID org = UUID.randomUUID();
        Relation relation = newRelation(org);
        RelationJournal v1 = saveJournal(relation, org, "v1");
        replace(org, v1.getPublicId(), relation, "v2");
        AtomicBoolean factoryCalled = new AtomicBoolean();

        assertThatThrownBy(() -> inOrganization(org, () -> repository().replaceActiveRevision(
                v1.getPublicId(), relation, existing -> {
                    factoryCalled.set(true);
                    return revisionOf(existing, org, "v3");
                })))
                .isInstanceOfSatisfying(CustomException.class, e ->
                        assertThat(e.getExceptionStatus()).isEqualTo(ExceptionStatus.JOURNAL_REVISION_CONFLICT));

        assertThat(factoryCalled).isFalse();
        assertThat(list(org, relation, JournalStatus.ACTIVE))
                .extracting(RelationJournal::getTitle).containsExactly("v2");
    }

    @Test
    void 개정본을_만들다_실패하면_기존_일지가_ACTIVE로_남는다() {
        UUID org = UUID.randomUUID();
        Relation relation = newRelation(org);
        RelationJournal v1 = saveJournal(relation, org, "v1");

        assertThatThrownBy(() -> inOrganization(org, () -> repository().replaceActiveRevision(
                v1.getPublicId(), relation, existing -> {
                    throw new CustomException(ExceptionStatus.JOURNAL_TEMPLATE_NOT_FOUND);
                })))
                .isInstanceOfSatisfying(CustomException.class, e ->
                        assertThat(e.getExceptionStatus()).isEqualTo(ExceptionStatus.JOURNAL_TEMPLATE_NOT_FOUND));

        assertThat(list(org, relation, JournalStatus.ACTIVE))
                .extracting(RelationJournal::getTitle).containsExactly("v1");
        assertThat(list(org, relation, JournalStatus.SUPERSEDED)).isEmpty();
    }

    @Test
    void 같은_일지를_동시에_교체하면_하나만_성공하고_나머지는_충돌이다() throws Exception {
        UUID org = UUID.randomUUID();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 10; round++) {
                Relation relation = newRelation(org);
                UUID target = saveJournal(relation, org, "원본").getPublicId();
                CountDownLatch ready = new CountDownLatch(2);
                CountDownLatch go = new CountDownLatch(1);
                List<Future<String>> futures = new ArrayList<>();
                for (int i = 0; i < 2; i++) {
                    String title = "수정-" + i;
                    futures.add(pool.submit(() -> {
                        ready.countDown();
                        go.await();
                        try {
                            return replace(org, target, relation, title).isPresent() ? "성공" : "없음";
                        } catch (CustomException e) {
                            return e.getExceptionStatus().name();
                        }
                    }));
                }
                assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
                go.countDown();

                List<String> outcomes = List.of(
                        futures.get(0).get(30, TimeUnit.SECONDS), futures.get(1).get(30, TimeUnit.SECONDS));
                assertThat(outcomes).containsExactlyInAnyOrder("성공", "JOURNAL_REVISION_CONFLICT");
                assertThat(list(org, relation, JournalStatus.ACTIVE)).hasSize(1);
                assertThat(list(org, relation, JournalStatus.SUPERSEDED)).hasSize(1);
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
