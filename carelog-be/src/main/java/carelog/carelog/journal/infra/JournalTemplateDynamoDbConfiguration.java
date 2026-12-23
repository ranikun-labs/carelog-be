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
 * DynamoDB 저장소를 선택했을 때만 DynamoDbClient 빈을 만든다.
 * 플래그가 꺼져 있으면 이 클래스 자체가 등록되지 않으므로 AWS 리전·자격 증명 없이도 애플리케이션이 뜬다.
 * local·test 이외 프로필에서는 시작을 실패시킨다({@link GuardedDynamoDbClientFactory}).
 * {@link DynamoStoreGroup}의 저장소와 함께 켜야 시작한다.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "carelog.journal-template", name = "store", havingValue = "dynamodb")
class JournalTemplateDynamoDbConfiguration {

    static final String CLIENT_BEAN = "journalTemplateDynamoDbClient";

    @Bean(name = CLIENT_BEAN, destroyMethod = "close")
    DynamoDbClient journalTemplateDynamoDbClient(
            Environment environment,
            @Value("${carelog.journal-template.dynamodb.region}") String region,
            @Value("${carelog.journal-template.dynamodb.endpoint:}") String endpoint,
            @Value("${carelog.journal-template.dynamodb.table-name:}") String tableName
    ) {
        DynamoStoreGroup.requireAllEnabled(environment);
        return GuardedDynamoDbClientFactory.create(environment, "진료 기록 템플릿", region, endpoint, tableName);
    }
}
