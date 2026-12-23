package carelog.carelog.journal.infra;

import carelog.carelog.common.config.TenantContext;
import carelog.carelog.journal.domain.JournalTemplate;
import carelog.carelog.journal.domain.JournalTemplateStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.AuditorAware;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.CancellationReason;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.Put;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;
import software.amazon.awssdk.services.dynamodb.model.ScanRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** DynamoDB 어댑터의 키·조건식·조직 거부·페이징을 Docker 없이 SDK 목으로 고정한다. */
class DynamoJournalTemplateRepositoryAdapterTest {

    private static final String TABLE = "carelog-journal-template-test";
    private static final UUID ORG = UUID.fromString("11111111-2222-3333-4444-555555555555");
    private static final UUID OTHER_ORG = UUID.fromString("66666666-7777-8888-9999-000000000000");
    private static final OffsetDateTime FIXED_NOW = OffsetDateTime.of(2026, 12, 22, 9, 0, 0, 0, ZoneOffset.UTC);

    private final DynamoDbClient dynamo = mock(DynamoDbClient.class);
    private final AuditorAware<String> auditor = () -> Optional.of("SYSTEM");
    private final Clock clock = Clock.fixed(FIXED_NOW.toInstant(), ZoneOffset.UTC);
    private final DynamoJournalTemplateRepositoryAdapter adapter =
            new DynamoJournalTemplateRepositoryAdapter(dynamo, TABLE, clock, auditor);

    @AfterEach
    void clearTenant() {
        TenantContext.clear();
    }

