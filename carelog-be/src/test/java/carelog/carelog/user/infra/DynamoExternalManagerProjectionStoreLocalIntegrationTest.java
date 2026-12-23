package carelog.carelog.user.infra;

import carelog.carelog.common.crypto.FieldCipher;
import carelog.carelog.common.crypto.FieldKind;
import carelog.carelog.common.crypto.FieldLocation;
import carelog.carelog.common.crypto.OrganizationKey;
import carelog.carelog.common.crypto.OrganizationKeyException;
import carelog.carelog.common.crypto.OrganizationKeys;
import carelog.carelog.organization.app.OrganizationKeyProvisioner;
import carelog.carelog.organization.infra.OrganizationDynamoDbConfiguration;
import carelog.carelog.user.app.projection.ExternalManagerProjectionService.Projection;
import carelog.carelog.user.app.projection.ExternalManagerProjectionService.ProjectionConflictException;
import carelog.carelog.user.app.projection.ExternalManagerProjectionStore.Requester;
import carelog.carelog.user.app.projection.ExternalManagerProjectionStore.Withdrawal;
import carelog.carelog.user.domain.UserRepository;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.dao.QueryTimeoutException;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static carelog.carelog.user.infra.LocalOrganizationTables.KEYS;
import static carelog.carelog.user.infra.LocalOrganizationTables.ORGANIZATIONS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * DynamoDB Local(실제 엔진)로 조직 만들기, 첫 키 만들기, 매니저 투영의 순서와 재시도를 시험한다.
 * Docker가 없으면 건너뛰지 않고 실패한다. 시험마다 새 서버를 띄워 키 캐시가 남지 않게 한다.
 */
class DynamoExternalManagerProjectionStoreLocalIntegrationTest {

    private static final String EMAIL = "sentinel@example.test";
    private static final String NAME = "시험이름";

    private static LocalOrganizationTables tables;

    private final UserRepository localUsers = mock(UserRepository.class);
    private final UUID external = UUID.randomUUID();
    private final String userId = "login-" + external;
    private final Fault fault = new Fault();
    private AnnotationConfigApplicationContext server;

    @BeforeAll
    static void start() {
        System.setProperty("aws.accessKeyId", "local");
        System.setProperty("aws.secretAccessKey", "local");
        tables = new LocalOrganizationTables();
    }

    @AfterAll
    static void stop() {
        System.clearProperty("aws.accessKeyId");
        System.clearProperty("aws.secretAccessKey");
        tables.close();
    }

    @BeforeEach
    void startServer() {
        server = new AnnotationConfigApplicationContext();
        server.getEnvironment().setActiveProfiles("test");
        server.getEnvironment().getPropertySources().addFirst(new MapPropertySource("tables", tables.properties()));
        server.getBeanFactory().setConversionService(ApplicationConversionService.getSharedInstance());
        server.registerBean(Clock.class, Clock::systemUTC);
        server.registerBean(UserRepository.class, () -> localUsers);
        server.registerBean(FaultInjector.class, () -> new FaultInjector(fault));
        server.scan("carelog.carelog.common.crypto", "carelog.carelog.organization");
        server.register(DynamoExternalManagerProjectionStore.class);
        server.refresh();
    }

    @AfterEach
    void stopServer() {
        server.close();
    }

    @Test
    void 가입하면_조직과_첫_키_기록과_매니저가_생기고_개인정보는_암호문으로만_남는다() {
        Projection projection = project();

        Map<String, AttributeValue> organization = item(projection, "ORGANIZATION");
        Map<String, AttributeValue> manager = item(projection, "MANAGER#" + projection.publicId());
        Map<String, AttributeValue> enrollment = enrollment();
        assertThat(organization.get("firstKeyId").s()).isEqualTo(activeKeyId(projection));
        // 로그인 ID, 비밀번호, 로컬 계정 연결, 전화, 주소는 항목에 없다
        assertThat(manager).containsOnlyKeys("pk", "sk", "organizationId", "publicId", "externalAccountId",
                "managerType", "name", "email", "createdAt", "updatedAt");
        assertThat(enrollment).containsOnlyKeys(
                "pk", "sk", "organizationId", "publicId", "createdAt", "receipt");
        assertThat(List.of(organization, manager, enrollment).toString())
                .doesNotContain(EMAIL, NAME, userId);

        assertThat(decrypt(projection, manager.get("name").s(), FieldKind.MANAGER_NAME)).isEqualTo(NAME);
        assertThat(decrypt(projection, manager.get("email").s(), FieldKind.MANAGER_EMAIL)).isEqualTo(EMAIL);
    }

