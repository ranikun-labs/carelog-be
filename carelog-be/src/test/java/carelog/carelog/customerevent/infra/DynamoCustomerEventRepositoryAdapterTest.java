package carelog.carelog.customerevent.infra;

import carelog.carelog.common.crypto.InMemoryOrganizationKeys;
import carelog.carelog.common.crypto.KeyedFingerprint;
import carelog.carelog.common.crypto.OrganizationKeys;
import carelog.carelog.common.config.audit.AuditorAwareImpl;
import carelog.carelog.common.idempotency.IdempotencyKeyReusedException;
import carelog.carelog.common.idempotency.IdempotencyOperation;
import carelog.carelog.common.idempotency.IdempotencyScope;
import carelog.carelog.customer.domain.CustomerRepository;
import carelog.carelog.customerevent.domain.CustomerEvent;
import carelog.carelog.user.domain.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.ConcurrencyFailureException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.CancellationReason;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsResponse;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 로컬 엔진으로 만들기 어려운 취소 원인별 처리와 재시도 한도를 고정한다(Docker 불필요). */
class DynamoCustomerEventRepositoryAdapterTest {

    private static final OffsetDateTime TIME = OffsetDateTime.parse("2026-08-20T10:00:00Z");
    private static final String REQUEST = "v1:sha256:request";

    private final UUID org = UUID.randomUUID();
    private final IdempotencyScope scope = IdempotencyScope.of(
            org, UUID.randomUUID(), IdempotencyOperation.CUSTOMER_EVENT_CREATE, "key");
    private final OrganizationKeys keys = keysOf(org);
    private final DynamoDbClient dynamoDb = mock(DynamoDbClient.class);
    private final DynamoCustomerEventRepositoryAdapter adapter = new DynamoCustomerEventRepositoryAdapter(
            dynamoDb, "table", Clock.systemUTC(), new AuditorAwareImpl(), mock(CustomerRepository.class), keys);
    private final AtomicInteger built = new AtomicInteger();

    @BeforeEach
    void 저장된_것이_없다() {
        when(dynamoDb.getItem(any(GetItemRequest.class))).thenReturn(GetItemResponse.builder().build());
    }

