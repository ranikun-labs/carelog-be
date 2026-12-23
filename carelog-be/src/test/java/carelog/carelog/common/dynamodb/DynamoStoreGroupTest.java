package carelog.carelog.common.dynamodb;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.FieldSource;
import org.springframework.mock.env.MockEnvironment;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DynamoStoreGroupTest {

    static final List<String> STORES = DynamoStoreGroup.STORES;

    @Test
    void 모두_켜면_통과한다() {
        assertThatCode(() -> DynamoStoreGroup.requireAllEnabled(allEnabled())).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @FieldSource("STORES")
    void 하나라도_jpa이거나_설정이_없으면_그_저장소를_알리며_거부한다(String store) {
        MockEnvironment jpa = allEnabled().withProperty("carelog." + store + ".store", "jpa");
        MockEnvironment absent = new MockEnvironment();
        STORES.stream().filter(other -> !other.equals(store))
                .forEach(other -> absent.setProperty("carelog." + other + ".store", "dynamodb"));

        for (MockEnvironment environment : List.of(jpa, absent)) {
            assertThatThrownBy(() -> DynamoStoreGroup.requireAllEnabled(environment))
                    .isInstanceOf(IllegalStateException.class).hasMessageEndingWith("[" + store + "]");
        }
    }

    private static MockEnvironment allEnabled() {
        MockEnvironment environment = new MockEnvironment();
        STORES.forEach(store -> environment.setProperty("carelog." + store + ".store", "dynamodb"));
        return environment;
    }
}
