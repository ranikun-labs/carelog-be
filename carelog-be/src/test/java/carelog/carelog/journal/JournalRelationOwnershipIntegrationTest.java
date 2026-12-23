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

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * RPL-570(A): 관계 ID와 일지의 소속 관계를 대조하지 않아 같은 조직 다른 담당자가 남의 일지를 읽고 고칠 수 있는지 검증한다.
 * 단언은 "바람직한 계약"으로 쓴다. 현재 코드에서 실패하면 결함 재현이고, 수정 후 통과하면 회귀 테스트가 된다.
 */
@SpringBootTest(classes = CarelogApplication.class)
@ActiveProfiles("test")
@Import(PostgreSqlTestContainerConfiguration.class)
@AutoConfigureMockMvc
class JournalRelationOwnershipIntegrationTest {

    private static final String GATEWAY_SECRET = "test-gateway-internal-secret";

    @Autowired private MockMvc mockMvc;
    @Autowired private UserRepository userRepository;
    @Autowired private RelationRepository relationRepository;
    @Autowired private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("RPL-570: 같은 조직 다른 담당자는 자기 관계 ID로 남의 일지 본문·privateData·이력을 읽거나 고칠 수 없다")
    void sameOrganizationOtherManager_cannotReachForeignJournalThroughOwnRelation() throws Exception {
        UUID org = UUID.randomUUID();
        UUID otherOrg = UUID.randomUUID();
        Manager m1 = saveManager(org);
        Manager m2 = saveManager(org);
        Manager outsider = saveManager(otherOrg);
        Relation r1 = saveRelation(m1.user, saveCustomer(org), org);
        Relation r2 = saveRelation(m2.user, saveCustomer(org), org);
        Relation outsiderRelation = saveRelation(outsider.user, saveCustomer(otherOrg), otherOrg);

        UUID journal = createJournal(m2, r2.getPublicId(), "secret-private-memo");
        String r1Path = "/relations/" + r1.getPublicId() + "/journals/" + journal;

        MvcResult attackGet = mockMvc.perform(as(get(r1Path), m1)).andReturn();
        MvcResult attackHistory = mockMvc.perform(as(get(r1Path + "/history"), m1)).andReturn();
        String journalStateBefore = journalState(journal);
        MvcResult attackPut = mockMvc.perform(as(put(r1Path), m1)
                .contentType(MediaType.APPLICATION_JSON).content(body("hijacked", "hijacked-private"))).andReturn();
        String journalStateAfter = journalState(journal);
        int activeRowsInChainAfterAttack = activeCount(journal);

        // 정상 대조군: 소유자 본인은 200, 다른 조직 사용자는 404.
        int ownerGet = mockMvc.perform(as(get("/relations/" + r2.getPublicId() + "/journals/" + latestActive(journal)), m2))
                .andReturn().getResponse().getStatus();
        int outsiderGet = mockMvc.perform(as(get("/relations/" + outsiderRelation.getPublicId() + "/journals/" + journal), outsider))
                .andReturn().getResponse().getStatus();

        System.out.println("REPRO_570 attack GET=" + attackGet.getResponse().getStatus()
                + " bodyHasPrivate=" + attackGet.getResponse().getContentAsString().contains("secret-private-memo")
                + " HISTORY=" + attackHistory.getResponse().getStatus()
                + " historyHasPrivate=" + attackHistory.getResponse().getContentAsString().contains("secret-private-memo")
                + " PUT=" + attackPut.getResponse().getStatus()
                + " journalBefore=" + journalStateBefore + " journalAfter=" + journalStateAfter
                + " activeRowsInChain=" + activeRowsInChainAfterAttack
                + " | control ownerGET=" + ownerGet + " otherOrgGET=" + outsiderGet);

        assertThat(ownerGet).as("owner control").isEqualTo(200);
        assertThat(outsiderGet).as("other-org control").isEqualTo(404);
        assertThat(attackGet.getResponse().getStatus()).as("attack GET").isIn(403, 404);
        assertThat(attackGet.getResponse().getContentAsString()).doesNotContain("secret-private-memo");
        assertThat(attackHistory.getResponse().getStatus()).as("attack history").isIn(403, 404);
        assertThat(attackHistory.getResponse().getContentAsString()).doesNotContain("secret-private-memo");
        assertThat(attackPut.getResponse().getStatus()).as("attack PUT").isIn(403, 404);
        assertThat(journalStateAfter).as("journal row unchanged").isEqualTo(journalStateBefore);
    }

    @Test
    @DisplayName("RPL-570: 담당 치료사 본인은 자기 관계의 일지를 조회·이력조회·수정할 수 있다(정상 접근 회귀)")
    void owner_canReadHistoryAndUpdateOwnJournal() throws Exception {
        UUID org = UUID.randomUUID();
        Manager m = saveManager(org);
        Relation r = saveRelation(m.user, saveCustomer(org), org);
        UUID journal = createJournal(m, r.getPublicId(), "own-memo");
        String path = "/relations/" + r.getPublicId() + "/journals/" + journal;

        assertThat(mockMvc.perform(as(get(path), m)).andReturn().getResponse().getStatus()).isEqualTo(200);
        assertThat(mockMvc.perform(as(get(path + "/history"), m)).andReturn().getResponse().getStatus()).isEqualTo(200);
        assertThat(mockMvc.perform(as(get("/relations/" + r.getPublicId() + "/journals"), m))
                .andReturn().getResponse().getStatus()).isEqualTo(200);
        assertThat(mockMvc.perform(as(put(path), m).contentType(MediaType.APPLICATION_JSON)
                .content(body("수정", "own-memo-2"))).andReturn().getResponse().getStatus()).isEqualTo(200);
        assertThat(activeCount(journal)).isEqualTo(1);
    }

    @Test
    @DisplayName("RPL-570: 같은 담당자라도 일지가 경로의 관계 소속이 아니면(자기 다른 관계 경로) 404로 거부한다")
    void journalNotBelongingToPathRelation_isNotFoundEvenForSameManager() throws Exception {
        UUID org = UUID.randomUUID();
        Manager m = saveManager(org);
        Relation ra = saveRelation(m.user, saveCustomer(org), org);
        Relation rb = saveRelation(m.user, saveCustomer(org), org);
        UUID journal = createJournal(m, ra.getPublicId(), "memo");

        String wrong = "/relations/" + rb.getPublicId() + "/journals/" + journal;
        assertThat(mockMvc.perform(as(get(wrong), m)).andReturn().getResponse().getStatus()).isEqualTo(404);
        assertThat(mockMvc.perform(as(get(wrong + "/history"), m)).andReturn().getResponse().getStatus()).isEqualTo(404);
        assertThat(mockMvc.perform(as(put(wrong), m).contentType(MediaType.APPLICATION_JSON)
                .content(body("x", "y"))).andReturn().getResponse().getStatus()).isEqualTo(404);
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
