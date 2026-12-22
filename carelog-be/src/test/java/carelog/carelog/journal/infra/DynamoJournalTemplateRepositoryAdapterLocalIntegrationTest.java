package carelog.carelog.journal.infra;

import carelog.carelog.common.config.TenantContext;
import carelog.carelog.common.config.audit.AuditorAwareImpl;
import carelog.carelog.journal.domain.JournalTemplate;
import carelog.carelog.journal.domain.JournalTemplateRepository;
import carelog.carelog.journal.domain.JournalTemplateStatus;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.CreateTableRequest;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;

import java.net.URI;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * DynamoDB 어댑터에 계약 테스트를 적용하고, DynamoDB Local(실제 엔진)로 동시 생성·조직 거부를 시험한다.
 * Docker가 없으면 컨테이너 시작에서 실패한다. 건너뛰지 않는다(SKIP은 PASS가 아니다).
 * 자격 증명은 DynamoDB Local용 더미 값이고 엔드포인트는 컨테이너 주소로만 간다. 실제 AWS에는 연결하지 않는다.
 */
class DynamoJournalTemplateRepositoryAdapterLocalIntegrationTest extends JournalTemplateRepositoryContractTest {

    /** Identity·platform-services와 같은 DynamoDB Local 이미지 버전. */
    private static final GenericContainer<?> DYNAMODB =
            new GenericContainer<>(DockerImageName.parse("amazon/dynamodb-local:2.5.2")).withExposedPorts(8000);

    static {
        DYNAMODB.start();
    }

    private static final String TABLE = "carelog-journal-template-it-" + UUID.randomUUID().toString().replace("-", "");
    private static DynamoDbClient client;
    private static DynamoJournalTemplateRepositoryAdapter adapter;

    @BeforeAll
    static void createTableAndAdapter() {
        client = DynamoDbClient.builder()
                .endpointOverride(URI.create("http://" + DYNAMODB.getHost() + ":" + DYNAMODB.getMappedPort(8000)))
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local")))
                .build();
        client.createTable(CreateTableRequest.builder()
                .tableName(TABLE)
                .billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(
                        AttributeDefinition.builder().attributeName("pk").attributeType(ScalarAttributeType.S).build(),
                        AttributeDefinition.builder().attributeName("sk").attributeType(ScalarAttributeType.S).build())
                .keySchema(
                        KeySchemaElement.builder().attributeName("pk").keyType(KeyType.HASH).build(),
                        KeySchemaElement.builder().attributeName("sk").keyType(KeyType.RANGE).build())
                .build());
        adapter = new DynamoJournalTemplateRepositoryAdapter(client, TABLE, Clock.systemDefaultZone(), new AuditorAwareImpl());
    }

    @AfterAll
    static void stop() {
        if (client != null) {
            client.close();
        }
        DYNAMODB.stop();
    }

    @Override
    protected JournalTemplateRepository repository() {
        return adapter;
    }

    /** DynamoDB 경로는 영속성 컨텍스트가 없으므로 아무 일도 하지 않는다. */
    @Override
    protected void flushAndClear() {
    }

    @Override
    protected void enterOrganization(UUID organizationId) {
        TenantContext.set(organizationId);
    }

    @Override
    protected void exitOrganization() {
        TenantContext.clear();
    }

    @Test
    void 조직_컨텍스트가_없으면_어떤_조회도_저장소를_건드리지_않고_거부한다() {
        TenantContext.clear();

        assertThatThrownBy(() -> adapter.findAllByStatus(JournalTemplateStatus.ACTIVE))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> adapter.findByPublicId(UUID.randomUUID()))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void 같은_publicId_생성이_거부되면_원래_템플릿은_그대로_남는다() {
        UUID organizationId = UUID.randomUUID();
        enterOrganization(organizationId);
        JournalTemplate original = adapter.save(newTemplate("원본", organizationId));

        JournalTemplate duplicate = JournalTemplate.restore(
                original.getPublicId(), organizationId, "덮어쓰기 시도",
                List.of(Map.of("key", "other")), JournalTemplateStatus.ACTIVE, null, null, null, null);
        assertThatThrownBy(() -> adapter.save(duplicate)).isInstanceOf(IllegalStateException.class);

        assertThat(adapter.findByPublicId(original.getPublicId()))
                .get()
                .satisfies(found -> {
                    assertThat(found.getName()).isEqualTo("원본");
                    assertThat(found.getFields()).isEqualTo(List.of(Map.of("key", "value")));
                });
    }

    @Test
    void 존재하지_않는_템플릿은_갱신할_수_없다() {
        UUID organizationId = UUID.randomUUID();
        enterOrganization(organizationId);
        JournalTemplate neverSaved = JournalTemplate.restore(
                UUID.randomUUID(), organizationId, "없음", List.of(), JournalTemplateStatus.ACTIVE,
                java.time.OffsetDateTime.now(), java.time.OffsetDateTime.now(), "SYSTEM", "SYSTEM");

        assertThatThrownBy(() -> adapter.save(neverSaved)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void 서로_다른_publicId를_동시에_생성하면_모두_저장된다() throws Exception {
        UUID organizationId = UUID.randomUUID();
        int contenders = 16;
        ExecutorService pool = Executors.newFixedThreadPool(contenders);
        try {
            List<Future<JournalTemplate>> futures = new ArrayList<>();
            for (int i = 0; i < contenders; i++) {
                JournalTemplate template = newTemplate("동시-" + i, organizationId);
                futures.add(pool.submit(inOrganization(organizationId, () -> adapter.save(template))));
            }
            for (Future<JournalTemplate> future : futures) {
                future.get(60, java.util.concurrent.TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        enterOrganization(organizationId);
        assertThat(adapter.findAllByStatus(JournalTemplateStatus.ACTIVE))
                .extracting(JournalTemplate::getName)
                .filteredOn(name -> name.startsWith("동시-"))
                .hasSize(contenders);
    }

    @Test
    void 같은_publicId를_동시에_생성하면_정확히_한_건만_성공한다() throws Exception {
        UUID organizationId = UUID.randomUUID();
        UUID sharedPublicId = UUID.randomUUID();
        int contenders = 8;
        ExecutorService pool = Executors.newFixedThreadPool(contenders);
        try {
            List<Future<Boolean>> outcomes = new ArrayList<>();
            for (int i = 0; i < contenders; i++) {
                JournalTemplate candidate = JournalTemplate.restore(
                        sharedPublicId, organizationId, "경쟁-" + i, List.of(Map.of("n", i)),
                        JournalTemplateStatus.ACTIVE, null, null, null, null);
                outcomes.add(pool.submit(inOrganization(organizationId, () -> {
                    try {
                        adapter.save(candidate);
                        return true;
                    } catch (IllegalStateException rejected) {
                        return false;
                    }
                })));
            }
            long successes = 0;
            for (Future<Boolean> outcome : outcomes) {
                if (outcome.get(60, java.util.concurrent.TimeUnit.SECONDS)) {
                    successes++;
                }
            }
            assertThat(successes).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }

        enterOrganization(organizationId);
        assertThat(adapter.findByPublicId(sharedPublicId)).isPresent();
    }

    /** 풀 스레드는 TenantContext를 공유하지 않으므로 작업마다 조직을 설정하고 해제한다. */
    private static <T> Callable<T> inOrganization(UUID organizationId, Callable<T> work) {
        return () -> {
            TenantContext.set(organizationId);
            try {
                return work.call();
            } finally {
                TenantContext.clear();
            }
        };
    }
}
