package carelog.carelog.user.infra;

import carelog.carelog.user.app.projection.ExternalManagerProjectionService.Projection;
import carelog.carelog.user.app.projection.ExternalManagerProjectionService.ProjectionConflictException;
import carelog.carelog.user.app.projection.ExternalManagerProjectionStore;
import carelog.carelog.user.app.projection.ExternalManagerProjectionStore.Requester;
import carelog.carelog.user.app.projection.ExternalManagerProjectionStore.Withdrawal;
import carelog.carelog.user.domain.ManagerType;
import carelog.carelog.user.domain.User;
import carelog.carelog.user.domain.UserRole;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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

    protected static Requester self(Projection manager) {
        return new Requester(manager.organizationId(), manager.externalAccountId(), manager.publicId());
    }

    private static String login(Projection manager) {
        return "login-" + manager.externalAccountId();
    }

    private static String email(Projection manager) {
        return manager.externalAccountId() + "@example.test";
    }

    @Test
    void 본인_정보는_본인의_로그인_ID와_이메일로만_찾는다() {
        Projection manager = signUp();
        Projection other = signUp();

        assertThat(store().findOwnProfileByUserId(self(manager), login(manager))).get()
                .satisfies(user -> assertThat(user.getUserId()).isEqualTo(login(manager)));
        for (Optional<User> found : List.of(
                store().findOwnProfileByUserId(self(manager), login(manager)),
                store().findOwnProfileByEmail(self(manager), email(manager)),
                store().findOwnProfile(self(manager), manager.publicId()))) {
            assertThat(found).get().satisfies(user -> {
                assertThat(user.getPublicId()).isEqualTo(manager.publicId());
                assertThat(user.getEmail()).isEqualTo(email(manager));
                assertThat(user.getName()).isEqualTo("담당자");
                assertThat(user.getRole()).isEqualTo(UserRole.MANAGER);
                assertThat(user.getManagerType()).isEqualTo(ManagerType.PHYSICAL_THERAPIST);
            });
        }
        for (Requester stranger : List.of(self(other), new Requester(null, null, null))) {
            assertThat(store().findOwnProfileByUserId(stranger, login(manager))).isEmpty();
            assertThat(store().findOwnProfileByEmail(stranger, email(manager))).isEmpty();
            assertThat(store().findOwnProfile(stranger, manager.publicId())).isEmpty();
        }
        // 대소문자까지 같아야 한다
        assertThat(store().findOwnProfileByUserId(self(manager), login(manager).toUpperCase())).isEmpty();
        assertThat(store().findOwnProfileByEmail(self(manager), email(manager).toUpperCase())).isEmpty();
    }

    @Test
    void 탈퇴는_본인만_한_번_할_수_있고_다시_가입할_수_없다() {
        Projection manager = signUp();
        Projection other = signUp();

        assertThat(store().withdraw(self(other), manager.publicId())).isEqualTo(Withdrawal.NOT_FOUND);
        assertThat(store().withdraw(new Requester(null, null, null), manager.publicId()))
                .isEqualTo(Withdrawal.NOT_FOUND);
        assertThat(store().withdraw(self(manager), UUID.randomUUID())).isEqualTo(Withdrawal.NOT_FOUND);
        assertThat(forSignIn(manager.externalAccountId())).isPresent();

        assertThat(store().withdraw(self(manager), manager.publicId())).isEqualTo(Withdrawal.WITHDRAWN);
        assertThat(store().withdraw(self(manager), manager.publicId())).isEqualTo(Withdrawal.NOT_FOUND);

        assertThat(store().findOwnProfileByUserId(self(manager), login(manager))).isEmpty();
        assertThat(store().findOwnProfileByEmail(self(manager), email(manager))).isEmpty();
        assertThat(store().findOwnProfile(self(manager), manager.publicId())).isEmpty();
        assertThat(forSignIn(manager.externalAccountId())).isEmpty();
        assertThat(byAccount(manager.organizationId(), manager.externalAccountId())).isEmpty();
        assertThatThrownBy(() -> store().project(
                manager.externalAccountId(), login(manager), email(manager), "담당자"))
                .isInstanceOf(ProjectionConflictException.class);
        assertThat(forSignIn(other.externalAccountId())).isPresent();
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
