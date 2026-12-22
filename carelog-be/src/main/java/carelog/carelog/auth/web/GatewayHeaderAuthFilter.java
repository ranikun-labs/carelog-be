package carelog.carelog.auth.web;

import carelog.carelog.auth.app.*;
import carelog.carelog.user.domain.UserRole;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import lombok.*;
import lombok.extern.slf4j.*;
import org.springframework.security.authentication.*;
import org.springframework.security.core.context.*;
import org.springframework.web.filter.*;

import java.io.*;
import java.util.*;

@Slf4j
@RequiredArgsConstructor
public class GatewayHeaderAuthFilter extends OncePerRequestFilter {

    private final String internalSecret;

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return "OPTIONS".equalsIgnoreCase(request.getMethod()) && !isCustomerRole(request.getHeader("X-Role"));
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {

        // X-Gateway-Secret 검증 => 불일치 시 403
        String secret = request.getHeader("X-Gateway-Secret");
        if (secret == null || !secret.equals(internalSecret)) {
            response.sendError(HttpServletResponse.SC_FORBIDDEN, "Forbidden");
            return;
        }

        String role = request.getHeader("X-Role");
        String userId = request.getHeader("X-User-Id");
        boolean hasUserId = userId != null && !userId.isBlank();
        // 향후 공유 항목 조회는 별도 읽기 전용 토큰 경로에서 검증한다.
        // 사용자 ID 없이 CUSTOMER 역할만 전달된 요청도 기존과 같이 차단한다.
        if (hasUserId ? !UserRole.MANAGER.name().equals(role) : isCustomerRole(role)) {
            response.sendError(HttpServletResponse.SC_FORBIDDEN, "Forbidden");
            return;
        }

        // 헤더에서 유저 정보 추출
        String organizationId = request.getHeader("X-Organization-Id");
        String publicId = request.getHeader("X-Public-Id");

        if (hasUserId) {
            if (organizationId == null || publicId == null) {
                response.sendError(HttpServletResponse.SC_FORBIDDEN, "Missing required auth headers");
                return;
            }
            UUID parsedAccountId;
            UUID parsedOrgId;
            UUID parsedPublicId;
            try {
                // X-User-Id는 Identity Foundation B0부터 accountId(UUID)다(과거 loginId 문자열 대체).
                parsedAccountId = UUID.fromString(userId);
                parsedOrgId = UUID.fromString(organizationId);
                parsedPublicId = UUID.fromString(publicId);
            } catch (IllegalArgumentException e) {
                // 헤더 값은 검증되지 않은 문자열이라 남기지 않고, 형식이 틀린 헤더 이름만 남긴다.
                log.warn("Malformed UUID in gateway headers: {}",
                        malformedHeaders(userId, organizationId, publicId));
                response.sendError(HttpServletResponse.SC_FORBIDDEN, "Malformed auth headers");
                return;
            }
            GatewayUserDetails userDetails = new GatewayUserDetails(
                    parsedAccountId,
                    parsedOrgId,
                    role,
                    parsedPublicId
            );

            // SecurityContext에 인증 정보 설정
            UsernamePasswordAuthenticationToken auth =
                    new UsernamePasswordAuthenticationToken(
                            userDetails, null, userDetails.getAuthorities()
                    );
            SecurityContextHolder.getContext().setAuthentication(auth);

            log.debug("Gateway auth set for user: {}", userId);
        }

        filterChain.doFilter(request, response);
    }

    private static List<String> malformedHeaders(String userId, String organizationId, String publicId) {
        List<String> malformed = new ArrayList<>();
        if (!isUuid(userId)) malformed.add("X-User-Id");
        if (!isUuid(organizationId)) malformed.add("X-Organization-Id");
        if (!isUuid(publicId)) malformed.add("X-Public-Id");
        return malformed;
    }

    private static boolean isUuid(String value) {
        try {
            UUID.fromString(value);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static boolean isCustomerRole(String role) {
        return UserRole.CUSTOMER.name().equalsIgnoreCase(role);
    }
}
