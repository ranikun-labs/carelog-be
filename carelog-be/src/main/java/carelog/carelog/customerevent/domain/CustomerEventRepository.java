package carelog.carelog.customerevent.domain;

import carelog.carelog.common.idempotency.IdempotencyScope;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * 고객 이벤트(일정) 저장소 포트. 서비스가 실제로 쓰는 동작만 노출한다.
 * Spring Data 타입과 잠금·더티 체킹 같은 JPA 개념은 노출하지 않는다.
 *
 * <p>모든 조회·변경은 인자로 받은 조직의 이벤트만 대상으로 한다. 생성 경로에는 조직 필터(TenantAspect)가
 * 걸리지 않으므로 구현은 필터 유무와 관계없이 조직 조건을 직접 지켜야 한다.
 *
 * <p>일정의 기준 시각은 실제 발생 시각이고, 없으면 예정 시각이다. 취소된 이벤트도 목록에 포함한다.
 */
public interface CustomerEventRepository {

    /**
     * 멱등 키 범위 안에서 이벤트를 한 번만 만든다. 이벤트와 생성 멱등 기록은 함께 확정되거나 함께 남지 않는다.
     * 저장된 이벤트의 변경은 {@link #update}만 쓴다. 이 메서드가 확정까지 책임지므로 바깥 트랜잭션 안에서 부르지 않는다.
     *
     * <ul>
     *   <li>처음 보는 키: newEvent로 만든 이벤트를 저장해 돌려준다. newEvent가 예외를 던지면 아무것도 남기지 않는다.</li>
     *   <li>같은 키, 같은 요청: 새로 저장하지 않고 이미 만든 이벤트의 현재 상태를 돌려준다. 동시 요청도 같다.</li>
     *   <li>같은 키, 다른 요청: {@link carelog.carelog.common.idempotency.IdempotencyKeyReusedException}</li>
     * </ul>
     *
     * @return 만든(또는 이미 만들었던) 이벤트. 이미 만들었던 이벤트가 사라졌으면 빈 결과
     */
    Optional<CustomerEvent> create(IdempotencyScope scope, String requestFingerprint, Supplier<CustomerEvent> newEvent);

    Optional<CustomerEvent> findByOrganizationIdAndPublicId(UUID organizationId, UUID publicId);

    /**
     * 이벤트 하나를 최신 상태로 읽어 바꾸고 저장한다. 같은 이벤트의 동시 변경은 하나씩 차례로 적용된다.
     * 동시 변경과 겹치면 최신 상태로 change를 다시 호출할 수 있으므로, change는 이벤트만 바꾸고 다른 부수 효과를 두지 않는다.
     * change는 재시도 때 여러 번 불릴 수 있다. 콜백 안에서 외부 호출이나 다른 저장을 하지 않는다.
     * 대상이 없으면 change를 호출하지 않는다. change가 예외를 던지면 저장하지 않고 그대로 전달한다.
     *
     * @return 바뀐 이벤트. 해당 조직에 없으면 빈 결과
     */
    Optional<CustomerEvent> update(UUID organizationId, UUID publicId, Consumer<CustomerEvent> change);

    /** 기준 시각이 from 이상 to 미만인 이벤트를 기준 시각, publicId 순으로 최대 limit건 돌려준다. */
    List<CustomerEvent> findSchedule(UUID organizationId, OffsetDateTime from, OffsetDateTime to, int limit);

    /** {@link #findSchedule}과 같되 한 고객의 이벤트만 돌려준다. */
    List<CustomerEvent> findCustomerSchedule(
            UUID organizationId, UUID customerPublicId, OffsetDateTime from, OffsetDateTime to, int limit);

    /** 한 고객의 이벤트를 최근 등록순으로 최대 limit건 돌려준다. */
    List<CustomerEvent> findCustomerHistory(UUID organizationId, UUID customerPublicId, int limit);
}
