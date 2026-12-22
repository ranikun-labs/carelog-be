package carelog.carelog.journal.infra;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import java.net.URI;

/**
 * DynamoDB 저장소를 선택했을 때만 DynamoDbClient 빈을 만든다.
 * 플래그가 꺼져 있으면 이 클래스 자체가 등록되지 않으므로 AWS 리전·자격 증명 없이도 애플리케이션이 뜬다.
 *
 * <p>자격 증명은 SDK 기본 체인을 쓴다(코드·설정에 키를 넣지 않는다). 엔드포인트는 로컬 DynamoDB 시험용 선택 설정이다.
 * 테이블 생성은 이 코드에서 하지 않는다(운영 테이블은 인프라 변경으로 만든다).
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "carelog.journal-template", name = "store", havingValue = "dynamodb")
class JournalTemplateDynamoDbConfiguration {

    @Bean(destroyMethod = "close")
    DynamoDbClient journalTemplateDynamoDbClient(
            @Value("${carelog.journal-template.dynamodb.region}") String region,
            @Value("${carelog.journal-template.dynamodb.endpoint:}") String endpoint
    ) {
        var builder = DynamoDbClient.builder().region(Region.of(region));
        if (!endpoint.isBlank()) {
            builder.endpointOverride(URI.create(endpoint));
        }
        return builder.build();
    }
}
