package carelog.carelog.common.idempotency;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 생성 API의 멱등 실행기.
 *
 * <ul>
 *   <li>최초 요청: 리소스 INSERT와 키 기록 INSERT를 한 트랜잭션에서 수행한다. 실패하면 둘 다 롤백되어 키가 남지 않는다.</li>
 *   <li>같은 키 + 같은 fingerprint: 저장된 리소스 ID로 현재 상태를 다시 읽어 반환한다(본문은 저장하지 않는다).</li>
 *   <li>같은 키 + 다른 fingerprint: {@link IdempotencyKeyReusedException}(409).</li>
 *   <li>동시 요청: 키 행의 유니크 제약에서 대기한다. 나중 요청은 unique 위반을 받고 롤백된 뒤, 새 트랜잭션에서 승자 기록을 읽는다.</li>
 * </ul>
 */
@Component
public class IdempotentCreateExecutor {

    private final TransactionTemplate writeTransaction;
    private final TransactionTemplate readTransaction;
    private final IdempotencyRecordRepository recordRepository;

    public IdempotentCreateExecutor(TransactionTemplate transactionTemplate,
                                    IdempotencyRecordRepository recordRepository) {
        this.writeTransaction = transactionTemplate;
        this.readTransaction = new TransactionTemplate(transactionTemplate.getTransactionManager());
        this.readTransaction.setReadOnly(true);
        this.recordRepository = recordRepository;
    }

    /**
     * @param creator 리소스를 저장하고 (리소스 공개 ID, 응답 본문)을 반환한다. 쓰기 트랜잭션 안에서 호출된다.
     * @param replayLoader 재생 시 리소스 공개 ID로 현재 상태를 조회한다. 대상이 없으면 404 예외를 던진다.
     */
    public <T> T execute(IdempotencyScope scope, String requestFingerprint,
                         Supplier<Created<T>> creator, Function<UUID, T> replayLoader) {
        UUID replayResourceId;
        try {
            Step<T> step = writeTransaction.execute(status -> {
                Optional<IdempotencyRecord> existing = find(scope);
                if (existing.isPresent()) {
                    return Step.replay(verifiedResourceId(existing.get(), requestFingerprint));
                }
                Created<T> created = creator.get();
                recordRepository.saveAndFlush(
                        IdempotencyRecord.of(scope, requestFingerprint, created.resourceId()));
                return Step.created(created.body());
            });
            if (step.created) {
                return step.body;
            }
            replayResourceId = step.resourceId;
        } catch (DataIntegrityViolationException exception) {
            if (!isScopeUniqueViolation(exception)) {
                throw exception;
            }
            IdempotencyRecord winner = readTransaction.execute(status -> find(scope)).orElseThrow(() -> exception);
            replayResourceId = verifiedResourceId(winner, requestFingerprint);
        }
        UUID resourceToReload = replayResourceId;
        return readTransaction.execute(status -> replayLoader.apply(resourceToReload));
    }

    private Optional<IdempotencyRecord> find(IdempotencyScope scope) {
        return recordRepository.findByOrganizationIdAndManagerAccountIdAndOperationAndIdempotencyKey(
                scope.organizationId(), scope.managerAccountId(), scope.operation(), scope.key());
    }

    private static UUID verifiedResourceId(IdempotencyRecord record, String requestFingerprint) {
        if (!record.getRequestFingerprint().equals(requestFingerprint)) {
            throw new IdempotencyKeyReusedException();
        }
        return record.getResourcePublicId();
    }

    private static boolean isScopeUniqueViolation(Throwable exception) {
        for (Throwable current = exception; current != null; current = current.getCause()) {
            String message = current.getMessage();
            if (message != null && message.contains(IdempotencyRecord.SCOPE_CONSTRAINT)) {
                return true;
            }
        }
        return false;
    }

    /** 최초 생성 결과: 리소스 공개 ID와 응답 본문. */
    public record Created<T>(UUID resourceId, T body) {
    }

    private record Step<T>(boolean created, T body, UUID resourceId) {

        static <T> Step<T> created(T body) {
            return new Step<>(true, body, null);
        }

        static <T> Step<T> replay(UUID resourceId) {
            return new Step<>(false, null, resourceId);
        }
    }
}
