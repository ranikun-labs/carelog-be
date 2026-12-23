package carelog.carelog.journal.infra;

import carelog.carelog.CarelogApplication;
import carelog.carelog.PostgreSqlTestContainerConfiguration;
import carelog.carelog.user.app.projection.ExternalManagerProjectionService;
import carelog.carelog.user.app.projection.ExternalManagerProjectionService.Projection;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 모든 제품 저장소를 DynamoDB로 켠 실제 앱에서 일지 API가 같은 상태 코드와 접근 판정을 지키는지 확인한다. */
@SpringBootTest(classes = CarelogApplication.class)
@ActiveProfiles("test")
@Import(PostgreSqlTestContainerConfiguration.class)
@AutoConfigureMockMvc
@DirtiesContext
@ExtendWith(OutputCaptureExtension.class)
class JournalDynamoStoreApiIntegrationTest {

    private static LocalJournalTables tables;

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ExternalManagerProjectionService projection;

    @DynamicPropertySource
    static void dynamoDbStores(DynamicPropertyRegistry registry) {
        tables = new LocalJournalTables();
        System.setProperty("aws.accessKeyId", "local");
        System.setProperty("aws.secretAccessKey", "local");
        String endpoint = tables.endpoint();
        for (String store : List.of(
                "customer", "customer-event", "organization", "organization-key", "journal", "journal-template")) {
            if (store.equals("journal")) {
                LocalJournalTables.createJournalTable(tables.client, store);
            } else {
                tables.createTable(store);
            }
            registry.add("carelog." + store + ".store", () -> "dynamodb");
            registry.add("carelog." + store + ".dynamodb.table-name", () -> store);
            registry.add("carelog." + store + ".dynamodb.region", () -> "us-east-1");
            registry.add("carelog." + store + ".dynamodb.endpoint", () -> endpoint);
        }
        registry.add("carelog.relation.store", () -> "dynamodb");
        byte[] wrappingKey = new byte[32];
        new SecureRandom().nextBytes(wrappingKey);
        registry.add("carelog.organization-key.local.wrapping-key",
                () -> Base64.getEncoder().encodeToString(wrappingKey));
    }

    @AfterAll
    static void stop() {
        System.clearProperty("aws.accessKeyId");
        System.clearProperty("aws.secretAccessKey");
        tables.close();
    }

