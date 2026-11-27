package carelog.carelog.preparation;

import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static carelog.carelog.preparation.PlannedVisitExperiment.*;

class PlannedVisitExperimentTest {
    static final Scope SCOPE = new Scope("W1", "C1", "E1");
    static final Scope OTHER = new Scope("W1", "C1", "E2");
    static final class Fake implements VisitAccess, AtomicSave {
        boolean authorized = true; boolean planned = true; String revision = "v1"; String note = "이전 상담 내용 확인";
        int reads; int writes; final Map<String, SaveIntent> intents = new HashMap<>();
        public synchronized Optional<Visit> authorizedRead(Scope scope) {
            if (!authorized || !SCOPE.equals(scope)) return Optional.empty();
            reads++; return Optional.of(new Visit(SCOPE, revision, planned, note));
        }
        public synchronized SaveResult appendIfAuthorized(SaveIntent intent) {
            if (!authorized || !(SCOPE.equals(intent.scope()) || OTHER.equals(intent.scope())) || !planned) return SaveResult.UNAVAILABLE;
            SaveIntent prior = intents.get(intent.id());
            if (prior != null) return prior.equals(intent) ? SaveResult.REPLAYED : SaveResult.CONFLICT;
            if (!SCOPE.equals(intent.scope())) return SaveResult.UNAVAILABLE;
            if (!revision.equals(intent.confirmedRevision())) return SaveResult.CONFLICT;
            note += "\n" + intent.addition(); revision = "v2"; writes++; intents.put(intent.id(), intent);
            return SaveResult.APPLIED;
        }
    }
    static SaveIntent intent() { return new SaveIntent("intent1", SCOPE, "v1", "확인한 추가 내용"); }
    @Test void preparationRequiresCurrentPermissionAndStableOriginal() {
        Fake f = new Fake(); PlannedVisitExperiment app = new PlannedVisitExperiment(f, f);
        assertEquals(Optional.of("방문 목적: 이전 상담 내용 확인"), app.prepare(SCOPE));
        f.authorized = false; int reads = f.reads; assertTrue(app.prepare(SCOPE).isEmpty()); assertEquals(reads, f.reads);
        f.authorized = true; assertTrue(app.prepare(OTHER).isEmpty()); f.planned = false; assertTrue(app.prepare(SCOPE).isEmpty());
        f.planned = true; VisitAccess revoked = scope -> { Optional<Visit> v = f.authorizedRead(scope); f.authorized = false; return v; };
        assertTrue(new PlannedVisitExperiment(revoked, f).prepare(SCOPE).isEmpty());
    }
    @Test void savePreservesPriorNoteAndReplaysOnlyTheSameIntent() {
        Fake f = new Fake(); PlannedVisitExperiment app = new PlannedVisitExperiment(f, f);
        assertEquals(SaveResult.APPLIED, app.save(intent())); assertEquals("이전 상담 내용 확인\n확인한 추가 내용", f.note);
        assertEquals(SaveResult.REPLAYED, app.save(intent())); assertEquals(1, f.writes);
        assertEquals(SaveResult.CONFLICT, app.save(new SaveIntent("intent1", SCOPE, "v1", "변경된 내용")));
        assertEquals(SaveResult.CONFLICT, app.save(new SaveIntent("intent1", OTHER, "v1", "확인한 추가 내용"))); assertEquals(1, f.writes);
        f.authorized = false; assertEquals(SaveResult.UNAVAILABLE, app.save(intent())); assertEquals(1, f.writes);
    }
    @Test void staleOrUnauthorizedOrChangedTargetCannotWrite() {
        Fake f = new Fake(); PlannedVisitExperiment app = new PlannedVisitExperiment(f, f);
        f.revision = "v2"; assertEquals(SaveResult.CONFLICT, app.save(intent()));
        f.revision = "v1"; f.authorized = false; assertEquals(SaveResult.UNAVAILABLE, app.save(intent()));
        f.authorized = true; assertEquals(SaveResult.UNAVAILABLE, app.save(new SaveIntent("intent1", OTHER, "v1", "추가")));
        f.planned = false; assertEquals(SaveResult.UNAVAILABLE, app.save(intent())); assertEquals(0, f.writes);
    }
    @Test void concurrentReplaysProduceExactlyOneWrite() throws Exception {
        Fake f = new Fake(); PlannedVisitExperiment app = new PlannedVisitExperiment(f, f); ExecutorService pool = Executors.newFixedThreadPool(2);
        try { CountDownLatch start = new CountDownLatch(1); Callable<SaveResult> call = () -> { start.await(); return app.save(intent()); };
            Future<SaveResult> a = pool.submit(call), b = pool.submit(call); start.countDown();
            assertEquals(Set.of(SaveResult.APPLIED, SaveResult.REPLAYED), Set.of(a.get(5, TimeUnit.SECONDS), b.get(5, TimeUnit.SECONDS))); assertEquals(1, f.writes);
        } finally { pool.shutdownNow(); }
    }
}
