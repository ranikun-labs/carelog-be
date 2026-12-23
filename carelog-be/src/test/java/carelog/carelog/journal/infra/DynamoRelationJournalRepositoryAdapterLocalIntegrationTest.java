package carelog.carelog.journal.infra;

import carelog.carelog.common.config.TenantContext;
import carelog.carelog.common.config.audit.AuditorAwareImpl;
import carelog.carelog.common.crypto.FieldEncryptionException;
import carelog.carelog.common.crypto.InMemoryOrganizationKeys;
import carelog.carelog.common.crypto.OrganizationKeyException;
import carelog.carelog.common.dynamodb.ResponseLosingHttpClient;
import carelog.carelog.common.web.exception.CustomException;
import carelog.carelog.common.web.exception.ExceptionStatus;
import carelog.carelog.journal.domain.JournalStatus;
import carelog.carelog.journal.domain.JournalTemplate;
import carelog.carelog.journal.domain.RelationJournal;
import carelog.carelog.journal.domain.RelationJournalRepository;
import carelog.carelog.relation.domain.Relation;
import carelog.carelog.user.domain.User;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.AdditionalAnswers;
import org.springframework.dao.ConcurrencyFailureException;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.CancellationReason;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * DynamoDB 어댑터에 일지 저장소 계약 테스트를 적용하고 암호화, 관계 확인, 크기, 응답 유실을 더 본다.
 * DynamoDB Local(Docker)이 필요하다. 관계 항목은 키만 직접 넣는다. 실제 관계 저장소와의 연결은
 * {@link JournalDynamoStoreApiIntegrationTest}가 확인한다.
 */
class DynamoRelationJournalRepositoryAdapterLocalIntegrationTest extends RelationJournalRepositoryContractTest {

    private static final InMemoryOrganizationKeys KEYS = new InMemoryOrganizationKeys();
    private static LocalJournalTables tables;

    @BeforeAll
    static void start() {
        tables = new LocalJournalTables();
    }

    @AfterAll
    static void stop() {
        tables.close();
    }

    @Override
    protected RelationJournalRepository repository() {
        return adapter(tables.client, KEYS, Clock.systemUTC());
    }

    private static DynamoRelationJournalRepositoryAdapter adapter(
            DynamoDbClient client, InMemoryOrganizationKeys keys, Clock clock) {
        return new DynamoRelationJournalRepositoryAdapter(client, LocalJournalTables.JOURNALS,
                LocalJournalTables.RELATIONS, clock, new AuditorAwareImpl(), new ObjectMapper(), keys.open());
    }

    @Override
    protected Relation newRelation(UUID organizationId) {
        KEYS.rotate(organizationId);
        return relation(User.managerReference(UUID.randomUUID(), organizationId),
                User.customerReference(UUID.randomUUID(), organizationId));
    }

    private static Relation relation(User manager, User customer) {
        Relation relation = Relation.create(manager, customer);
        relation.assignOrganization(manager.getOrganizationId());
        Map<String, AttributeValue> item = new HashMap<>(pairKey(relation));
        item.put("relationId", AttributeValue.fromS(relation.getPublicId().toString()));
        tables.client.putItem(put -> put.tableName(LocalJournalTables.RELATIONS).item(item));
        return relation;
    }

    private static void deleteRelation(Relation relation) {
        tables.client.deleteItem(delete -> delete.tableName(LocalJournalTables.RELATIONS).key(pairKey(relation)));
    }

    private static Map<String, AttributeValue> pairKey(Relation relation) {
        return Map.of("pk", AttributeValue.fromS("ORG#" + relation.getOrganizationId()),
                "sk", AttributeValue.fromS("RELATION_PAIR#" + relation.getManager().getPublicId()
                        + "#" + relation.getCustomer().getPublicId()));
    }

    @Override
    protected <T> T inOrganization(UUID organizationId, Supplier<T> work) {
        TenantContext.set(organizationId);
        try {
            return work.get();
        } finally {
            TenantContext.clear();
        }
    }

