package carelog.carelog.common.crypto;

import carelog.carelog.common.dynamodb.DynamoStoreGroup;
import carelog.carelog.common.dynamodb.GuardedDynamoDbClientFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import java.time.Clock;
import java.time.Duration;

/**
 * 조직 키 보관을 켰을 때만({@code carelog.organization-key.store=dynamodb}) 빈을 만든다. 기본은 꺼짐이다.
 *
 * <p>프로필과 접속 주소 제한은 다른 저장소와 같다({@link GuardedDynamoDbClientFactory}). 표는 여기서 만들지 않는다.
 * {@link DynamoStoreGroup}의 저장소와 함께 켜야 시작한다.
 * 감싸는 키({@code carelog.organization-key.local.wrapping-key})는 기본값이 없어, 넣지 않으면 시작하지 않는다.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "carelog.organization-key", name = "store", havingValue = "dynamodb")
class OrganizationKeyConfiguration {

    private static final String CLIENT = "organizationKeyDynamoDbClient";

    /** 다른 저장소가 타입만으로 주입받는 클라이언트와 섞이지 않도록 이름으로만 주입되게 한다. */
    @Bean(name = CLIENT, destroyMethod = "close", defaultCandidate = false)
    DynamoDbClient organizationKeyDynamoDbClient(
            Environment environment,
            @Value("${carelog.organization-key.dynamodb.region}") String region,
            @Value("${carelog.organization-key.dynamodb.endpoint:}") String endpoint,
            @Value("${carelog.organization-key.dynamodb.table-name:}") String tableName
    ) {
        DynamoStoreGroup.requireAllEnabled(environment);
        return GuardedDynamoDbClientFactory.create(environment, "조직 키", region, endpoint, tableName);
    }

    @Bean
    DataKeyWrapper dataKeyWrapper(
            Environment environment,
            @Value("${carelog.organization-key.local.wrapping-key}") String wrappingKey
    ) {
        return new LocalDataKeyWrapper(environment.getActiveProfiles(), wrappingKey);
    }

    @Bean
    OrganizationKeys organizationKeys(
            @Qualifier(CLIENT) DynamoDbClient dynamoDb,
            DataKeyWrapper wrapper,
            Clock clock,
            @Value("${carelog.organization-key.dynamodb.table-name}") String tableName,
            @Value("${carelog.organization-key.cache.ttl:5m}") Duration ttl,
            @Value("${carelog.organization-key.cache.max-entries:1000}") int maxEntries
    ) {
        return new OrganizationKeys(
                new DynamoOrganizationKeyStore(dynamoDb, tableName, clock), wrapper, ttl, maxEntries);
    }
}
