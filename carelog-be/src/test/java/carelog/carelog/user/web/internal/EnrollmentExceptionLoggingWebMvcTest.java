package carelog.carelog.user.web.internal;

import carelog.carelog.common.config.aop.LoggingAspect;
import carelog.carelog.user.app.projection.ExternalManagerProjectionService;
import carelog.carelog.user.app.projection.ExternalManagerProjectionService.ProjectionConflictException;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.EnableAspectJAutoProxy;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 실제 LoggingAspect 프록시를 거쳐 등록 API의 로그 전체(루트 로거 기준)를 검증한다.
 *
 * <p>Docker 없이 도는 slice test다. 등록 API 실패 시 예외 메시지·개인정보가 어떤 로거에서도 남지 않아야 한다.
 */
@WebMvcTest(
        controllers = EnrollmentController.class,
        properties = "carelog.identity.enrollment.enabled=true"
)
@AutoConfigureMockMvc(addFilters = false)
@Import(LoggingAspect.class)
@EnableAspectJAutoProxy
class EnrollmentExceptionLoggingWebMvcTest {
    private static final String PII_SENTINEL = "PII-SENTINEL x@y.com";
    private static final String PII_USER_ID = "pii-user-id-7731";
    private static final String PII_EMAIL = "pii-user@example.com";
    private static final String PII_NAME = "개인정보이름";
    private static final String BODY = "{\"userId\":\"" + PII_USER_ID + "\",\"email\":\"" + PII_EMAIL + "\",\"name\":\"" + PII_NAME + "\"}";
    private static final String[] FORBIDDEN = {PII_SENTINEL, "outer wrapper", PII_USER_ID, PII_EMAIL, PII_NAME};

    @Autowired MockMvc mvc;
    @MockitoBean ExternalManagerProjectionService projection;

    private final UUID accountId = UUID.randomUUID();
    private final Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

    @BeforeEach
    void attachRootAppender() {
        appender.start();
        root.addAppender(appender);
    }

    @AfterEach
    void detachRootAppender() {
        root.detachAppender(appender);
    }

    @Test
    void unexpectedFailureThroughAopKeeps500AndLeaksNoMessageOrThrowableAnywhere() throws Exception {
        doThrow(new IllegalStateException("outer wrapper", new IllegalArgumentException(PII_SENTINEL)))
                .when(projection).project(any(), any(), any(), any());

        mvc.perform(put(path()).contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isInternalServerError())
                .andExpect(content().string(""));

        List<ILoggingEvent> events = appender.list;
        assertThat(events).isNotEmpty();
        assertNoForbiddenText(events);
        assertThat(events).allSatisfy(e -> assertThat(e.getThrowableProxy()).isNull());

        // 핸들러 로그는 타입 체인만 담는다.
        assertThat(events).anySatisfy(e -> {
            assertThat(e.getLevel()).isEqualTo(Level.ERROR);
            assertThat(e.getFormattedMessage()).isEqualTo(
                    "carelog_enrollment_unexpected_error exception=IllegalStateException causes=IllegalArgumentException");
        });
    }

    @Test
    void conflictKeeps409AndHandlerDoesNotLogIt_AopLogsErrorWithTypeOnly() throws Exception {
        doThrow(new ProjectionConflictException()).when(projection).project(any(), any(), any(), any());

        mvc.perform(put(path()).contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isConflict())
                .andExpect(content().string(""));

        List<ILoggingEvent> events = appender.list;
        // 핸들러는 409를 로그로 남기지 않는다.
        assertThat(events).noneMatch(e -> e.getFormattedMessage().contains("carelog_enrollment_unexpected_error"));
        // 결정: 409 충돌은 공통 business base type이 없어 AOP가 ERROR로 남긴다. 이때도 타입만 기록한다.
        List<ILoggingEvent> errors = events.stream().filter(e -> e.getLevel() == Level.ERROR).toList();
        assertThat(errors).isNotEmpty();
        assertThat(errors).allSatisfy(e -> {
            assertThat(e.getThrowableProxy()).isNull();
            assertThat(e.getFormattedMessage()).contains("ProjectionConflictException");
            assertThat(e.getFormattedMessage()).doesNotContain("Projection conflict");
        });
        assertNoForbiddenText(events);
    }

    private void assertNoForbiddenText(List<ILoggingEvent> events) {
        for (ILoggingEvent e : events) {
            for (String forbidden : FORBIDDEN) {
                assertThat(e.getFormattedMessage())
                        .as("log message of logger %s", e.getLoggerName())
                        .doesNotContain(forbidden);
            }
            assertThat(e.getFormattedMessage()).doesNotContain(accountId.toString());
            Object[] args = e.getArgumentArray();
            if (args != null) {
                for (Object arg : args) {
                    String text = Objects.toString(arg, "");
                    for (String forbidden : FORBIDDEN) {
                        assertThat(text).as("argument of logger %s", e.getLoggerName()).doesNotContain(forbidden);
                    }
                }
            }
        }
    }

    private String path() {
        return "/internal/v1/identity/carelog/enrollments/" + accountId;
    }
}
