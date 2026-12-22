package carelog.carelog.journal;

import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/** 진료 일지 저장소 포트에 저장소 기술(Spring Data, JPA 잠금 등)이 다시 새지 않도록 고정한다. */
@AnalyzeClasses(packages = "carelog.carelog")
class RelationJournalBoundaryArchitectureTest {

    @ArchTest
    static final ArchRule relation_journal_포트는_Spring과_JPA_타입에_의존하지_않는다 =
            noClasses()
                    .that().haveFullyQualifiedName("carelog.carelog.journal.domain.RelationJournalRepository")
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "org.springframework..", "jakarta.persistence..", "org.hibernate.."
                    )
                    .because("포트는 저장소 기술 중립이어야 한다(JPA 엔티티 타입 자체는 현 단계에서 허용)");
}
