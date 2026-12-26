package carelog.carelog.auth.web.dto.response;

/**
 * 로그아웃 미완료(503) 본문. 재시도 가능 여부와 세션 폐기 단계 상태만 담는다(계약 §9.4, RPL-427).
 */
public record LogoutIncompleteResponse(String code, boolean retryable, boolean sessionRevoked) {
}
