package carelog.carelog.journal.domain;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 진료 기록 템플릿 저장소 포트. 서비스가 실제로 쓰는 메서드만 노출한다.
 * Spring Data 타입(Page, Specification, JpaRepository)은 노출하지 않는다.
 * 구현은 infra 패키지의 어댑터가 맡는다(현재는 JPA, 추후 다른 저장소로 교체 가능).
 */
public interface JournalTemplateRepository {

    JournalTemplate save(JournalTemplate template);

    Optional<JournalTemplate> findByPublicId(UUID publicId);

    List<JournalTemplate> findAllByStatus(JournalTemplateStatus status);
}
