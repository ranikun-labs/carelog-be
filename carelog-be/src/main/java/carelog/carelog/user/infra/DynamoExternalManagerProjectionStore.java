package carelog.carelog.user.infra;

import carelog.carelog.common.crypto.FieldCipher;
import carelog.carelog.common.crypto.FieldKind;
import carelog.carelog.common.crypto.FieldLocation;
import carelog.carelog.common.crypto.OrganizationKey;
import carelog.carelog.common.crypto.OrganizationKeys;
import carelog.carelog.organization.app.OrganizationKeyProvisioner;
import carelog.carelog.organization.infra.DynamoOrganizationRepository;
import carelog.carelog.organization.infra.OrganizationDynamoDbConfiguration;
import carelog.carelog.user.app.projection.ExternalManagerProjectionService.Projection;
import carelog.carelog.user.app.projection.ExternalManagerProjectionService.ProjectionConflictException;
import carelog.carelog.user.app.projection.ExternalManagerProjectionStore;
import carelog.carelog.user.domain.ManagerType;
import carelog.carelog.user.domain.User;
import carelog.carelog.user.domain.UserRepository;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Repository;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.Put;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;
import software.amazon.awssdk.services.dynamodb.model.Update;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 매니저 투영의 DynamoDB 구현. 기본값은 꺼져 있다({@code carelog.organization.store=dynamodb}일 때만 생성).
 *
 * <pre>
 * pk=PRINCIPAL#&lt;외부 계정&gt;  sk=ENROLLMENT            조직 ID, 매니저 publicId, 영수증(가입을 마친 뒤에만)
 * pk=ORG#&lt;조직&gt;            sk=ORGANIZATION          {@link DynamoOrganizationRepository}
 * pk=ORG#&lt;조직&gt;            sk=MANAGER#&lt;publicId&gt;    제품이 쓰는 프로필
 * </pre>
 *
 * <p>가입 순서
 * <ol>
 *   <li>조직 항목과 가입 항목을 한 트랜잭션으로 만든다. 이때 조직 ID와 publicId가 정해지고 재시도해도 바뀌지 않는다.</li>
 *   <li>조직의 첫 키를 만들고 기록한다.</li>
 *   <li>매니저와 영수증을 한 트랜잭션으로 쓴다. 영수증이 있어야 가입을 마친 것이다.</li>
 * </ol>
 * 중간에 끊기면 같은 요청을 다시 보내 이어 간다.
 * PostgreSQL의 {@code users}에 같은 외부 계정, 로그인 ID, 이메일이 있으면 탈퇴했더라도 가입을 충돌로 거절한다.
 * 비교 기준은 PostgreSQL 저장소와 같다. 이 저장소에만 있는 매니저끼리의 이메일과 로그인 ID는 비교하지 않는다.
 *
 * <p>탈퇴는 매니저 항목에 {@code deletedAt}을 한 번만 쓴다. 매니저 항목과 가입 항목은 지우지 않는다.
 * 남아 있어야 같은 계정의 가입 재시도가 새 매니저를 만들지 못한다.
 *
 * <p>로그인 ID, 비밀번호, 로컬 계정 연결은 저장하지 않는다. 영수증에는 최초 입력의 해시만 암호화해 담는다.
 */
@Repository
@ConditionalOnProperty(prefix = "carelog.organization", name = "store", havingValue = "dynamodb")
class DynamoExternalManagerProjectionStore implements ExternalManagerProjectionStore {

    private static final int MAX_ATTEMPTS = 10;
    private static final Set<String> LOST_RACE = Set.of("ConditionalCheckFailed", "TransactionConflict");
    private static final String ORGANIZATION_ID = "organizationId";
    private static final String PUBLIC_ID = "publicId";
    private static final String RECEIPT = "receipt";

    private final DynamoDbClient dynamoDb;
    private final String tableName;
    private final Clock clock;
    private final DynamoOrganizationRepository organizations;
    private final OrganizationKeyProvisioner keyProvisioner;
    private final OrganizationKeys keys;
    private final UserRepository localUsers;
    private final FieldCipher cipher = new FieldCipher();

