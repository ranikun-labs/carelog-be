package carelog.carelog.common.crypto;

import carelog.carelog.common.crypto.OrganizationKeyException.Reason;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.CancellationReason;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsResponse;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;

import java.security.SecureRandom;
import java.time.Clock;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 실제 엔진으로 만들기 어려운 저장소 장애를 흉내 낸다. 장애를 "키가 없음"으로 바꿔 말하지 않아야 한다. */
class DynamoOrganizationKeyStoreFailureTest {

    private static final UUID ORGANIZATION = UUID.randomUUID();
    private static final SdkClientException TIMEOUT = SdkClientException.create("timeout");

    private final DynamoDbClient client = mock(DynamoDbClient.class);
    private final DynamoOrganizationKeyStore store =
            new DynamoOrganizationKeyStore(client, "keys", Clock.systemUTC());

    @Test
    void 모든_읽기는_강한_일관성으로_요청한다() {
        noKeys();
        assertThatThrownBy(() -> store.getActive(ORGANIZATION)).isInstanceOf(OrganizationKeyException.class);
        assertThatThrownBy(() -> store.get(ORGANIZATION, KeyId.random(new SecureRandom())))
                .isInstanceOf(OrganizationKeyException.class);

        ArgumentCaptor<GetItemRequest> gets = ArgumentCaptor.forClass(GetItemRequest.class);
        ArgumentCaptor<QueryRequest> queries = ArgumentCaptor.forClass(QueryRequest.class);
        verify(client, times(2)).getItem(gets.capture());
        verify(client, times(1)).query(queries.capture());
        assertThat(gets.getAllValues()).allMatch(GetItemRequest::consistentRead);
        assertThat(queries.getAllValues()).allMatch(QueryRequest::consistentRead);
    }

    /** 첫 읽기와 확인 사이에 다른 요청이 두 항목을 만든 순서를 고정한다. */
    @Test
    void 읽는_사이에_키가_만들어지면_잃은_것으로_보지_않는다() {
        WrappedDataKey created = key(ORGANIZATION);
        AttributeValue keyId = AttributeValue.fromS(created.keyId().value());
        when(client.getItem(any(GetItemRequest.class))).thenReturn(
                GetItemResponse.builder().build(),
                GetItemResponse.builder().item(Map.of("activeKeyId", keyId)).build(),
                GetItemResponse.builder().item(Map.of("wrappedKey", AttributeValue.fromS("wrapped"))).build());
        when(client.query(any(QueryRequest.class)))
                .thenReturn(QueryResponse.builder().items(Map.of("activeKeyId", keyId)).build());

        assertThat(store.getActive(ORGANIZATION)).isEqualTo(created);
    }

    @Test
    void 읽기가_실패하면_없다고_하지_않고_키도_만들지_않는다() {
        when(client.getItem(any(GetItemRequest.class))).thenThrow(TIMEOUT);

        assertUnavailable(() -> store.getActive(ORGANIZATION));
        assertUnavailable(() -> store.get(ORGANIZATION, KeyId.random(new SecureRandom())));
        assertUnavailable(this::createFirst);
        verify(client, never()).transactWriteItems(any(TransactWriteItemsRequest.class));
    }

    @Test
    void 키_항목_확인이_실패하면_키를_만들지_않는다() {
        when(client.getItem(any(GetItemRequest.class))).thenReturn(GetItemResponse.builder().build());
        when(client.query(any(QueryRequest.class))).thenThrow(TIMEOUT);

        assertUnavailable(() -> store.getActive(ORGANIZATION));
        assertUnavailable(this::createFirst);
        verify(client, never()).transactWriteItems(any(TransactWriteItemsRequest.class));
    }

    @Test
    void 쓰기_응답을_받지_못하면_성공으로_보지_않고_한_번만_쓴다() {
        noKeys();
        when(client.transactWriteItems(any(TransactWriteItemsRequest.class))).thenThrow(TIMEOUT);

        assertUnavailable(this::createFirst);
        verify(client, times(1)).transactWriteItems(any(TransactWriteItemsRequest.class));
    }

    @Test
    void 쓰기가_충돌하면_처음부터_다시_확인하고_쓴다() {
        noKeys();
        when(client.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenThrow(cancelled("TransactionConflict"))
                .thenReturn(TransactWriteItemsResponse.builder().build());

        assertThat(createFirst().organizationId()).isEqualTo(ORGANIZATION);
        verify(client, times(2)).query(any(QueryRequest.class));
    }

    @Test
    void 충돌이_계속되면_횟수를_정해_두고_실패한다() {
        noKeys();
        when(client.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenThrow(cancelled("TransactionConflict"));

        assertUnavailable(this::createFirst);
        verify(client, times(5)).transactWriteItems(any(TransactWriteItemsRequest.class));
    }

    @Test
    void 경쟁과_무관한_취소는_다시_쓰지_않는다() {
        noKeys();
        when(client.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenThrow(cancelled("ThrottlingError"));

        assertUnavailable(this::createFirst);
        verify(client, times(1)).transactWriteItems(any(TransactWriteItemsRequest.class));
    }

    @Test
    void 다른_조직의_키는_보관하지_않는다() {
        noKeys();

        assertThatThrownBy(() -> store.getOrCreateFirst(ORGANIZATION, () -> key(UUID.randomUUID())))
                .isInstanceOf(IllegalArgumentException.class);
        verify(client, never()).transactWriteItems(any(TransactWriteItemsRequest.class));
    }

    private void noKeys() {
        when(client.getItem(any(GetItemRequest.class))).thenReturn(GetItemResponse.builder().build());
        when(client.query(any(QueryRequest.class))).thenReturn(QueryResponse.builder().build());
    }

    private WrappedDataKey createFirst() {
        return store.getOrCreateFirst(ORGANIZATION, () -> key(ORGANIZATION));
    }

    private static WrappedDataKey key(UUID organizationId) {
        return new WrappedDataKey(organizationId, KeyId.random(new SecureRandom()), "wrapped");
    }

    private static TransactionCanceledException cancelled(String code) {
        return (TransactionCanceledException) TransactionCanceledException.builder()
                .cancellationReasons(
                        CancellationReason.builder().code("None").build(),
                        CancellationReason.builder().code(code).build())
                .build();
    }

    private static void assertUnavailable(Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(OrganizationKeyException.class,
                e -> assertThat(e.reason()).isEqualTo(Reason.STORE_UNAVAILABLE));
    }
}
