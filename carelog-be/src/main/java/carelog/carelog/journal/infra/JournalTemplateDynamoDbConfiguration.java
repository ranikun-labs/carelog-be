package carelog.carelog.journal.infra;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import java.net.URI;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;

/**
 * DynamoDB 저장소를 선택했을 때만 DynamoDbClient 빈을 만든다.
 * 플래그가 꺼져 있으면 이 클래스 자체가 등록되지 않으므로 AWS 리전·자격 증명 없이도 애플리케이션이 뜬다.
 *
 * <p>자격 증명은 SDK 기본 체인을 쓴다(코드·설정에 키를 넣지 않는다). 엔드포인트는 로컬 DynamoDB 시험용 선택 설정이다.
 * 테이블 생성은 이 코드에서 하지 않는다(운영 테이블은 인프라 변경으로 만든다).
 *
 * <p>허용 목록: DynamoDB 저장소는 활성 프로필이 1개 이상이고 모두 local 또는 test(대소문자 무시)일 때만 시작된다.
 * 프로필이 없거나 prod·dev 등 하나라도 섞이면 시작을 실패시킨다. 운영 DB 연결을 기본으로 막기 위한 장치다.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "carelog.journal-template", name = "store", havingValue = "dynamodb")
class JournalTemplateDynamoDbConfiguration {

    /** DynamoDB 저장소를 허용하는 프로필 목록(소문자). 목록에 없는 프로필은 전부 거부한다. */
    static final Set<String> ALLOWED_PROFILES = Set.of("local", "test");

    @Bean(destroyMethod = "close")
    DynamoDbClient journalTemplateDynamoDbClient(
            Environment environment,
            @Value("${carelog.journal-template.dynamodb.region}") String region,
            @Value("${carelog.journal-template.dynamodb.endpoint:}") String endpoint
    ) {
        requireAllowedProfiles(environment.getActiveProfiles());
        var builder = DynamoDbClient.builder().region(Region.of(region));
        if (!endpoint.isBlank()) {
            builder.endpointOverride(URI.create(endpoint));
        }
        return builder.build();
    }

    /**
     * 활성 프로필이 비었거나 허용 목록 밖 값이 하나라도 있으면 거부한다.
     * 오류 문구에는 프로필 값이나 설정 값을 넣지 않는다(로그·장애 보고로 새지 않게).
     */
    static void requireAllowedProfiles(String[] activeProfiles) {
        boolean allAllowed = activeProfiles.length > 0
                && Arrays.stream(activeProfiles)
                .allMatch(profile -> ALLOWED_PROFILES.contains(profile.toLowerCase(Locale.ROOT)));
        if (!allAllowed) {
            throw new IllegalStateException("진료 기록 템플릿 DynamoDB 저장소는 local 또는 test 프로필에서만 켤 수 있다");
        }
    }
}