    DynamoExternalManagerProjectionStore(
            @Qualifier(OrganizationDynamoDbConfiguration.CLIENT_BEAN) DynamoDbClient dynamoDb,
            @Value("${carelog.organization.dynamodb.table-name}") String tableName,
            Clock clock,
            DynamoOrganizationRepository organizations,
            OrganizationKeyProvisioner keyProvisioner,
            OrganizationKeys keys,
            UserRepository localUsers
    ) {
        this.dynamoDb = dynamoDb;
        this.tableName = tableName;
        this.clock = clock;
        this.organizations = organizations;
        this.keyProvisioner = keyProvisioner;
        this.keys = keys;
        this.localUsers = localUsers;
    }

    @Override
    public Projection project(UUID externalAccountId, String userId, String email, String name) {
        String receipt = receiptOf(externalAccountId, userId, email, name);
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            Enrollment enrollment = findEnrollment(externalAccountId);
            // 가입을 마친 매니저는 옛 저장소에 행이 남아 있어도 재시도가 그대로 성공한다. 마치기 전이면 옛 저장소를 먼저 본다.
            // 옛 저장소에 같은 계정, 로그인 ID, 이메일이 있는 매니저(탈퇴 포함)에게 새 조직을 만들면 원래 조직과 갈라진다. 읽지 못하면 예외로 끝낸다.
            if ((enrollment == null || enrollment.encryptedReceipt() == null)
                    && (localUsers.externalAccountExistsIncludingDeleted(externalAccountId)
                    || localUsers.userIdOrEmailExistsIncludingDeleted(userId, email))) {
                throw new ProjectionConflictException();
            }
            if (enrollment == null) {
                // 로컬 계정이 남아 있는 동안 같은 ID를 외부 계정으로 다시 쓰지 않는다. 로컬 계정을 없앨 때 함께 지운다.
                if (localUsers.localAccountExistsIncludingDeleted(externalAccountId)) {
                    throw new ProjectionConflictException();
                }
                enrollment = begin(externalAccountId);
            }
            if (enrollment != null) {
                if (enrollment.encryptedReceipt() != null) {
                    return replay(enrollment, receipt);
                }
                OrganizationKey key = keyProvisioner.ensureFirstKey(enrollment.organizationId());
                if (complete(enrollment, key, receipt, email, name)) {
                    return enrollment.toProjection();
                }
            }
            backOff(attempt);
        }
        throw new IllegalStateException("매니저 투영이 다른 요청과 계속 겹쳐 마치지 못했다");
    }

    private Projection replay(Enrollment enrollment, String receipt) {
        Map<String, AttributeValue> manager = requireManagerItem(enrollment);
        if (manager.containsKey("deletedAt")) {
            throw new ProjectionConflictException();
        }
        keyProvisioner.requireExistingKey(enrollment.organizationId());
        OrganizationKey key = keys.byId(
                enrollment.organizationId(), FieldCipher.keyIdOf(enrollment.encryptedReceipt()));
        String initial = cipher.decrypt(
                key, enrollment.at(FieldKind.MANAGER_ENROLLMENT_RECEIPT), enrollment.encryptedReceipt());
        if (!initial.equals(receipt)) {
            throw new ProjectionConflictException();
        }
        return enrollment.toProjection();
    }

    @Override
    public Optional<User> findManagerByAccountId(UUID organizationId, UUID accountId) {
        Enrollment enrollment = findEnrollment(accountId);
        return enrollment != null && enrollment.organizationId().equals(organizationId)
                ? findManager(enrollment) : Optional.empty();
    }

    @Override
    public Optional<User> findForSignIn(UUID accountId) {
        Enrollment enrollment = findEnrollment(accountId);
        return enrollment != null ? findManager(enrollment) : Optional.empty();
    }

    private Optional<User> findManager(Enrollment enrollment) {
        if (enrollment.encryptedReceipt() == null) {
            return Optional.empty();
        }
        return toManager(enrollment.organizationId(), enrollment.publicId(), requireManagerItem(enrollment));
    }

    @Override
    public Optional<User> findManagerByPublicId(UUID organizationId, UUID publicId) {
        Map<String, AttributeValue> manager = getItem(managerKey(organizationId, publicId));
        return manager.isEmpty() ? Optional.empty() : toManager(organizationId, publicId, manager);
    }

    /** 저장하지 않은 로그인 ID는 가입 영수증과 대조한다. 이름과 이메일은 가입한 뒤 바뀌지 않는다. */
    @Override
    public Optional<User> findOwnProfileByUserId(Requester requester, String userId) {
        return findOwn(requester).filter(own -> {
            String receipt = decrypt(own.enrollment(), FieldKind.MANAGER_ENROLLMENT_RECEIPT,
                    own.enrollment().encryptedReceipt());
            return receipt.equals(receiptOf(requester.accountId(), userId, own.email(), own.name()));
        }).map(own -> own.toUser(userId));
    }

    @Override
    public Optional<User> findOwnProfileByEmail(Requester requester, String email) {
        return findOwn(requester).filter(own -> own.email().equals(email)).map(own -> own.toUser(null));
    }

    @Override
    public Optional<User> findOwnProfile(Requester requester, UUID publicId) {
        return publicId.equals(requester.publicId())
                ? findOwn(requester).map(own -> own.toUser(null)) : Optional.empty();
    }

    @Override
    public Withdrawal withdraw(Requester requester, UUID publicId) {
        if (!publicId.equals(requester.publicId())) {
            return Withdrawal.NOT_FOUND;
        }
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            Optional<OwnItem> own = findOwnItem(requester);
            if (own.isEmpty()) {
                return Withdrawal.NOT_FOUND;
            }
            AttributeValue now = now();
            // 조건이 맞지 않으면 다른 탈퇴 요청이 먼저 끝난 것이다. 다시 읽어 확인한다.
            if (write(TransactWriteItem.builder().update(Update.builder()
                    .tableName(tableName)
                    .key(managerKey(own.get().enrollment()))
                    .updateExpression("SET deletedAt = :now, updatedAt = :now")
                    .conditionExpression("externalAccountId = :account AND attribute_not_exists(deletedAt)")
                    .expressionAttributeValues(Map.of(
                            ":now", now, ":account", s(requester.accountId().toString())))
                    .build()).build())) {
                return Withdrawal.WITHDRAWN;
            }
            backOff(attempt);
        }
        throw new IllegalStateException("탈퇴가 다른 요청과 계속 겹쳐 마치지 못했다");
    }

    private Optional<OwnProfile> findOwn(Requester requester) {
        return findOwnItem(requester).map(own -> new OwnProfile(
                own.enrollment(),
                decrypt(own.enrollment(), FieldKind.MANAGER_EMAIL, required(own.manager(), "email")),
                decrypt(own.enrollment(), FieldKind.MANAGER_NAME, required(own.manager(), "name")),
                ManagerType.valueOf(required(own.manager(), "managerType"))));
    }

    /** 계정, 조직, 공개 ID가 모두 맞고 탈퇴하지 않은 본인의 항목. */
    private Optional<OwnItem> findOwnItem(Requester requester) {
        if (requester.accountId() == null) {
            return Optional.empty();
        }
        Enrollment enrollment = findEnrollment(requester.accountId());
        if (enrollment == null || enrollment.encryptedReceipt() == null
                || !enrollment.organizationId().equals(requester.organizationId())
                || !enrollment.publicId().equals(requester.publicId())) {
            return Optional.empty();
        }
        Map<String, AttributeValue> manager = requireManagerItem(enrollment);
        if (!requester.accountId().toString().equals(required(manager, "externalAccountId"))) {
            throw new IllegalStateException("매니저 항목의 계정이 가입 항목과 다르다");
        }
        return manager.containsKey("deletedAt") ? Optional.empty() : Optional.of(new OwnItem(enrollment, manager));
    }

    private String decrypt(Enrollment enrollment, FieldKind kind, String ciphertext) {
        OrganizationKey key = keys.byId(enrollment.organizationId(), FieldCipher.keyIdOf(ciphertext));
        return cipher.decrypt(key, enrollment.at(kind), ciphertext);
    }

    private Map<String, AttributeValue> requireManagerItem(Enrollment enrollment) {
        Map<String, AttributeValue> manager = getItem(managerKey(enrollment));
        if (manager.isEmpty()) {
            throw new IllegalStateException("영수증은 있는데 매니저 항목이 없다");
        }
        return manager;
    }

    /** 이름과 이메일은 풀지 않는다. 찾는 쪽이 쓰지 않으며, 키 문제로 다른 기능까지 멈추지 않게 한다. */
    private static Optional<User> toManager(UUID organizationId, UUID publicId, Map<String, AttributeValue> manager) {
        return manager.containsKey("deletedAt")
                ? Optional.empty() : Optional.of(User.managerReference(publicId, organizationId));
    }

    /** @return 다른 요청이 먼저 만들었으면 null */
    private Enrollment begin(UUID externalAccountId) {
        Enrollment enrollment = new Enrollment(externalAccountId, UUID.randomUUID(), UUID.randomUUID(), null);
        boolean written = write(
                organizations.newOrganization(enrollment.organizationId()),
                putIfAbsent(Map.of(
                        "pk", s("PRINCIPAL#" + externalAccountId),
                        "sk", s("ENROLLMENT"),
                        ORGANIZATION_ID, s(enrollment.organizationId().toString()),
                        PUBLIC_ID, s(enrollment.publicId().toString()),
                        "createdAt", now())));
        return written ? enrollment : null;
    }

    /** @return 다른 요청이 먼저 마쳤으면 false */
    private boolean complete(Enrollment enrollment, OrganizationKey key, String receipt, String email, String name) {
        Map<String, AttributeValue> managerKey = managerKey(enrollment);
        AttributeValue now = now();
        return write(
                organizations.requireFirstKeyRecorded(enrollment.organizationId()),
                putIfAbsent(Map.of(
                        "pk", managerKey.get("pk"),
                        "sk", managerKey.get("sk"),
                        ORGANIZATION_ID, s(enrollment.organizationId().toString()),
                        PUBLIC_ID, s(enrollment.publicId().toString()),
                        "externalAccountId", s(enrollment.externalAccountId().toString()),
                        "managerType", s(ManagerType.PHYSICAL_THERAPIST.name()),
                        "name", s(cipher.encrypt(key, enrollment.at(FieldKind.MANAGER_NAME), name)),
                        "email", s(cipher.encrypt(key, enrollment.at(FieldKind.MANAGER_EMAIL), email)),
                        "createdAt", now,
                        "updatedAt", now)),
                TransactWriteItem.builder().update(Update.builder()
                        .tableName(tableName)
                        .key(enrollmentKey(enrollment.externalAccountId()))
                        .updateExpression("SET " + RECEIPT + " = :receipt")
                        .conditionExpression("organizationId = :organizationId AND publicId = :publicId"
                                + " AND attribute_not_exists(" + RECEIPT + ")")
                        .expressionAttributeValues(Map.of(
                                ":receipt", s(cipher.encrypt(
                                        key, enrollment.at(FieldKind.MANAGER_ENROLLMENT_RECEIPT), receipt)),
                                ":organizationId", s(enrollment.organizationId().toString()),
                                ":publicId", s(enrollment.publicId().toString())))
                        .build()).build());
    }

    /** 요청 토큰을 고정해, 저장된 뒤 응답만 유실돼도 SDK 재시도가 같은 결과를 받게 한다. */
    private boolean write(TransactWriteItem... items) {
        try {
            dynamoDb.transactWriteItems(TransactWriteItemsRequest.builder()
                    .clientRequestToken(UUID.randomUUID().toString())
                    .transactItems(items)
                    .build());
            return true;
        } catch (TransactionCanceledException e) {
            if (e.cancellationReasons().stream().anyMatch(reason -> LOST_RACE.contains(reason.code()))) {
                return false;
            }
            throw e;
        }
    }

    private TransactWriteItem putIfAbsent(Map<String, AttributeValue> item) {
        return TransactWriteItem.builder().put(Put.builder()
                .tableName(tableName)
                .item(item)
                .conditionExpression("attribute_not_exists(pk)")
                .build()).build();
    }

    private Enrollment findEnrollment(UUID externalAccountId) {
        Map<String, AttributeValue> item = getItem(enrollmentKey(externalAccountId));
        if (item.isEmpty()) {
            return null;
        }
        return new Enrollment(externalAccountId,
                UUID.fromString(required(item, ORGANIZATION_ID)),
                UUID.fromString(required(item, PUBLIC_ID)),
                item.containsKey(RECEIPT) ? required(item, RECEIPT) : null);
    }

    private Map<String, AttributeValue> getItem(Map<String, AttributeValue> key) {
        return dynamoDb.getItem(GetItemRequest.builder()
                .tableName(tableName)
                .key(key)
                .consistentRead(true)
                .build()).item();
    }

    private static String required(Map<String, AttributeValue> item, String name) {
        AttributeValue value = item.get(name);
        if (value == null || value.s() == null || value.s().isBlank()) {
            throw new IllegalStateException("가입 항목을 읽을 수 없다: " + name);
        }
        return value.s();
    }

    private static Map<String, AttributeValue> enrollmentKey(UUID externalAccountId) {
        return Map.of("pk", s("PRINCIPAL#" + externalAccountId), "sk", s("ENROLLMENT"));
    }

    private static Map<String, AttributeValue> managerKey(Enrollment enrollment) {
        return managerKey(enrollment.organizationId(), enrollment.publicId());
    }

    private static Map<String, AttributeValue> managerKey(UUID organizationId, UUID publicId) {
        return Map.of(
                "pk", s(DynamoOrganizationRepository.partitionKey(organizationId)),
                "sk", s("MANAGER#" + publicId));
    }

    private AttributeValue now() {
        return s(clock.instant().toString());
    }

    private static AttributeValue s(String value) {
        return AttributeValue.fromS(value);
    }

    /** 최초 입력이 같은지만 비교할 수 있는 값. 길이를 함께 넣어 값의 경계가 달라지면 결과도 달라진다. */
    private static String receiptOf(UUID externalAccountId, String userId, String email, String name) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bytes);
            for (String value : new String[]{externalAccountId.toString(), userId, email, name}) {
                out.writeInt(value.length());
                out.writeChars(value);
            }
            return Base64.getEncoder().encodeToString(
                    MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void backOff(int attempt) {
        try {
            Thread.sleep(ThreadLocalRandom.current().nextLong(5, 20L * attempt));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("매니저 투영이 중단됐다", e);
        }
    }

    private record OwnItem(Enrollment enrollment, Map<String, AttributeValue> manager) {}

    /** 풀린 개인정보를 담는다. 로그에 섞이지 않도록 문자열로 바꿔도 값이 나오지 않는다. */
    private record OwnProfile(Enrollment enrollment, String email, String name, ManagerType managerType) {

        User toUser(String userId) {
            return User.restoreExternalManager(enrollment.publicId(), enrollment.organizationId(),
                    enrollment.externalAccountId(), userId, email, name, managerType);
        }

        @Override
        public String toString() {
            return "OwnProfile[redacted]";
        }
    }

    /** @param encryptedReceipt 가입을 마치기 전이면 null */
    private record Enrollment(UUID externalAccountId, UUID organizationId, UUID publicId, String encryptedReceipt) {

        FieldLocation at(FieldKind kind) {
            return FieldLocation.topLevel(organizationId, publicId, kind);
        }

        Projection toProjection() {
            return new Projection(externalAccountId, publicId, organizationId);
        }
    }
}