    @Test
    void 키가_이미_쓰였고_같은_요청이면_승자의_이벤트를_돌려준다() {
        CustomerEvent winner = event();
        winner.recordAudit(TIME, TIME, "SYSTEM", "SYSTEM");
        when(dynamoDb.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenThrow(canceled("ConditionalCheckFailed", "None"));
        when(dynamoDb.getItem(any(GetItemRequest.class))).thenReturn(
                GetItemResponse.builder().build(),
                found(CustomerEventDynamoMapper.idempotencyItem(scope, fingerprint(REQUEST), winner.getPublicId(), TIME)),
                found(sealed(winner)));

        assertThat(create()).get().extracting(CustomerEvent::getPublicId).isEqualTo(winner.getPublicId());
        verify(dynamoDb, times(1)).transactWriteItems(any(TransactWriteItemsRequest.class));
    }

    @Test
    void 키가_이미_쓰였고_다른_요청이면_거절한다() {
        when(dynamoDb.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenThrow(canceled("ConditionalCheckFailed", "None"));
        when(dynamoDb.getItem(any(GetItemRequest.class))).thenReturn(
                GetItemResponse.builder().build(),
                found(CustomerEventDynamoMapper.idempotencyItem(scope, fingerprint("v1:sha256:other"), UUID.randomUUID(), TIME)));

        assertThatThrownBy(this::create).isInstanceOf(IdempotencyKeyReusedException.class);
    }

    @Test
    void 이미_만든_이벤트가_사라졌으면_다시_만들지_않고_빈_결과다() {
        when(dynamoDb.getItem(any(GetItemRequest.class))).thenReturn(
                found(CustomerEventDynamoMapper.idempotencyItem(scope, fingerprint(REQUEST), UUID.randomUUID(), TIME)),
                GetItemResponse.builder().build());

        assertThat(create()).isEmpty();
        assertThat(built).hasValue(0);
        verify(dynamoDb, never()).transactWriteItems(any(TransactWriteItemsRequest.class));
    }

    @Test
    void 트랜잭션_충돌이면_같은_이벤트로_다시_시도한다() {
        when(dynamoDb.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenThrow(canceled("TransactionConflict", "None"))
                .thenReturn(TransactWriteItemsResponse.builder().build());

        assertThat(create()).isPresent();
        assertThat(built).hasValue(1);
        // 우리 코드의 재시도는 앞선 시도와 다른 요청이므로 토큰도 새로 만든다.
        assertThat(sentTokens()).hasSize(2).doesNotContainNull().doesNotHaveDuplicates();
    }

    @Test
    void 충돌이_계속되면_정해진_횟수에서_멈춘다() {
        when(dynamoDb.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenThrow(canceled("TransactionConflict", "None"));

        assertThatThrownBy(this::create).isInstanceOf(ConcurrencyFailureException.class);
        verify(dynamoDb, times(DynamoCustomerEventRepositoryAdapter.MAX_ATTEMPTS))
                .transactWriteItems(any(TransactWriteItemsRequest.class));
    }

    @Test
    void 이벤트_식별자가_겹친_취소는_재생이_아니라_오류다() {
        when(dynamoDb.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenThrow(canceled("None", "ConditionalCheckFailed"));

        assertThatThrownBy(this::create).isInstanceOf(IllegalStateException.class);
        verify(dynamoDb, times(1)).transactWriteItems(any(TransactWriteItemsRequest.class));
    }

    @Test
    void 용량_초과나_검증_실패로_취소되면_재시도하지_않고_그대로_알린다() {
        for (String code : new String[]{"ThrottlingError", "ValidationError", "ItemCollectionSizeLimitExceeded"}) {
            TransactionCanceledException canceled = canceled("None", code);
            when(dynamoDb.transactWriteItems(any(TransactWriteItemsRequest.class))).thenThrow(canceled);

            assertThatThrownBy(this::create).isSameAs(canceled);
        }
        verify(dynamoDb, times(3)).transactWriteItems(any(TransactWriteItemsRequest.class));
    }

    @Test
    void 요청_조직과_다른_조직의_이벤트는_저장하지_않는다() {
        CustomerEvent other = event();
        other.assignOrganization(UUID.randomUUID());

        assertThatThrownBy(() -> adapter.create(scope, REQUEST, () -> other))
                .isInstanceOf(IllegalArgumentException.class);
        verify(dynamoDb, never()).transactWriteItems(any(TransactWriteItemsRequest.class));
    }

    @Test
    void 변경_충돌이_계속되면_정해진_횟수에서_멈춘다() {
        CustomerEvent stored = event();
        stored.recordAudit(TIME, TIME, "SYSTEM", "SYSTEM");
        when(dynamoDb.getItem(any(GetItemRequest.class)))
                .thenReturn(found(sealed(stored)));
        when(dynamoDb.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenThrow(canceled("ConditionalCheckFailed"));

        assertThatThrownBy(() -> adapter.update(org, stored.getPublicId(), CustomerEvent::cancel))
                .isInstanceOf(ConcurrencyFailureException.class);
        assertThat(sentTokens()).hasSize(DynamoCustomerEventRepositoryAdapter.MAX_ATTEMPTS).doesNotHaveDuplicates();
    }

    @Test
    void 변경이_용량_초과나_검증_실패로_취소되면_재시도하지_않고_그대로_알린다() {
        CustomerEvent stored = event();
        stored.recordAudit(TIME, TIME, "SYSTEM", "SYSTEM");
        when(dynamoDb.getItem(any(GetItemRequest.class)))
                .thenReturn(found(sealed(stored)));
        for (String code : new String[]{"ThrottlingError", "ValidationError", "ItemCollectionSizeLimitExceeded"}) {
            TransactionCanceledException canceled = canceled(code);
            when(dynamoDb.transactWriteItems(any(TransactWriteItemsRequest.class))).thenThrow(canceled);

            assertThatThrownBy(() -> adapter.update(org, stored.getPublicId(), CustomerEvent::cancel))
                    .isSameAs(canceled);
        }
        assertThat(sentTokens()).hasSize(3);
    }

    @Test
    void 바뀐_내용이_없으면_쓰지_않는다() {
        CustomerEvent stored = event();
        stored.recordAudit(TIME, TIME, "SYSTEM", "SYSTEM");
        when(dynamoDb.getItem(any(GetItemRequest.class)))
                .thenReturn(found(sealed(stored)));

        assertThat(adapter.update(org, stored.getPublicId(), event -> event.updateNote("메모")))
                .get().extracting(CustomerEvent::getUpdatedAt).isEqualTo(TIME);
        verify(dynamoDb, never()).transactWriteItems(any(TransactWriteItemsRequest.class));
    }

    private static OrganizationKeys keysOf(UUID organizationId) {
        InMemoryOrganizationKeys keys = new InMemoryOrganizationKeys();
        keys.rotate(organizationId);
        return keys.open();
    }

    private Map<String, AttributeValue> sealed(CustomerEvent event) {
        return new CustomerEventItemCipher(keys).seal(CustomerEventDynamoMapper.toItem(event, 1));
    }

    private String fingerprint(String request) {
        return KeyedFingerprint.calculate(keys.active(org), request);
    }

    private Optional<CustomerEvent> create() {
        return adapter.create(scope, REQUEST, () -> {
            built.incrementAndGet();
            return event();
        });
    }

    private List<String> sentTokens() {
        ArgumentCaptor<TransactWriteItemsRequest> sent = ArgumentCaptor.forClass(TransactWriteItemsRequest.class);
        verify(dynamoDb, atLeastOnce()).transactWriteItems(sent.capture());
        return sent.getAllValues().stream().map(TransactWriteItemsRequest::clientRequestToken).toList();
    }

    private CustomerEvent event() {
        CustomerEvent event = CustomerEvent.createPlanned(
                User.customerReference(UUID.randomUUID(), org), TIME, "상담", "메모");
        event.assignOrganization(org);
        return event;
    }

    private static GetItemResponse found(Map<String, AttributeValue> item) {
        return GetItemResponse.builder().item(item).build();
    }

    private static TransactionCanceledException canceled(String... codes) {
        return TransactionCanceledException.builder()
                .cancellationReasons(Stream.of(codes)
                        .map(code -> CancellationReason.builder().code(code).build()).toList())
                .build();
    }
}
