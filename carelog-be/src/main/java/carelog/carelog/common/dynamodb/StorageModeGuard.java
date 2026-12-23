package carelog.carelog.common.dynamodb;

import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Lazy;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 저장소 설정이 {@code carelog.storage.mode}와 다르면 애플리케이션을 시작하지 않는다.
 *
 * <ul>
 *   <li>{@code dynamodb}: 모든 저장소가 DynamoDB여야 한다. DynamoDB 구현이 없는 저장소가 하나라도 있으면 시작하지 않는다.</li>
 *   <li>{@code jpa}: DynamoDB로 켠 저장소가 없어야 한다.</li>
 *   <li>설정이 없으면 검사하지 않는다. 다른 값이면 시작하지 않는다.</li>
 * </ul>
 *
 * <p>{@link DynamoStoreGroup}은 켠 저장소가 있을 때만 확인한다. 이 검사는 아무것도 켜지 않아도 항상 실행한다.
 * 어떤 저장소로 시작했는지도 한 줄로 남긴다. 테이블 이름과 접속 주소는 남기지 않는다.
 */
@Slf4j
@Component
@Lazy(false)
class StorageModeGuard {

    static final String MODE = "carelog.storage.mode";
    static final List<String> STORES =
            Stream.concat(DynamoStoreGroup.STORES.stream(), Stream.of("journal-template")).toList();
    /** DynamoDB 구현이 없어 항상 PostgreSQL을 쓰는 저장소. 구현하면 {@link #STORES}로 옮긴다. */
    static final List<String> JPA_ONLY_STORES = List.of("journal");

    private static final String JPA = "jpa";
    private static final String DYNAMODB = "dynamodb";

    StorageModeGuard(Environment environment) {
        String mode = environment.getProperty(MODE);
        if (mode != null) {
            requireMatching(mode, environment);
        }
        log.info("저장소 {} ({}={})", describe(environment), MODE, mode == null ? "없음" : mode);
    }

    private static void requireMatching(String mode, Environment environment) {
        switch (mode) {
            case JPA -> refuseIfAny(storesExcept(JPA, environment), "jpa가 아닌 저장소");
            case DYNAMODB -> {
                refuseIfAny(storesExcept(DYNAMODB, environment), "DynamoDB로 켜지 않은 저장소");
                refuseIfAny(JPA_ONLY_STORES, "DynamoDB 구현이 없는 저장소");
            }
            // 잘못 넣은 값이 비밀값일 수도 있어 문구에 담지 않는다.
            default -> throw new IllegalStateException(MODE + "는 jpa 또는 dynamodb여야 한다");
        }
    }

    private static void refuseIfAny(List<String> stores, String reason) {
        if (!stores.isEmpty()) {
            throw new IllegalStateException(MODE + " 설정과 맞지 않는다. " + reason + ": " + stores);
        }
    }

    private static List<String> storesExcept(String kind, Environment environment) {
        return STORES.stream().filter(store -> !kind.equals(kindOf(store, environment))).toList();
    }

    private static String describe(Environment environment) {
        return Stream.concat(
                        STORES.stream().map(store -> store + "=" + kindOf(store, environment)),
                        JPA_ONLY_STORES.stream().map(store -> store + "=" + JPA))
                .collect(Collectors.joining(", "));
    }

    /** 저장소를 고르는 조건({@code @ConditionalOnProperty})처럼 대소문자를 가리지 않는다. 설정이 없으면 jpa다. */
    private static String kindOf(String store, Environment environment) {
        String value = environment.getProperty(DynamoStoreGroup.propertyOf(store), JPA);
        return Stream.of(JPA, DYNAMODB).filter(value::equalsIgnoreCase).findFirst().orElse("알 수 없는 값");
    }
}
