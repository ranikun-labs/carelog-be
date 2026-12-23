package carelog.carelog.user.infra;

import carelog.carelog.user.app.projection.ExternalManagerProjectionService.Projection;
import carelog.carelog.user.app.projection.ExternalManagerProjectionStore;
import carelog.carelog.user.domain.User;
import carelog.carelog.user.domain.UserRole;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** 매니저 조회 계약 테스트. 저장소 구현은 이 추상 클래스를 상속하고 훅만 제공한다. 조직 필터는 걸지 않는다. */
abstract class ManagerLookupContractTest {

    protected abstract ExternalManagerProjectionStore store();

    /** 매니저를 논리 삭제한다. */
    protected abstract void delete(Projection manager);

    protected Projection signUp() {
        UUID account = UUID.randomUUID();
        return store().project(account, "login-" + account, account + "@example.test", "담당자");
    }

    private Optional<User> byAccount(UUID organizationId, UUID accountId) {
        return store().findManagerByAccountId(organizationId, accountId);
    }

    private Optional<User> byPublicId(UUID organizationId, UUID publicId) {
        return store().findManagerByPublicId(organizationId, publicId);
    }

    private Optional<User> forSignIn(UUID accountId) {
        return store().findForSignIn(accountId);
    }

    @Test
    void 가입한_매니저는_계정과_공개_ID로_바로_찾는다() {
        Projection manager = signUp();

        for (Optional<User> found : List.of(
                byAccount(manager.organizationId(), manager.externalAccountId()),
                byPublicId(manager.organizationId(), manager.publicId()),
                forSignIn(manager.externalAccountId()))) {
            assertThat(found).get().satisfies(user -> {
                assertThat(user.getPublicId()).isEqualTo(manager.publicId());
                assertThat(user.getOrganizationId()).isEqualTo(manager.organizationId());
                assertThat(user.getRole()).isEqualTo(UserRole.MANAGER);
            });
        }
    }

    @Test
    void 다른_조직에서는_없는_매니저다() {
        Projection manager = signUp();
        UUID other = signUp().organizationId();

        assertThat(byAccount(other, manager.externalAccountId())).isEmpty();
        assertThat(byPublicId(other, manager.publicId())).isEmpty();
        assertThat(byAccount(null, manager.externalAccountId())).isEmpty();
        assertThat(byPublicId(null, manager.publicId())).isEmpty();
    }

    @Test
    void 없는_식별자나_서로_바뀐_식별자로는_찾지_못한다() {
        Projection manager = signUp();

        assertThat(byAccount(manager.organizationId(), UUID.randomUUID())).isEmpty();
        assertThat(byAccount(manager.organizationId(), manager.publicId())).isEmpty();
        assertThat(byPublicId(manager.organizationId(), UUID.randomUUID())).isEmpty();
        assertThat(byPublicId(manager.organizationId(), manager.externalAccountId())).isEmpty();
        assertThat(forSignIn(UUID.randomUUID())).isEmpty();
        assertThat(forSignIn(manager.publicId())).isEmpty();
        assertThat(forSignIn(manager.organizationId())).isEmpty();
    }

    @Test
    void 삭제된_매니저는_찾지_못한다() {
        Projection manager = signUp();

        delete(manager);

        assertThat(byAccount(manager.organizationId(), manager.externalAccountId())).isEmpty();
        assertThat(byPublicId(manager.organizationId(), manager.publicId())).isEmpty();
        assertThat(forSignIn(manager.externalAccountId())).isEmpty();
    }
}
