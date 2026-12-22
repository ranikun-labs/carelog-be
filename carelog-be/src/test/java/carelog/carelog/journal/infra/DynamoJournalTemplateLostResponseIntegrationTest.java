package carelog.carelog.journal.infra;

import carelog.carelog.common.config.TenantContext;
import carelog.carelog.common.config.audit.AuditorAwareImpl;
import carelog.carelog.journal.domain.JournalTemplate;
import carelog.carelog.journal.domain.JournalTemplateStatus;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.http.ExecutableHttpRequest;
import software.amazon.awssdk.http.HttpExecuteRequest;
import software.amazon.awssdk.http.HttpExecuteResponse;
import software.amazon.awssdk.http.SdkHttpClient;
import software.amazon.awssdk.http.SdkHttpService;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;

import java.io.IOException;
import java.net.URI;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 저장은 됐는데 응답만 유실된 쓰기를 실제 엔진(DynamoDB Local)과 SDK 재시도로 확인한다.
 * 성공한 생성을 "이미 있음"으로 거부하면 안 되고, 결과를 모르는 쓰기를 성공으로 보고해도 안 된다.
 */
class DynamoJournalTemplateLostResponseIntegrationTest {

    private static final String TABLE = "carelog-journal-template-lost-response";
    private static final GenericContainer<?> DYNAMODB =
            new GenericContainer<>(DockerImageName.parse("amazon/dynamodb-local:2.5.2")).withExposedPorts(8000);
    private static final ResponseLosingHttpClient HTTP = new ResponseLosingHttpClient();

    private static DynamoDbClient client;
    private static DynamoJournalTemplateRepositoryAdapter adapter;

    private final UUID organizationId = UUID.randomUUID();

    @BeforeAll
    static void start() {
        DYNAMODB.start();
        client = DynamoDbClient.builder()
                .endpointOverride(URI.create("http://" + DYNAMODB.getHost() + ":" + DYNAMODB.getMappedPort(8000)))
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local")))
                .httpClient(HTTP)
                .build();
        client.createTable(table -> table.tableName(TABLE).billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(
                        AttributeDefinition.builder().attributeName("pk").attributeType(ScalarAttributeType.S).build(),
                        AttributeDefinition.builder().attributeName("sk").attributeType(ScalarAttributeType.S).build())
                .keySchema(
                        KeySchemaElement.builder().attributeName("pk").keyType(KeyType.HASH).build(),
                        KeySchemaElement.builder().attributeName("sk").keyType(KeyType.RANGE).build()));
        adapter = new DynamoJournalTemplateRepositoryAdapter(client, TABLE, Clock.systemUTC(), new AuditorAwareImpl());
    }

    @AfterAll
    static void stop() {
        client.close();
        HTTP.close();
        DYNAMODB.stop();
    }

    @BeforeEach
    void enterOrganization() {
        HTTP.loseNextWriteResponses(0);
        TenantContext.set(organizationId);
    }

    @AfterEach
    void exitOrganization() {
        TenantContext.clear();
    }

    @Test
    void 생성이_저장되고_응답만_유실되면_성공한다() {
        JournalTemplate template = newTemplate("초진");
        HTTP.loseNextWriteResponses(1);

        JournalTemplate saved = adapter.save(template);

        assertThat(HTTP.writes).hasValue(2);
        assertThat(saved.getCreatedAt()).isNotNull();
        assertThat(adapter.findAllByStatus(JournalTemplateStatus.ACTIVE))
                .extracting(JournalTemplate::getPublicId).containsExactly(template.getPublicId());
    }

    @Test
    void 진짜_중복_생성은_응답이_유실돼도_그대로_거부한다() {
        JournalTemplate original = adapter.save(newTemplate("원본"));
        JournalTemplate duplicate = JournalTemplate.restore(
                original.getPublicId(), organizationId, "덮어쓰기", List.of(), JournalTemplateStatus.ACTIVE,
                null, null, null, null);
        HTTP.loseNextWriteResponses(1);

        assertThatThrownBy(() -> adapter.save(duplicate))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("같은 식별자의 진료 기록 템플릿이 이미 있어 생성을 거부했다");

        assertThat(adapter.findByPublicId(original.getPublicId()))
                .get().extracting(JournalTemplate::getName).isEqualTo("원본");
    }

    @Test
    void 생성_응답이_끝까지_유실되면_성공이나_중복으로_보고하지_않는다() {
        JournalTemplate template = newTemplate("초진");
        HTTP.loseNextWriteResponses(Integer.MAX_VALUE);

        assertThatThrownBy(() -> adapter.save(template)).isInstanceOf(SdkClientException.class);
        assertThat(template.getCreatedAt()).isNull();
    }

    @Test
    void 갱신이_저장되고_응답만_유실되면_성공한다() {
        JournalTemplate template = adapter.save(newTemplate("초진"));
        template.deactivate();
        HTTP.loseNextWriteResponses(1);

        adapter.save(template);

        assertThat(adapter.findByPublicId(template.getPublicId()))
                .get().extracting(JournalTemplate::getStatus).isEqualTo(JournalTemplateStatus.INACTIVE);
    }

    private JournalTemplate newTemplate(String name) {
        JournalTemplate template = JournalTemplate.create(name, List.of(Map.of("key", "value")));
        template.assignOrganization(organizationId);
        return template;
    }

    /** 쓰기 요청은 저장소에 실제로 반영하고 응답만 버린다. */
    private static final class ResponseLosingHttpClient implements SdkHttpClient {

        private final SdkHttpClient delegate =
                ServiceLoader.load(SdkHttpService.class).findFirst().orElseThrow().createHttpClientBuilder().build();
        private final AtomicInteger responsesToLose = new AtomicInteger();
        /** 전송된 쓰기 요청 수. SDK 재시도도 한 건으로 센다. */
        private final AtomicInteger writes = new AtomicInteger();

        void loseNextWriteResponses(int count) {
            writes.set(0);
            responsesToLose.set(count);
        }

        @Override
        public ExecutableHttpRequest prepareRequest(HttpExecuteRequest request) {
            ExecutableHttpRequest prepared = delegate.prepareRequest(request);
            String operation = request.httpRequest().firstMatchingHeader("X-Amz-Target").orElse("");
            if (!operation.endsWith(".TransactWriteItems") && !operation.endsWith(".PutItem")) {
                return prepared;
            }
            writes.incrementAndGet();
            return new ExecutableHttpRequest() {
                @Override
                public HttpExecuteResponse call() throws IOException {
                    HttpExecuteResponse response = prepared.call();
                    if (responsesToLose.getAndUpdate(left -> Math.max(0, left - 1)) == 0) {
                        return response;
                    }
                    response.responseBody().ifPresent(AbortableInputStream::abort);
                    throw new IOException("시험용 응답 유실");
                }

                @Override
                public void abort() {
                    prepared.abort();
                }
            };
        }

        @Override
        public void close() {
            delegate.close();
        }
    }
}