    @Test
    void 제목과_본문은_저장된_어떤_값에도_원문으로_남지_않고_인덱스에는_키만_있다() {
        UUID org = UUID.randomUUID();
        Relation relation = newRelation(org);
        RelationJournal journal = RelationJournal.create(relation, JournalTemplate.reference(UUID.randomUUID(), org),
                "비밀제목", LocalDate.of(2026, 12, 1), Map.of("비밀키", "비밀업무"), Map.of("이름", "비밀이름"));
        journal.assignOrganization(org);
        inOrganization(org, () -> repository().save(journal));
        replace(org, journal.getPublicId(), relation, "비밀수정");

        List<Map<String, AttributeValue>> items = items(relation);
        assertThat(items).hasSize(2).allSatisfy(item -> {
            assertThat(item.toString()).doesNotContain("비밀", "이름", "memo", "private-2", "case-2");
            for (String field : List.of("title", "caseData", "privateData")) {
                assertThat(item.get(field).s()).startsWith("ce1:");
            }
        });
        assertThat(tables.client.query(query -> query.tableName(LocalJournalTables.JOURNALS)
                .indexName(JournalDynamoMapper.LIST_INDEX).keyConditionExpression("pk = :pk")
                .expressionAttributeValues(Map.of(":pk", items.get(0).get("pk")))).items())
                .hasSize(2).allSatisfy(item -> assertThat(item).containsOnlyKeys("pk", "sk", "listKey"));
        assertThat(find(org, journal.getPublicId(), relation, JournalStatus.SUPERSEDED)).get().satisfies(found -> {
            assertThat(found.getTitle()).isEqualTo("비밀제목");
            assertThat(found.getTemplate().getPublicId()).isEqualTo(journal.getTemplate().getPublicId());
        });
    }

    @Test
    void 수정해도_옛_일지의_암호문은_그대로이고_키를_교체한_뒤에도_이력을_읽는다() {
        UUID org = UUID.randomUUID();
        Relation relation = newRelation(org);
        RelationJournal v1 = saveJournal(relation, org, "v1");
        Map<String, AttributeValue> before = item(v1);
        String newKey = KEYS.rotate(org).value();

        RelationJournal v2 = replace(org, v1.getPublicId(), relation, "v2").orElseThrow();

        Map<String, AttributeValue> after = item(v1);
        for (String same : List.of("title", "caseData", "privateData", "createdAt", "createdBy")) {
            assertThat(after.get(same)).isEqualTo(before.get(same));
        }
        assertThat(after.get("status").s()).isEqualTo("SUPERSEDED");
        assertThat(after.get("listKey").s()).isEqualTo(before.get("listKey").s().replace("ACTIVE#", "SUPERSEDED#"));
        assertThat(item(v2).get("title").s()).startsWith("ce1:" + newKey + ":");
        assertThat(inOrganization(org, () -> repository().findPreviousRevision(v2))).get()
                .extracting(RelationJournal::getTitle).isEqualTo("v1");
    }

    @Test
    void 다른_일지나_다른_관계나_다른_필드로_옮긴_암호문은_읽지_않는다() {
        UUID org = UUID.randomUUID();
        Relation relation = newRelation(org);
        RelationJournal journal = saveJournal(relation, org, "원본");
        Map<String, AttributeValue> sibling = item(saveJournal(relation, org, "같은 관계"));
        Map<String, AttributeValue> elsewhere = item(saveJournal(newRelation(org), org, "다른 관계"));

        for (Map<String, String> moved : List.of(
                Map.of("title", sibling.get("title").s()),
                Map.of("privateData", elsewhere.get("privateData").s()),
                Map.of("caseData", item(journal).get("privateData").s()),
                Map.of("title", "원문"))) {
            assertUnreadable(journal, item -> moved.forEach((name, value) -> item.put(name, AttributeValue.fromS(value))),
                    FieldEncryptionException.class, "");
        }
    }

