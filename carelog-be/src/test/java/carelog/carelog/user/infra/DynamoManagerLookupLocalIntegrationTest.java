package carelog.carelog.user.infra;

import carelog.carelog.user.app.projection.ExternalManagerProjectionService.Projection;
import carelog.carelog.user.app.projection.ExternalManagerProjectionStore;
import carelog.carelog.user.domain.UserRepository;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

import java.time.Clock;
import java.util.Map;

import static carelog.carelog.user.infra.LocalOrganizationTables.KEYS;
import static carelog.carelog.user.infra.LocalOrganizationTables.ORGANIZATIONS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/** DynamoDB 구현에 매니저 조회 계약 테스트를 적용한다. DynamoDB Local(Docker)이 필요하다. */
class DynamoManagerLookupLocalIntegrationTest extends ManagerLookupContractTest {

    private static LocalOrganizationTables tables;
    private static AnnotationConfigApplicationContext server;

    @BeforeAll
    static void start() {
        System.setProperty("aws.accessKeyId", "local");
        System.setProperty("aws.secretAccessKey", "local");
        tables = new LocalOrganizationTables();
        server = new AnnotationConfigApplicationContext();
        server.getEnvironment().setActiveProfiles("test");
        server.getEnvironment().getPropertySources().addFirst(new MapPropertySource("tables", tables.properties()));
        server.getBeanFactory().setConversionService(ApplicationConversionService.getSharedInstance());
        server.registerBean(Clock.class, Clock::systemUTC);
        server.registerBean(UserRepository.class, () -> mock(UserRepository.class));
        server.scan("carelog.carelog.common.crypto", "carelog.carelog.organization");
        server.register(DynamoExternalManagerProjectionStore.class);
        server.refresh();
    }

    @AfterAll
    static void stop() {
        server.close();
        tables.close();
        System.clearProperty("aws.accessKeyId");
        System.clearProperty("aws.secretAccessKey");
    }

    @Override
    protected ExternalManagerProjectionStore store() {
        return server.getBean(ExternalManagerProjectionStore.class);
    }

    @Override
    protected void delete(Projection manager) {
        tables.change(ORGANIZATIONS, managerItem(manager), "deletedAt", "2026-08-20T00:00:00Z");
    }

    @Test
    void 가입을_마치지_않은_계정은_찾지_못한다() {
        Projection manager = signUp();
        tables.change(ORGANIZATIONS, enrollment(manager), "receipt", null);

        assertThat(store().findManagerByAccountId(manager.organizationId(), manager.externalAccountId())).isEmpty();
        assertThat(store().findForSignIn(manager.externalAccountId())).isEmpty();
    }

    @Test
    void 가입을_마쳤는데_매니저_항목이_없으면_없다고_답하지_않고_실패한다() {
        Projection manager = signUp();
        tables.delete(ORGANIZATIONS, managerItem(manager));

        assertThatThrownBy(() -> store().findManagerByAccountId(
                manager.organizationId(), manager.externalAccountId())).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> store().findForSignIn(manager.externalAccountId()))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void 조직_키를_읽을_수_없어도_매니저는_찾는다() {
        Projection manager = signUp();
        tables.all(KEYS).stream()
                .filter(item -> item.get("pk").s().contains(manager.organizationId().toString()))
                .forEach(item -> tables.delete(KEYS, item));

        assertThat(store().findManagerByAccountId(manager.organizationId(), manager.externalAccountId())).isPresent();
        assertThat(store().findForSignIn(manager.externalAccountId())).isPresent();
    }

    private static Map<String, AttributeValue> managerItem(Projection manager) {
        return tables.items(ORGANIZATIONS, "ORG#" + manager.organizationId()).stream()
                .filter(item -> item.get("sk").s().equals("MANAGER#" + manager.publicId())).findFirst().orElseThrow();
    }

    private static Map<String, AttributeValue> enrollment(Projection manager) {
        return tables.items(ORGANIZATIONS, "PRINCIPAL#" + manager.externalAccountId()).get(0);
    }
}
