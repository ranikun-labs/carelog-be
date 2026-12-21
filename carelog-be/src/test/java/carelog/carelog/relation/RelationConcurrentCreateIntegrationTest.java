package carelog.carelog.relation;

import carelog.carelog.CarelogApplication;
import carelog.carelog.PostgreSqlTestContainerConfiguration;
import carelog.carelog.user.domain.User;
import carelog.carelog.user.domain.UserRepository;
import carelog.carelog.user.domain.UserRole;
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

/**
 * RPL-572: 같은 manager·customer 관계 생성 요청 2건이 동시에 와도 관계 행은 1개, 응답은 201+409,
 * 이후 쌍 조회는 200이어야 한다. 고객 행 잠금으로 생성을 직렬화하는 수정의 회귀 시험이다.
 */
@SpringBootTest(classes = CarelogApplication.class)
@ActiveProfiles("test")
@Import(PostgreSqlTestContainerConfiguration.class)
@AutoConfigureMockMvc
class RelationConcurrentCreateIntegrationTest {

    private static final String GATEWAY_SECRET = "test-gateway-internal-secret";

    @Autowired private MockMvc mockMvc;
    @Autowired private UserRepository userRepository;
    @Autowired private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("RPL-572: 같은 관계 동시 생성 2건은 1행만 남기고 후속 요청은 409, 이후 쌍 조회는 200이다")
    void concurrentCreate_leavesSingleRelation() throws Exception {
        UUID org = UUID.randomUUID();
        UUID accountId = UUID.randomUUID();
        User manager = userRepository.saveAndFlush(User.externalManager(accountId,
                accountId.toString(), accountId + "@example.test", "담당자", org));
        int rounds = 10;
        int roundsWithDuplicates = 0;
        int roundsWithBrokenLookup = 0;
        int roundsWithWrongStatuses = 0;
        List<String> details = new ArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < rounds; i++) {
                User customer = User.builder().name("고객" + i).role(UserRole.CUSTOMER).build();
                customer.assignOrganization(org);
                customer = userRepository.saveAndFlush(customer);
                String payload = "{\"customerPublicId\":\"%s\"}".formatted(customer.getPublicId());
                CountDownLatch ready = new CountDownLatch(2);
                CountDownLatch go = new CountDownLatch(1);
                List<Future<Integer>> futures = new ArrayList<>();
                for (int t = 0; t < 2; t++) {
                    futures.add(pool.submit(() -> {
                        ready.countDown();
                        go.await();
                        return mockMvc.perform(as(post("/relations"), org, accountId, manager.getPublicId())
                                        .contentType(MediaType.APPLICATION_JSON).content(payload))
                                .andReturn().getResponse().getStatus();
                    }));
                }
                ready.await(10, TimeUnit.SECONDS);
                go.countDown();
                int s1 = futures.get(0).get(30, TimeUnit.SECONDS);
                int s2 = futures.get(1).get(30, TimeUnit.SECONDS);
                Integer rows = jdbcTemplate.queryForObject("""
                        select count(*) from relations r
                        join users m on m.id = r.manager_id join users c on c.id = r.customer_id
                        where m.public_id = ? and c.public_id = ? and r.deleted_at is null
                        """, Integer.class, manager.getPublicId(), customer.getPublicId());
                int lookup = mockMvc.perform(as(get("/relations/manager/" + manager.getPublicId()
                                + "/customer/" + customer.getPublicId()), org, accountId, manager.getPublicId()))
                        .andReturn().getResponse().getStatus();
                if (rows != null && rows > 1) roundsWithDuplicates++;
                if (!List.of(s1, s2).stream().sorted().toList().equals(List.of(201, 409))) roundsWithWrongStatuses++;
                if (lookup != 200) roundsWithBrokenLookup++;
                details.add("round" + i + "[" + s1 + "," + s2 + ",rows=" + rows + ",lookup=" + lookup + "]");
            }
        } finally {
            pool.shutdownNow();
        }
        System.out.println("CONCURRENT_572 rounds=" + rounds + " roundsWithDuplicates=" + roundsWithDuplicates
                + " roundsWithBrokenLookup=" + roundsWithBrokenLookup + " " + String.join(" ", details));
        assertThat(roundsWithWrongStatuses).as("rounds not exactly one 201 and one 409").isZero();
        assertThat(roundsWithDuplicates).as("rounds with duplicate relation rows").isZero();
        assertThat(roundsWithBrokenLookup).as("rounds with non-200 pair lookup").isZero();
    }

    private MockHttpServletRequestBuilder as(MockHttpServletRequestBuilder request, UUID org, UUID accountId, UUID publicId) {
        return request
                .header("X-Gateway-Secret", GATEWAY_SECRET)
                .header("X-User-Id", accountId.toString())
                .header("X-Organization-Id", org.toString())
                .header("X-Role", "MANAGER")
                .header("X-Public-Id", publicId.toString());
    }
}
