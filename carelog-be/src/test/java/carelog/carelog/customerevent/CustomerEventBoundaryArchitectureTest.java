package carelog.carelog.customerevent;

import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/** 고객 이벤트 저장소 포트와 서비스에 저장소 기술(Spring Data, JPA 잠금 등)이 다시 새지 않도록 고정한다. */
@AnalyzeClasses(packages = "carelog.carelog")
class CustomerEventBoundaryArchitectureTest {

    @ArchTest
    static final ArchRule 포트는_Spring과_JPA_타입에_의존하지_않는다 =
            noClasses()
                    .that().haveFullyQualifiedName("carelog.carelog.customerevent.domain.CustomerEventRepository")
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "org.springframework..", "jakarta.persistence..", "org.hibernate..")
                    .because("포트는 저장소 기술 중립이어야 한다(JPA 엔티티 타입 자체는 현 단계에서 허용)");

    @ArchTest
    static final ArchRule 서비스는_저장소_기술에_의존하지_않는다 =
            noClasses()
                    .that().resideInAPackage("carelog.carelog.customerevent.app..")
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "org.springframework.data..", "jakarta.persistence..", "org.hibernate..")
                    .because("서비스는 domain 포트로만 저장소에 접근한다");

    @ArchTest
    static final ArchRule domain과_app은_AWS_SDK에_의존하지_않는다 =
            noClasses()
                    .that().resideInAnyPackage("carelog.carelog.customerevent.domain..", "carelog.carelog.customerevent.app..")
                    .should().dependOnClassesThat().resideInAPackage("software.amazon.awssdk..")
                    .because("DynamoDB는 infra 어댑터 안에만 둔다");

    @ArchTest
    static final ArchRule infra는_밖에서_참조하지_않는다 =
            noClasses()
                    .that().resideOutsideOfPackage("carelog.carelog.customerevent.infra..")
                    .should().dependOnClassesThat().resideInAPackage("carelog.carelog.customerevent.infra..")
                    .because("domain 포트에만 의존해야 저장소 구현을 교체할 수 있다");
}
