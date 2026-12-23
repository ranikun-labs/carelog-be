package carelog.carelog.customerevent.domain;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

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

    /** 새 이벤트를 저장한다. 저장된 이벤트의 변경은 {@link #update}만 쓴다. */
    CustomerEvent save(CustomerEvent event);

    Optional<CustomerEvent> findByOrganizationIdAndPublicId(UUID organizationId, UUID publicId);

    /**
     * 이벤트 하나를 최신 상태로 읽어 바꾸고 저장한다. 같은 이벤트의 동시 변경은 하나씩 차례로 적용된다.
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
