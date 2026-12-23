package carelog.carelog.user.app.projection;

import carelog.carelog.user.app.projection.ExternalManagerProjectionService.Projection;
import carelog.carelog.user.app.projection.ExternalManagerProjectionService.ProjectionConflictException;
import carelog.carelog.user.domain.User;

import java.util.Optional;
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

    /**
     * 로그인한 계정의 매니저. 다른 조직이거나, 삭제됐거나, 가입을 마치지 않았으면 빈 값이다. 가장 최근에 확정된 상태를 읽는다.
     *
     * <p>매니저인지 확인하고 다른 데이터와 잇는 데만 쓴다. 저장소에 따라 이름, 이메일 같은 값은 비어 있다.
     * PostgreSQL 구현은 외부 계정으로 바뀌지 않은 로컬 계정도 찾는다.
     */
    Optional<User> findManagerByAccountId(UUID organizationId, UUID accountId);

    /**
     * 조직을 아직 모르는 로그인 단계에서 계정으로 찾는다. 조직, 역할, 공개 ID를 정할 때만 쓴다.
     * 조직을 아는 요청은 {@link #findManagerByAccountId}를 쓴다.
     *
     * <p>삭제됐거나 가입을 마치지 않았으면 빈 값이다. 읽지 못했거나 저장된 값이 어긋나면 빈 값이 아니라 예외다.
     * 돌려주는 값의 제한과 로컬 계정 처리는 {@link #findManagerByAccountId}와 같다.
     */
    Optional<User> findForSignIn(UUID accountId);

    /** 공개 ID로 찾은 매니저. 조직과 삭제 조건, 돌려주는 값의 제한은 {@link #findManagerByAccountId}와 같다. */
    Optional<User> findManagerByPublicId(UUID organizationId, UUID publicId);

    /**
     * 로그인 ID가 본인 것일 때만 본인 정보를 돌려준다. 남의 것이거나 없는 값이면 똑같이 빈 값이다.
     * 저장된 값을 풀지 못하면 빈 값이 아니라 예외다.
     */
    Optional<User> findOwnProfileByUserId(Requester requester, String userId);

    /**
     * 이메일이 본인 것일 때만 본인 정보를 돌려준다. 나머지는 {@link #findOwnProfileByUserId}와 같다.
     * DynamoDB 구현은 로그인 ID를 저장하지 않으므로 {@code userId}가 비어 있다.
     */
    Optional<User> findOwnProfileByEmail(Requester requester, String email);

    /** 공개 ID가 본인 것일 때만 본인 정보를 돌려준다. 나머지는 {@link #findOwnProfileByEmail}과 같다. */
    Optional<User> findOwnProfile(Requester requester, UUID publicId);

    /** 본인 계정을 논리 삭제한다. 이미 탈퇴했거나 본인이 아니면 {@link Withdrawal#NOT_FOUND}다. */
    Withdrawal withdraw(Requester requester, UUID publicId);

    /** 로그인한 사람. 확인되지 않은 요청이면 값이 비어 있을 수 있고, 그때는 누구의 본인도 아니다. */
    record Requester(UUID organizationId, UUID accountId, UUID publicId) {}

    enum Withdrawal { WITHDRAWN, NOT_FOUND, NOT_A_MANAGER }
}
