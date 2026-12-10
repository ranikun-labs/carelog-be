package carelog.carelog.auth.app.port;

import java.util.UUID;

/**
 * 로그인·refresh 시점에 Account가 활성 상태인지 확인하는 경계(RPL-452).
 * 존재하지 않는 계정과 비활성 계정을 같은 결과(false)로 돌려준다.
 */
public interface AccountStatusPort {

    boolean isActive(UUID accountId);
}
