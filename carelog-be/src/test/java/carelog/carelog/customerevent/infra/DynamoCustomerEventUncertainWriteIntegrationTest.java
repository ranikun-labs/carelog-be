package carelog.carelog.customerevent.infra;

import carelog.carelog.common.crypto.InMemoryOrganizationKeys;
import carelog.carelog.common.config.audit.AuditorAwareImpl;
import carelog.carelog.common.dynamodb.ResponseLosingHttpClient;
import carelog.carelog.common.idempotency.IdempotencyFingerprint;
import carelog.carelog.common.idempotency.IdempotencyKeyReusedException;
import carelog.carelog.common.idempotency.IdempotencyOperation;
import carelog.carelog.common.idempotency.IdempotencyScope;
import carelog.carelog.customer.domain.CustomerRepository;
import carelog.carelog.customerevent.domain.CustomerEvent;
import carelog.carelog.customerevent.domain.CustomerEventStatus;
import carelog.carelog.user.domain.User;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.ConcurrencyFailureException;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException;

import java.net.URI;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * 저장은 됐는데 응답이 유실된 경우와 저장 한도를 넘은 경우를 실제 엔진(DynamoDB Local)으로 확인한다.
 * 성공한 쓰기를 충돌로, 실패한 쓰기를 성공·중복으로 보고하면 안 된다.
 */
class DynamoCustomerEventUncertainWriteIntegrationTest {

    private static final OffsetDateTime TIME = OffsetDateTime.parse("2026-08-20T10:00:00Z");
    private static final int ALL = Integer.MAX_VALUE;
    /** DynamoDB 아이템 한도(400KB)를 넘는 메모. 제품의 메모 길이 정책이 아니다. */
    private static final String OVERSIZED_NOTE = "a".repeat(400 * 1024);

    private static LocalCustomerEventTable table;
    private static ResponseLosingHttpClient http;
    private static DynamoDbClient client;
    private static DynamoCustomerEventRepositoryAdapter adapter;

    private static final InMemoryOrganizationKeys KEYS = new InMemoryOrganizationKeys();

    private final UUID org = UUID.randomUUID();
    private final IdempotencyScope scope = IdempotencyScope.of(
            org, UUID.randomUUID(), IdempotencyOperation.CUSTOMER_EVENT_CREATE, "key");

    @BeforeEach
    void 조직에_키가_있다() {
        KEYS.rotate(org);
    }

    @BeforeAll
    static void start() {
        table = new LocalCustomerEventTable();
        http = new ResponseLosingHttpClient();
        client = DynamoDbClient.builder()
                .endpointOverride(URI.create(table.endpoint()))
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local")))
                .httpClient(http)
                .build();
        adapter = new DynamoCustomerEventRepositoryAdapter(
                client, table.name, Clock.systemUTC(), new AuditorAwareImpl(), mock(CustomerRepository.class),
                KEYS.open());
    }

    @AfterAll
    static void stop() {
        client.close();
        http.close();
        table.close();
    }

    @Test
    void 생성이_저장되고_응답만_유실되면_한_건만_만들고_성공한다() {
        http.loseNextWriteResponses(1);

        CustomerEvent created = create("메모");

        assertSameTokenRetried();
        assertThat(schedule()).containsExactly(created.getPublicId());
    }

    @Test
    void 완료가_저장되고_응답만_유실되면_성공한다() {
        CustomerEvent updated = updateLosingOneResponse(event -> event.occur(TIME.plusHours(1)));

        assertThat(updated.getStatus()).isEqualTo(CustomerEventStatus.OCCURRED);
        assertThat(stored(updated).getStatus()).isEqualTo(CustomerEventStatus.OCCURRED);
    }

    @Test
    void 취소가_저장되고_응답만_유실되면_성공한다() {
        CustomerEvent updated = updateLosingOneResponse(CustomerEvent::cancel);

        assertThat(updated.getStatus()).isEqualTo(CustomerEventStatus.CANCELLED);
        assertThat(stored(updated).getStatus()).isEqualTo(CustomerEventStatus.CANCELLED);
    }

    @Test
    void 시각_변경이_저장되고_응답만_유실되면_한_번만_적용하고_성공한다() {
        CustomerEvent updated = updateLosingOneResponse(event -> event.reschedule(TIME.plusHours(2)));

        assertThat(updated.getScheduledAt()).isEqualTo(TIME.plusHours(2));
        assertThat(stored(updated).getScheduledAt()).isEqualTo(TIME.plusHours(2));
    }

