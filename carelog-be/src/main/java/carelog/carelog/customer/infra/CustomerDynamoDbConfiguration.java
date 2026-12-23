package carelog.carelog.customer.infra;

import carelog.carelog.common.dynamodb.DynamoStoreGroup;
import carelog.carelog.common.dynamodb.GuardedDynamoDbClientFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

/**
 * 고객 저장소로 DynamoDB를 선택했을 때만({@code carelog.customer.store=dynamodb}) 클라이언트를 만든다. 기본은 꺼짐이다.
 * local·test 이외 프로필에서는 시작을 실패시킨다({@link GuardedDynamoDbClientFactory}). 표는 여기서 만들지 않는다.
 *
 * <p>{@link DynamoStoreGroup}의 저장소와 함께 켜야 시작한다. 일지는 아직 PostgreSQL의 관계 행이 필요해 이 설정에서는 쓸 수 없다.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "carelog.customer", name = "store", havingValue = "dynamodb")
class CustomerDynamoDbConfiguration {

    static final String CLIENT_BEAN = "customerDynamoDbClient";

    /** 다른 저장소가 타입만으로 주입받는 클라이언트와 섞이지 않도록 이름으로만 주입되게 한다. */
    @Bean(name = CLIENT_BEAN, destroyMethod = "close", defaultCandidate = false)
    DynamoDbClient customerDynamoDbClient(
            Environment environment,
            @Value("${carelog.customer.dynamodb.region}") String region,
            @Value("${carelog.customer.dynamodb.endpoint:}") String endpoint,
            @Value("${carelog.customer.dynamodb.table-name:}") String tableName
    ) {
        DynamoStoreGroup.requireAllEnabled(environment);
        return GuardedDynamoDbClientFactory.create(environment, "고객", region, endpoint, tableName);
    }
}
