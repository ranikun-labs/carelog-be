package carelog.carelog.user.app.projection;

import carelog.carelog.user.app.projection.ExternalManagerProjectionService.Projection;
import carelog.carelog.user.app.projection.ExternalManagerProjectionService.ProjectionConflictException;

import java.util.UUID;

/**
 * 외부 계정의 매니저와 최초 등록 영수증을 함께 저장하는 포트.
 *
 * <ul>
 *   <li>매니저와 영수증은 둘 다 저장되거나 둘 다 저장되지 않는다. 트랜잭션은 구현이 관리한다.</li>
 *   <li>같은 계정을 최초 등록과 같은 값으로 다시 보내면 처음 결과를 돌려준다. 동시에 보내도 같다.</li>
 *   <li>최초 등록과 값이 다르거나, 삭제된 매니저의 계정이면 {@link ProjectionConflictException}으로 거부한다.</li>
 * </ul>
 */
public interface ExternalManagerProjectionStore {

    Projection project(UUID externalAccountId, String userId, String email, String name);
}
