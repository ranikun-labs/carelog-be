package carelog.carelog.journal.infra;

import carelog.carelog.common.dynamodb.DynamoStoreGroup;
import carelog.carelog.common.dynamodb.GuardedDynamoDbClientFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

/**
 * 일지 저장소로 DynamoDB를 선택했을 때만 DynamoDbClient 빈을 만든다. 기본값은 꺼져 있다.
 * local·test 이외 프로필에서는 시작을 실패시킨다({@link GuardedDynamoDbClientFactory}). 표는 여기서 만들지 않는다.
 *
 * <p>일지를 쓸 때 관계가 있는지 같은 트랜잭션에서 확인하므로 관계와 고객이 있는 표도 읽는다.
 * {@link DynamoStoreGroup}의 저장소와 함께 켜야 시작한다.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "carelog.journal", name = "store", havingValue = "dynamodb")
class JournalDynamoDbConfiguration {

    static final String CLIENT_BEAN = "journalDynamoDbClient";

    /** 다른 저장소가 타입만으로 주입받는 클라이언트와 섞이지 않도록 이름으로만 주입되게 한다. */
    @Bean(name = CLIENT_BEAN, destroyMethod = "close", defaultCandidate = false)
    DynamoDbClient journalDynamoDbClient(
            Environment environment,
            @Value("${carelog.journal.dynamodb.region}") String region,
            @Value("${carelog.journal.dynamodb.endpoint:}") String endpoint,
            @Value("${carelog.journal.dynamodb.table-name:}") String tableName
    ) {
        DynamoStoreGroup.requireAllEnabled(environment);
        return GuardedDynamoDbClientFactory.create(environment, "일지", region, endpoint, tableName);
    }
}
