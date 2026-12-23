package carelog.carelog.common.crypto;

import java.util.UUID;
import java.util.function.Supplier;

/**
 * 감싼 조직 키를 보관하는 포트. 키를 찾지 못하면 빈 값을 돌려주지 않고 {@link OrganizationKeyException}으로 이유를 알린다.
 */
interface OrganizationKeyStore {

    /** 새로 암호화할 때 쓰는 키. */
    WrappedDataKey getActive(UUID organizationId);

    /** 암호문에 적힌 키 ID의 키. 교체된 이전 키도 찾는다. */
    WrappedDataKey get(UUID organizationId, KeyId keyId);

    /**
     * 조직의 첫 키를 만든다. 이미 있으면 그 키를 돌려준다. 동시에 불려도 모두 같은 키를 받는다.
     * 키를 잃은 것으로 보이면 만들지 않고 실패한다.
     *
     * @param newKey 새 키를 만드는 함수. 필요할 때만 부르고, 경쟁에서 지면 결과를 버린다
     */
    WrappedDataKey getOrCreateFirst(UUID organizationId, Supplier<WrappedDataKey> newKey);
}
