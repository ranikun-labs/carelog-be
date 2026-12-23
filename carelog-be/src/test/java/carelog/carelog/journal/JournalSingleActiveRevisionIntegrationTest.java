package carelog.carelog.journal;

import carelog.carelog.CarelogApplication;
import carelog.carelog.PostgreSqlTestContainerConfiguration;
import carelog.carelog.relation.domain.Relation;
import carelog.carelog.relation.domain.RelationRepository;
import carelog.carelog.user.domain.User;
import carelog.carelog.user.domain.UserRepository;
import carelog.carelog.user.domain.UserRole;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * RPL-571(B): 같은 ACTIVE 일지에 동시 수정 2건이 들어오면 최신(ACTIVE) 개정본이 둘 이상 생기는지 검증한다.
 * 단언은 "바람직한 계약"으로 쓴다. 현재 코드에서 실패하면 결함 재현이고, 수정 후 통과하면 회귀 테스트가 된다.
 */
@SpringBootTest(classes = CarelogApplication.class)
@ActiveProfiles("test")
@Import(PostgreSqlTestContainerConfiguration.class)
@AutoConfigureMockMvc
class JournalSingleActiveRevisionIntegrationTest {

    private static final String GATEWAY_SECRET = "test-gateway-internal-secret";

    @Autowired private MockMvc mockMvc;
    @Autowired private UserRepository userRepository;
    @Autowired private RelationRepository relationRepository;
    @Autowired private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("RPL-571: 같은 ACTIVE 일지에 동시 수정 2건이 와도 ACTIVE 개정본은 1개이고 후속 요청은 409다")
    void concurrentRevisions_leaveExactlyOneActiveRevision() throws Exception {
        UUID org = UUID.randomUUID();
        Manager owner = saveManager(org);
        Relation relation = saveRelation(owner.user, saveCustomer(org), org);
        int rounds = 10;
        int roundsWithMultipleActive = 0;
        int okCount = 0;
        int conflictCount = 0;
        List<String> details = new ArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < rounds; i++) {
                UUID journal = createJournal(owner, relation.getPublicId(), "p" + i);
                String path = "/relations/" + relation.getPublicId() + "/journals/" + journal;
                CountDownLatch ready = new CountDownLatch(2);
                CountDownLatch go = new CountDownLatch(1);
                List<Future<Integer>> futures = new ArrayList<>();
                for (int t = 0; t < 2; t++) {
                    String title = "rev-" + i + "-" + t;
                    futures.add(pool.submit(() -> {
                        ready.countDown();
                        go.await();
                        return mockMvc.perform(as(put(path), owner)
                                        .contentType(MediaType.APPLICATION_JSON).content(body(title, "x")))
                                .andReturn().getResponse().getStatus();
                    }));
                }
                ready.await(10, TimeUnit.SECONDS);
                go.countDown();
                int s1 = futures.get(0).get(30, TimeUnit.SECONDS);
                int s2 = futures.get(1).get(30, TimeUnit.SECONDS);
                okCount += (s1 == 200 ? 1 : 0) + (s2 == 200 ? 1 : 0) == 1 ? 1 : 0;
                conflictCount += (s1 == 409 ? 1 : 0) + (s2 == 409 ? 1 : 0) == 1 ? 1 : 0;
                int active = activeCount(journal);
                if (active > 1) roundsWithMultipleActive++;
                details.add("round" + i + "[" + s1 + "," + s2 + ",active=" + active + "]");
            }
        } finally {
            pool.shutdownNow();
        }
        System.out.println("REPRO_571 rounds=" + rounds + " roundsWithMultipleActive=" + roundsWithMultipleActive
                + " " + String.join(" ", details));
        assertThat(roundsWithMultipleActive).as("rounds with >1 ACTIVE revision").isZero();
        assertThat(okCount).as("동시 2건 중 정확히 1건만 200").isEqualTo(rounds);
        assertThat(conflictCount).as("나머지는 409").isEqualTo(rounds);
    }

    @Test
    @DisplayName("RPL-571: 이미 대체된 일지를 수정하면 409와 data.code=JOURNAL_REVISION_CONFLICT를 반환하고 ACTIVE는 1개로 유지된다")
    void updatingSupersededJournal_returns409WithMachineReadableCode() throws Exception {
        UUID org = UUID.randomUUID();
        Manager owner = saveManager(org);
        Relation relation = saveRelation(owner.user, saveCustomer(org), org);
        UUID journal = createJournal(owner, relation.getPublicId(), "m");
        String path = "/relations/" + relation.getPublicId() + "/journals/" + journal;
        assertThat(mockMvc.perform(as(put(path), owner).contentType(MediaType.APPLICATION_JSON)
                .content(body("v2", "x"))).andReturn().getResponse().getStatus()).isEqualTo(200);

        MvcResult stale = mockMvc.perform(as(put(path), owner).contentType(MediaType.APPLICATION_JSON)
                .content(body("v3", "x"))).andReturn();
        assertThat(stale.getResponse().getStatus()).isEqualTo(409);
        assertThat((String) JsonPath.read(stale.getResponse().getContentAsString(), "$.data.code"))
                .isEqualTo("JOURNAL_REVISION_CONFLICT");
        assertThat(activeCount(journal)).isEqualTo(1);
    }

    // --- helpers ---

    private record Manager(User user, UUID accountId, UUID org) {}

    private Manager saveManager(UUID org) {
        UUID accountId = UUID.randomUUID();
        User user = userRepository.saveAndFlush(User.externalManager(accountId,
                accountId.toString(), accountId + "@example.test", "담당자", org));
        return new Manager(user, accountId, org);
    }

    private User saveCustomer(UUID org) {
        User customer = User.builder().name("고객").role(UserRole.CUSTOMER).build();
        customer.assignOrganization(org);
        return userRepository.saveAndFlush(customer);
    }

    private Relation saveRelation(User manager, User customer, UUID org) {
        Relation relation = Relation.create(manager, customer);
        relation.assignOrganization(org);
        return relationRepository.createIfAbsent(relation).orElseThrow();
    }

    private UUID createJournal(Manager owner, UUID relationPublicId, String privateMemo) throws Exception {
        String created = mockMvc.perform(as(post("/relations/" + relationPublicId + "/journals"), owner)
                        .contentType(MediaType.APPLICATION_JSON).content(body("원본", privateMemo)))
                .andReturn().getResponse().getContentAsString();
        return UUID.fromString(JsonPath.read(created, "$.data.publicId"));
    }

    private static String body(String title, String privateMemo) {
        return """
                {"title":"%s","visitDate":"2026-12-01","caseData":{"memo":"case"},"privateData":{"memo":"%s"}}
                """.formatted(title, privateMemo);
    }

    private String journalState(UUID publicId) {
        return jdbcTemplate.queryForObject(
                "select status || '|' || title from relation_journals where public_id = ?", String.class, publicId);
    }

    /** 같은 기록(원본 + 원본을 previous로 가리키는 개정본) 중 ACTIVE 행 수. */
    private int activeCount(UUID originalPublicId) {
        Integer count = jdbcTemplate.queryForObject("""
                select count(*) from relation_journals j
                where j.status = 'ACTIVE'
                  and (j.public_id = ? or j.previous_id = (select relation_journals_id from relation_journals where public_id = ?))
                """, Integer.class, originalPublicId, originalPublicId);
        return count == null ? 0 : count;
    }

    private UUID latestActive(UUID originalPublicId) {
        return jdbcTemplate.queryForObject("""
                select j.public_id from relation_journals j
                where j.status = 'ACTIVE'
                  and (j.public_id = ? or j.previous_id = (select relation_journals_id from relation_journals where public_id = ?))
                order by j.relation_journals_id desc limit 1
                """, UUID.class, originalPublicId, originalPublicId);
    }

    private MockHttpServletRequestBuilder as(MockHttpServletRequestBuilder request, Manager caller) {
        return request
                .header("X-Gateway-Secret", GATEWAY_SECRET)
                .header("X-User-Id", caller.accountId.toString())
                .header("X-Organization-Id", caller.org.toString())
                .header("X-Role", "MANAGER")
                .header("X-Public-Id", caller.user.getPublicId().toString());
    }
}
