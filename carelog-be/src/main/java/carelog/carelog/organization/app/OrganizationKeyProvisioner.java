package carelog.carelog.organization.app;

import carelog.carelog.common.crypto.KeyId;
import carelog.carelog.common.crypto.OrganizationKey;
import carelog.carelog.common.crypto.OrganizationKeys;
import carelog.carelog.organization.domain.OrganizationRepository;
import carelog.carelog.organization.domain.OrganizationRepository.Organization;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.util.UUID;

/**
 * 조직의 첫 키를 준비한다. 첫 키 ID 기록이 있는 조직에는 새 키를 만들지 않는다.
 * 키를 찾지 못한 상태를 새 키로 덮으면 잃은 사실이 드러나지 않기 때문이다.
 *
 * <p>순서: 조직 항목 확인 → 키 만들기 → 첫 키 ID 기록 → 암호화 시작.
 * 키를 만든 뒤 기록하지 못했으면 다시 부른다. 이미 만든 키를 받아 같은 ID를 기록한다.
 */
@Slf4j
@Service
@ConditionalOnProperty(prefix = "carelog.organization", name = "store", havingValue = "dynamodb")
@RequiredArgsConstructor
public class OrganizationKeyProvisioner {

    private final OrganizationRepository organizations;
    private final OrganizationKeys keys;

    /** 가입을 마치기 전에 부른다. 돌려받은 키는 기록까지 끝난 키이므로 바로 암호화에 쓸 수 있다. */
    public OrganizationKey ensureFirstKey(UUID organizationId) {
        KeyId firstKeyId = find(organizationId).firstKeyId();
        if (firstKeyId != null) {
            return requireIntact(organizationId, firstKeyId);
        }
        OrganizationKey created = keys.createFirst(organizationId);
        KeyId recorded = organizations.recordFirstKeyId(organizationId, created.keyId());
        if (!recorded.equals(created.keyId())) {
            throw failure("기록된 첫 키와 지금 키가 다르다", organizationId);
        }
        return created;
    }

    /** 이미 가입을 마친 조직의 키가 온전한지 확인한다. 어떤 경우에도 키를 만들지 않는다. */
    public void requireExistingKey(UUID organizationId) {
        KeyId firstKeyId = find(organizationId).firstKeyId();
        if (firstKeyId == null) {
            throw failure("가입을 마친 조직에 첫 키 기록이 없다", organizationId);
        }
        requireIntact(organizationId, firstKeyId);
    }

    /** 키를 교체한 뒤에도 첫 키로 쓴 값이 남아 있을 수 있어, 지금 쓰는 키와 기록된 첫 키를 모두 확인한다. */
    private OrganizationKey requireIntact(UUID organizationId, KeyId firstKeyId) {
        OrganizationKey active = keys.active(organizationId);
        keys.byId(organizationId, firstKeyId);
        return active;
    }

    private Organization find(UUID organizationId) {
        return organizations.find(organizationId)
                .orElseThrow(() -> failure("조직 항목이 없다", organizationId));
    }

    private static IllegalStateException failure(String reason, UUID organizationId) {
        log.error("조직 키 준비 실패: reason={}, organizationId={}", reason, organizationId);
        return new IllegalStateException("조직 키 준비 실패: " + reason);
    }
}
