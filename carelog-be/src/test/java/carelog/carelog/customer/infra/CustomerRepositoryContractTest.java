package carelog.carelog.customer.infra;

import carelog.carelog.common.idempotency.IdempotencyFingerprint;
import carelog.carelog.common.idempotency.IdempotencyKeyReusedException;
import carelog.carelog.common.idempotency.IdempotencyOperation;
import carelog.carelog.common.idempotency.IdempotencyScope;
import carelog.carelog.common.web.exception.CustomException;
import carelog.carelog.common.web.exception.ExceptionStatus;
import carelog.carelog.customer.domain.CustomerRepository;
import carelog.carelog.user.domain.User;
import carelog.carelog.user.domain.UserRole;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

/**
 * CustomerRepository 포트 계약 테스트. 저장소 구현은 이 추상 클래스를 상속하고 훅만 제공한다.
 * 저장소 호출마다 확정되며, 테스트마다 새 조직을 써서 서로 섞이지 않게 한다. 조직 필터는 걸지 않는다.
 */
abstract class CustomerRepositoryContractTest {

    private static final UUID MANAGER = UUID.fromString("11111111-2222-3333-4444-555555555555");

    protected final UUID org = newOrganization();

    protected abstract CustomerRepository repository();

    /** 고객을 저장할 준비가 된 새 조직. */
    protected abstract UUID newOrganization();

    protected static IdempotencyScope scope(UUID org, String key) {
        return IdempotencyScope.of(org, MANAGER, IdempotencyOperation.CUSTOMER_CREATE, key);
    }

    protected static User customer(UUID org, String name, String memo) {
        User customer = User.builder().name(name).customerMemo(memo).role(UserRole.CUSTOMER).build();
        customer.assignOrganization(org);
        return customer;
    }

    protected Optional<User> create(UUID org, String key, String name, String memo) {
        return createWith(org, key, name, () -> customer(org, name, memo));
    }

    private Optional<User> createWith(UUID org, String key, String request, Supplier<User> newCustomer) {
        return repository().create(scope(org, key),
                IdempotencyFingerprint.calculate(IdempotencyOperation.CUSTOMER_CREATE, request), newCustomer);
    }

    protected UUID save(UUID org, String name, String memo) {
        return create(org, "key-" + UUID.randomUUID(), name, memo).orElseThrow().getPublicId();
    }

    private List<String> names(String text) {
        return repository().findAllByOrganizationIdAndNameContaining(org, text).stream().map(User::getName).toList();
    }

    @Test
    void 저장한_고객을_같은_값으로_돌려준다() {
        UUID id = save(org, "김 고객 😀", "여러 줄\n메모");

        User found = repository().findByOrganizationIdAndPublicId(org, id).orElseThrow();

        assertThat(found.getPublicId()).isEqualTo(id);
        assertThat(found.getOrganizationId()).isEqualTo(org);
        assertThat(found.getRole()).isEqualTo(UserRole.CUSTOMER);
        assertThat(found.getName()).isEqualTo("김 고객 😀");
        assertThat(found.getCustomerMemo()).isEqualTo("여러 줄\n메모");
        assertThat(found.getCreatedAt()).isNotNull();
        assertThat(found.getUpdatedAt()).isNotNull();
    }

    @Test
    void 메모_없음과_빈_메모를_구분한다() {
        UUID none = save(org, "없음", null);
        UUID empty = save(org, "빈 값", "");

        assertThat(repository().findByOrganizationIdAndPublicId(org, none).orElseThrow().getCustomerMemo()).isNull();
        assertThat(repository().findByOrganizationIdAndPublicId(org, empty).orElseThrow().getCustomerMemo()).isEmpty();
    }

    @Test
    void 다른_조직의_고객은_조회와_변경_모두_없는_것으로_본다() {
        UUID other = newOrganization();
        UUID id = save(org, "고객", null);

        assertThat(repository().findByOrganizationIdAndPublicId(other, id)).isEmpty();
        assertThat(repository().findAllByOrganizationId(other)).isEmpty();
        assertThat(repository().findAllByOrganizationIdAndNameContaining(other, "고객")).isEmpty();
        assertThat(repository().update(other, id, customer -> {
            throw new AssertionError("대상이 없으면 부르지 않는다");
        })).isEmpty();
        assertThat(repository().findByOrganizationIdAndPublicId(org, id).orElseThrow().getName()).isEqualTo("고객");
    }

    @Test
    void 목록은_조직의_모든_고객을_돌려준다() {
        List<UUID> ids = List.of(save(org, "가", null), save(org, "나", "메모"), save(org, "가", null));

        assertThat(repository().findAllByOrganizationId(org)).extracting(User::getPublicId)
                .containsExactlyInAnyOrderElementsOf(ids);
    }

    @Test
    void 식별자로_고르면_그_조직의_고른_고객만_돌려준다() {
        UUID first = save(org, "가", "메모");
        UUID second = save(org, "나", null);
        save(org, "고르지 않음", null);
        UUID foreign = save(newOrganization(), "다른 조직", null);

        assertThat(repository().findAllByOrganizationIdAndPublicIds(
                org, Set.of(first, second, foreign, UUID.randomUUID())))
                .extracting(User::getPublicId, User::getName)
                .containsExactlyInAnyOrder(tuple(first, "가"), tuple(second, "나"));
        assertThat(repository().findAllByOrganizationIdAndPublicIds(org, Set.of())).isEmpty();
    }

