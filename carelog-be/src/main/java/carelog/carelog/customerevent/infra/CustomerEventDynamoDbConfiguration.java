package carelog.carelog.customerevent.infra;

import carelog.carelog.common.dynamodb.DynamoStoreGroup;
import carelog.carelog.common.dynamodb.GuardedDynamoDbClientFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

/**
 * 일정 저장소로 DynamoDB를 선택했을 때만 DynamoDbClient 빈을 만든다. 기본값은 꺼져 있다.
 * local·test 이외 프로필에서는 시작을 실패시킨다({@link GuardedDynamoDbClientFactory}).
 *
 * <p>일정과 생성 멱등 기록은 이 설정 하나로 함께 옮겨진다. 둘 중 하나만 켜는 설정은 두지 않는다.
 *
 * <p>{@link DynamoStoreGroup}의 저장소와 함께 켜야 시작한다.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "carelog.customer-event", name = "store", havingValue = "dynamodb")
class CustomerEventDynamoDbConfiguration {

    static final String CLIENT_BEAN = "customerEventDynamoDbClient";

    @Bean(name = CLIENT_BEAN, destroyMethod = "close")
    DynamoDbClient customerEventDynamoDbClient(
            Environment environment,
            @Value("${carelog.customer-event.dynamodb.region}") String region,
            @Value("${carelog.customer-event.dynamodb.endpoint:}") String endpoint,
            @Value("${carelog.customer-event.dynamodb.table-name:}") String tableName
    ) {
        DynamoStoreGroup.requireAllEnabled(environment);
        return GuardedDynamoDbClientFactory.create(environment, "고객 일정", region, endpoint, tableName);
    }
}
