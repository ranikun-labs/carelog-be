package carelog.carelog.customer;

import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

@AnalyzeClasses(packages = "carelog.carelog")
class CustomerBoundaryArchitectureTest {

    @ArchTest
    static final ArchRule product_customer_dto는_auth_identity_구현에_의존하지_않는다 =
            noClasses()
                    .that().resideInAPackage("carelog.carelog.customer.web.dto")
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "carelog.carelog.auth..",
                            "carelog.carelog.identity.."
                    )
                    .because("Product Customer DTO는 현재 UserPrincipal을 소비하되 Auth/Identity 구현을 노출하지 않는다");

    @ArchTest
    static final ArchRule 포트는_Spring_JPA_AWS_타입에_의존하지_않는다 =
            noClasses()
                    .that().resideInAPackage("carelog.carelog.customer.domain..")
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "org.springframework..", "jakarta.persistence..", "org.hibernate..",
                            "software.amazon.awssdk..")
                    .because("포트는 저장소 기술 중립이어야 한다(User 엔티티 타입 자체는 현 단계에서 허용)");

    @ArchTest
    static final ArchRule 고객_서비스는_포트로만_저장소에_접근한다 =
            noClasses()
                    .that().resideInAPackage("carelog.carelog.customer.app..")
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "org.springframework.data..", "jakarta.persistence..", "org.hibernate..",
                            "software.amazon.awssdk..")
                    .orShould().dependOnClassesThat().haveFullyQualifiedName(
                            "carelog.carelog.user.domain.UserRepository");

    @ArchTest
    static final ArchRule 일정은_고객을_고객_포트로만_조회한다 =
            noClasses()
                    .that().resideInAnyPackage(
                            "carelog.carelog.customerevent.app..", "carelog.carelog.customerevent.domain..")
                    .should().dependOnClassesThat().haveFullyQualifiedName(
                            "carelog.carelog.user.domain.UserRepository");

    @ArchTest
    static final ArchRule infra는_밖에서_참조하지_않는다 =
            noClasses()
                    .that().resideOutsideOfPackage("carelog.carelog.customer.infra..")
                    .should().dependOnClassesThat().resideInAPackage("carelog.carelog.customer.infra..")
                    .because("domain 포트에만 의존해야 저장소 구현을 교체할 수 있다");
}