    @Test
    void 생성_응답이_끝까지_유실되면_성공이나_중복으로_보고하지_않고_같은_키로_확인할_수_있다() {
        http.loseNextWriteResponses(ALL);
        assertThatThrownBy(() -> create("메모")).isInstanceOf(SdkClientException.class);
        assertSameTokenRetried();

        http.loseNextWriteResponses(0);
        CustomerEvent replayed = create("메모");

        assertThat(http.writeTokens).isEmpty();
        assertThat(schedule()).containsExactly(replayed.getPublicId());
    }

    @Test
    void 변경_응답이_끝까지_유실되면_성공이나_충돌로_보고하지_않는다() {
        UUID eventId = create("메모").getPublicId();
        http.loseNextWriteResponses(ALL);

        assertThatThrownBy(() -> adapter.update(org, eventId, CustomerEvent::cancel))
                .isInstanceOf(SdkClientException.class);
        assertSameTokenRetried();
        http.loseNextWriteResponses(0);
    }

    @Test
    void 아이템_한도를_넘는_생성은_오류이고_키도_남지_않는다() {
        http.loseNextWriteResponses(0);
        assertThatThrownBy(() -> create(OVERSIZED_NOTE)).satisfies(this::isStoreRejection);
        assertThat(schedule()).isEmpty();

        UUID eventId = create("메모").getPublicId();
        assertThat(schedule()).containsExactly(eventId);
    }

    @Test
    void 아이템_한도를_넘는_변경은_오류이고_원래_내용이_남는다() {
        http.loseNextWriteResponses(0);
        CustomerEvent created = create("메모");
        http.loseNextWriteResponses(0);

        assertThatThrownBy(() -> adapter.update(org, created.getPublicId(), event -> event.updateNote(OVERSIZED_NOTE)))
                .satisfies(this::isStoreRejection);

        assertThat(http.writeTokens).hasSize(1);
        assertThat(stored(created).getNote()).isEqualTo("메모");
    }

    /** 저장소가 거부한 원래 오류여야 한다. 키 재사용(409)이나 동시 충돌로 바뀌면 안 된다. */
    private void isStoreRejection(Throwable error) {
        assertThat(error).isInstanceOf(DynamoDbException.class)
                .isNotInstanceOf(IdempotencyKeyReusedException.class)
                .isNotInstanceOf(ConcurrencyFailureException.class);
        assertThat(error.toString()).doesNotContain("aaaa");
    }

    private CustomerEvent updateLosingOneResponse(Consumer<CustomerEvent> change) {
        UUID eventId = create("메모").getPublicId();
        http.loseNextWriteResponses(1);

        CustomerEvent updated = adapter.update(org, eventId, change).orElseThrow();

        assertSameTokenRetried();
        // 생성 1 + 변경 1. 재시도가 다시 적용되지 않았다.
        assertThat(CustomerEventDynamoMapper.version(client.getItem(get -> get.tableName(table.name)
                .key(CustomerEventDynamoMapper.eventKey(org, eventId))).item())).isEqualTo(2);
        return updated;
    }

    /** SDK가 재시도했고, 모든 시도가 비어 있지 않은 같은 토큰을 썼다. */
    private static void assertSameTokenRetried() {
        assertThat(http.writeTokens).hasSizeGreaterThan(1).doesNotContain("");
        assertThat(http.writeTokens.stream().distinct()).hasSize(1);
    }

    private CustomerEvent create(String note) {
        return adapter.create(scope, IdempotencyFingerprint.calculate("test"), () -> {
            CustomerEvent event = CustomerEvent.createPlanned(
                    User.customerReference(UUID.randomUUID(), org), TIME, "상담", note);
            event.assignOrganization(org);
            return event;
        }).orElseThrow();
    }

    private CustomerEvent stored(CustomerEvent event) {
        return adapter.findByOrganizationIdAndPublicId(org, event.getPublicId()).orElseThrow();
    }

    private List<UUID> schedule() {
        return adapter.findSchedule(org, TIME.minusDays(1), TIME.plusDays(1), 10).stream()
                .map(CustomerEvent::getPublicId).toList();
    }
}
