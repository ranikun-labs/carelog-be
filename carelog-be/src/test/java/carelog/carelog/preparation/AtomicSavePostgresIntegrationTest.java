package carelog.carelog.preparation;

import carelog.carelog.CarelogApplication;
import carelog.carelog.PostgreSqlTestContainerConfiguration;
import carelog.carelog.customerevent.domain.*;
import carelog.carelog.user.domain.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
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
@SpringBootTest(classes = CarelogApplication.class)
@ActiveProfiles("test")
@Import(PostgreSqlTestContainerConfiguration.class)
class AtomicSavePostgresIntegrationTest {
    @Autowired CustomerEventRepository events;
    @Autowired UserRepository users;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    UUID org, event, actor;
    AtomicBoolean authorized;
    long revision;

    @BeforeEach void setup() {
        jdbc.execute("CREATE TABLE IF NOT EXISTS synthetic_save_intents (actor uuid NOT NULL, intent uuid NOT NULL, event uuid NOT NULL, expected bigint NOT NULL, addition text NOT NULL, PRIMARY KEY(actor,intent))");
        jdbc.execute("CREATE TABLE IF NOT EXISTS synthetic_event_versions (event uuid PRIMARY KEY, version bigint NOT NULL)");
        jdbc.execute("CREATE OR REPLACE FUNCTION synthetic_increment_event_version() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN UPDATE synthetic_event_versions SET version=version+1 WHERE event=NEW.public_id; RETURN NEW; END $$");
        jdbc.execute("DROP TRIGGER IF EXISTS synthetic_event_version ON customer_events");
        jdbc.execute("CREATE TRIGGER synthetic_event_version AFTER UPDATE ON customer_events FOR EACH ROW EXECUTE FUNCTION synthetic_increment_event_version()");
        org=UUID.randomUUID(); actor=UUID.randomUUID(); authorized=new AtomicBoolean(true);
        User user=User.builder().name("합성 고객").role(UserRole.CUSTOMER).build(); user.assignOrganization(org); users.saveAndFlush(user);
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
