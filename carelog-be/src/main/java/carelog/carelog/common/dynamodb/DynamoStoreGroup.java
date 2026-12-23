package carelog.carelog.common.dynamodb;

import org.springframework.core.env.Environment;

import java.util.List;

/**
 * 함께 켜거나 함께 꺼야 하는 저장소 묶음. {@code carelog.<이름>.store}가 모두 {@code dynamodb}이거나 모두 아니어야 한다.
 *
 * <p>하나만 옮기면 나머지가 남은 쪽의 데이터를 찾지 못한다. 관계와 일정은 고객을, 관계는 담당자를 참조하고,
 * 고객과 일정과 일지는 조직 저장소가 만드는 조직 키로 암호화한다. 일지는 관계와 템플릿을 참조한다.
 * 첫 요청에서 드러나기 전에 시작할 때 막는다.
 *
 * <p>빈이 아니라 설정값만 본다. 묶음의 어느 저장소에서 확인해도 결과가 같고 서로를 기다리지 않는다.
 * 켠 저장소가 부르는 검사다. 아무것도 켜지 않아도 도는 검사는 {@link StorageModeGuard}에 있다.
 */
public final class DynamoStoreGroup {

    public static final List<String> STORES =
            List.of("organization-key", "organization", "customer", "relation", "customer-event",
                    "journal-template", "journal");

    private DynamoStoreGroup() {
    }

    static String propertyOf(String store) {
        return "carelog." + store + ".store";
    }

    /** 묶음의 저장소를 DynamoDB로 켤 때 부른다. */
    public static void requireAllEnabled(Environment environment) {
        List<String> missing = STORES.stream()
                .filter(store -> !"dynamodb".equals(environment.getProperty(propertyOf(store))))
                .toList();
        if (!missing.isEmpty()) {
            throw new IllegalStateException("DynamoDB 저장소는 함께 켜야 한다. 켜지지 않은 저장소: " + missing);
        }
    }
}
