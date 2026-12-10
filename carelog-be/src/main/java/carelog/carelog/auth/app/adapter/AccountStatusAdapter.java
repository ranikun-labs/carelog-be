package carelog.carelog.auth.app.adapter;

import carelog.carelog.auth.app.port.AccountStatusPort;
import carelog.carelog.identity.domain.AccountStatus;
import carelog.carelog.identity.domain.PlatformAccountRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** {@link AccountStatusPort}의 Identity 구현. PlatformAccount.status(ACTIVE 여부)를 본다. */
@Component
@RequiredArgsConstructor
public class AccountStatusAdapter implements AccountStatusPort {

    private final PlatformAccountRepository platformAccountRepository;

    @Override
    public boolean isActive(UUID accountId) {
        return platformAccountRepository.findById(accountId)
                .map(account -> account.getStatus() == AccountStatus.ACTIVE)
                .orElse(false);
    }
}