    @Test
    void 같은_요청은_처음_결과를_돌려주고_최초_입력과_다르면_거부한다() {
        Projection first = project();

        assertThat(project()).isEqualTo(first);
        assertConflict(() -> project(external, userId + "x", EMAIL, NAME));
        assertConflict(() -> project(external, userId, "x" + EMAIL, NAME));
        assertConflict(() -> project(external, userId, EMAIL, NAME + "x"));
        assertThat(project()).isEqualTo(first);
        assertThat(tables.items(ORGANIZATIONS, orgPk(first))).hasSize(2);
        assertThat(tables.items(KEYS, orgPk(first))).hasSize(2);
    }

    @Test
    void 프로필이_나중에_바뀌어도_최초_입력으로_재시도를_판정한다() {
        Projection first = project();
        Map<String, AttributeValue> manager = item(first, "MANAGER#" + first.publicId());
        String renamed = new FieldCipher().encrypt(
                bean(OrganizationKeys.class).active(first.organizationId()), at(first, FieldKind.MANAGER_NAME), "새이름");
        tables.change(ORGANIZATIONS, manager, "name", renamed);

        assertThat(project()).isEqualTo(first);
        assertConflict(() -> project(external, userId, EMAIL, "새이름"));
    }

    @Test
    void 동시에_같은_요청을_보내도_조직과_키와_매니저는_하나다() throws Exception {
        List<Object> results = race(8, contender -> this::project);

        assertThat(results).hasSize(8).allMatch(Projection.class::isInstance);
        Projection projection = (Projection) results.get(0);
        assertThat(results).containsOnly(projection);
        assertSingleCompletedEnrollment(projection);
    }

    @Test
    void 동시에_다른_값을_보내면_하나만_성공한다() throws Exception {
        List<Object> results = race(4, contender -> () -> project(external, userId, EMAIL, NAME + contender));

        assertThat(results).filteredOn(Projection.class::isInstance).hasSize(1);
        assertThat(results).filteredOn(ProjectionConflictException.class::isInstance).hasSize(3);
    }

    /** 단계마다 "저장 전에 끊김"과 "저장된 뒤 응답만 잃음"을 만들고, 같은 요청으로 이어지는지 본다. */
    @ParameterizedTest
    @CsvSource({
            "transactWriteItems, 1, false", "transactWriteItems, 1, true",
            "updateItem, 1, false", "updateItem, 1, true",
            "transactWriteItems, 2, false", "transactWriteItems, 2, true"})
    void 중간에_끊겨도_다시_보내면_같은_조직과_키로_이어_간다(String method, int nth, boolean afterWrite) {
        fault.arm(method, nth, afterWrite);
        assertThatThrownBy(this::project).isInstanceOf(SdkClientException.class);
        List<Map<String, AttributeValue>> reserved = tables.items(ORGANIZATIONS, "PRINCIPAL#" + external);

        Projection projection = project();

        if (!reserved.isEmpty()) {
            assertThat(projection.organizationId()).hasToString(reserved.get(0).get("organizationId").s());
        }
        assertSingleCompletedEnrollment(projection);
        assertThat(project()).isEqualTo(projection);
    }

    @Test
    void 첫_키_기록이_있는데_키가_모두_사라지면_가입_재시도가_새_키를_만들지_않는다() {
        fault.arm("transactWriteItems", 2, false);
        assertThatThrownBy(this::project).isInstanceOf(SdkClientException.class);
        String organizationPk = "ORG#" + enrollment().get("organizationId").s();
        tables.items(KEYS, organizationPk).forEach(key -> tables.delete(KEYS, key));
        restartServer();

        assertKeyFailure(OrganizationKeyException.Reason.NO_KEY_ITEMS);

        assertThat(tables.items(KEYS, organizationPk)).isEmpty();
        assertThat(enrollment()).doesNotContainKey("receipt");
    }

    @Test
    void 가입을_마친_뒤_키가_사라지면_재전송도_실패하고_새_키를_만들지_않는다() {
        Projection projection = project();
        tables.items(KEYS, orgPk(projection)).forEach(key -> tables.delete(KEYS, key));
        restartServer();

        assertKeyFailure(OrganizationKeyException.Reason.NO_KEY_ITEMS);

        assertThat(tables.items(KEYS, orgPk(projection))).isEmpty();
    }

