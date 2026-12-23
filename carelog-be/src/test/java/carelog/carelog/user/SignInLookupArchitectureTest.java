package carelog.carelog.user;

import carelog.carelog.auth.app.adapter.LegacyCrmIdentityProjectionAdapter;
import carelog.carelog.user.app.projection.ExternalManagerProjectionStore;
import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaAccess;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;

import java.util.UUID;

import static com.tngtech.archunit.core.domain.JavaClass.Predicates.assignableTo;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.type;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/** 로그인용 매니저 조회는 조직을 확인하지 않는다. 다른 기능이 이 조회로 조직 확인을 건너뛰지 못하게 한다. */
@AnalyzeClasses(packages = "carelog.carelog", importOptions = ImportOption.DoNotIncludeTests.class)
class SignInLookupArchitectureTest {

    private static final String METHOD = "findForSignIn";

    @ArchTest
    static void 로그인용_매니저_조회는_인증_어댑터와_저장소_구현만_부른다(JavaClasses classes) {
        // 메서드 이름이 바뀌면 규칙이 조용히 비지 않고 여기서 실패한다.
        classes.get(ExternalManagerProjectionStore.class).getMethod(METHOD, UUID.class);

        noClasses()
                .that(DescribedPredicate.not(type(LegacyCrmIdentityProjectionAdapter.class)
                        .or(assignableTo(ExternalManagerProjectionStore.class))))
                .should().accessTargetWhere(new DescribedPredicate<JavaAccess<?>>("로그인용 매니저 조회") {
                    @Override
                    public boolean test(JavaAccess<?> access) {
                        return access.getTarget().getName().equals(METHOD)
                                && access.getTargetOwner().isAssignableTo(ExternalManagerProjectionStore.class);
                    }
                })
                .because("조직을 아는 요청은 조직을 함께 확인하는 조회를 써야 한다")
                .check(classes);
    }
}
