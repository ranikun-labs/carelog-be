package carelog.carelog.journal.infra;

import carelog.carelog.journal.domain.JournalTemplate;
import carelog.carelog.journal.domain.JournalTemplateRepository;
import carelog.carelog.journal.domain.JournalTemplateStatus;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * JPA 기반 JournalTemplateRepository 구현.
 * 조직 필터(organizationFilter)는 서비스 트랜잭션의 Hibernate Session에 걸리므로
 * 이 어댑터가 같은 EntityManager로 호출하는 한 그대로 적용된다(TenantAspect는 app.*ServiceImpl 기준).
 */
@Repository
@RequiredArgsConstructor
// 기본 저장소다. carelog.journal-template.store가 없거나 jpa면 활성, dynamodb면 비활성(DynamoDB 어댑터와 상호 배타).
@ConditionalOnProperty(prefix = "carelog.journal-template", name = "store", havingValue = "jpa", matchIfMissing = true)
class JpaJournalTemplateRepositoryAdapter implements JournalTemplateRepository {

    private final JournalTemplateJpaRepository jpaRepository;

    @Override
    public JournalTemplate save(JournalTemplate template) {
        return jpaRepository.save(template);
    }

    @Override
    public Optional<JournalTemplate> findByPublicId(UUID publicId) {
        return jpaRepository.findByPublicId(publicId);
    }

    @Override
    public List<JournalTemplate> findAllByStatus(JournalTemplateStatus status) {
        return jpaRepository.findAllByStatus(status);
    }
}
