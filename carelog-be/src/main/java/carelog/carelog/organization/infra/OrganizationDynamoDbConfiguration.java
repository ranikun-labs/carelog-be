package carelog.carelog.organization.infra;

import carelog.carelog.common.dynamodb.DynamoStoreGroup;
import carelog.carelog.common.dynamodb.GuardedDynamoDbClientFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

/**
 * 조직·매니저 저장소로 DynamoDB를 선택했을 때만({@code carelog.organization.store=dynamodb}) 빈을 만든다. 기본은 꺼짐이다.
 * local·test 이외 프로필에서는 시작을 실패시킨다({@link GuardedDynamoDbClientFactory}). 표는 여기서 만들지 않는다.
 *
 * <p>조직 항목과 매니저는 한 트랜잭션으로 쓰므로 설정과 표가 하나다.
 * {@link DynamoStoreGroup}의 저장소와 함께 켜야 시작한다.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "carelog.organization", name = "store", havingValue = "dynamodb")
public class OrganizationDynamoDbConfiguration {

    public static final String CLIENT_BEAN = "organizationDynamoDbClient";

    /** 다른 저장소가 타입만으로 주입받는 클라이언트와 섞이지 않도록 이름으로만 주입되게 한다. */
    @Bean(name = CLIENT_BEAN, destroyMethod = "close", defaultCandidate = false)
    DynamoDbClient organizationDynamoDbClient(
            Environment environment,
            @Value("${carelog.organization.dynamodb.region}") String region,
            @Value("${carelog.organization.dynamodb.endpoint:}") String endpoint,
            @Value("${carelog.organization.dynamodb.table-name:}") String tableName
    ) {
        DynamoStoreGroup.requireAllEnabled(environment);
        return GuardedDynamoDbClientFactory.create(environment, "조직", region, endpoint, tableName);
    }
}
