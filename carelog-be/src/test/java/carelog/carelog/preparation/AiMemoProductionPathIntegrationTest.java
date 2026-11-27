package carelog.carelog.preparation;

import carelog.carelog.CarelogApplication;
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
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(classes=CarelogApplication.class,properties="carelog.ai-memo.enabled=true")
@ActiveProfiles("test") @Import(PostgreSqlTestContainerConfiguration.class)
class AiMemoProductionPathIntegrationTest {
    @Autowired UserRepository users; @Autowired RelationRepository relations; @Autowired CustomerEventRepository events;
    @Autowired AiMemoAppendService ai; @Autowired CustomerEventService normal;
    UUID org, customer, event; UserPrincipal principal;
    @BeforeEach void setup() {
        org=UUID.randomUUID(); UUID actor=UUID.randomUUID();
        User m=User.externalManager(actor,"s-"+actor,actor+"@example.test","합성 관리자",org); users.saveAndFlush(m);
        User c=User.builder().name("합성 고객").role(UserRole.CUSTOMER).build(); c.assignOrganization(org); users.saveAndFlush(c); customer=c.getPublicId();
        Relation relation=Relation.create(m,c); relation.assignOrganization(org); relations.saveAndFlush(relation);
        CustomerEvent e=CustomerEvent.createPlanned(c,OffsetDateTime.parse("2026-12-01T10:00:00Z"),"상담","기존 메모"); e.assignOrganization(org); events.saveAndFlush(e); event=e.getPublicId();
        principal=new GatewayUserDetails(actor,org,"MANAGER",m.getPublicId());
    }
    AiMemoAppendService.Request req(UUID id,long version,String text) { return new AiMemoAppendService.Request(customer,id,version,text); }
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
