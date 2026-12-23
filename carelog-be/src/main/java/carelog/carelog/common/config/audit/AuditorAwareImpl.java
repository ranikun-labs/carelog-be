package carelog.carelog.common.config.audit;

import carelog.carelog.auth.app.UserPrincipal;
import org.springframework.data.domain.AuditorAware;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetails;

import java.util.Optional;

public class AuditorAwareImpl implements AuditorAware<String> {

    private static final String SYSTEM = "SYSTEM";

    @Override
    public Optional<String> getCurrentAuditor() {
        try {
            Authentication authentication = SecurityContextHolder.getContext().getAuthentication();

            if (authentication == null || !authentication.isAuthenticated()) {
                return Optional.of(SYSTEM);
            }

            Object principal = authentication.getPrincipal();

            // 로그인 ID는 이메일일 수 있어 작성자로 남기지 않는다. 계정 ID가 없으면 SYSTEM이다.
            if (principal instanceof UserPrincipal userPrincipal) {
                return Optional.of(userPrincipal.getAccountId() == null
                        ? SYSTEM : userPrincipal.getAccountId().toString());
            }

            if (principal instanceof UserDetails userDetails) {
                String username = userDetails.getUsername();
                return Optional.ofNullable(username)
                        .filter(s -> !s.isBlank())
                        .or(() -> Optional.of(SYSTEM));
            }

            if (principal instanceof String s) {
                if (s.isBlank() || "anonymousUser".equalsIgnoreCase(s)) {
                    return Optional.of(SYSTEM);
                }
                return Optional.of(s);
            }
        } catch (Exception ignored) {
            // Fall through to default SYSTEM user
        }

        return Optional.of(SYSTEM);
    }
}