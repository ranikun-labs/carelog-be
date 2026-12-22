package carelog.carelog.journal;

import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * 진료 기록 템플릿 저장소 경계. 서비스는 domain 포트에만 의존하고,
 * 포트는 Spring Data 타입을 노출하지 않는다. DynamoDB 전환 시 서비스 코드 변경이 없도록 고정한다.
 */
@AnalyzeClasses(packages = "carelog.carelog")
class JournalBoundaryArchitectureTest {

    @ArchTest
    static final ArchRule journal_app_서비스는_infra_구현에_의존하지_않는다 =
            noClasses()
                    .that().resideInAPackage("carelog.carelog.journal.app..")
                    .should().dependOnClassesThat().resideInAPackage("carelog.carelog.journal.infra..")
                    .because("서비스는 domain 포트에만 의존해야 저장소 구현을 교체할 수 있다");

    @ArchTest
    static final ArchRule journal_app_서비스는_Spring_Data_타입에_의존하지_않는다 =
            noClasses()
                    .that().resideInAPackage("carelog.carelog.journal.app..")
                    .should().dependOnClassesThat().resideInAPackage("org.springframework.data..")
                    .because("Spring Data 타입(Page·Specification·JpaRepository)은 서비스에 노출하지 않는다");

    @ArchTest
    static final ArchRule journal_domain_과_app은_AWS_SDK에_의존하지_않는다 =
            noClasses()
                    .that().resideInAnyPackage("carelog.carelog.journal.domain..", "carelog.carelog.journal.app..")
                    .should().dependOnClassesThat().resideInAPackage("software.amazon.awssdk..")
                    .because("AWS SDK 타입은 infra 어댑터 안에만 머문다. 도메인·서비스는 저장소 기술을 모른다");

    @ArchTest
    static final ArchRule journal_template_포트는_Spring_Data_타입에_의존하지_않는다 =
            noClasses()
                    .that().haveFullyQualifiedName("carelog.carelog.journal.domain.JournalTemplateRepository")
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "org.springframework..", "jakarta.persistence.."
                    )
                    .because("포트는 저장소 기술 중립이어야 한다(JPA 엔티티 타입 자체는 현 단계에서 허용)");
}
