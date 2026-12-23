package carelog.carelog.customer.infra;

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
 * <p>조직 키 보관({@code carelog.organization-key.store=dynamodb})이 함께 켜져 있어야 시작한다.
 * PostgreSQL의 일정은 PostgreSQL의 고객 행을 참조하므로, 일정 저장소도 DynamoDB일 때만 시작한다.
 * 관계도 같은 이유로 {@code carelog.relation.store=dynamodb}일 때만 쓸 수 있다. 일지는 아직 쓸 수 없다.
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
            @Value("${carelog.customer.dynamodb.table-name:}") String tableName,
            @Value("${carelog.customer-event.store:jpa}") String customerEventStore
    ) {
        if (!"dynamodb".equals(customerEventStore)) {
            throw new IllegalStateException("고객 저장소를 DynamoDB로 쓰려면 일정 저장소도 DynamoDB여야 한다");
        }
        return GuardedDynamoDbClientFactory.create(environment, "고객", region, endpoint, tableName);
    }
}
