package carelog.carelog.customer.domain;

import carelog.carelog.common.idempotency.IdempotencyKeyReusedException;
import carelog.carelog.common.idempotency.IdempotencyScope;
import carelog.carelog.user.domain.User;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * 고객 저장소 포트. 저장소 기술(JPA, DynamoDB)과 무관하게 아래 규칙을 지킨다.
 *
 * <ul>
 *   <li>모든 조회·변경은 조직 조건을 포함한다. 다른 조직의 고객, 삭제된 고객, 고객이 아닌 사용자는 없는 것으로 본다.</li>
 *   <li>돌려받은 고객 객체를 고쳐도 저장되지 않는다고 가정한다. 변경은 {@link #update}로만 한다.</li>
 *   <li>목록 순서는 정하지 않는다.</li>
 * </ul>
 */
public interface CustomerRepository {

    /**
     * 고객과 멱등 기록을 함께 저장한다. 둘 다 남거나 둘 다 남지 않는다. 확정은 이 메서드가 책임진다.
     *
     * <p>같은 범위의 기록이 이미 있으면 newCustomer를 저장하지 않고 그때 만든 고객의 현재 상태를 돌려준다.
     * 그 고객이 지금 없으면 빈 값이다.
     *
     * @param newCustomer 저장할 고객. 조직은 scope의 조직과 같아야 한다.
     * @throws IdempotencyKeyReusedException 같은 키를 다른 요청 내용으로 다시 쓴 경우
     */
    Optional<User> create(IdempotencyScope scope, String requestFingerprint, Supplier<User> newCustomer);

    Optional<User> findByOrganizationIdAndPublicId(UUID organizationId, UUID publicId);

    List<User> findAllByOrganizationId(UUID organizationId);

    /** 식별자로 고른 고객. 없는 고객은 결과에서 빠진다. 고르지 않은 고객은 읽지 않는다. */
    List<User> findAllByOrganizationIdAndPublicIds(UUID organizationId, Set<UUID> publicIds);

    /** 이름에 text가 그대로 들어 있는 고객. 대소문자를 구분하고 특수 문자({@code %}, {@code _})도 글자로 본다. */
    List<User> findAllByOrganizationIdAndNameContaining(UUID organizationId, String text);

    /**
     * 현재 상태에 change를 적용해 저장하고 결과를 돌려준다. 대상이 없으면 change를 부르지 않고 빈 값이다.
     * change가 예외를 던지면 아무것도 저장하지 않는다. 구현에 따라 change가 여러 번 불릴 수 있다.
     * 콜백 안에서 외부 호출이나 다른 저장을 하지 않는다.
     */
    Optional<User> update(UUID organizationId, UUID publicId, Consumer<User> change);
}
