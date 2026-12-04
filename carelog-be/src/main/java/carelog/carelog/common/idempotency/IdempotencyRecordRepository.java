package carelog.carelog.common.idempotency;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface IdempotencyRecordRepository extends JpaRepository<IdempotencyRecord, Long> {

    Optional<IdempotencyRecord> findByOrganizationIdAndManagerAccountIdAndOperationAndIdempotencyKey(
            UUID organizationId, UUID managerAccountId, String operation, String idempotencyKey);
}