    @Test
    void 작성_수정_목록_이력이_이어지고_저장소와_로그에_원문이_남지_않는다(CapturedOutput output) throws Exception {
        Projection manager = signUp();
        String relation = createRelation(manager);
        String path = "/relations/" + relation + "/journals";
        String template = JsonPath.read(mockMvc.perform(json(post("/journal-templates"), manager,
                        "{\"name\": \"양식\", \"fields\": [{\"key\": \"a\"}]}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString(), "$.data.publicId");

        String v1 = write(post(path), manager, "비밀첫글", template);
        String v2 = JsonPath.read(mockMvc.perform(json(put(path + "/" + v1), manager, body("비밀둘째글", null)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.title").value("비밀둘째글"))
                .andReturn().getResponse().getContentAsString(), "$.data.publicId");

        mockMvc.perform(as(get(path), manager)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data", hasSize(1)))
                .andExpect(jsonPath("$.data[0].publicId").value(v2))
                .andExpect(jsonPath("$.data[0].relationPublicId").value(relation))
                .andExpect(jsonPath("$.data[0].caseData.memo").value("비밀업무"))
                .andExpect(jsonPath("$.data[0].privateData.name").value("비밀이름"))
                .andExpect(jsonPath("$.data[0].status").value("ACTIVE"));
        mockMvc.perform(as(get(path + "/" + v2 + "/history"), manager)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data", hasSize(2)))
                .andExpect(jsonPath("$.data[1].publicId").value(v1))
                .andExpect(jsonPath("$.data[1].templatePublicId").value(template))
                .andExpect(jsonPath("$.data[1].status").value("SUPERSEDED"));
        mockMvc.perform(as(get(path + "/" + v1), manager)).andExpect(status().isNotFound());
        mockMvc.perform(json(put(path + "/" + v1), manager, body("늦은 수정", null))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.data.code").value("JOURNAL_REVISION_CONFLICT"));

        assertThat(tables.client.scanPaginator(scan -> scan.tableName("journal")).items().stream().toList())
                .hasSizeGreaterThanOrEqualTo(2)
                .allSatisfy(item -> assertThat(item.toString()).doesNotContain("비밀"));
        assertThat(output.getAll()).doesNotContain("비밀");
        assertThat(jdbc.queryForObject("select count(*) from relation_journals where organization_id = ?",
                Integer.class, manager.organizationId())).isZero();
    }

    @Test
    void 관계와_담당자와_템플릿_판정이_같고_종결된_관계에는_쓸_수_있다() throws Exception {
        Projection manager = signUp();
        Projection outsider = signUp();
        String relation = createRelation(manager);
        String path = "/relations/" + relation + "/journals";
        String otherPath = "/relations/" + createRelation(manager) + "/journals";
        String journal = write(post(path), manager, "글", null);
        String missingTemplate = UUID.randomUUID().toString();

        // 다른 조직에서는 관계가 있는지도 알 수 없고, 다른 관계의 경로로는 일지를 찾을 수 없다
        for (MockHttpServletRequestBuilder request : List.of(get(path), get(path + "/" + journal))) {
            mockMvc.perform(as(request, outsider)).andExpect(status().isNotFound());
        }
        mockMvc.perform(json(post(path), outsider, body("글", null))).andExpect(status().isNotFound());
        mockMvc.perform(as(get(otherPath + "/" + journal), manager)).andExpect(status().isNotFound());
        mockMvc.perform(json(put(otherPath + "/" + journal), manager, body("수정", null))).andExpect(status().isNotFound());
        mockMvc.perform(json(post(path), manager, body("글", missingTemplate))).andExpect(status().isNotFound());
        mockMvc.perform(json(put(path + "/" + journal), manager, body("수정", missingTemplate)))
                .andExpect(status().isNotFound());
        // 필수 값이 빠진 요청은 지금 PostgreSQL 저장소와 같은 응답이고 저장되지 않는다
        mockMvc.perform(json(post(path), manager, "{\"visitDate\": \"2026-12-01\", \"caseData\": {}}"))
                .andExpect(status().isInternalServerError());
        mockMvc.perform(json(post(path), manager, """
                {"title": "큰 글", "visitDate": "2026-12-01", "caseData": {"a": "%s"}}""".formatted("a".repeat(400_000))))
                .andExpect(status().isPayloadTooLarge());
        mockMvc.perform(as(get(path), manager)).andExpect(jsonPath("$.data", hasSize(1)));

        mockMvc.perform(json(patch("/relations/" + relation + "/status"), manager, "{\"status\": \"TERMINATED\"}"))
                .andExpect(status().isOk());
        write(post(path), manager, "종결 뒤 글", null);
        mockMvc.perform(json(put(path + "/" + journal), manager, body("종결 뒤 수정", null))).andExpect(status().isOk());

        mockMvc.perform(as(delete("/relations/" + relation), manager)).andExpect(status().is2xxSuccessful());
        mockMvc.perform(as(get(path), manager)).andExpect(status().isNotFound());
        mockMvc.perform(json(post(path), manager, body("글", null))).andExpect(status().isNotFound());
    }

    private String write(MockHttpServletRequestBuilder request, Projection manager, String title, String template)
            throws Exception {
        return JsonPath.read(mockMvc.perform(json(request, manager, body(title, template)))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString(), "$.data.publicId");
    }

    private static String body(String title, String template) {
        return """
                {"title": "%s", "visitDate": "2026-12-01", "templatePublicId": %s,
                 "caseData": {"memo": "비밀업무"}, "privateData": {"name": "비밀이름"}}
                """.formatted(title, template == null ? "null" : "\"" + template + "\"");
    }

    private String createRelation(Projection manager) throws Exception {
        String customer = JsonPath.read(mockMvc.perform(json(post("/users/customers"), manager,
                        "{\"displayName\": \"고객\"}").header("Idempotency-Key", UUID.randomUUID().toString()))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString(), "$.data.publicId");
        return JsonPath.read(mockMvc.perform(json(post("/relations"), manager,
                        "{\"customerPublicId\": \"" + customer + "\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString(), "$.data.publicId");
    }

    private Projection signUp() {
        UUID account = UUID.randomUUID();
        return projection.project(account, account.toString(), account + "@example.test", "담당자");
    }

    private static MockHttpServletRequestBuilder json(
            MockHttpServletRequestBuilder request, Projection manager, String body) {
        return as(request, manager).contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private static MockHttpServletRequestBuilder as(MockHttpServletRequestBuilder request, Projection manager) {
        return request
                .header("X-Gateway-Secret", "test-gateway-internal-secret")
                .header("X-User-Id", manager.externalAccountId().toString())
                .header("X-Organization-Id", manager.organizationId().toString())
                .header("X-Role", "MANAGER")
                .header("X-Public-Id", manager.publicId().toString());
    }
}
