package carelog.carelog.preparation;

import java.util.Objects;
import java.util.Optional;

/** 합성 실험 전용. 실제 인증, 영속화, HTTP 또는 모델과 연결하지 않는다. */
final class PlannedVisitExperiment {
    record Scope(String workspace, String customer, String event) {}
    record Visit(Scope scope, String revision, boolean planned, String note) {}
    record SaveIntent(String id, Scope scope, String confirmedRevision, String addition) {}
    enum SaveResult { APPLIED, REPLAYED, CONFLICT, UNAVAILABLE }

    /** 각 호출은 현재 권한과 대상 관계를 확인하고, 실패 시 내용을 반환하지 않는다. */
    interface VisitAccess { Optional<Visit> authorizedRead(Scope scope); }
    /** 권한 확인·이전 의도 조회·버전 비교·추가·의도 기록을 하나의 원자 연산으로 수행한다. */
    interface AtomicSave { SaveResult appendIfAuthorized(SaveIntent intent); }
    private final VisitAccess access;
    private final AtomicSave save;
    PlannedVisitExperiment(VisitAccess access, AtomicSave save) { this.access = access; this.save = save; }

    Optional<String> prepare(Scope scope) {
        Optional<Visit> before = access.authorizedRead(scope);
        if (before.isEmpty() || !before.get().planned() || !scope.equals(before.get().scope())) return Optional.empty();
        // 이 실험은 정해진 합성 레코드만 사용한다.
        if (!new Visit(new Scope("W1", "C1", "E1"), "v1", true, "이전 상담 내용 확인").equals(before.get())) return Optional.empty();
        String text = "방문 목적: 이전 상담 내용 확인";
        Optional<Visit> after = access.authorizedRead(scope);
        return after.filter(before.get()::equals).map(ignored -> text);
    }
    SaveResult save(SaveIntent intent) {
        if (intent == null || intent.scope() == null || blank(intent.id()) || blank(intent.confirmedRevision()) || blank(intent.addition())) return SaveResult.UNAVAILABLE;
        return Objects.requireNonNull(save.appendIfAuthorized(intent));
    }
    private static boolean blank(String value) { return value == null || value.isBlank(); }
}