    @Test
    void 지금_쓰는_키_표시만_사라져도_재전송이_실패하고_새_키를_만들지_않는다() {
        Projection projection = project();
        tables.items(KEYS, orgPk(projection)).stream().filter(key -> key.get("sk").s().equals("ACTIVE"))
                .forEach(key -> tables.delete(KEYS, key));
        restartServer();

        assertKeyFailure(OrganizationKeyException.Reason.ACTIVE_MISSING);

        assertThat(tables.items(KEYS, orgPk(projection))).hasSize(1);
    }

    /** 교체는 앱이 하지 않으므로, 운영 역할이 새 키로 바꾼 상태를 만든 뒤 첫 키만 없앤다. */
    @Test
    void 교체된_뒤_첫_키만_사라지면_가입_재시도가_새_키를_만들지_않고_멈춘다() {
        fault.arm("transactWriteItems", 2, false);
        assertThatThrownBy(this::project).isInstanceOf(SdkClientException.class);
        UUID organizationId = UUID.fromString(enrollment().get("organizationId").s());
        String organizationPk = "ORG#" + organizationId;
        List<Map<String, AttributeValue>> first = tables.items(KEYS, organizationPk);
        first.forEach(key -> tables.delete(KEYS, key));
        String rotated = bean(OrganizationKeys.class).createFirst(organizationId).keyId().value();
        restartServer();

        assertKeyFailure(OrganizationKeyException.Reason.KEY_NOT_FOUND);
        assertThat(tables.items(KEYS, organizationPk)).extracting(key -> key.get("sk").s())
                .containsExactly("ACTIVE", "KEY#" + rotated);
        assertThat(enrollment()).doesNotContainKey("receipt");

        // 첫 키를 되살리면 교체된 키로 가입을 이어 간다
        first.stream().filter(key -> !key.get("sk").s().equals("ACTIVE"))
                .forEach(key -> tables.change(KEYS, key, "wrappedKey", key.get("wrappedKey").s()));
        Projection projection = project();
        assertThat(FieldCipher.keyIdOf(enrollment().get("receipt").s()).value()).isEqualTo(rotated);
        assertThat(project()).isEqualTo(projection);
    }

    @Test
    void 가입을_마치고_교체된_뒤_첫_키만_사라지면_재전송도_실패한다() {
        Projection projection = project();
        tables.items(KEYS, orgPk(projection)).forEach(key -> tables.delete(KEYS, key));
        bean(OrganizationKeys.class).createFirst(projection.organizationId());
        restartServer();

        assertKeyFailure(OrganizationKeyException.Reason.KEY_NOT_FOUND);
        assertThat(tables.items(KEYS, orgPk(projection))).hasSize(2);
    }

    @Test
    void 가입을_마친_조직에_첫_키_기록이나_조직_항목이_없으면_키를_만들지_않고_멈춘다() {
        Projection projection = project();
        tables.items(KEYS, orgPk(projection)).forEach(key -> tables.delete(KEYS, key));
        Map<String, AttributeValue> organization = item(projection, "ORGANIZATION");

        tables.change(ORGANIZATIONS, organization, "firstKeyId", null);
        assertThatThrownBy(this::project).hasMessageContaining("첫 키 기록이 없다");
        tables.change(ORGANIZATIONS, organization, "firstKeyId", "깨진 값");
        assertThatThrownBy(this::project).hasMessageContaining("첫 키 ID 기록을 읽을 수 없다");
        tables.delete(ORGANIZATIONS, organization);
        assertThatThrownBy(this::project).hasMessageContaining("조직 항목이 없다");

        assertThat(tables.items(KEYS, orgPk(projection))).isEmpty();
    }

    @Test
    void 조직_항목이_없으면_첫_키를_만들지_않는다() {
        UUID unknown = UUID.randomUUID();

        assertThatThrownBy(() -> bean(OrganizationKeyProvisioner.class).ensureFirstKey(unknown))
                .hasMessageContaining("조직 항목이 없다");

        assertThat(tables.items(KEYS, "ORG#" + unknown)).isEmpty();
    }

