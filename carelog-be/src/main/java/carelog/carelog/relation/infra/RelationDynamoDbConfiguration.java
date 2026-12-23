package carelog.carelog.relation.infra;

import carelog.carelog.common.dynamodb.DynamoStoreGroup;
import carelog.carelog.common.dynamodb.GuardedDynamoDbClientFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

/**
 * 관계 저장소로 DynamoDB를 선택했을 때만({@code carelog.relation.store=dynamodb}) 클라이언트를 만든다. 기본은 꺼짐이다.
 * local·test 이외 프로필에서는 시작을 실패시킨다({@link GuardedDynamoDbClientFactory}). 표는 여기서 만들지 않는다.
 *
 * <p>고객이 있는지 확인하는 조건을 관계 저장과 한 트랜잭션에 넣으므로, 관계는 고객과 같은 표를 쓴다.
 * 표 설정은 {@code carelog.customer.dynamodb.*}를 그대로 읽는다. {@link DynamoStoreGroup}의 저장소와 함께 켜야 시작한다.
 *
 * <p>PostgreSQL 일지 저장소는 PostgreSQL의 관계 행을 참조한다. 일지 저장소({@code carelog.journal.store})도
 * DynamoDB로 켜야 이 설정에서 일지를 쓸 수 있다.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "carelog.relation", name = "store", havingValue = "dynamodb")
class RelationDynamoDbConfiguration {

    static final String CLIENT_BEAN = "relationDynamoDbClient";

    /** 다른 저장소가 타입만으로 주입받는 클라이언트와 섞이지 않도록 이름으로만 주입되게 한다. */
    @Bean(name = CLIENT_BEAN, destroyMethod = "close", defaultCandidate = false)
    DynamoDbClient relationDynamoDbClient(
            Environment environment,
            @Value("${carelog.customer.dynamodb.region}") String region,
            @Value("${carelog.customer.dynamodb.endpoint:}") String endpoint,
            @Value("${carelog.customer.dynamodb.table-name:}") String tableName
    ) {
        DynamoStoreGroup.requireAllEnabled(environment);
        return GuardedDynamoDbClientFactory.create(environment, "관계", region, endpoint, tableName);
    }
}
