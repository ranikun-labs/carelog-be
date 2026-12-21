package carelog.carelog.journal.infra;

import carelog.carelog.journal.domain.JournalTemplate;
import carelog.carelog.journal.domain.JournalTemplateStatus;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Spring Data JPA 구현 세부. 서비스는 이 인터페이스를 직접 참조하지 않고 domain 포트를 통해 접근한다. */
public interface JournalTemplateJpaRepository extends JpaRepository<JournalTemplate, Long> {

    Optional<JournalTemplate> findByPublicId(UUID publicId);

    List<JournalTemplate> findAllByStatus(JournalTemplateStatus status);
}