    @Test
    void 조직_컨텍스트가_없으면_SDK를_호출하지_않고_거부한다() {
        assertThatThrownBy(() -> adapter.findAllByStatus(JournalTemplateStatus.ACTIVE))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> adapter.findByPublicId(UUID.randomUUID()))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> adapter.save(template("무조직", ORG)))
                .isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(dynamo);
    }

    @Test
    void 다른_조직의_템플릿은_저장을_거부하고_SDK를_호출하지_않는다() {
        TenantContext.set(ORG);

        assertThatThrownBy(() -> adapter.save(template("타 조직", OTHER_ORG)))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(dynamo);
    }

    @Test
    void 신규_저장은_조직_PK와_템플릿_SK로_쓰고_생성_조건을_건다() {
        TenantContext.set(ORG);
        JournalTemplate template = template("초진", ORG);

        JournalTemplate saved = adapter.save(template);

        ArgumentCaptor<TransactWriteItemsRequest> captor = ArgumentCaptor.forClass(TransactWriteItemsRequest.class);
        verify(dynamo).transactWriteItems(captor.capture());
        assertThat(captor.getValue().clientRequestToken()).isNotBlank();
        assertThat(captor.getValue().transactItems()).hasSize(1);
        Put request = captor.getValue().transactItems().get(0).put();
        assertThat(request.tableName()).isEqualTo(TABLE);
        assertThat(request.conditionExpression()).isEqualTo("attribute_not_exists(#pk)");
        assertThat(request.item().get("pk").s()).isEqualTo("ORG#" + ORG);
        assertThat(request.item().get("sk").s()).isEqualTo("JOURNAL_TEMPLATE#" + template.getPublicId());
        assertThat(request.item().get("status").s()).isEqualTo("ACTIVE");
        // 감사 값은 어댑터가 Clock·AuditorAware로 채우고, 저장 성공 후 엔티티에도 반영한다.
        assertThat(saved.getCreatedAt()).isEqualTo(FIXED_NOW);
        assertThat(saved.getCreatedBy()).isEqualTo("SYSTEM");
        assertThat(saved.getUpdatedBy()).isEqualTo("SYSTEM");
    }

    @Test
    void 기존_템플릿_갱신은_존재_조건으로_쓴다() {
        TenantContext.set(ORG);
        JournalTemplate existing = JournalTemplate.restore(
                UUID.randomUUID(), ORG, "기존", List.of(), JournalTemplateStatus.ACTIVE,
                FIXED_NOW.minusDays(1), FIXED_NOW.minusDays(1), "SYSTEM", "SYSTEM");
        existing.deactivate();

        adapter.save(existing);

        ArgumentCaptor<PutItemRequest> captor = ArgumentCaptor.forClass(PutItemRequest.class);
        verify(dynamo).putItem(captor.capture());
        assertThat(captor.getValue().conditionExpression()).isEqualTo("attribute_exists(#pk)");
        assertThat(captor.getValue().item().get("status").s()).isEqualTo("INACTIVE");
        assertThat(existing.getCreatedAt()).isEqualTo(FIXED_NOW.minusDays(1));
        assertThat(existing.getUpdatedAt()).isEqualTo(FIXED_NOW);
    }

    @Test
    void 조건_실패가_아닌_SDK_오류에도_감사_값을_되돌리고_원래_오류를_그대로_던진다() {
        TenantContext.set(ORG);
        software.amazon.awssdk.core.exception.SdkClientException network =
                software.amazon.awssdk.core.exception.SdkClientException.create("연결 실패");
        when(dynamo.putItem(any(PutItemRequest.class))).thenThrow(network);
        JournalTemplate existing = JournalTemplate.restore(
                UUID.randomUUID(), ORG, "기존", List.of(), JournalTemplateStatus.ACTIVE,
                FIXED_NOW.minusDays(1), FIXED_NOW.minusDays(1), "SYSTEM", "SYSTEM");
        existing.deactivate();

        assertThatThrownBy(() -> adapter.save(existing)).isSameAs(network);
        assertThat(existing.getUpdatedAt()).isEqualTo(FIXED_NOW.minusDays(1));
        assertThat(existing.getUpdatedBy()).isEqualTo("SYSTEM");
    }

    @Test
    void 조건_실패면_거부하고_엔티티의_감사_값을_원래대로_되돌린다() {
        TenantContext.set(ORG);
        when(dynamo.transactWriteItems(any(TransactWriteItemsRequest.class)))
                .thenThrow(canceled("ConditionalCheckFailed"));
        JournalTemplate candidate = template("중복", ORG);

        assertThatThrownBy(() -> adapter.save(candidate)).isInstanceOf(IllegalStateException.class);
        assertThat(candidate.getCreatedAt()).isNull();
        assertThat(candidate.getCreatedBy()).isNull();
    }

    @Test
    void 저장된_적_없는_템플릿_갱신은_거부한다() {
        TenantContext.set(ORG);
        when(dynamo.putItem(any(PutItemRequest.class)))
                .thenThrow(ConditionalCheckFailedException.builder().message("condition").build());
        JournalTemplate missing = JournalTemplate.restore(
                UUID.randomUUID(), ORG, "없음", List.of(), JournalTemplateStatus.ACTIVE,
                FIXED_NOW.minusDays(1), FIXED_NOW.minusDays(1), "SYSTEM", "SYSTEM");

        assertThatThrownBy(() -> adapter.save(missing)).isInstanceOf(IllegalStateException.class);
        assertThat(missing.getUpdatedAt()).isEqualTo(FIXED_NOW.minusDays(1));
    }

    @Test
    void 동시_생성과_겹치면_새_토큰으로_다시_시도하고_한도에서_멈춘다() {
        TenantContext.set(ORG);
        TransactionCanceledException conflict = canceled("TransactionConflict");
        when(dynamo.transactWriteItems(any(TransactWriteItemsRequest.class))).thenThrow(conflict);

        assertThatThrownBy(() -> adapter.save(template("충돌", ORG))).isSameAs(conflict);

        ArgumentCaptor<TransactWriteItemsRequest> captor = ArgumentCaptor.forClass(TransactWriteItemsRequest.class);
        verify(dynamo, org.mockito.Mockito.times(DynamoJournalTemplateRepositoryAdapter.MAX_CREATE_ATTEMPTS))
                .transactWriteItems(captor.capture());
        assertThat(captor.getAllValues()).extracting(TransactWriteItemsRequest::clientRequestToken)
                .doesNotHaveDuplicates();
    }

    @Test
    void 용량_초과나_검증_실패로_취소된_생성은_중복으로_바꾸지_않는다() {
        TenantContext.set(ORG);
        for (String code : List.of("ThrottlingError", "ValidationError", "ItemCollectionSizeLimitExceeded")) {
            TransactionCanceledException canceled = canceled(code);
            when(dynamo.transactWriteItems(any(TransactWriteItemsRequest.class))).thenThrow(canceled);

            assertThatThrownBy(() -> adapter.save(template("한도", ORG))).isSameAs(canceled);
        }
    }

    @Test
    void 단건_조회는_강한_일관성으로_조직_PK를_키로_쓴다() {
        TenantContext.set(ORG);
        UUID publicId = UUID.randomUUID();
        when(dynamo.getItem(any(GetItemRequest.class))).thenReturn(GetItemResponse.builder().build());

        assertThat(adapter.findByPublicId(publicId)).isEmpty();

        ArgumentCaptor<GetItemRequest> captor = ArgumentCaptor.forClass(GetItemRequest.class);
        verify(dynamo).getItem(captor.capture());
        assertThat(captor.getValue().consistentRead()).isTrue();
        assertThat(captor.getValue().key().get("pk").s()).isEqualTo("ORG#" + ORG);
        assertThat(captor.getValue().key().get("sk").s()).isEqualTo("JOURNAL_TEMPLATE#" + publicId);
    }

    @Test
    void 목록은_PK_Query와_begins_with로_읽고_Scan은_쓰지_않으며_페이지를_끝까지_따라간다() {
        TenantContext.set(ORG);
        JournalTemplate first = template("첫 페이지", ORG);
        JournalTemplate second = template("둘째 페이지", ORG);
        Map<String, AttributeValue> lastKey = Map.of("pk", AttributeValue.builder().s("ORG#" + ORG).build());
        when(dynamo.query(any(QueryRequest.class)))
                .thenReturn(QueryResponse.builder()
                        .items(List.of(item(first)))
                        .lastEvaluatedKey(lastKey)
                        .build())
                .thenReturn(QueryResponse.builder()
                        .items(List.of(item(second)))
                        .build());

        List<JournalTemplate> result = adapter.findAllByStatus(JournalTemplateStatus.ACTIVE);

        assertThat(result).extracting(JournalTemplate::getName).containsExactly("첫 페이지", "둘째 페이지");
        ArgumentCaptor<QueryRequest> captor = ArgumentCaptor.forClass(QueryRequest.class);
        verify(dynamo, org.mockito.Mockito.times(2)).query(captor.capture());
        assertThat(captor.getAllValues().get(0).keyConditionExpression()).contains("begins_with(#sk, :prefix)");
        assertThat(captor.getAllValues().get(0).consistentRead()).isTrue();
        assertThat(captor.getAllValues().get(1).exclusiveStartKey()).isEqualTo(lastKey);
        verify(dynamo, never()).scan(any(ScanRequest.class));
    }

    @Test
    void 조회_결과가_다른_조직_소속이면_거부한다() {
        TenantContext.set(ORG);
        JournalTemplate foreign = template("타 조직 데이터", OTHER_ORG);
        when(dynamo.getItem(any(GetItemRequest.class)))
                .thenReturn(GetItemResponse.builder().item(item(foreign)).build());

        assertThatThrownBy(() -> adapter.findByPublicId(foreign.getPublicId()))
                .isInstanceOf(IllegalStateException.class);
    }

    private static TransactionCanceledException canceled(String code) {
        return TransactionCanceledException.builder()
                .cancellationReasons(CancellationReason.builder().code(code).build())
                .build();
    }

    private static JournalTemplate template(String name, UUID organizationId) {
        JournalTemplate template = JournalTemplate.create(name, List.of(Map.of("key", "value")));
        template.assignOrganization(organizationId);
        return template;
    }

    /** 저장 형식과 같은 아이템을 만든다(테스트 전용). 감사 값은 저장된 상태를 흉내 낸다. */
    private static Map<String, AttributeValue> item(JournalTemplate template) {
        JournalTemplateDynamoMapper mapper = new JournalTemplateDynamoMapper(new com.fasterxml.jackson.databind.ObjectMapper());
        Map<String, AttributeValue> item = new HashMap<>(mapper.toItem(JournalTemplate.restore(
                template.getPublicId(), template.getOrganizationId(), template.getName(), template.getFields(),
                template.getStatus(), FIXED_NOW, FIXED_NOW, "SYSTEM", "SYSTEM")));
        return item;
    }
}
