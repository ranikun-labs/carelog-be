package carelog.carelog.relation.infra;

import carelog.carelog.common.web.exception.CustomException;
import carelog.carelog.common.web.exception.ExceptionStatus;
import carelog.carelog.relation.domain.Relation;
import carelog.carelog.relation.domain.RelationRepository;
import carelog.carelog.relation.domain.RelationStatus;
import carelog.carelog.user.domain.User;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * RelationRepository 포트 계약 테스트. 저장소 구현은 이 추상 클래스를 상속하고 훅만 제공한다.
 *
 * <p>동시 생성을 검증하려면 데이터가 실제로 확정돼야 하므로 테스트 단위 트랜잭션을 쓰지 않는다.
 * 저장소 호출은 모두 {@link #inOrganization}으로 감싸 매번 확정하고, 테스트마다 새 조직을 써서 서로 섞이지 않게 한다.
 *
 * <p>목록 순서는 현재 제품 동작에 없으므로 계약에 넣지 않는다.
 */
public abstract class RelationRepositoryContractTest {

    protected abstract RelationRepository repository();

    protected abstract User newManager(UUID organizationId);

    protected abstract User newCustomer(UUID organizationId);

    protected abstract void deleteCustomer(User customer);

    /** 해당 조직으로 작업을 실행하고 결과를 확정한다. 예외가 나면 되돌리고 그대로 던진다. 여러 스레드에서 호출된다. */
    protected abstract <T> T inOrganization(UUID organizationId, Supplier<T> work);

    private Optional<Relation> create(UUID org, User manager, User customer) {
        return inOrganization(org, () -> {
            Relation relation = Relation.create(manager, customer);
            relation.assignOrganization(org);
            return repository().createIfAbsent(relation);
        });
    }

    private Optional<Relation> find(UUID org, UUID publicId) {
        return inOrganization(org, () -> repository().findByPublicId(publicId));
    }

    private List<UUID> listIds(UUID org, User manager) {
        return inOrganization(org, () -> repository().findAllByOrganizationIdAndManager(org, manager).stream()
                .map(Relation::getPublicId).toList());
    }

    @Test
    void 만든_관계는_식별자와_쌍으로_조회된다() {
        UUID org = UUID.randomUUID();
        User manager = newManager(org);
        User customer = newCustomer(org);
        Relation saved = create(org, manager, customer).orElseThrow();

        inOrganization(org, () -> {
            assertThat(repository().findByPublicId(saved.getPublicId())).get().satisfies(found -> {
                assertThat(found.getManager().getPublicId()).isEqualTo(manager.getPublicId());
                assertThat(found.getCustomer().getPublicId()).isEqualTo(customer.getPublicId());
                assertThat(found.getStatus()).isEqualTo(RelationStatus.ACTIVE);
                assertThat(found.getOrganizationId()).isEqualTo(org);
            });
            assertThat(repository().findByManagerAndCustomer(manager, customer)).get()
                    .extracting(Relation::getPublicId).isEqualTo(saved.getPublicId());
            return null;
        });
    }

    @Test
    void 없는_관계는_빈_결과다() {
        UUID org = UUID.randomUUID();
        User manager = newManager(org);
        User customer = newCustomer(org);

        assertThat(find(org, UUID.randomUUID())).isEmpty();
        assertThat(inOrganization(org, () -> repository().findByManagerAndCustomer(manager, customer))).isEmpty();
        assertThat(listIds(org, manager)).isEmpty();
    }

    @Test
    void 같은_쌍을_다시_만들면_빈_결과이고_기존_관계는_그대로다() {
        UUID org = UUID.randomUUID();
        User manager = newManager(org);
        User customer = newCustomer(org);
        Relation first = create(org, manager, customer).orElseThrow();

        assertThat(create(org, manager, customer)).isEmpty();
        assertThat(listIds(org, manager)).containsExactly(first.getPublicId());
    }

    @Test
    void 삭제된_고객과는_관계를_만들_수_없다() {
        UUID org = UUID.randomUUID();
        User manager = newManager(org);
        User customer = newCustomer(org);
        deleteCustomer(customer);

        assertThatThrownBy(() -> create(org, manager, customer))
                .isInstanceOfSatisfying(CustomException.class,
                        e -> assertThat(e.getExceptionStatus()).isEqualTo(ExceptionStatus.USER_NOT_FOUND));
        assertThat(listIds(org, manager)).isEmpty();
    }

    @Test
    void 목록은_해당_담당자의_관계만_돌려준다() {
        UUID org = UUID.randomUUID();
        User manager = newManager(org);
        User other = newManager(org);
        Relation r1 = create(org, manager, newCustomer(org)).orElseThrow();
        Relation r2 = create(org, manager, newCustomer(org)).orElseThrow();
        create(org, other, newCustomer(org)).orElseThrow();

        assertThat(listIds(org, manager)).containsExactlyInAnyOrder(r1.getPublicId(), r2.getPublicId());
    }

    @Test
    void 다른_조직에서는_관계가_보이지_않는다() {
        UUID org = UUID.randomUUID();
        UUID otherOrg = UUID.randomUUID();
        User manager = newManager(org);
        User customer = newCustomer(org);
        Relation saved = create(org, manager, customer).orElseThrow();

        assertThat(find(otherOrg, saved.getPublicId())).isEmpty();
        assertThat(inOrganization(otherOrg, () -> repository().findByManagerAndCustomer(manager, customer))).isEmpty();
        assertThat(listIds(otherOrg, manager)).isEmpty();
    }

    @Test
    void 바꾼_상태가_저장된다() {
        UUID org = UUID.randomUUID();
        Relation saved = create(org, newManager(org), newCustomer(org)).orElseThrow();

        inOrganization(org, () -> {
            Relation relation = repository().findByPublicId(saved.getPublicId()).orElseThrow();
            relation.updateStatus(RelationStatus.TERMINATED);
            return repository().update(relation).getStatus();
        });

        assertThat(find(org, saved.getPublicId())).get()
                .extracting(Relation::getStatus).isEqualTo(RelationStatus.TERMINATED);
    }

    @Test
    void 삭제한_관계는_조회되지_않고_같은_쌍을_다시_만들_수_있다() {
        UUID org = UUID.randomUUID();
        User manager = newManager(org);
        User customer = newCustomer(org);
        Relation first = create(org, manager, customer).orElseThrow();

        inOrganization(org, () -> {
            repository().delete(repository().findByPublicId(first.getPublicId()).orElseThrow());
            return null;
        });

        assertThat(find(org, first.getPublicId())).isEmpty();
        assertThat(listIds(org, manager)).isEmpty();
        Relation second = create(org, manager, customer).orElseThrow();
        assertThat(listIds(org, manager)).containsExactly(second.getPublicId());
    }

    @Test
    void 같은_쌍을_동시에_만들면_하나만_저장된다() throws Exception {
        UUID org = UUID.randomUUID();
        User manager = newManager(org);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 10; round++) {
                User customer = newCustomer(org);
                CountDownLatch ready = new CountDownLatch(2);
                CountDownLatch go = new CountDownLatch(1);
                List<Future<Boolean>> results = new ArrayList<>();
                for (int i = 0; i < 2; i++) {
                    results.add(pool.submit(() -> {
                        ready.countDown();
                        go.await();
                        return create(org, manager, customer).isPresent();
                    }));
                }
                assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
                go.countDown();

                assertThat(List.of(results.get(0).get(30, TimeUnit.SECONDS), results.get(1).get(30, TimeUnit.SECONDS)))
                        .containsExactlyInAnyOrder(true, false);
                assertThat(listIds(org, manager)).hasSize(round + 1);
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
