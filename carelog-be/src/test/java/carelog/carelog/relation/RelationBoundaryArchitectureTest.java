package carelog.carelog.relation;

import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/** 관계 저장소 포트와 서비스에 저장소 기술(Spring Data, JPA 잠금 등)이 다시 새지 않도록 고정한다. */
@AnalyzeClasses(packages = "carelog.carelog")
class RelationBoundaryArchitectureTest {

    @ArchTest
    static final ArchRule relation_포트는_Spring과_JPA_타입에_의존하지_않는다 =
            noClasses()
                    .that().haveFullyQualifiedName("carelog.carelog.relation.domain.RelationRepository")
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "org.springframework..", "jakarta.persistence..", "org.hibernate.."
                    )
                    .because("포트는 저장소 기술 중립이어야 한다(JPA 엔티티 타입 자체는 현 단계에서 허용)");

    @ArchTest
    static final ArchRule relation_infra는_밖에서_참조하지_않는다 =
            noClasses()
                    .that().resideOutsideOfPackage("carelog.carelog.relation.infra..")
                    .should().dependOnClassesThat().resideInAPackage("carelog.carelog.relation.infra..")
                    .because("domain 포트에만 의존해야 저장소 구현을 교체할 수 있다");

    @ArchTest
    static final ArchRule relation_서비스는_users를_직접_읽지_않는다 =
            noClasses()
                    .that().resideInAnyPackage("carelog.carelog.relation.app..", "carelog.carelog.customer.app..",
                            "carelog.carelog.customerevent.app..", "carelog.carelog.journal.app..")
                    .and().haveSimpleNameEndingWith("ServiceImpl")
                    .should().dependOnClassesThat().haveFullyQualifiedName("carelog.carelog.user.domain.UserRepository")
                    .because("매니저와 고객은 저장소를 바꿀 수 있는 포트로만 찾는다");
}
