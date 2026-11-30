package carelog.carelog.preparation;

import carelog.carelog.CarelogApplication;
import carelog.carelog.common.web.exception.CustomException;
import carelog.carelog.common.web.exception.ExceptionStatus;
import org.junit.jupiter.api.function.Executable;
import carelog.carelog.PostgreSqlTestContainerConfiguration;
import carelog.carelog.auth.app.*;
import carelog.carelog.customerevent.ai.AiMemoAppendService;
import carelog.carelog.customerevent.app.CustomerEventService;
import carelog.carelog.customerevent.domain.*;
import carelog.carelog.customerevent.web.dto.CustomerEventUpdateRequest;
import carelog.carelog.relation.domain.*;
import carelog.carelog.user.domain.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(classes=CarelogApplication.class,properties="carelog.ai-memo.enabled=true")
@AutoConfigureMockMvc
@ActiveProfiles("test") @Import(PostgreSqlTestContainerConfiguration.class)
class AiMemoProductionPathIntegrationTest {
    @Autowired UserRepository users; @Autowired RelationRepository relations; @Autowired CustomerEventRepository events;
    @Autowired AiMemoAppendService ai; @Autowired CustomerEventService normal;
    @Autowired MockMvc mvc; @Autowired JdbcTemplate jdbc; @Autowired TransactionTemplate tx;
    UUID org, customer, event, actorId, managerId, sessionId, token; UserPrincipal principal;
    @BeforeEach void setup() {
        org=UUID.randomUUID(); UUID actor=UUID.randomUUID(); actorId=actor;
        User m=User.externalManager(actor,"s-"+actor,actor+"@example.test","합성 관리자",org); users.saveAndFlush(m); managerId=m.getPublicId();
        User c=User.builder().name("합성 고객").role(UserRole.CUSTOMER).build(); c.assignOrganization(org); users.saveAndFlush(c); customer=c.getPublicId();
        Relation relation=Relation.create(m,c); relation.assignOrganization(org); relations.saveAndFlush(relation);
        CustomerEvent e=CustomerEvent.createPlanned(c,OffsetDateTime.parse("2026-12-01T10:00:00Z"),"상담","기존 메모"); e.assignOrganization(org); events.saveAndFlush(e); event=e.getPublicId();
        principal=new GatewayUserDetails(actor,org,"MANAGER",m.getPublicId());
        sessionId=UUID.randomUUID(); token=ai.prepare(principal,event,customer,sessionId).token();
    }
    AiMemoAppendService.Request req(UUID id,long version,String text) { return new AiMemoAppendService.Request(customer,id,version,text,sessionId,token); }
    @Test void appendThenOldNormalEditRejectsAndReplayDoesNotWrite() {
        UUID intent=UUID.randomUUID(); var first=ai.append(principal,event,req(intent,0,"추가")); assertFalse(first.replayed()); assertEquals(1,first.revision());
        assertTrue(ai.append(principal,event,req(intent,0,"추가")).replayed());
        assertThrows(RuntimeException.class,()->ai.append(principal,event,req(intent,0,"변경")));
        CustomerEventUpdateRequest update=new CustomerEventUpdateRequest(); update.setNote("오래된 편집"); update.setExpectedRevision(0L);
        assertThrows(RuntimeException.class,()->normal.update(org,event,update));
        assertEquals("기존 메모\n추가",events.findByOrganizationIdAndPublicId(org,event).orElseThrow().getNote());
    }
    @Test void ordinaryEditThenStaleAppendAndMissingVersionReject() {
        CustomerEventUpdateRequest missing=new CustomerEventUpdateRequest(); missing.setNote("누락"); assertThrows(RuntimeException.class,()->normal.update(org,event,missing));
        CustomerEventUpdateRequest good=new CustomerEventUpdateRequest(); good.setNote("일반 편집"); good.setExpectedRevision(0L); assertEquals(1,normal.update(org,event,good).revision());
        assertThrows(RuntimeException.class,()->ai.append(principal,event,req(UUID.randomUUID(),0,"오래된 추가")));
        assertEquals("일반 편집",events.findByOrganizationIdAndPublicId(org,event).orElseThrow().getNote());
    }
    @Test void springEndpointEnforcesAuthenticationAndConflict() throws Exception {
        UUID intent=UUID.randomUUID();
        String payload="{\"customerId\":\"%s\",\"intentId\":\"%s\",\"expectedRevision\":0,\"addition\":\"추가\",\"sessionId\":\"%s\",\"token\":\"%s\"}".formatted(customer,intent,sessionId,token);
        String other="{\"customerId\":\"%s\",\"intentId\":\"%s\",\"expectedRevision\":0,\"addition\":\"변경\",\"sessionId\":\"%s\",\"token\":\"%s\"}".formatted(customer,intent,sessionId,token);
        mvc.perform(post("/customer-events/"+event+"/ai-memo-append").contentType(MediaType.APPLICATION_JSON).content(payload)).andExpect(status().isForbidden());
        mvc.perform(post("/customer-events/"+event+"/ai-memo-append").header("X-Gateway-Secret","test-gateway-internal-secret").header("X-User-Id",actorId).header("X-Organization-Id",UUID.randomUUID()).header("X-Role","MANAGER").header("X-Public-Id",managerId).contentType(MediaType.APPLICATION_JSON).content(payload)).andExpect(status().isForbidden());
        String fractional=payload.replace("\"expectedRevision\":0", "\"expectedRevision\":0.5");
        mvc.perform(post("/customer-events/"+event+"/ai-memo-append").header("X-Gateway-Secret","test-gateway-internal-secret").header("X-User-Id",actorId).header("X-Organization-Id",org).header("X-Role","MANAGER").header("X-Public-Id",managerId).contentType(MediaType.APPLICATION_JSON).content(fractional)).andExpect(status().isBadRequest());
        mvc.perform(post("/customer-events/"+event+"/ai-memo-append").header("X-Gateway-Secret","test-gateway-internal-secret").header("X-User-Id",actorId).header("X-Organization-Id",org).header("X-Role","MANAGER").header("X-Public-Id",managerId).contentType(MediaType.APPLICATION_JSON).content(payload)).andExpect(status().isOk());
        mvc.perform(post("/customer-events/"+event+"/ai-memo-append").header("X-Gateway-Secret","test-gateway-internal-secret").header("X-User-Id",actorId).header("X-Organization-Id",org).header("X-Role","MANAGER").header("X-Public-Id",managerId).contentType(MediaType.APPLICATION_JSON).content(payload)).andExpect(status().isOk());
        mvc.perform(post("/customer-events/"+event+"/ai-memo-append").header("X-Gateway-Secret","test-gateway-internal-secret").header("X-User-Id",actorId).header("X-Organization-Id",org).header("X-Role","MANAGER").header("X-Public-Id",managerId).contentType(MediaType.APPLICATION_JSON).content(other)).andExpect(status().isConflict());
        assertEquals("기존 메모\n추가",events.findByOrganizationIdAndPublicId(org,event).orElseThrow().getNote());
    }
    @Test void forgedExpiredAndMismatchedBindingCannotWrite() {
        assertThrows(RuntimeException.class,()->ai.append(principal,event,new AiMemoAppendService.Request(customer,UUID.randomUUID(),0L,"추가",sessionId,UUID.randomUUID())));
        assertThrows(RuntimeException.class,()->ai.append(principal,event,new AiMemoAppendService.Request(customer,UUID.randomUUID(),0L,"추가",UUID.randomUUID(),token)));
        ai.expireSynthetic(principal,sessionId);
        assertThrows(RuntimeException.class,()->ai.append(principal,event,req(UUID.randomUUID(),0,"추가")));
        assertEquals("기존 메모",events.findByOrganizationIdAndPublicId(org,event).orElseThrow().getNote());
    }
    record Target(UUID customer, UUID event) {}
    Target otherTarget() {
        User m=users.findByExternalAccountId(actorId).orElseThrow();
        User c=User.builder().name("다른 합성 고객").role(UserRole.CUSTOMER).build(); c.assignOrganization(org); users.saveAndFlush(c);
        Relation r=Relation.create(m,c); r.assignOrganization(org); relations.saveAndFlush(r);
        CustomerEvent e=CustomerEvent.createPlanned(c,OffsetDateTime.parse("2026-12-02T10:00:00Z"),"다른 상담","메모"); e.assignOrganization(org); events.saveAndFlush(e);
        return new Target(c.getPublicId(),e.getPublicId());
    }
    void lockSessionForTest() {
        String key="synthetic-session:"+actorId+":"+org+":"+sessionId;
        jdbc.queryForObject("SELECT pg_advisory_xact_lock(hashtextextended(?, 0)) IS NULL",Boolean.class,key);
    }
    void waitForBlockedAdvisory() {
        for (int i=0;i<100;i++) {
            Integer count=jdbc.queryForObject("SELECT count(*) FROM pg_locks WHERE locktype='advisory' AND NOT granted",Integer.class);
            if(count!=null && count>0) return;
            try { Thread.sleep(20); } catch(InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
        }
        fail("waiting operation did not block on the session lock");
    }
    @Test void newerPreparationWinsBeforeBlockedOldSave() throws Exception {
        Target other=otherTarget(); ExecutorService pool=Executors.newSingleThreadExecutor();
        try {
            final Future<?>[] pending=new Future<?>[1];
            tx.executeWithoutResult(status -> {
                lockSessionForTest(); pending[0]=pool.submit(()->ai.append(principal,event,req(UUID.randomUUID(),0,"오래된 추가")));
                waitForBlockedAdvisory(); ai.prepare(principal,other.event(),other.customer(),sessionId);
            });
            assertThrows(ExecutionException.class,()->pending[0].get(10,TimeUnit.SECONDS));
            assertEquals("기존 메모",events.findByOrganizationIdAndPublicId(org,event).orElseThrow().getNote());
        } finally {pool.shutdownNow();}
    }
    @Test void oldSaveCompletesBeforeBlockedNewPreparation() throws Exception {
        Target other=otherTarget(); ExecutorService pool=Executors.newSingleThreadExecutor();
        try {
            final Future<AiMemoAppendService.Preparation>[] pending=new Future[1];
            tx.executeWithoutResult(status -> {
                lockSessionForTest(); pending[0]=pool.submit(()->ai.prepare(principal,other.event(),other.customer(),sessionId));
                waitForBlockedAdvisory(); assertFalse(ai.append(principal,event,req(UUID.randomUUID(),0,"먼저 저장")).replayed());
            });
            assertNotNull(pending[0].get(10,TimeUnit.SECONDS).token());
            assertEquals("기존 메모\n먼저 저장",events.findByOrganizationIdAndPublicId(org,event).orElseThrow().getNote());
            assertThrows(RuntimeException.class,()->ai.append(principal,event,req(UUID.randomUUID(),0,"이전 토큰")));
        } finally {pool.shutdownNow();}
    }
    @Test void legacyWriterWithoutVersionIsBlockedByDatabaseGuard() {
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class,()->jdbc.update("UPDATE customer_events SET note=? WHERE organization_id=? AND public_id=?", "구버전 기록",org,event));
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class,()->jdbc.update("UPDATE customer_events SET descriptor=? WHERE organization_id=? AND public_id=?", "구버전 목적",org,event));
        assertEquals("기존 메모",events.findByOrganizationIdAndPublicId(org,event).orElseThrow().getNote());
        CustomerEventUpdateRequest update=new CustomerEventUpdateRequest(); update.setNote("신형 편집"); update.setExpectedRevision(0L);
        assertEquals(1,normal.update(org,event,update).revision());
        assertEquals("신형 편집",events.findByOrganizationIdAndPublicId(org,event).orElseThrow().getNote());
    }
    @Test void revisionCannotBeResetOrReusedWithoutAnEventChange() {
        CustomerEventUpdateRequest first=new CustomerEventUpdateRequest(); first.setNote("정상 변경"); first.setExpectedRevision(0L);
        assertEquals(1,normal.update(org,event,first).revision());
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class,()->jdbc.update("UPDATE customer_events SET revision=0 WHERE organization_id=? AND public_id=?",org,event));
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class,()->jdbc.update("UPDATE customer_events SET revision=9 WHERE organization_id=? AND public_id=?",org,event));
        assertEquals(1,events.findByOrganizationIdAndPublicId(org,event).orElseThrow().getRevision());
        CustomerEventUpdateRequest stale=new CustomerEventUpdateRequest(); stale.setNote("이전 화면"); stale.setExpectedRevision(0L);
        assertThrows(RuntimeException.class,()->normal.update(org,event,stale));
        assertEquals("정상 변경",events.findByOrganizationIdAndPublicId(org,event).orElseThrow().getNote());
    }
    @Test void unconditionalRevisionIncrementStillAllowsLostUpdate_characterization() {
        // 구버전 writer가 아닌, revision을 올리지만 예상값을 비교하지 않는 외부 writer의 위험 재현이다.
        assertEquals(1,jdbc.update("UPDATE customer_events SET note=?, revision=revision+1 WHERE organization_id=? AND public_id=?", "선행 기록",org,event));
        assertEquals(1,jdbc.update("UPDATE customer_events SET note=?, revision=revision+1 WHERE organization_id=? AND public_id=?", "오래된 화면",org,event));
        var current=events.findByOrganizationIdAndPublicId(org,event).orElseThrow();
        assertEquals("오래된 화면",current.getNote()); assertEquals(2,current.getRevision());
    }
    private static void assertRevisionConflict(Executable action) {
        assertEquals(ExceptionStatus.CUSTOMER_EVENT_REVISION_CONFLICT, assertThrows(CustomException.class,action).getExceptionStatus());
    }
    @Test void staleDescriptorAndScheduledTimeAreRejectedWithoutMutation() {
        CustomerEventUpdateRequest fresh=new CustomerEventUpdateRequest(); fresh.setDescriptor("최신 목적"); fresh.setScheduledAt("2026-12-02T10:00:00Z"); fresh.setExpectedRevision(0L);
        assertEquals(1,normal.update(org,event,fresh).revision());
        CustomerEventUpdateRequest stale=new CustomerEventUpdateRequest(); stale.setExpectedRevision(0L); stale.setDescriptor("이전 목적"); stale.setScheduledAt("2026-12-01T10:00:00Z");
        assertRevisionConflict(()->normal.update(org,event,stale));
        var current=events.findByOrganizationIdAndPublicId(org,event).orElseThrow();
        assertEquals(1,current.getRevision()); assertEquals("최신 목적",current.getDescriptor()); assertTrue(current.getScheduledAt().isEqual(OffsetDateTime.parse("2026-12-02T10:00:00Z")));
    }
    @Test void mixedPatchAndStateTransitionsCheckRevisionAtomically() {
        CustomerEventUpdateRequest first=new CustomerEventUpdateRequest(); first.setExpectedRevision(0L); first.setDescriptor("최신 목적");
        assertEquals(1,normal.update(org,event,first).revision());
        CustomerEventUpdateRequest stale=new CustomerEventUpdateRequest(); stale.setExpectedRevision(0L); stale.setDescriptor("이전 목적"); stale.setNote("이전 메모");
        assertRevisionConflict(()->normal.update(org,event,stale));
        CustomerEventUpdateRequest missing=new CustomerEventUpdateRequest(); missing.setScheduledAt("2026-12-03T10:00:00Z");
        assertRevisionConflict(()->normal.update(org,event,missing));
        var unchanged=events.findByOrganizationIdAndPublicId(org,event).orElseThrow();
        assertEquals("최신 목적",unchanged.getDescriptor()); assertEquals("기존 메모",unchanged.getNote()); assertEquals(1,unchanged.getRevision());
        assertRevisionConflict(()->normal.occur(org,event,OffsetDateTime.parse("2026-12-01T10:30:00Z"),0L));
        assertEquals(CustomerEventStatus.OCCURRED,normal.occur(org,event,OffsetDateTime.parse("2026-12-01T10:30:00Z"),1L).status());
        assertRevisionConflict(()->normal.occur(org,event,OffsetDateTime.parse("2026-12-01T10:30:00Z"),1L));
        assertEquals(CustomerEventStatus.OCCURRED,events.findByOrganizationIdAndPublicId(org,event).orElseThrow().getStatus());
    }
    @Test void cancellationRejectsStaleMissingAndDuplicate() {
        CustomerEventUpdateRequest update=new CustomerEventUpdateRequest(); update.setExpectedRevision(0L); update.setDescriptor("최신 목적"); normal.update(org,event,update);
        assertRevisionConflict(()->normal.cancel(org,event,null));
        assertRevisionConflict(()->normal.cancel(org,event,0L));
        assertEquals(CustomerEventStatus.CANCELLED,normal.cancel(org,event,1L).status());
        assertRevisionConflict(()->normal.cancel(org,event,1L));
        assertEquals(CustomerEventStatus.CANCELLED,events.findByOrganizationIdAndPublicId(org,event).orElseThrow().getStatus());
    }
    @Test void denyOtherOrganizationAndConcurrentDuplicate() throws Exception {
        UserPrincipal other=new GatewayUserDetails(principal.getAccountId(),UUID.randomUUID(),"MANAGER",principal.getPublicId());
        assertThrows(RuntimeException.class,()->ai.append(other,event,req(UUID.randomUUID(),0,"침범")));
        UUID intent=UUID.randomUUID(); ExecutorService pool=Executors.newFixedThreadPool(2); CountDownLatch gate=new CountDownLatch(1);
        try { Callable<AiMemoAppendService.Receipt> task=()->{gate.await(); return ai.append(principal,event,req(intent,0,"추가"));}; var a=pool.submit(task); var b=pool.submit(task); gate.countDown();
            assertNotEquals(a.get(10,TimeUnit.SECONDS).replayed(),b.get(10,TimeUnit.SECONDS).replayed());
            assertEquals("기존 메모\n추가",events.findByOrganizationIdAndPublicId(org,event).orElseThrow().getNote());
        } finally {pool.shutdownNow();}
    }
}
