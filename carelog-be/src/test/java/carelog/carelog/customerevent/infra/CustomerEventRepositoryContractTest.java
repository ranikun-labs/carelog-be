package carelog.carelog.customerevent.infra;

import carelog.carelog.common.idempotency.IdempotencyFingerprint;
import carelog.carelog.common.idempotency.IdempotencyKeyReusedException;
import carelog.carelog.common.idempotency.IdempotencyOperation;
import carelog.carelog.common.idempotency.IdempotencyScope;
import carelog.carelog.common.web.exception.CustomException;
import carelog.carelog.common.web.exception.ExceptionStatus;
import carelog.carelog.customerevent.domain.CustomerEvent;
import carelog.carelog.customerevent.domain.CustomerEventRepository;
import carelog.carelog.customerevent.domain.CustomerEventStatus;
import carelog.carelog.user.domain.User;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * CustomerEventRepository 포트 계약 테스트. 저장소 구현은 이 추상 클래스를 상속하고 훅만 제공한다.
 *
 * <p>동시 변경을 검증하려면 데이터가 실제로 확정돼야 하므로 테스트 단위 트랜잭션을 쓰지 않는다.
 * 저장소 호출은 {@link #committed}로 감싸 매번 확정하고, 테스트마다 새 조직을 써서 서로 섞이지 않게 한다.
 *
 * <p>이벤트 삭제와 시간 겹침 판정은 현재 제품 동작에 없으므로 계약에 넣지 않는다.
 */
abstract class CustomerEventRepositoryContractTest {

    private static final OffsetDateTime FROM = OffsetDateTime.parse("2026-08-20T00:00:00+09:00");
    private static final OffsetDateTime TO = OffsetDateTime.parse("2026-08-21T00:00:00+09:00");

    private static final UUID MANAGER = UUID.fromString("11111111-2222-3333-4444-555555555555");

    protected abstract CustomerEventRepository repository();

    protected abstract User newCustomer(UUID organizationId);

    /** 고객을 논리 삭제한다. */
    protected abstract void deleteCustomer(User customer);

    /**
     * 작업을 실행하고 결과를 확정한다. 예외가 나면 되돌리고 그대로 던진다. 여러 스레드에서 호출된다.
     * 조직 필터는 걸지 않는다. 포트가 조직 조건을 직접 지키는지 확인하기 위해서다.
     */
    protected abstract <T> T committed(Supplier<T> work);

    private UUID plan(UUID org, User customer, OffsetDateTime scheduledAt) {
        return save(org, CustomerEvent.createPlanned(customer, scheduledAt, "상담", "메모"));
    }

    private UUID save(UUID org, CustomerEvent event) {
        return create(scope(org, "key-" + UUID.randomUUID()), "요청", () -> event).orElseThrow().getPublicId();
    }

    private static IdempotencyScope scope(UUID org, String key) {
        return IdempotencyScope.of(org, MANAGER, IdempotencyOperation.CUSTOMER_EVENT_CREATE, key);
    }

    /** 생성은 포트가 스스로 확정하므로 {@link #committed}로 감싸지 않는다. */
    private Optional<CustomerEvent> create(IdempotencyScope scope, String request, Supplier<CustomerEvent> newEvent) {
        return repository().create(scope, IdempotencyFingerprint.calculate(scope.operation(), request), () -> {
            CustomerEvent event = newEvent.get();
            event.assignOrganization(scope.organizationId());
            return event;
        });
    }

    private Optional<CustomerEvent> find(UUID org, UUID eventId) {
        return committed(() -> repository().findByOrganizationIdAndPublicId(org, eventId));
    }

    private Optional<CustomerEvent> update(UUID org, UUID eventId, Consumer<CustomerEvent> change) {
        return committed(() -> repository().update(org, eventId, change));
    }

    private List<UUID> schedule(UUID org, int limit) {
        return ids(() -> repository().findSchedule(org, FROM, TO, limit));
    }

    private List<UUID> customerSchedule(UUID org, User customer, int limit) {
        return ids(() -> repository().findCustomerSchedule(org, customer.getPublicId(), FROM, TO, limit));
    }

    private List<UUID> history(UUID org, User customer, int limit) {
        return ids(() -> repository().findCustomerHistory(org, customer.getPublicId(), limit));
    }

    private List<UUID> ids(Supplier<List<CustomerEvent>> query) {
        return committed(() -> query.get().stream().map(CustomerEvent::getPublicId).toList());
    }

    private static Instant instant(OffsetDateTime time) {
        return time == null ? null : time.toInstant();
    }

    @Test
    void 저장한_이벤트는_내용이_그대로_조회된다() {
        UUID org = UUID.randomUUID();
        User customer = newCustomer(org);
        UUID eventId = plan(org, customer, FROM);

        committed(() -> {
            assertThat(repository().findByOrganizationIdAndPublicId(org, eventId)).get().satisfies(found -> {
                assertThat(found.getOrganizationId()).isEqualTo(org);
                assertThat(found.getCustomer().getPublicId()).isEqualTo(customer.getPublicId());
                assertThat(found.getStatus()).isEqualTo(CustomerEventStatus.PLANNED);
                assertThat(instant(found.getScheduledAt())).isEqualTo(instant(FROM));
                assertThat(found.getOccurredAt()).isNull();
                assertThat(found.getDescriptor()).isEqualTo("상담");
                assertThat(found.getNote()).isEqualTo("메모");
            });
            return null;
        });
    }

    @Test
    void 없는_이벤트는_조회와_변경_모두_빈_결과이고_변경을_호출하지_않는다() {
        UUID org = UUID.randomUUID();
        AtomicBoolean called = new AtomicBoolean();

        assertThat(find(org, UUID.randomUUID())).isEmpty();
        assertThat(update(org, UUID.randomUUID(), event -> called.set(true))).isEmpty();
        assertThat(called).isFalse();
        assertThat(schedule(org, 10)).isEmpty();
    }

    @Test
    void 다른_조직에서는_이벤트를_조회하거나_바꿀_수_없다() {
        UUID org = UUID.randomUUID();
        UUID otherOrg = UUID.randomUUID();
        User customer = newCustomer(org);
        UUID eventId = plan(org, customer, FROM);
        AtomicBoolean called = new AtomicBoolean();

        assertThat(find(otherOrg, eventId)).isEmpty();
        assertThat(schedule(otherOrg, 10)).isEmpty();
        assertThat(customerSchedule(otherOrg, customer, 10)).isEmpty();
        assertThat(history(otherOrg, customer, 10)).isEmpty();
        assertThat(update(otherOrg, eventId, event -> called.set(true))).isEmpty();
        assertThat(called).isFalse();
        assertThat(schedule(org, 10)).containsExactly(eventId);
    }

    @Test
    void 기간은_시작을_포함하고_끝을_제외한다() {
        UUID org = UUID.randomUUID();
        User customer = newCustomer(org);
        plan(org, customer, FROM.minusNanos(1_000));
        UUID atStart = plan(org, customer, FROM);
        UUID beforeEnd = plan(org, customer, TO.minusNanos(1_000));
        plan(org, customer, TO);

        assertThat(schedule(org, 10)).containsExactly(atStart, beforeEnd);
        assertThat(customerSchedule(org, customer, 10)).containsExactly(atStart, beforeEnd);
    }

    @Test
    void 발생_시각이_있으면_예정_시각_대신_그_시각으로_기간과_순서를_정한다() {
        UUID org = UUID.randomUUID();
        User customer = newCustomer(org);
        UUID planned = plan(org, customer, FROM.plusHours(10));
        UUID movedIn = plan(org, customer, FROM.minusDays(3));
        UUID movedOut = plan(org, customer, FROM.plusHours(5));
        update(org, movedIn, event -> event.occur(FROM.plusHours(9)));
        update(org, movedOut, event -> event.occur(TO.plusHours(1)));
        UUID occurred = save(org, CustomerEvent.createOccurred(customer, FROM.plusHours(11), null, null));

        assertThat(schedule(org, 10)).containsExactly(movedIn, planned, occurred);
        assertThat(customerSchedule(org, customer, 10)).containsExactly(movedIn, planned, occurred);
    }

    @Test
    void 같은_시각의_일정은_모두_나오고_식별자_순으로_정렬되며_개수를_제한한다() {
        UUID org = UUID.randomUUID();
        User customer = newCustomer(org);
        List<UUID> expected = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            expected.add(plan(org, customer, FROM));
        }
        // PostgreSQL uuid는 부호 없는 바이트 순이라 UUID.compareTo가 아니라 문자열 순과 같다
        expected.sort(Comparator.comparing(UUID::toString));

        assertThat(schedule(org, 10)).containsExactlyElementsOf(expected);
        assertThat(schedule(org, 3)).containsExactlyElementsOf(expected.subList(0, 3));
        assertThat(customerSchedule(org, customer, 3)).containsExactlyElementsOf(expected.subList(0, 3));
    }

    @Test
    void 고객별_목록은_그_고객의_이벤트만_돌려준다() {
        UUID org = UUID.randomUUID();
        User customer = newCustomer(org);
        User other = newCustomer(org);
        UUID own = plan(org, customer, FROM);
        UUID others = plan(org, other, FROM.plusHours(1));

        assertThat(customerSchedule(org, customer, 10)).containsExactly(own);
        assertThat(history(org, customer, 10)).containsExactly(own);
        assertThat(schedule(org, 10)).containsExactly(own, others);
    }

    @Test
    void 고객_이력은_일정_시각과_관계없이_최근_등록순이며_개수를_제한한다() {
        UUID org = UUID.randomUUID();
        User customer = newCustomer(org);
        UUID first = plan(org, customer, FROM.plusDays(30));
        UUID second = plan(org, customer, FROM.minusDays(30));
        UUID third = plan(org, customer, FROM);
        // 변경해도 등록순은 바뀌지 않는다
        update(org, first, event -> event.updateNote("수정"));

        assertThat(history(org, customer, 10)).containsExactly(third, second, first);
        assertThat(history(org, customer, 2)).containsExactly(third, second);
    }

    @Test
    void 취소한_이벤트도_목록에_남는다() {
        UUID org = UUID.randomUUID();
        User customer = newCustomer(org);
        UUID eventId = plan(org, customer, FROM);
        update(org, eventId, CustomerEvent::cancel);

        assertThat(find(org, eventId)).get()
                .extracting(CustomerEvent::getStatus).isEqualTo(CustomerEventStatus.CANCELLED);
        assertThat(schedule(org, 10)).containsExactly(eventId);
        assertThat(history(org, customer, 10)).containsExactly(eventId);
    }

    @Test
    void 삭제된_고객의_고객별_목록은_비어_있다() {
        UUID org = UUID.randomUUID();
        User customer = newCustomer(org);
        plan(org, customer, FROM);
        deleteCustomer(customer);

        assertThat(customerSchedule(org, customer, 10)).isEmpty();
        assertThat(history(org, customer, 10)).isEmpty();
    }

    @Test
    void 변경한_내용이_반환되고_저장된다() {
        UUID org = UUID.randomUUID();
        UUID eventId = plan(org, newCustomer(org), FROM);

        Optional<CustomerEvent> updated = update(org, eventId, event -> {
            event.reschedule(FROM.plusHours(2));
            event.updateDescriptor("재상담");
            event.updateNote(null);
        });

        assertThat(updated).get().extracting(CustomerEvent::getDescriptor).isEqualTo("재상담");
        assertThat(find(org, eventId)).get().satisfies(found -> {
            assertThat(instant(found.getScheduledAt())).isEqualTo(instant(FROM.plusHours(2)));
            assertThat(found.getDescriptor()).isEqualTo("재상담");
            assertThat(found.getNote()).isNull();
        });
    }

    @Test
    void 변경_중_실패하면_앞서_바꾼_내용도_저장되지_않는다() {
        UUID org = UUID.randomUUID();
        UUID eventId = plan(org, newCustomer(org), FROM);

        assertThatThrownBy(() -> update(org, eventId, event -> {
            event.updateNote("저장되면 안 됨");
            event.updateOccurredAt(FROM);
        })).isInstanceOfSatisfying(CustomException.class, e ->
                assertThat(e.getExceptionStatus()).isEqualTo(ExceptionStatus.INVALID_CUSTOMER_EVENT_TRANSITION));

        assertThat(find(org, eventId)).get().extracting(CustomerEvent::getNote).isEqualTo("메모");
    }

    @Test
    void 완료와_취소를_동시에_하면_하나만_성공한다() throws Exception {
        UUID org = UUID.randomUUID();
        User customer = newCustomer(org);
        for (int round = 0; round < 10; round++) {
            UUID eventId = plan(org, customer, FROM);

            List<String> outcomes = concurrently(org, eventId,
                    event -> event.occur(FROM.plusHours(1)), CustomerEvent::cancel);

            assertThat(outcomes).containsExactlyInAnyOrder("성공", "INVALID_CUSTOMER_EVENT_TRANSITION");
            assertThat(find(org, eventId)).get().extracting(CustomerEvent::getStatus)
                    .isEqualTo(outcomes.get(0).equals("성공")
                            ? CustomerEventStatus.OCCURRED : CustomerEventStatus.CANCELLED);
        }
    }

    @Test
    void 서로_다른_항목을_동시에_바꿔도_둘_다_남는다() throws Exception {
        UUID org = UUID.randomUUID();
        User customer = newCustomer(org);
        for (int round = 0; round < 10; round++) {
            UUID eventId = plan(org, customer, FROM);

            assertThat(concurrently(org, eventId,
                    event -> event.updateDescriptor("새 제목"), event -> event.updateNote("새 메모")))
                    .containsExactly("성공", "성공");
            assertThat(find(org, eventId)).get().satisfies(found -> {
                assertThat(found.getDescriptor()).isEqualTo("새 제목");
                assertThat(found.getNote()).isEqualTo("새 메모");
            });
        }
    }

    @Test
    void 같은_키와_같은_요청은_새로_만들지_않고_현재_상태를_돌려준다() {
        UUID org = UUID.randomUUID();
        User customer = newCustomer(org);
        IdempotencyScope scope = scope(org, "replay");
        UUID eventId = create(scope, "요청", () -> CustomerEvent.createPlanned(customer, FROM, "상담", "메모"))
                .orElseThrow().getPublicId();
        update(org, eventId, CustomerEvent::cancel);

        assertThat(create(scope, "요청", () -> CustomerEvent.createPlanned(customer, FROM, "상담", "메모")))
                .get().satisfies(replayed -> {
                    assertThat(replayed.getPublicId()).isEqualTo(eventId);
                    assertThat(replayed.getStatus()).isEqualTo(CustomerEventStatus.CANCELLED);
                    assertThat(replayed.getCustomer().getPublicId()).isEqualTo(customer.getPublicId());
                });
        assertThat(schedule(org, 10)).containsExactly(eventId);
    }

    @Test
    void 같은_키와_다른_요청은_거절하고_아무것도_만들지_않는다() {
        UUID org = UUID.randomUUID();
        User customer = newCustomer(org);
        IdempotencyScope scope = scope(org, "reused");
        UUID eventId = create(scope, "요청", () -> CustomerEvent.createPlanned(customer, FROM, "상담", "메모"))
                .orElseThrow().getPublicId();

        assertThatThrownBy(() -> create(scope, "다른 요청",
                () -> CustomerEvent.createPlanned(customer, FROM, "다른 상담", null)))
                .isInstanceOf(IdempotencyKeyReusedException.class);

        assertThat(schedule(org, 10)).containsExactly(eventId);
        assertThat(find(org, eventId)).get().extracting(CustomerEvent::getDescriptor).isEqualTo("상담");
    }

    @Test
    void 조직이나_매니저가_다르면_같은_키도_서로_독립이다() {
        UUID org = UUID.randomUUID();
        UUID otherOrg = UUID.randomUUID();
        User customer = newCustomer(org);
        User otherCustomer = newCustomer(otherOrg);
        IdempotencyScope otherManager = IdempotencyScope.of(
                org, UUID.randomUUID(), IdempotencyOperation.CUSTOMER_EVENT_CREATE, "shared");

        UUID first = create(scope(org, "shared"), "요청",
                () -> CustomerEvent.createPlanned(customer, FROM, null, null)).orElseThrow().getPublicId();
        UUID second = create(otherManager, "요청",
                () -> CustomerEvent.createPlanned(customer, FROM.plusHours(1), null, null)).orElseThrow().getPublicId();
        UUID third = create(scope(otherOrg, "shared"), "다른 요청",
                () -> CustomerEvent.createPlanned(otherCustomer, FROM, null, null)).orElseThrow().getPublicId();

        assertThat(schedule(org, 10)).containsExactly(first, second);
        assertThat(schedule(otherOrg, 10)).containsExactly(third);
    }

    @Test
    void 만들다_실패하면_키도_남지_않아_같은_키로_다시_만들_수_있다() {
        UUID org = UUID.randomUUID();
        User customer = newCustomer(org);
        IdempotencyScope scope = scope(org, "retry");

        assertThatThrownBy(() -> create(scope, "요청", () -> {
            throw new CustomException(ExceptionStatus.CUSTOMER_NOT_FOUND);
        })).isInstanceOf(CustomException.class);
        // 저장 단계의 실패: 제목 한도(200자) 초과
        assertThatThrownBy(() -> create(scope, "요청",
                () -> CustomerEvent.createPlanned(customer, FROM, "가".repeat(201), null)))
                .isInstanceOf(RuntimeException.class);
        assertThat(schedule(org, 10)).isEmpty();

        UUID eventId = create(scope, "고친 요청",
                () -> CustomerEvent.createPlanned(customer, FROM, "가".repeat(200), null)).orElseThrow().getPublicId();
        assertThat(schedule(org, 10)).containsExactly(eventId);
    }

    @Test
    void 같은_키와_같은_요청이_동시에_와도_한_건만_만들고_모두_같은_이벤트를_받는다() throws Exception {
        UUID org = UUID.randomUUID();
        User customer = newCustomer(org);
        for (int round = 0; round < 10; round++) {
            List<String> outcomes = createConcurrently(org, customer, "same-" + round, List.of("요청", "요청", "요청", "요청"));

            assertThat(outcomes.stream().distinct()).hasSize(1).doesNotContain("거절");
            assertThat(history(org, customer, 100)).hasSize(round + 1);
        }
    }

    @Test
    void 같은_키와_다른_요청이_동시에_오면_하나만_만들고_나머지는_거절한다() throws Exception {
        UUID org = UUID.randomUUID();
        User customer = newCustomer(org);
        for (int round = 0; round < 10; round++) {
            List<String> outcomes = createConcurrently(org, customer, "diff-" + round, List.of("가", "나", "다", "라"));

            assertThat(outcomes).filteredOn("거절"::equals).hasSize(3);
            assertThat(history(org, customer, 100)).hasSize(round + 1);
        }
    }

    private List<String> createConcurrently(UUID org, User customer, String key, List<String> requests) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(requests.size());
        try {
            CountDownLatch ready = new CountDownLatch(requests.size());
            CountDownLatch go = new CountDownLatch(1);
            List<Future<String>> futures = new ArrayList<>();
            for (String request : requests) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    try {
                        return create(scope(org, key), request,
                                () -> CustomerEvent.createPlanned(customer, FROM, null, null))
                                .orElseThrow().getPublicId().toString();
                    } catch (IdempotencyKeyReusedException e) {
                        return "거절";
                    }
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            List<String> outcomes = new ArrayList<>();
            for (Future<String> future : futures) {
                outcomes.add(future.get(30, TimeUnit.SECONDS));
            }
            return outcomes;
        } finally {
            pool.shutdownNow();
        }
    }

    private List<String> concurrently(
            UUID org, UUID eventId, Consumer<CustomerEvent> first, Consumer<CustomerEvent> second) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<String>> futures = new ArrayList<>();
            for (Consumer<CustomerEvent> change : List.of(first, second)) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    try {
                        return update(org, eventId, change).isPresent() ? "성공" : "없음";
                    } catch (CustomException e) {
                        return e.getExceptionStatus().name();
                    }
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            return List.of(futures.get(0).get(30, TimeUnit.SECONDS), futures.get(1).get(30, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
    }
}
