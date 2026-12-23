package carelog.carelog.common.crypto;

import java.util.UUID;

/**
 * 조직 키를 만들고 감싸고 푸는 포트. 감싼 키는 조직과 키 ID에 묶여, 다른 조직이나 다른 키 ID로는 풀리지 않는다.
 *
 * <p>{@link #create}는 부를 때마다 새 키를 만든다. 키를 찾지 못했을 때 대신 부르면 안 된다.
 */
public interface DataKeyWrapper {

    WrappedDataKey create(UUID organizationId);

    OrganizationKey unwrap(WrappedDataKey wrappedKey);
}