    /** 키를 만든 뒤 기록하기 직전에 다른 ID가 기록된 상태를 만든다. */
    @Test
    void 기록된_첫_키와_만든_키가_다르면_멈추고_기록을_바꾸지_않는다() {
        String other = "AAAAAAAAAAAAAAAAAAAAAA";
        fault.beforeNext("updateItem", () -> {
            Map<String, AttributeValue> organization =
                    tables.items(ORGANIZATIONS, "ORG#" + enrollment().get("organizationId").s()).get(0);
            tables.change(ORGANIZATIONS, organization, "firstKeyId", other);
        });

        assertThatThrownBy(this::project).hasMessageContaining("기록된 첫 키와 지금 키가 다르다");

        assertThat(tables.items(ORGANIZATIONS, "ORG#" + enrollment().get("organizationId").s()))
                .singleElement().satisfies(item -> assertThat(item.get("firstKeyId").s()).isEqualTo(other));
        assertThat(enrollment()).doesNotContainKey("receipt");
    }

    @Test
    void 삭제된_매니저의_계정은_다시_쓰지_않는다() {
        Projection projection = project();
        tables.change(ORGANIZATIONS, item(projection, "MANAGER#" + projection.publicId()),
                "deletedAt", "2026-12-23T00:00:00Z");

        assertConflict(this::project);
    }

    @Test
    void 탈퇴는_계정과_조직과_공개_ID가_모두_본인일_때만_삭제_표시를_남긴다() {
        Projection projection = project();
        Map<String, AttributeValue> before = item(projection, "MANAGER#" + projection.publicId());
        UUID other = UUID.randomUUID();
        for (Requester wrong : List.of(
                new Requester(other, external, projection.publicId()),
                new Requester(projection.organizationId(), other, projection.publicId()),
                new Requester(projection.organizationId(), external, other))) {
            assertThat(withdraw(wrong, projection)).isEqualTo(Withdrawal.NOT_FOUND);
            assertThat(bean(DynamoExternalManagerProjectionStore.class).findOwnProfileByEmail(wrong, EMAIL)).isEmpty();
        }
        assertThat(item(projection, "MANAGER#" + projection.publicId())).isEqualTo(before);

        assertThat(withdraw(self(projection), projection)).isEqualTo(Withdrawal.WITHDRAWN);

        Map<String, AttributeValue> after = item(projection, "MANAGER#" + projection.publicId());
        assertThat(after).containsKey("deletedAt");
        assertThat(withdraw(self(projection), projection)).isEqualTo(Withdrawal.NOT_FOUND);
        assertThat(item(projection, "MANAGER#" + projection.publicId())).isEqualTo(after);
    }

    @Test
    void 탈퇴와_가입_재시도가_겹쳐도_매니저가_되살아나지_않는다() throws Exception {
        for (int round = 0; round < 5; round++) {
            UUID account = UUID.randomUUID();
            Projection projection = project(account, userId, EMAIL, NAME);
            Requester self = new Requester(projection.organizationId(), account, projection.publicId());

            List<Object> results = race(8, contender -> contender % 2 == 0
                    ? () -> withdraw(self, projection) : () -> project(account, userId, EMAIL, NAME));

            assertThat(results).filteredOn(Withdrawal.WITHDRAWN::equals).hasSize(1);
            assertThat(results).filteredOn(Withdrawal.NOT_FOUND::equals).hasSize(3);
            assertThat(results).filteredOn(result -> !(result instanceof Withdrawal))
                    .allMatch(result -> result.equals(projection) || result instanceof ProjectionConflictException);
            assertConflict(() -> project(account, userId, EMAIL, NAME));
            assertThat(tables.items(ORGANIZATIONS, orgPk(projection))).hasSize(2);
            assertThat(item(projection, "MANAGER#" + projection.publicId())).containsKey("deletedAt");
        }
    }

    @Test
    void 삭제_표시를_쓰기_직전에_다른_탈퇴가_끝나면_없는_계정으로_답하고_기록을_바꾸지_않는다() {
        Projection projection = project();
        fault.beforeNext("transactWriteItems", () -> tables.change(ORGANIZATIONS,
                item(projection, "MANAGER#" + projection.publicId()), "deletedAt", "2026-12-23T00:00:00Z"));

        assertThat(withdraw(self(projection), projection)).isEqualTo(Withdrawal.NOT_FOUND);

        assertThat(item(projection, "MANAGER#" + projection.publicId()).get("deletedAt").s())
                .isEqualTo("2026-12-23T00:00:00Z");
    }