    @Test
    void 항목의_식별자가_키와_다르거나_필수_값이_없으면_되살리지_않고_실패한다() {
        UUID org = UUID.randomUUID();
        RelationJournal journal = saveJournal(newRelation(org), org, "원본");

        for (String id : List.of("organizationId", "relationId", "publicId")) {
            assertUnreadable(journal, item -> item.put(id, AttributeValue.fromS(UUID.randomUUID().toString())),
                    IllegalStateException.class, "키와 다르다");
        }
        for (String required : List.of("organizationId", "relationId", "publicId", "status", "visitDate",
                "title", "caseData", "createdAt", "updatedAt", "createdBy", "updatedBy")) {
            assertUnreadable(journal, item -> item.remove(required), IllegalStateException.class, required);
        }
    }

    /** 항목을 바꿔 두고 상세와 목록이 모두 실패하는지 본 뒤 되돌린다. */
    private void assertUnreadable(RelationJournal journal, Consumer<Map<String, AttributeValue>> change,
                                  Class<? extends Throwable> type, String message) {
        UUID org = journal.getOrganizationId();
        Map<String, AttributeValue> stored = item(journal);
        Map<String, AttributeValue> changed = new HashMap<>(stored);
        change.accept(changed);
        put(changed);
        for (Supplier<?> read : List.<Supplier<?>>of(
                () -> find(org, journal.getPublicId(), journal.getRelation(), JournalStatus.ACTIVE),
                () -> list(org, journal.getRelation(), JournalStatus.ACTIVE))) {
            assertThatThrownBy(read::get).isInstanceOf(type).hasMessageContaining(message)
                    .hasMessageNotContaining("원본").hasMessageNotContaining("ce1:");
        }
        put(stored);
    }

    @Test
    void 상태와_목록_키가_다르면_목록은_실패한다() {
        UUID org = UUID.randomUUID();
        RelationJournal journal = saveJournal(newRelation(org), org, "원본");
        Map<String, AttributeValue> changed = new HashMap<>(item(journal));
        changed.put("status", AttributeValue.fromS("SUPERSEDED"));
        put(changed);

        assertThatThrownBy(() -> list(org, journal.getRelation(), JournalStatus.ACTIVE))
                .hasMessageContaining("목록 키와 다르다");
    }

    @Test
    void 조직_키가_없으면_저장도_읽기도_하지_않는다() {
        UUID org = UUID.randomUUID();
        Relation relation = newRelation(org);
        RelationJournal saved = saveJournal(relation, org, "원본");
        RelationJournalRepository keyless = adapter(tables.client, new InMemoryOrganizationKeys(), Clock.systemUTC());

        assertThatThrownBy(() -> inOrganization(org, () -> keyless.save(newJournal(relation, org, "새 일지"))))
                .isInstanceOf(OrganizationKeyException.class);
        assertThatThrownBy(() -> inOrganization(org, () -> keyless.findByPublicIdAndRelationAndStatus(
                saved.getPublicId(), relation, JournalStatus.ACTIVE))).isInstanceOf(OrganizationKeyException.class);
        assertThat(items(relation)).hasSize(1);
    }

