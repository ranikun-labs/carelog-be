package carelog.carelog.common.logging;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.util.ClassUtils;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class RequestPathMaskerTest {

    @ParameterizedTest
    @CsvSource({
            "/api/v1/users/user-id/kim01, /api/v1/users/user-id/{masked}",
            "/api/v1/users/user-id/email, /api/v1/users/user-id/{masked}",
            "/api/v1/users/email//a@b.c/, /api/v1/users/email//{masked}/",
            "/unknown/a@b.c/next, /unknown/{masked}/next",
            "/api/v1/users/em%61il/kim01, {masked}",
            "/api/v1/users/email;x=1/kim01, {masked}",
            "/api/v1/auth/login, /api/v1/auth/login",
            "/relations/7f0c1d52-9a3e-4a7b-8f55-0a4f3f1f2b11/journals, /relations/7f0c1d52-9a3e-4a7b-8f55-0a4f3f1f2b11/journals"
    })
    void 개인정보_구간만_가리고_나머지_경로는_유지한다(String path, String expected) {
        assertThat(RequestPathMasker.mask(path)).isEqualTo(expected);
    }

    @Test
    void 경로가_없으면_빈_문자열이다() {
        assertThat(RequestPathMasker.mask(null)).isEmpty();
    }

    @Test
    void UUID가_아닌_경로_변수를_받는_모든_API의_값이_가려진다() {
        var scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(RestController.class));
        int checked = 0;
        for (var candidate : scanner.findCandidateComponents("carelog.carelog")) {
            Class<?> controller = ClassUtils.resolveClassName(candidate.getBeanClassName(), null);
            RequestMapping base = AnnotatedElementUtils.findMergedAnnotation(controller, RequestMapping.class);
            String prefix = base == null || base.path().length == 0 ? "" : base.path()[0];
            for (Method method : controller.getDeclaredMethods()) {
                RequestMapping mapping = AnnotatedElementUtils.findMergedAnnotation(method, RequestMapping.class);
                boolean freeText = Arrays.stream(method.getParameters())
                        .anyMatch(p -> p.isAnnotationPresent(PathVariable.class) && p.getType() != UUID.class);
                if (mapping == null || !freeText) {
                    continue;
                }
                for (String path : mapping.path()) {
                    String actual = (prefix + path).replaceAll("\\{[^}]+}", "free-text");
                    assertThat(RequestPathMasker.mask(actual)).as(controller + "." + method.getName())
                            .doesNotContain("free-text");
                    checked++;
                }
            }
        }
        assertThat(checked).isPositive();
    }
}
