package carelog.carelog.organization.domain;

import carelog.carelog.common.crypto.KeyId;

import java.util.Optional;
import java.util.UUID;

/**
 * 조직 항목을 보관하는 포트. 조직 항목의 첫 키 ID는 "이 조직의 키를 만든 적이 있다"는 표시다.
 * 키 보관 표와 다른 표에 두며, 키를 교체해도 바꾸지 않는다.
 */
public interface OrganizationRepository {

    /** 조직 항목이 없으면 빈 값. 방금 쓴 내용도 보이도록 강한 일관성으로 읽는다. */
    Optional<Organization> find(UUID organizationId);

    /**
     * 첫 키 ID가 아직 없을 때만 기록한다. 조직 항목을 새로 만들지는 않는다.
     *
     * @return 저장소에 남은 첫 키 ID. 다른 요청이 먼저 기록했으면 그 값이다
     */
    KeyId recordFirstKeyId(UUID organizationId, KeyId keyId);

    /** @param firstKeyId 키를 만든 기록이 없으면 null */
    record Organization(UUID organizationId, KeyId firstKeyId) {
    }
}