    @Test
    void 키가_없으면_본인_정보는_없는_계정이_아니라_실패로_답하고_탈퇴는_된다() {
        Projection projection = project();
        tables.items(KEYS, orgPk(projection)).forEach(key -> tables.delete(KEYS, key));
        restartServer();
        DynamoExternalManagerProjectionStore store = bean(DynamoExternalManagerProjectionStore.class);

        assertThatThrownBy(() -> store.findOwnProfileByEmail(self(projection), EMAIL))
                .isInstanceOf(OrganizationKeyException.class).hasMessageNotContaining(EMAIL);
        assertThatThrownBy(() -> store.findOwnProfileByUserId(self(projection), userId))
                .isInstanceOf(OrganizationKeyException.class).hasMessageNotContaining(userId);
        assertThat(withdraw(self(projection), projection)).isEqualTo(Withdrawal.WITHDRAWN);
    }

    private Requester self(Projection projection) {
        return new Requester(projection.organizationId(), external, projection.publicId());
    }

    private Withdrawal withdraw(Requester requester, Projection target) {
        return bean(DynamoExternalManagerProjectionStore.class).withdraw(requester, target.publicId());
    }

    @Test
    void 로컬_계정과_같은_ID는_거부하고_아무것도_만들지_않는다() {
        when(localUsers.localAccountExistsIncludingDeleted(external)).thenReturn(true);

        assertConflict(this::project);

        assertThat(tables.items(ORGANIZATIONS, "PRINCIPAL#" + external)).isEmpty();
    }

    @Test
    void 옛_저장소에_같은_외부_계정이_있으면_동시에_요청해도_모두_거부하고_아무것도_만들지_않는다() throws Exception {
        when(localUsers.externalAccountExistsIncludingDeleted(external)).thenReturn(true);
        var organizations = tables.all(ORGANIZATIONS);
        var keys = tables.all(KEYS);

        List<Object> results = race(8, contender -> this::project);

        assertThat(results).hasSize(8).allMatch(ProjectionConflictException.class::isInstance);
        assertThat(tables.all(ORGANIZATIONS)).containsExactlyInAnyOrderElementsOf(organizations);
        assertThat(tables.all(KEYS)).containsExactlyInAnyOrderElementsOf(keys);
    }

    @Test
    void 이미_옮긴_매니저는_옛_저장소에_남아_있어도_같은_요청이_성공한다() {
        Projection moved = project();
        when(localUsers.externalAccountExistsIncludingDeleted(external)).thenReturn(true);

        assertThat(project()).isEqualTo(moved);
        assertConflict(() -> project(external, userId, EMAIL, NAME + "x"));
        assertSingleCompletedEnrollment(moved);
    }

    @Test
    void 가입이_중간에_끊긴_사이_옛_저장소에_계정이_생겼으면_이어_가지_않는다() {
        fault.arm("transactWriteItems", 2, false);
        assertThatThrownBy(this::project).isInstanceOf(SdkClientException.class);
        when(localUsers.externalAccountExistsIncludingDeleted(external)).thenReturn(true);

        assertConflict(this::project);

        assertThat(enrollment()).doesNotContainKey("receipt");
    }

    @Test
    void 옛_저장소를_읽지_못하면_가입을_거부하고_아무것도_만들지_않으며_복구되면_이어_간다() {
        var failure = new QueryTimeoutException("읽지 못함");
        when(localUsers.externalAccountExistsIncludingDeleted(external)).thenThrow(failure).thenReturn(false);

        assertThatThrownBy(this::project).isSameAs(failure);
        assertThat(tables.items(ORGANIZATIONS, "PRINCIPAL#" + external)).isEmpty();

        assertSingleCompletedEnrollment(project());
    }

    private void assertSingleCompletedEnrollment(Projection projection) {
        assertThat(tables.items(ORGANIZATIONS, orgPk(projection))).extracting(item -> item.get("sk").s())
                .containsExactly("MANAGER#" + projection.publicId(), "ORGANIZATION");
        assertThat(tables.items(KEYS, orgPk(projection))).hasSize(2);
        assertThat(item(projection, "ORGANIZATION").get("firstKeyId").s()).isEqualTo(activeKeyId(projection));
        assertThat(enrollment()).containsKey("receipt");
        assertThat(tables.all(ORGANIZATIONS))
                .filteredOn(item -> item.containsKey("externalAccountId")
                        && item.get("externalAccountId").s().equals(external.toString()))
                .hasSize(1);
    }