    @Test
    void 조직_정보가_없으면_실패하고_다른_조직이나_관계의_일지로는_저장하지_않는다() {
        UUID org = UUID.randomUUID();
        Relation relation = newRelation(org);
        RelationJournal saved = saveJournal(relation, org, "원본");

        for (Supplier<?> work : List.<Supplier<?>>of(
                () -> repository().save(newJournal(relation, org, "새 일지")),
                () -> repository().findAllByRelationAndStatus(relation, JournalStatus.ACTIVE),
                () -> repository().findByPublicIdAndRelationAndStatus(
                        saved.getPublicId(), relation, JournalStatus.ACTIVE),
                () -> repository().replaceActiveRevision(
                        saved.getPublicId(), relation, existing -> revisionOf(existing, org, "수정")))) {
            assertThatThrownBy(work::get).isInstanceOf(IllegalStateException.class);
        }

        UUID other = UUID.randomUUID();
        KEYS.rotate(other);
        for (Supplier<?> work : List.<Supplier<?>>of(
                () -> inOrganization(other, () -> repository().save(newJournal(relation, org, "새 일지"))),
                () -> inOrganization(org, () -> repository().save(newJournal(relation, other, "새 일지"))),
                () -> inOrganization(org, () -> repository().replaceActiveRevision(saved.getPublicId(), relation,
                        existing -> newJournal(relation, org, "이전을 가리키지 않음"))),
                () -> inOrganization(org, () -> repository().replaceActiveRevision(saved.getPublicId(), relation,
                        existing -> revisionOf(existing, other, "다른 조직"))))) {
            assertThatThrownBy(work::get).isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(items(relation)).hasSize(1);
    }

    @Test
    void 관계가_삭제되거나_다시_만들어졌으면_작성과_수정이_404이고_아무것도_바뀌지_않는다() {
        UUID org = UUID.randomUUID();
        Relation old = newRelation(org);
        RelationJournal saved = saveJournal(old, org, "원본");
        List<Map<String, AttributeValue>> before = items(old);

        deleteRelation(old);
        assertRelationGone(old, saved, repository());
        Relation renewed = relation(old.getManager(), old.getCustomer());
        assertRelationGone(old, saved, repository());

        assertThat(items(old)).isEqualTo(before);
        assertThat(items(renewed)).isEmpty();
    }

    @Test
    void 저장하기_직전에_관계가_삭제돼도_404이고_아무것도_바뀌지_않는다() {
        UUID org = UUID.randomUUID();
        Relation relation = newRelation(org);
        RelationJournal saved = saveJournal(relation, org, "원본");
        List<Map<String, AttributeValue>> before = items(relation);
        DynamoDbClient client = delegating();
        doAnswer(call -> {
            deleteRelation(relation);
            return tables.client.transactWriteItems(call.<TransactWriteItemsRequest>getArgument(0));
        }).when(client).transactWriteItems(any(TransactWriteItemsRequest.class));

        assertRelationGone(relation, saved, adapter(client, KEYS, Clock.systemUTC()));

        assertThat(items(relation)).isEqualTo(before);
    }

    private void assertRelationGone(Relation relation, RelationJournal saved, RelationJournalRepository repository) {
        UUID org = relation.getOrganizationId();
        assertStatus(() -> inOrganization(org, () -> repository.save(newJournal(relation, org, "새 일지"))),
                ExceptionStatus.RELATION_NOT_FOUND);
        assertStatus(() -> inOrganization(org, () -> repository.replaceActiveRevision(saved.getPublicId(), relation,
                existing -> revisionOf(existing, org, "수정"))), ExceptionStatus.RELATION_NOT_FOUND);
    }

    @Test
    void 저장하기_직전에_다른_수정이_끝나면_409이고_유효한_본은_하나다() {
        UUID org = UUID.randomUUID();
        Relation relation = newRelation(org);
        RelationJournal v1 = saveJournal(relation, org, "v1");
        DynamoDbClient client = delegating();
        doAnswer(call -> {
            replace(org, v1.getPublicId(), relation, "먼저 끝난 수정");
            TenantContext.set(org);
            return tables.client.transactWriteItems(call.<TransactWriteItemsRequest>getArgument(0));
        }).when(client).transactWriteItems(any(TransactWriteItemsRequest.class));

        assertStatus(() -> inOrganization(org, () -> adapter(client, KEYS, Clock.systemUTC()).replaceActiveRevision(
                v1.getPublicId(), relation, existing -> revisionOf(existing, org, "늦은 수정"))),
                ExceptionStatus.JOURNAL_REVISION_CONFLICT);

        assertThat(list(org, relation, JournalStatus.ACTIVE))
                .extracting(RelationJournal::getTitle).containsExactly("먼저 끝난 수정");
        assertThat(items(relation)).hasSize(2);
    }

    @Test
    void 충돌이_끝까지_계속되면_10번_뒤_오류이고_새_개정본은_한_번만_만든다() {
        UUID org = UUID.randomUUID();
        Relation relation = newRelation(org);
        RelationJournal v1 = saveJournal(relation, org, "v1");
        DynamoDbClient client = delegating();
        doThrow(TransactionCanceledException.builder().message("충돌").cancellationReasons(
                CancellationReason.builder().code("TransactionConflict").build(),
                CancellationReason.builder().code("None").build(),
                CancellationReason.builder().code("None").build()).build())
                .when(client).transactWriteItems(any(TransactWriteItemsRequest.class));
        AtomicInteger made = new AtomicInteger();

        assertThatThrownBy(() -> inOrganization(org, () -> adapter(client, KEYS, Clock.systemUTC())
                .replaceActiveRevision(v1.getPublicId(), relation, existing -> {
                    made.incrementAndGet();
                    return revisionOf(existing, org, "v2");
                }))).isInstanceOf(ConcurrencyFailureException.class);

        assertThat(made).hasValue(1);
        verify(client, times(10)).transactWriteItems(any(TransactWriteItemsRequest.class));
        assertThat(items(relation)).hasSize(1);
    }

    @Test
    void 새_개정본을_만들지_못하면_쓰기를_시도하지_않는다() {
        UUID org = UUID.randomUUID();
        Relation relation = newRelation(org);
        RelationJournal v1 = saveJournal(relation, org, "v1");
        DynamoDbClient client = delegating();

        assertStatus(() -> inOrganization(org, () -> adapter(client, KEYS, Clock.systemUTC())
                .replaceActiveRevision(v1.getPublicId(), relation, existing -> {
                    throw new CustomException(ExceptionStatus.JOURNAL_TEMPLATE_NOT_FOUND);
                })), ExceptionStatus.JOURNAL_TEMPLATE_NOT_FOUND);

        verify(client, never()).transactWriteItems(any(TransactWriteItemsRequest.class));
    }

    /**
     * 저장할 수 있는 가장 큰 일지를 실제로 저장하고 수정해, 계산한 크기가 저장소의 한도와 맞는지 확인한다.
     * 저장할 때는 시각과 작성자를 짧게, 수정할 때는 길게 해 대체된 항목이 가장 많이 늘어나게 한다.
     */
    @Test
    void 저장할_수_있는_가장_큰_일지도_수정할_수_있고_넘으면_413이며_아무것도_쓰지_않는다() {
        UUID org = UUID.randomUUID();
        Relation relation = newRelation(org);
        RelationJournalRepository shortest = adapter("2026-12-01T00:00:00Z", "SYSTEM");
        RelationJournalRepository longest = adapter("2026-12-01T01:02:03.123456Z", UUID.randomUUID().toString());
        // 저장되지 않을 만큼 큰 값에서 시작해 처음 저장되는 크기를 찾는다. 평문 3바이트가 암호문 4글자가 된다
        int length = 309_000;
        RelationJournal largest = null;
        while (largest == null) {
            RelationJournal candidate = sized(relation, length);
            try {
                largest = inOrganization(org, () -> shortest.save(candidate));
            } catch (CustomException tooLarge) {
                assertThat(tooLarge.getExceptionStatus()).isEqualTo(ExceptionStatus.JOURNAL_TOO_LARGE);
                assertThat(items(relation)).isEmpty();
                length -= 3;
            }
        }
        RelationJournal saved = largest;
        int tooLong = length + 3;

        assertThat(JournalDynamoMapper.sizeOf(item(saved)))
                .isBetween(DynamoRelationJournalRepositoryAdapter.MAX_ITEM_BYTES - 100,
                        DynamoRelationJournalRepositoryAdapter.MAX_ITEM_BYTES);
        assertStatus(() -> inOrganization(org, () -> longest.replaceActiveRevision(saved.getPublicId(), relation,
                existing -> sizedRevision(existing, tooLong))), ExceptionStatus.JOURNAL_TOO_LARGE);
        assertThat(items(relation)).hasSize(1);

        inOrganization(org, () -> longest.replaceActiveRevision(saved.getPublicId(), relation,
                existing -> revisionOf(existing, org, "수정"))).orElseThrow();

        assertThat(find(org, saved.getPublicId(), relation, JournalStatus.SUPERSEDED)).get()
                .extracting(found -> ((String) found.getCaseData().get("a")).length()).isEqualTo(tooLong - 3);
        assertThat(JournalDynamoMapper.sizeOf(item(saved)))
                .isLessThanOrEqualTo(DynamoRelationJournalRepositoryAdapter.MAX_ITEM_BYTES);
    }

    private static DynamoRelationJournalRepositoryAdapter adapter(String now, String auditor) {
        return new DynamoRelationJournalRepositoryAdapter(tables.client, LocalJournalTables.JOURNALS,
                LocalJournalTables.RELATIONS, Clock.fixed(Instant.parse(now), ZoneOffset.UTC),
                () -> Optional.of(auditor), new ObjectMapper(), KEYS.open());
    }

    private static RelationJournal sizedRevision(RelationJournal existing, int length) {
        RelationJournal revision = RelationJournal.createAsRevision(existing.getRelation(), null, "제목",
                LocalDate.of(2026, 12, 1), Map.of("a", "a".repeat(length)), null, existing);
        revision.assignOrganization(existing.getOrganizationId());
        return revision;
    }

    private static RelationJournal sized(Relation relation, int length) {
        RelationJournal journal = RelationJournal.create(relation, null, "제목", LocalDate.of(2026, 12, 1),
                Map.of("a", "a".repeat(length)), null);
        journal.assignOrganization(relation.getOrganizationId());
        return journal;
    }

    @Test
    void 목록이_여러_쪽으로_나뉘어도_빠짐없이_최신_방문일부터_돌려준다() {
        UUID org = UUID.randomUUID();
        Relation relation = newRelation(org);
        List<UUID> newestFirst = new ArrayList<>();
        // 방문일 순서와 저장 순서를 다르게 하고, 전체가 1MB를 넘게 한다
        for (int day : List.of(9, 10, 8, 11, 7, 12)) {
            RelationJournal journal = RelationJournal.create(relation, null, "일지", LocalDate.of(2026, 12, day),
                    Map.of("a", "a".repeat(200_000)), null);
            journal.assignOrganization(org);
            inOrganization(org, () -> repository().save(journal));
        }
        list(org, relation, JournalStatus.ACTIVE).forEach(journal -> newestFirst.add(journal.getPublicId()));
        replace(org, newestFirst.get(5), relation, "수정");

        assertThat(list(org, relation, JournalStatus.ACTIVE))
                .extracting(journal -> journal.getVisitDate().getDayOfMonth()).containsExactly(12, 11, 10, 9, 8, 2);
        DynamoDbClient paging = delegating();
        doAnswer(call -> tables.client.query(call.<QueryRequest>getArgument(0).toBuilder().limit(2).build()))
                .when(paging).query(any(QueryRequest.class));
        assertThat(inOrganization(org, () -> adapter(paging, KEYS, Clock.systemUTC())
                .findAllByRelationAndStatus(relation, JournalStatus.ACTIVE))).hasSize(6);
    }

    @Test
    void 이전_개정본이_적혀_있는데_없으면_이력을_끝난_것으로_보지_않고_실패한다() {
        UUID org = UUID.randomUUID();
        Relation relation = newRelation(org);
        RelationJournal v1 = saveJournal(relation, org, "v1");
        RelationJournal v2 = replace(org, v1.getPublicId(), relation, "v2").orElseThrow();
        Map<String, AttributeValue> lost = item(v1);
        tables.client.deleteItem(delete -> delete.tableName(LocalJournalTables.JOURNALS)
                .key(Map.of("pk", lost.get("pk"), "sk", lost.get("sk"))));

        assertThatThrownBy(() -> inOrganization(org, () -> repository().findPreviousRevision(v2)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("이전 개정본이 저장소에 없다");
    }

    @Test
    void 저장됐지만_응답만_잃으면_한_번만_저장하고_끝까지_잃으면_성공이나_충돌로_꾸미지_않는다() {
        UUID org = UUID.randomUUID();
        Relation relation = newRelation(org);
        try (ResponseLosingHttpClient http = new ResponseLosingHttpClient();
             DynamoDbClient client = DynamoDbClient.builder()
                     .endpointOverride(URI.create(tables.endpoint())).region(Region.US_EAST_1).httpClient(http)
                     .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local")))
                     .build()) {
            RelationJournalRepository repository = adapter(client, KEYS, Clock.systemUTC());

            http.loseNextWriteResponses(1);
            RelationJournal v1 = inOrganization(org, () -> repository.save(newJournal(relation, org, "v1")));
            assertSameTokenRetried(http);
            http.loseNextWriteResponses(1);
            RelationJournal v2 = inOrganization(org, () -> repository.replaceActiveRevision(
                    v1.getPublicId(), relation, existing -> revisionOf(existing, org, "v2"))).orElseThrow();
            assertSameTokenRetried(http);
            assertThat(items(relation)).hasSize(2);

            http.loseNextWriteResponses(Integer.MAX_VALUE);
            assertThatThrownBy(() -> inOrganization(org, () -> repository.replaceActiveRevision(
                    v2.getPublicId(), relation, existing -> revisionOf(existing, org, "v3"))))
                    .isInstanceOf(SdkClientException.class).hasMessageNotContaining("v3");
            assertSameTokenRetried(http);
            http.loseNextWriteResponses(0);

            // 다시 보내면 이미 저장된 것을 409로 알 수 있고 유효한 본은 하나다
            assertStatus(() -> replace(org, v2.getPublicId(), relation, "v3"),
                    ExceptionStatus.JOURNAL_REVISION_CONFLICT);
            assertThat(list(org, relation, JournalStatus.ACTIVE))
                    .extracting(RelationJournal::getTitle).containsExactly("v3");
        }
    }

    private static void assertSameTokenRetried(ResponseLosingHttpClient http) {
        assertThat(http.writeTokens).hasSizeGreaterThan(1).doesNotContain("");
        assertThat(http.writeTokens.stream().distinct()).hasSize(1);
    }

    private static DynamoDbClient delegating() {
        return mock(DynamoDbClient.class, AdditionalAnswers.delegatesTo(tables.client));
    }

    private static void assertStatus(org.assertj.core.api.ThrowableAssert.ThrowingCallable work, ExceptionStatus status) {
        assertThatThrownBy(work).isInstanceOf(CustomException.class).hasFieldOrPropertyWithValue("exceptionStatus", status);
    }

    private static List<Map<String, AttributeValue>> items(Relation relation) {
        return tables.client.query(query -> query.tableName(LocalJournalTables.JOURNALS).consistentRead(true)
                .keyConditionExpression("pk = :pk").expressionAttributeValues(Map.of(":pk", AttributeValue.fromS(
                        JournalDynamoMapper.partitionKey(relation.getOrganizationId(), relation.getPublicId())))))
                .items();
    }

    private static Map<String, AttributeValue> item(RelationJournal journal) {
        return tables.client.getItem(get -> get.tableName(LocalJournalTables.JOURNALS).consistentRead(true)
                .key(JournalDynamoMapper.key(journal.getOrganizationId(), journal.getRelation().getPublicId(),
                        journal.getPublicId()))).item();
    }

    private static void put(Map<String, AttributeValue> item) {
        tables.client.putItem(request -> request.tableName(LocalJournalTables.JOURNALS).item(item));
    }
}