    @Test
    void 이름_검색은_글자_그대로_부분_일치하고_대소문자를_구분한다() {
        save(org, "Kim 100%", null);
        save(org, "kim_1", null);
        save(org, "이름", "Kim");

        assertThat(names("Kim")).containsExactly("Kim 100%");
        assertThat(names("im")).containsExactlyInAnyOrder("Kim 100%", "kim_1");
        assertThat(names("%")).containsExactly("Kim 100%");
        assertThat(names("_")).containsExactly("kim_1");
        assertThat(names("없는 이름")).isEmpty();
    }

    @Test
    void 변경은_저장되고_건드리지_않은_값은_남는다() {
        UUID id = save(org, "이전", "메모");

        User updated = repository().update(org, id, customer -> customer.updateName("이후")).orElseThrow();

        assertThat(updated.getName()).isEqualTo("이후");
        User found = repository().findByOrganizationIdAndPublicId(org, id).orElseThrow();
        assertThat(found.getName()).isEqualTo("이후");
        assertThat(found.getCustomerMemo()).isEqualTo("메모");
        assertThat(names("이전")).isEmpty();
        assertThat(names("이후")).containsExactly("이후");
    }

    @Test
    void 변경_중_예외가_나면_아무것도_저장하지_않는다() {
        UUID id = save(org, "이전", "메모");

        assertThatThrownBy(() -> repository().update(org, id, customer -> {
            customer.updateName("이후");
            throw new CustomException(ExceptionStatus.INVALID_CUSTOMER_DISPLAY_NAME);
        })).isInstanceOf(CustomException.class);

        assertThat(repository().findByOrganizationIdAndPublicId(org, id).orElseThrow().getName()).isEqualTo("이전");
    }

    @Test
    void 바뀐_내용이_없으면_수정_시각이_그대로다() {
        UUID id = save(org, "고객", "메모");
        User before = repository().findByOrganizationIdAndPublicId(org, id).orElseThrow();

        repository().update(org, id, customer -> customer.updateName("고객"));

        assertThat(repository().findByOrganizationIdAndPublicId(org, id).orElseThrow().getUpdatedAt().toInstant())
                .isEqualTo(before.getUpdatedAt().toInstant());
    }

    @Test
    void 같은_키를_다시_보내면_새로_만들지_않고_현재_상태를_돌려준다() {
        UUID id = create(org, "key-1", "고객", "메모").orElseThrow().getPublicId();
        repository().update(org, id, customer -> customer.updateCustomerMemo("바뀐 메모"));

        User replayed = createWith(org, "key-1", "고객", () -> {
            throw new AssertionError("이미 만든 고객이 있으면 부르지 않는다");
        }).orElseThrow();

        assertThat(replayed.getPublicId()).isEqualTo(id);
        assertThat(replayed.getCustomerMemo()).isEqualTo("바뀐 메모");
        assertThat(repository().findAllByOrganizationId(org)).hasSize(1);
    }

    @Test
    void 같은_키를_다른_내용으로_쓰면_거절한다() {
        create(org, "key-1", "고객", null);

        assertThatThrownBy(() -> create(org, "key-1", "다른 고객", null))
                .isInstanceOf(IdempotencyKeyReusedException.class);
        assertThat(repository().findAllByOrganizationId(org)).hasSize(1);
    }

    @Test
    void 같은_키라도_조직이_다르면_따로_만든다() {
        UUID other = newOrganization();

        UUID first = create(org, "key-1", "고객", null).orElseThrow().getPublicId();
        UUID second = create(other, "key-1", "고객", null).orElseThrow().getPublicId();

        assertThat(first).isNotEqualTo(second);
    }

    @Test
    void 생성이_실패하면_키가_남지_않아_다시_만들_수_있다() {
        assertThatThrownBy(() -> createWith(org, "key-1", "고객", () -> {
            throw new CustomException(ExceptionStatus.INVALID_CUSTOMER_DISPLAY_NAME);
        })).isInstanceOf(CustomException.class);

        assertThat(create(org, "key-1", "고객", null)).isPresent();
    }

    @Test
    void 같은_키의_동시_생성은_고객을_하나만_남긴다() throws Exception {
        int threads = 5;
        AtomicInteger order = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        try {
            List<Future<UUID>> results = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                results.add(executor.submit(() -> {
                    start.await();
                    return create(org, "key-1", "고객", "메모 " + order.incrementAndGet())
                            .orElseThrow().getPublicId();
                }));
            }
            start.countDown();
            List<UUID> ids = new ArrayList<>();
            for (Future<UUID> result : results) {
                ids.add(result.get(30, TimeUnit.SECONDS));
            }
            assertThat(ids).containsOnly(ids.get(0));
        } finally {
            executor.shutdownNow();
        }
        assertThat(repository().findAllByOrganizationId(org)).hasSize(1);
    }
}
