package carelog.carelog.auth.app.adapter;

import carelog.carelog.auth.app.port.CRMIdentityClaims;
import carelog.carelog.auth.app.port.CRMIdentityProjectionPort;
import carelog.carelog.common.web.exception.CustomException;
import carelog.carelog.common.web.exception.ExceptionStatus;
import carelog.carelog.user.app.projection.ExternalManagerProjectionStore;
import carelog.carelog.user.domain.User;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.UUID;

/**
 * {@link CRMIdentityProjectionPort}의 Legacy 구현.
 *
 * <p>{@link ExternalManagerProjectionStore} 조회 결과({@link User})에서 organizationId/role/publicId
 * 세 필드만 뽑아 {@link CRMIdentityClaims}로 변환한다. {@link User} Entity 자체는
 * Port 반환 타입으로 노출하지 않는다.
 *
 * <p>계정 ID 전용 조회를 쓴다. 로컬 MANAGER는 accountId==publicId가 성립하지만 그 사실에 기대지 않는다.
 * 삭제된 외부 계정을 로컬 계정으로 해석하지 않는 규칙은 저장소 구현이 지킨다.
 */
@Component
@RequiredArgsConstructor
public class LegacyCrmIdentityProjectionAdapter implements CRMIdentityProjectionPort {

    private final ExternalManagerProjectionStore managers;

    @Override
    public CRMIdentityClaims getIdentityClaims(UUID accountId) {
        return findIdentityClaims(accountId)
                .orElseThrow(() -> new CustomException(ExceptionStatus.USER_NOT_FOUND));
    }

    @Override
    public Optional<CRMIdentityClaims> findIdentityClaims(UUID accountId) {
        return managers.findForSignIn(accountId).map(this::toClaims);
    }

    private CRMIdentityClaims toClaims(User user) {
        return new CRMIdentityClaims(user.getOrganizationId(), user.getRole().name(), user.getPublicId());
    }
}
