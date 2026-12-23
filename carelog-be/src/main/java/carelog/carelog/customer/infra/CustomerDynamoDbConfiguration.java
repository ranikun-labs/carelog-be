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
 * <p>다음 저장소가 모두 DynamoDB일 때만 시작한다. 빈이 아니라 설정값만 보므로 서로를 확인해도 순환하지 않는다.
 * <ul>
 *   <li>일정, 관계: PostgreSQL에 두면 PostgreSQL의 고객 행을 참조한다.</li>
 *   <li>조직: 조직 키를 만들고 첫 키를 기록하는 곳이다. 꺼져 있으면 고객을 암호화할 키가 생기지 않는다.</li>
 *   <li>조직 키 보관({@code carelog.organization-key.store}): 키를 꺼내는 곳이다.</li>
 * </ul>
 * 일지는 아직 PostgreSQL의 관계 행이 필요해 이 설정에서는 쓸 수 없다.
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
            @Value("${carelog.customer-event.store:jpa}") String customerEventStore,
            @Value("${carelog.relation.store:jpa}") String relationStore,
            @Value("${carelog.organization.store:jpa}") String organizationStore
    ) {
        requireDynamoDb("일정", customerEventStore);
        requireDynamoDb("관계", relationStore);
        requireDynamoDb("조직", organizationStore);
        return GuardedDynamoDbClientFactory.create(environment, "고객", region, endpoint, tableName);
    }

    private static void requireDynamoDb(String storeName, String store) {
        if (!"dynamodb".equals(store)) {
            throw new IllegalStateException("고객 저장소를 DynamoDB로 쓰려면 " + storeName + " 저장소도 DynamoDB여야 한다");
        }
    }
}
