package carelog.carelog.user.web.internal;

import carelog.carelog.user.app.projection.ExternalManagerProjectionService;
import carelog.carelog.user.app.projection.ExternalManagerProjectionService.ProjectionConflictException;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * EnrollmentExceptionHandler 단독 검증(AOP 없음).
 * 전체 앱의 로그(AOP 포함)는 {@link EnrollmentExceptionLoggingWebMvcTest}가 검증한다.
 */
class EnrollmentExceptionHandlerTest {
    private static final String PII_SENTINEL = "PII-SENTINEL x@y.com";
    private static final String PII_USER_ID = "pii-user-id-7731";
    private static final String PII_EMAIL = "pii-user@example.com";
    private static final String PII_NAME = "개인정보이름";
    private static final String BODY = "{\"userId\":\"" + PII_USER_ID + "\",\"email\":\"" + PII_EMAIL + "\",\"name\":\"" + PII_NAME + "\"}";

    private final ExternalManagerProjectionService projection = mock(ExternalManagerProjectionService.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new EnrollmentController(projection))
            .setControllerAdvice(new EnrollmentExceptionHandler())
            .build();
    private final UUID accountId = UUID.randomUUID();
    private final Logger logger = (Logger) LoggerFactory.getLogger(EnrollmentExceptionHandler.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

    @BeforeEach
    void attachAppender() {
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void detachAppender() {
        logger.detachAppender(appender);
    }

    @Test
    void unexpectedFailureKeeps500AndLogsTypeChainOnlyWithoutMessageOrThrowable() throws Exception {
        doThrow(new IllegalStateException("outer wrapper",
                new IllegalArgumentException(PII_SENTINEL)))
                .when(projection).project(any(), any(), any(), any());

        mvc.perform(put(path()).contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isInternalServerError())
                .andExpect(content().string(""));

        List<ILoggingEvent> errors = errorEvents();
        assertThat(errors).hasSize(1);
        ILoggingEvent event = errors.get(0);
        assertThat(event.getFormattedMessage())
                .isEqualTo("carelog_enrollment_unexpected_error exception=IllegalStateException causes=IllegalArgumentException");
        assertThat(event.getThrowableProxy()).isNull();
        assertThat(event.getFormattedMessage())
                .doesNotContain(PII_SENTINEL, "outer wrapper", PII_USER_ID, PII_EMAIL, PII_NAME, accountId.toString());
    }

    /** 핸들러 자신은 409를 로그로 남기지 않는다. (앱 전체에서는 AOP가 별도로 ERROR를 남김. 전체 검증은 WebMvcTest 참고) */
    @Test
    void handlerItselfDoesNotLogConflict() throws Exception {
        doThrow(new ProjectionConflictException()).when(projection).project(any(), any(), any(), any());

        mvc.perform(put(path()).contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isConflict());

        assertThat(errorEvents()).isEmpty();
    }

    @Test
    void malformedRequestKeeps400AndIsNotLoggedAtError() throws Exception {
        mvc.perform(put(path()).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest());

        assertThat(errorEvents()).isEmpty();
    }

    private String path() {
        return "/internal/v1/identity/carelog/enrollments/" + accountId;
    }

    private List<ILoggingEvent> errorEvents() {
        return appender.list.stream().filter(e -> e.getLevel() == Level.ERROR).toList();
    }
}
