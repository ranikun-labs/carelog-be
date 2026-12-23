package carelog.carelog.common.dynamodb;

import org.springframework.core.env.Environment;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import java.net.URI;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;

/**
 * DynamoDB 저장소를 선택한 모듈이 공통으로 쓰는 클라이언트 생성기. 프로필 허용 목록을 먼저 확인한다.
 *
 * <p>허용 목록: 활성 프로필이 1개 이상이고 모두 local 또는 test(대소문자 무시)일 때만 만든다.
 * 프로필이 없거나 prod·dev 등 하나라도 섞이면 시작을 실패시킨다. 운영 DB 연결을 기본으로 막기 위한 장치다.
 *
 * <p>local·test만 허용하는 동안에는 접속 주소(endpoint)도 필수다. 비어 있으면 SDK가 실제 AWS로 연결하므로 시작을 실패시킨다.
 * 테이블 이름이 비어도 첫 요청까지 미루지 않고 시작에서 실패시킨다.
 *
 * <p>자격 증명은 SDK 기본 체인을 쓴다(코드·설정에 키를 넣지 않는다).
 * 테이블 생성은 이 코드에서 하지 않는다(운영 테이블은 인프라 변경으로 만든다).
 */
public final class GuardedDynamoDbClientFactory {

    /** DynamoDB 저장소를 허용하는 프로필 목록(소문자). 목록에 없는 프로필은 전부 거부한다. */
    private static final Set<String> ALLOWED_PROFILES = Set.of("local", "test");

    private GuardedDynamoDbClientFactory() {
    }

    /** @param storeName 오류 문구에 넣을 저장소 이름 */
    public static DynamoDbClient create(
            Environment environment, String storeName, String region, String endpoint, String tableName) {
        requireAllowedProfiles(environment.getActiveProfiles(), storeName);
        requireSetting(endpoint, storeName, "endpoint");
        requireSetting(tableName, storeName, "table-name");
        return DynamoDbClient.builder().region(Region.of(region)).endpointOverride(URI.create(endpoint)).build();
    }

    private static void requireSetting(String value, String storeName, String settingName) {
        if (value.isBlank()) {
            throw new IllegalStateException(storeName + " DynamoDB 저장소의 " + settingName + " 설정이 비어 있다");
        }
    }

    /** 오류 문구에는 프로필 값이나 설정 값을 넣지 않는다(로그·장애 보고로 새지 않게). */
    private static void requireAllowedProfiles(String[] activeProfiles, String storeName) {
        boolean allAllowed = activeProfiles.length > 0
                && Arrays.stream(activeProfiles)
                .allMatch(profile -> ALLOWED_PROFILES.contains(profile.toLowerCase(Locale.ROOT)));
        if (!allAllowed) {
            throw new IllegalStateException(storeName + " DynamoDB 저장소는 local 또는 test 프로필에서만 켤 수 있다");
        }
    }
}
