package carelog.carelog.common.dynamodb;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.FieldSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 아무 저장소도 켜지 않은 상태를 포함해, 시작할 때 저장소 설정을 항상 확인하는지 본다. */
@ExtendWith(OutputCaptureExtension.class)
class StorageModeGuardTest {

    static final List<String> STORES = StorageModeGuard.STORES;

    // 빈을 직접 등록하지 않고 앱처럼 찾게 한다. 등록 표시가 빠지면 이 시험도 실패한다.
    private final ApplicationContextRunner runner = new ApplicationContextRunner().withUserConfiguration(Scan.class);

    @Configuration(proxyBeanMethods = false)
    @ComponentScan(basePackageClasses = StorageModeGuard.class)
    static class Scan {
    }

    @Test
    void 확인하는_저장소는_일지를_포함해_일곱_개다() {
        assertThat(STORES).containsExactly("organization-key", "organization", "customer", "relation",
                "customer-event", "journal-template", "journal");
    }

    @Test
    void 설정이_없으면_지금처럼_시작하고_저장소를_남긴다(CapturedOutput output) {
        runner.run(context -> assertThat(context).hasNotFailed().hasSingleBean(StorageModeGuard.class));

        assertThat(output).contains("저장소 organization-key=jpa, organization=jpa, customer=jpa, relation=jpa, "
                + "customer-event=jpa, journal-template=jpa, journal=jpa (carelog.storage.mode=없음)");
    }

    @Test
    void 모두_켜면_설정이_없거나_dynamodb일_때_시작하고_일지도_실제_설정대로_남긴다(CapturedOutput output) {
        for (String mode : List.of("unrelated=1", "carelog.storage.mode=dynamodb")) {
            runner.withPropertyValues(allEnabled()).withPropertyValues(mode,
                            "carelog.journal.dynamodb.table-name=hidden-table",
                            "carelog.journal.dynamodb.endpoint=http://hidden-endpoint")
                    .run(context -> assertThat(context).hasNotFailed());
        }

        String stores = "저장소 organization-key=dynamodb, organization=dynamodb, customer=dynamodb, relation=dynamodb, "
                + "customer-event=dynamodb, journal-template=dynamodb, journal=dynamodb (carelog.storage.mode=";
        assertThat(output).contains(stores + "없음)", stores + "dynamodb)").doesNotContain("hidden-", "=jpa");
    }

    @ParameterizedTest
    @FieldSource("STORES")
    void 설정이_없어도_일부만_켜져_있으면_시작하지_않는다(String store) {
        for (String value : List.of("jpa", "typo")) {
            runner.withPropertyValues(allEnabled()).withPropertyValues("carelog." + store + ".store=" + value)
                    .run(context -> assertThat(context).getFailure().rootCause()
                            .hasMessageContaining("일부 저장소만").hasMessageEndingWith("[" + store + "]"));
        }
        for (String value : List.of("dynamodb", "DynamoDB", "typo")) {
            runner.withPropertyValues("carelog." + store + ".store=" + value)
                    .run(context -> assertThat(context).getFailure().rootCause()
                            .hasMessageContaining("일부 저장소만"));
        }
    }

    private static String[] allEnabled() {
        return STORES.stream().map(store -> "carelog." + store + ".store=dynamodb").toArray(String[]::new);
    }

    @Test
    void jpa면_켠_저장소가_없을_때_시작한다() {
        runner.withPropertyValues("carelog.storage.mode=jpa", "carelog.customer.store=jpa")
                .run(context -> assertThat(context).hasNotFailed());
    }

    @ParameterizedTest
    @FieldSource("STORES")
    void jpa인데_하나라도_켜져_있으면_시작하지_않는다(String store) {
        for (String value : List.of("dynamodb", "DynamoDB", "typo")) {
            runner.withPropertyValues("carelog.storage.mode=jpa", "carelog." + store + ".store=" + value)
                    .run(context -> assertThat(context).getFailure().rootCause()
                            .hasMessageContaining("jpa가 아닌 저장소").hasMessageEndingWith("[" + store + "]"));
        }
    }

    @ParameterizedTest
    @FieldSource("STORES")
    void dynamodb인데_하나라도_빠지면_그_저장소를_알리며_시작하지_않는다(String missing) {
        String[] others = STORES.stream().filter(store -> !store.equals(missing))
                .map(store -> "carelog." + store + ".store=dynamodb").toArray(String[]::new);

        runner.withPropertyValues(others).withPropertyValues("carelog.storage.mode=dynamodb")
                .run(context -> assertThat(context).getFailure().rootCause()
                        .hasMessageContaining("켜지 않은 저장소").hasMessageEndingWith("[" + missing + "]"));
    }

    @Test
    void dynamodb인데_저장소_설정이_모두_빠지면_시작하지_않는다() {
        runner.withPropertyValues("carelog.storage.mode=dynamodb")
                .run(context -> assertThat(context).getFailure().rootCause()
                        .hasMessageContaining("켜지 않은 저장소").hasMessageEndingWith(STORES.toString()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "postgres", "DYNAMODB"})
    void 모르는_값이면_그_값을_남기지_않고_시작하지_않는다(String mode) {
        runner.withPropertyValues("carelog.storage.mode=" + mode)
                .run(context -> assertThat(context).getFailure().rootCause()
                        .hasMessage("carelog.storage.mode는 jpa 또는 dynamodb여야 한다"));
    }
}