    private void assertKeyFailure(OrganizationKeyException.Reason reason) {
        assertThatThrownBy(this::project).isInstanceOfSatisfying(OrganizationKeyException.class,
                e -> assertThat(e.reason()).isEqualTo(reason));
    }

    private static void assertConflict(Runnable action) {
        assertThatThrownBy(action::run).isInstanceOf(ProjectionConflictException.class);
    }

    private Projection project() {
        return project(external, userId, EMAIL, NAME);
    }

    private Projection project(UUID account, String login, String email, String name) {
        return bean(DynamoExternalManagerProjectionStore.class).project(account, login, email, name);
    }

    private <T> T bean(Class<T> type) {
        return server.getBean(type);
    }

    private void restartServer() {
        stopServer();
        startServer();
    }

    private Map<String, AttributeValue> enrollment() {
        return tables.items(ORGANIZATIONS, "PRINCIPAL#" + external).get(0);
    }

    private static Map<String, AttributeValue> item(Projection projection, String sk) {
        return tables.items(ORGANIZATIONS, orgPk(projection)).stream()
                .filter(item -> item.get("sk").s().equals(sk)).findFirst().orElseThrow();
    }

    private static String activeKeyId(Projection projection) {
        return tables.items(KEYS, orgPk(projection)).stream()
                .filter(item -> item.get("sk").s().equals("ACTIVE")).findFirst().orElseThrow()
                .get("activeKeyId").s();
    }

    private static String orgPk(Projection projection) {
        return "ORG#" + projection.organizationId();
    }

    private static FieldLocation at(Projection projection, FieldKind kind) {
        return FieldLocation.topLevel(projection.organizationId(), projection.publicId(), kind);
    }

    private String decrypt(Projection projection, String ciphertext, FieldKind kind) {
        OrganizationKey key = bean(OrganizationKeys.class)
                .byId(projection.organizationId(), FieldCipher.keyIdOf(ciphertext));
        return new FieldCipher().decrypt(key, at(projection, kind), ciphertext);
    }

    private interface Contender {
        Callable<?> of(int index);
    }

    /** 결과나 예외를 그대로 모은다. */
    private static List<Object> race(int contenders, Contender contender) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(contenders);
        try {
            List<Future<Object>> futures = new ArrayList<>();
            for (int i = 0; i < contenders; i++) {
                Callable<?> action = contender.of(i);
                futures.add(pool.submit(() -> {
                    start.await();
                    try {
                        return action.call();
                    } catch (RuntimeException e) {
                        return e;
                    }
                }));
            }
            start.countDown();
            List<Object> results = new ArrayList<>();
            for (Future<Object> future : futures) {
                results.add(future.get(60, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    /** 조직 표 클라이언트의 n번째 쓰기를 한 번만 실패시키거나, 쓰기 직전에 끼어든다. */
    private static final class Fault {
        private String method;
        private int remaining;
        private boolean afterWrite;
        private Runnable intrusion;

        void arm(String method, int nth, boolean afterWrite) {
            this.method = method;
            this.remaining = nth;
            this.afterWrite = afterWrite;
        }

        void beforeNext(String method, Runnable intrusion) {
            arm(method, 1, false);
            this.intrusion = intrusion;
        }

        synchronized boolean hits(String called) {
            return called.equals(method) && remaining > 0 && --remaining == 0;
        }
    }

    private record FaultInjector(Fault fault) implements BeanPostProcessor {

        @Override
        public Object postProcessAfterInitialization(Object bean, String beanName) {
            if (!beanName.equals(OrganizationDynamoDbConfiguration.CLIENT_BEAN)) {
                return bean;
            }
            return Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{DynamoDbClient.class},
                    (proxy, method, arguments) -> {
                        boolean hit = fault.hits(method.getName());
                        if (hit && fault.intrusion != null) {
                            fault.intrusion.run();
                        } else if (hit && !fault.afterWrite) {
                            throw SdkClientException.create("저장 전에 끊김");
                        }
                        Object result;
                        try {
                            result = method.invoke(bean, arguments);
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                        if (hit && fault.intrusion == null) {
                            throw SdkClientException.create("응답을 잃음");
                        }
                        return result;
                    });
        }
    }
}
