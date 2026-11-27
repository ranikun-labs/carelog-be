package carelog.carelog.preparation;

import carelog.carelog.CarelogApplication;
import carelog.carelog.PostgreSqlTestContainerConfiguration;
import carelog.carelog.customerevent.domain.*;
import carelog.carelog.user.domain.*;
import carelog.carelog.relation.domain.*;
import carelog.carelog.auth.app.GatewayUserDetails;
import carelog.carelog.auth.app.UserPrincipal;
import org.springframework.security.core.Authentication;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.http.MediaType;
import carelog.carelog.customerevent.app.CustomerEventService;
import carelog.carelog.customerevent.web.dto.CustomerEventUpdateRequest;
import com.fasterxml.jackson.databind.ObjectMapper;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.jupiter.api.Assertions.*;

/** 실제 Event 저장소와 테스트 전용 의도 테이블을 쓰는 합성 실험. 운영 인가/스키마가 아니다. */
@SpringBootTest(classes = CarelogApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {"carelog.ai-memo.enabled=true", "server.address=127.0.0.1"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(PostgreSqlTestContainerConfiguration.class)
class AtomicSavePostgresIntegrationTest {
    @Autowired CustomerEventRepository events;
    @Autowired UserRepository users;
    @Autowired RelationRepository relations;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired MockMvc mvc;
    @LocalServerPort int springPort;
    @Autowired ObjectMapper json;
    @Autowired CustomerEventService normal;
    UUID org, event, actor, customerId;
    User manager; Relation relation; Authentication authentication;
    AtomicBoolean authorized;
    long revision;

    @BeforeEach void setup() {
        jdbc.execute("CREATE TABLE IF NOT EXISTS synthetic_save_intents (actor uuid NOT NULL, intent uuid NOT NULL, event uuid NOT NULL, expected bigint NOT NULL, addition text NOT NULL, PRIMARY KEY(actor,intent))");
        jdbc.execute("CREATE TABLE IF NOT EXISTS synthetic_event_versions (event uuid PRIMARY KEY, version bigint NOT NULL)");
        jdbc.execute("CREATE OR REPLACE FUNCTION synthetic_increment_event_version() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN UPDATE synthetic_event_versions SET version=version+1 WHERE event=NEW.public_id; RETURN NEW; END $$");
        jdbc.execute("DROP TRIGGER IF EXISTS synthetic_event_version ON customer_events");
        jdbc.execute("CREATE TRIGGER synthetic_event_version AFTER UPDATE ON customer_events FOR EACH ROW EXECUTE FUNCTION synthetic_increment_event_version()");
        org=UUID.randomUUID(); actor=UUID.randomUUID(); authorized=new AtomicBoolean(true);
        User user=User.builder().name("합성 고객").role(UserRole.CUSTOMER).build(); user.assignOrganization(org); users.saveAndFlush(user); customerId=user.getPublicId();
        UUID externalId=UUID.randomUUID(); actor=externalId; manager=User.externalManager(externalId, "synthetic-"+externalId, externalId+"@example.test", "합성 관리자", org); users.saveAndFlush(manager);
        relation=Relation.create(manager,user); relation.assignOrganization(org); relations.saveAndFlush(relation);
        UserPrincipal principal=new GatewayUserDetails(externalId,org,"MANAGER",manager.getPublicId());
        authentication=UsernamePasswordAuthenticationToken.authenticated(principal,null,List.of(new SimpleGrantedAuthority("ROLE_MANAGER")));
        CustomerEvent e=CustomerEvent.createPlanned(user, OffsetDateTime.parse("2026-12-01T10:00:00Z"), "상담", "기존 메모"); e.assignOrganization(org); events.saveAndFlush(e); event=e.getPublicId();
        jdbc.update("INSERT INTO synthetic_event_versions(event,version) VALUES (?,0)",event); revision=0;
    }
    String save(UUID intent, UUID target, long expected, String addition) {
        return save(intent, target, expected, addition, false);
    }
    String save(UUID intent, UUID target, long expected, String addition, boolean abort) {
        if (!authorized.get()) return "UNAVAILABLE";
        return tx.execute(status -> {
            // actor/intent를 먼저 직렬화하여 다른 Event를 대상으로 한 동시 재사용도 충돌시킨다.
            jdbc.queryForObject("SELECT pg_advisory_xact_lock(hashtextextended(?, 0)) IS NULL", Boolean.class, actor+":"+intent);
            if (!authorized.get()) return "UNAVAILABLE";
            var e=events.findByOrganizationIdAndPublicIdForUpdate(org,target);
            if (e.isEmpty() || e.get().getStatus()!=CustomerEventStatus.PLANNED) return "UNAVAILABLE";
            var prior=jdbc.query("SELECT event, expected, addition FROM synthetic_save_intents WHERE actor=? AND intent=?", (rs,n) -> new Prior(rs.getObject(1,UUID.class),rs.getLong(2),rs.getString(3)), actor,intent);
            if (!prior.isEmpty()) return prior.get(0).equals(new Prior(target,expected,addition)) ? "REPLAYED" : "CONFLICT";
            Long currentVersion=jdbc.queryForObject("SELECT version FROM synthetic_event_versions WHERE event=?",Long.class,target);
            if (currentVersion == null || expected != currentVersion) return "CONFLICT";
            e.get().updateNote(e.get().getNote()+"\n"+addition); events.saveAndFlush(e.get());
            jdbc.update("INSERT INTO synthetic_save_intents(actor,intent,event,expected,addition) VALUES (?,?,?,?,?)",actor,intent,target,expected,addition);
            if (abort) throw new IllegalStateException("synthetic transaction failure");
            return "APPLIED";
        });
    }
    // 테스트 전용 조합: 검증된 Spring 인증 객체와 실제 사용자/관계 저장소를 사용한다.
    String saveWithRealRelation(Authentication auth, UUID requestedOrg, UUID customer, UUID intent, long expected, String addition) {
        if (auth == null || !auth.isAuthenticated() || !(auth.getPrincipal() instanceof UserPrincipal p)
                || auth.getAuthorities().stream().noneMatch(a -> a.getAuthority().equals("ROLE_MANAGER"))
                || !Objects.equals(p.getOrganizationId(),requestedOrg)) return "UNAVAILABLE";
        return tx.execute(status -> {
            var m=users.findByExternalAccountId(p.getAccountId());
            if (m.isEmpty() || m.get().getRole()!=UserRole.MANAGER || !Objects.equals(m.get().getOrganizationId(),requestedOrg)
                    || !Objects.equals(m.get().getPublicId(),p.getPublicId())) return "UNAVAILABLE";
            var c=users.findByOrganizationIdAndRoleAndPublicId(requestedOrg,UserRole.CUSTOMER,customer);
            if (c.isEmpty()) return "UNAVAILABLE";
            var r=relations.findByManagerAndCustomerForUpdate(m.get(),c.get());
            if (r.isEmpty() || r.get().getStatus()!=RelationStatus.ACTIVE || !Objects.equals(r.get().getOrganizationId(),requestedOrg)) return "UNAVAILABLE";
            // 원본 Event가 요청 고객에 속하는지도 저장 전에 확인한다.
            var selected=events.findByOrganizationIdAndPublicIdForUpdate(requestedOrg,event);
            if (selected.isEmpty() || !Objects.equals(selected.get().getCustomer().getPublicId(),customer)) return "UNAVAILABLE";
            return save(intent,event,expected,addition);
        });
    }
    record Prepared(String text, long revision) {}
    Prepared prepareWithRealRelation(Authentication auth) {
        if (auth == null || !auth.isAuthenticated() || !(auth.getPrincipal() instanceof UserPrincipal p)
                || auth.getAuthorities().stream().noneMatch(a -> a.getAuthority().equals("ROLE_MANAGER"))
                || !Objects.equals(p.getOrganizationId(),org)) return null;
        return tx.execute(status -> {
            var m=users.findByExternalAccountId(p.getAccountId());
            var c=users.findByOrganizationIdAndRoleAndPublicId(org,UserRole.CUSTOMER,customerId);
            if (m.isEmpty() || c.isEmpty() || !Objects.equals(m.get().getPublicId(),p.getPublicId()) || !Objects.equals(m.get().getOrganizationId(),org)) return null;
            var r=relations.findByManagerAndCustomerForUpdate(m.get(),c.get());
            if (r.isEmpty() || r.get().getStatus()!=RelationStatus.ACTIVE || !Objects.equals(r.get().getOrganizationId(),org)) return null;
            var e=events.findByOrganizationIdAndPublicIdForUpdate(org,event);
            if (e.isEmpty() || e.get().getStatus()!=CustomerEventStatus.PLANNED || !Objects.equals(e.get().getCustomer().getPublicId(),customerId)) return null;
            return new Prepared("방문 목적: " + e.get().getDescriptor(), e.get().getRevision());
        });
    }
    String normalEdit(long expected, String replacement) {
        if (!authorized.get()) return "UNAVAILABLE";
        return tx.execute(status -> {
            if (!authorized.get()) return "UNAVAILABLE";
            var e=events.findByOrganizationIdAndPublicIdForUpdate(org,event);
            if (e.isEmpty()) return "UNAVAILABLE";
            Long current=jdbc.queryForObject("SELECT version FROM synthetic_event_versions WHERE event=?",Long.class,event);
            if (current == null || current != expected) return "CONFLICT";
            e.get().updateNote(replacement); events.saveAndFlush(e.get());
            return "APPLIED";
        });
    }
    record Prior(UUID event, long expected, String addition) {}
    @Test void staleReplayAndAuthorization() {
        UUID id=UUID.randomUUID();
        assertEquals("CONFLICT", save(id,event,revision+1,"추가"));
        assertEquals("APPLIED", save(id,event,revision,"추가"));
        assertEquals("REPLAYED", save(id,event,revision,"추가"));
        assertEquals("CONFLICT", save(id,event,revision,"다른 내용"));
        assertEquals("기존 메모\n추가",events.findByOrganizationIdAndPublicId(org,event).orElseThrow().getNote());
        authorized.set(false); assertEquals("UNAVAILABLE",save(id,event,revision,"추가"));
    }
    @Test void interveningEventEditRejectsOldRevision() {
        tx.executeWithoutResult(status -> {
            CustomerEvent current = events.findByOrganizationIdAndPublicIdForUpdate(org,event).orElseThrow();
            current.updateNote("다른 사용자의 메모"); events.saveAndFlush(current);
        });
        assertEquals("CONFLICT", save(UUID.randomUUID(),event,revision,"추가"));
        assertEquals("다른 사용자의 메모",events.findByOrganizationIdAndPublicId(org,event).orElseThrow().getNote());
    }
    @Test void failureRollsBackEventIntentAndVersionTogether() {
        UUID id=UUID.randomUUID();
        assertThrows(IllegalStateException.class, () -> save(id,event,revision,"추가",true));
        assertEquals("기존 메모", events.findByOrganizationIdAndPublicId(org,event).orElseThrow().getNote());
        assertEquals(0L,jdbc.queryForObject("SELECT version FROM synthetic_event_versions WHERE event=?",Long.class,event));
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM synthetic_save_intents WHERE actor=? AND intent=?",Integer.class,actor,id));
        assertEquals("APPLIED",save(id,event,revision,"추가"));
    }
    @Test void versionDoesNotReturnToOriginalAfterChangesAreReverted() {
        tx.executeWithoutResult(status -> { CustomerEvent e=events.findByOrganizationIdAndPublicIdForUpdate(org,event).orElseThrow(); e.updateNote("임시 변경"); events.saveAndFlush(e); });
        tx.executeWithoutResult(status -> { CustomerEvent e=events.findByOrganizationIdAndPublicIdForUpdate(org,event).orElseThrow(); e.updateNote("기존 메모"); events.saveAndFlush(e); });
        assertEquals(2L,jdbc.queryForObject("SELECT version FROM synthetic_event_versions WHERE event=?",Long.class,event));
        assertEquals("CONFLICT",save(UUID.randomUUID(),event,revision,"추가"));
    }
    java.net.http.HttpResponse<String> callSpring(String path, String payload, UUID requestedOrg) throws Exception {
        var request=java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:"+springPort+"/api/v1/customer-events/"+event+path))
            .header("Content-Type","application/json").header("X-Gateway-Secret","test-gateway-internal-secret")
            .header("X-User-Id",actor.toString()).header("X-Organization-Id",requestedOrg.toString())
            .header("X-Role","MANAGER").header("X-Public-Id",manager.getPublicId().toString())
            .POST(java.net.http.HttpRequest.BodyPublishers.ofString(payload)).build();
        return java.net.http.HttpClient.newHttpClient().send(request,java.net.http.HttpResponse.BodyHandlers.ofString());
    }
    @Test void localBrowserSyntheticSuccessDeniedAndStale() throws Exception {
        // loopback에만 노출되는 테스트 전용 화면. 생성된 자격은 합성 테스트 객체다.
        var server=com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);
        AtomicBoolean denyPrepare=new AtomicBoolean(false); AtomicBoolean denySave=new AtomicBoolean(false); java.util.concurrent.atomic.AtomicReference<Long> boundRevision=new java.util.concurrent.atomic.AtomicReference<>(); java.util.concurrent.atomic.AtomicReference<UUID> boundToken=new java.util.concurrent.atomic.AtomicReference<>(); UUID browserSession=UUID.randomUUID();
        server.createContext("/", exchange -> {
            String path=exchange.getRequestURI().getPath(); String body; String type;
            type="text/plain; charset=utf-8";
            int statusCode=200;
            if (path.equals("/prepare")) {
                try {
                    String payload=json.writeValueAsString(Map.of("customerId",customerId,"sessionId",browserSession));
                    var result=callSpring("/synthetic-prepare",payload,denyPrepare.get()?UUID.randomUUID():org);
                    statusCode=result.statusCode();
                    if(statusCode==200) { var data=json.readTree(result.body()).get("data"); boundRevision.set(data.get("revision").asLong()); boundToken.set(UUID.fromString(data.get("token").asText())); body=data.get("summary").asText(); }
                    else { boundRevision.set(null); boundToken.set(null); body="UNAVAILABLE"; }
                } catch(Exception e) { throw new java.io.IOException(e); }
            } else if (path.equals("/deny-next")) { denyPrepare.set(true); boundRevision.set(null); boundToken.set(null); body="OK"; }
            else if (path.equals("/allow")) { denyPrepare.set(false); body="OK"; }
            else if (path.equals("/deny-save")) { denySave.set(true); body="OK"; }
            else if (path.equals("/note-check")) { body=events.findByOrganizationIdAndPublicId(org,event).orElseThrow().getNote(); }
            else if (path.equals("/advance")) {
                CustomerEventUpdateRequest edit=new CustomerEventUpdateRequest(); edit.setExpectedRevision(boundRevision.get()); edit.setNote("다른 사용자의 최신 메모"); normal.update(org,event,edit); body="OK";
            } else if (path.equals("/save")) {
                Long expected=boundRevision.getAndSet(null); UUID token=boundToken.getAndSet(null);
                if(expected==null || token==null) { statusCode=403; body="UNAVAILABLE"; }
                else {
                    String addition=new String(exchange.getRequestBody().readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);
                    String payload=json.writeValueAsString(Map.of("customerId",customerId,"intentId",UUID.randomUUID(),"expectedRevision",expected,"addition",addition,"sessionId",browserSession,"token",token));
                    try {
                        var result=callSpring("/ai-memo-append",payload,denySave.getAndSet(false)?UUID.randomUUID():org);
                        statusCode=result.statusCode(); body=statusCode==200?"APPLIED":statusCode==409?"CONFLICT":"UNAVAILABLE";
                    } catch(Exception e) { throw new java.io.IOException(e); }
                }
            } else { statusCode=404; body="NOT_FOUND"; }
            byte[] data=body.getBytes(java.nio.charset.StandardCharsets.UTF_8); exchange.getResponseHeaders().set("Content-Type",type);
            exchange.sendResponseHeaders(statusCode,data.length); try (var out=exchange.getResponseBody()) { out.write(data); }
        });
        server.start();
        Process vite=null;
        try {
            int fePort; try (var socket=new java.net.ServerSocket(0,0,java.net.InetAddress.getByName("127.0.0.1"))) { fePort=socket.getLocalPort(); }
            ProcessBuilder viteBuilder=new ProcessBuilder("/workspace/.cloud-setup/tools/node/bin/node", "/workspace/carelog-fe/node_modules/vite/bin/vite.js", "--config", "vite.synthetic.config.ts", "--mode", "test", "--port", Integer.toString(fePort), "--strictPort");
            viteBuilder.directory(new java.io.File("/workspace/work/carelog-local-browser-fe")); viteBuilder.environment().put("SYNTHETIC_BACKEND_URL","http://127.0.0.1:"+server.getAddress().getPort()); viteBuilder.environment().put("VITE_SYNTHETIC_PANEL","enabled");
            viteBuilder.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD); vite=viteBuilder.start();
            String origin="http://127.0.0.1:"+fePort;
            boolean ready=false; for (int i=0;i<100 && vite.isAlive();i++) { try { var c=(java.net.HttpURLConnection)new java.net.URL(origin+"/local-proof.html").openConnection(); c.setConnectTimeout(100); if(c.getResponseCode()==200) {ready=true;break;} } catch (java.io.IOException ignored) {} Thread.sleep(100); }
            assertTrue(ready,"Vite synthetic panel did not start");
            String script="""
              const {chromium}=require('/workspace/carelog-fe/node_modules/.pnpm/node_modules/playwright');
              (async()=>{ const b=await chromium.launch({executablePath:'/usr/bin/chromium',args:['--no-sandbox']});
                const p=await b.newPage(); p.setDefaultTimeout(8000); await p.addInitScript(()=>{ window.__CARELOG_TEST_INITIALIZATION__={authAdapterOptions:{bootstrap:'authenticated'}}; });
                const open=async()=>{ await p.goto(process.argv[1]+'/app/events/followup-tenant-1'); try { await p.locator('[data-assistant-entry=planned-event]').click(); } catch(e) { throw new Error('page '+p.url()+' '+await p.locator('body').innerText()+' '+e); } await p.locator('[data-assistant-page]').waitFor(); };
                await open(); if(await p.getByText('방문 목적: 상담',{exact:true}).count()) throw new Error('summary visible before auth');
                await p.request.post(process.argv[1]+'/synthetic/deny-next'); let response=p.waitForResponse(r=>r.url().endsWith('/synthetic/prepare')); await p.locator('[data-assistant-suggested-action]').first().click();
                if((await response).status()!==403) throw new Error('expected denied preparation'); await p.locator('[data-assistant-error]').waitFor();
                if(await p.getByText('방문 목적: 상담',{exact:true}).count()) throw new Error('denied summary visible');
                await p.request.post(process.argv[1]+'/synthetic/allow'); await open(); response=p.waitForResponse(r=>r.url().endsWith('/synthetic/prepare')); await p.locator('[data-assistant-suggested-action]').first().click();
                if((await response).status()!==200) throw new Error('prepare failed'); await p.locator('[data-assistant-result]').waitFor();
                await p.locator('[data-assistant-add-to-memo]').click(); await p.locator('[data-assistant-memo]').fill('거부된 내용'); await p.request.post(process.argv[1]+'/synthetic/deny-save'); response=p.waitForResponse(r=>r.url().endsWith('/synthetic/save')); await p.locator('[data-assistant-memo-save]').click();
                if((await response).status()!==403) throw new Error('expected actual endpoint denied'); if((await (await p.request.post(process.argv[1]+'/synthetic/note-check')).text())!=='기존 메모') throw new Error('denied request wrote');
                await open(); await p.locator('[data-assistant-suggested-action]').first().click(); await p.locator('[data-assistant-result]').waitFor();
                await p.locator('[data-assistant-add-to-memo]').click(); await p.locator('[data-assistant-memo]').fill('화면에서 확인한 내용'); response=p.waitForResponse(r=>r.url().endsWith('/synthetic/save')); await p.locator('[data-assistant-memo-save]').click();
                if((await response).status()!==200) throw new Error('save failed'); await p.locator('[data-assistant-save-confirmation]').waitFor();
                await open(); await p.locator('[data-assistant-suggested-action]').first().click(); await p.locator('[data-assistant-result]').waitFor(); await p.locator('[data-assistant-add-to-memo]').click(); await p.locator('[data-assistant-memo]').fill('오래된 내용'); await p.request.post(process.argv[1]+'/synthetic/advance');
                response=p.waitForResponse(r=>r.url().endsWith('/synthetic/save')); await p.locator('[data-assistant-memo-save]').click(); if((await response).status()!==409) throw new Error('expected conflict');
                await b.close(); console.log('assistant browser: 403 200 200 409');
              })().catch(e=>{console.error(e);process.exit(1)});
              """;
            Process process=new ProcessBuilder("node","-e",script,origin).redirectErrorStream(true).start();
            assertTrue(process.waitFor(30,TimeUnit.SECONDS)); String output=new String(process.getInputStream().readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(0,process.exitValue(),output); assertTrue(output.contains("assistant browser: 403 200 200 409"),output);
            assertEquals("다른 사용자의 최신 메모",events.findByOrganizationIdAndPublicId(org,event).orElseThrow().getNote());
        } finally { if(vite!=null) vite.destroyForcibly(); server.stop(0); }
    }
    @Test void actualRelationGateAndAtomicSave() {
        UUID id=UUID.randomUUID();
        assertEquals("UNAVAILABLE",saveWithRealRelation(null,org,customerId,id,revision,"추가"));
        assertEquals("UNAVAILABLE",saveWithRealRelation(authentication,UUID.randomUUID(),customerId,id,revision,"추가"));
        assertEquals("UNAVAILABLE",saveWithRealRelation(authentication,org,UUID.randomUUID(),id,revision,"추가"));
        assertEquals("CONFLICT",saveWithRealRelation(authentication,org,customerId,id,revision+1,"추가"));
        assertEquals("APPLIED",saveWithRealRelation(authentication,org,customerId,id,revision,"추가"));
        assertEquals("REPLAYED",saveWithRealRelation(authentication,org,customerId,id,revision,"추가"));
        assertEquals("CONFLICT",saveWithRealRelation(authentication,org,customerId,id,revision,"다른 추가"));
        assertEquals("기존 메모\n추가",events.findByOrganizationIdAndPublicId(org,event).orElseThrow().getNote());
        tx.executeWithoutResult(status -> { Relation r=relations.findById(relation.getId()).orElseThrow(); r.updateStatus(RelationStatus.TERMINATED); relations.saveAndFlush(r); });
        assertEquals("UNAVAILABLE",saveWithRealRelation(authentication,org,customerId,id,revision,"추가"));
        assertEquals("기존 메모\n추가",events.findByOrganizationIdAndPublicId(org,event).orElseThrow().getNote());
    }
    @Test void staleNormalEditCannotOverwriteEarlierAiAppend() {
        long oldRevision=revision;
        assertEquals("APPLIED",save(UUID.randomUUID(),event,oldRevision,"AI 확인 문구"));
        assertEquals("CONFLICT",normalEdit(oldRevision,"늦은 일반 편집"));
        assertEquals("기존 메모\nAI 확인 문구",events.findByOrganizationIdAndPublicId(org,event).orElseThrow().getNote());
        assertEquals(1L,jdbc.queryForObject("SELECT version FROM synthetic_event_versions WHERE event=?",Long.class,event));
    }
    @Test void staleAiAppendCannotOverwriteEarlierNormalEdit() {
        long oldRevision=revision;
        assertEquals("APPLIED",normalEdit(oldRevision,"먼저 저장된 일반 편집"));
        assertEquals("CONFLICT",save(UUID.randomUUID(),event,oldRevision,"늦은 AI 확인 문구"));
        assertEquals("먼저 저장된 일반 편집",events.findByOrganizationIdAndPublicId(org,event).orElseThrow().getNote());
        assertEquals(1L,jdbc.queryForObject("SELECT version FROM synthetic_event_versions WHERE event=?",Long.class,event));
    }
    @Test void concurrentSameIntentCommitsOneAppend() throws Exception {
        UUID id=UUID.randomUUID(); ExecutorService pool=Executors.newFixedThreadPool(2); CountDownLatch start=new CountDownLatch(1);
        try { Callable<String> task=()->{start.await(); return save(id,event,revision,"추가");};
            Future<String> one=pool.submit(task), two=pool.submit(task); start.countDown();
            assertEquals(Set.of("APPLIED","REPLAYED"),Set.of(one.get(10,TimeUnit.SECONDS),two.get(10,TimeUnit.SECONDS)));
            assertEquals("기존 메모\n추가",events.findByOrganizationIdAndPublicId(org,event).orElseThrow().getNote());
            assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM synthetic_save_intents WHERE actor=? AND intent=?",Integer.class,actor,id));
        } finally {pool.shutdownNow();}
    }
}
