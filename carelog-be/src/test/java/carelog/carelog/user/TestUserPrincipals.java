package carelog.carelog.user;

import carelog.carelog.auth.app.UserPrincipal;

import java.util.UUID;

/** 서비스 계층 테스트용 합성 요청자. publicId만 의미가 있고 나머지는 고정 합성 값이다. */
public final class TestUserPrincipals {

    private TestUserPrincipals() {
    }

    public static UserPrincipal of(UUID publicId) {
        return new UserPrincipal() {
            @Override public UUID getAccountId() { return publicId; }
            @Override public String getUserId() { return "synthetic-" + publicId; }
            @Override public UUID getOrganizationId() { return UUID.randomUUID(); }
            @Override public String getRole() { return "MANAGER"; }
            @Override public UUID getPublicId() { return publicId; }
        };
    }
}
