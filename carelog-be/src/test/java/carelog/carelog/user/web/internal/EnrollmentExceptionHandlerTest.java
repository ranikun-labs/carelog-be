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
 * 등록 내부 API 예외 처리 계약 검증.
 * 응답(상태·본문)은 기존과 같아야 하고, 예기치 못한 실패만 ERROR 로그 1건을 남겨야 한다.
 * 로그에는 요청 본문의 개인정보와 accountId가 들어가면 안 된다.
 */
class EnrollmentExceptionHandlerTest {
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
    void unexpectedFailureKeeps500WithEmptyBodyAndLogsOneErrorWithoutPii() throws Exception {
        doThrow(new IllegalStateException("db unavailable")).when(projection).project(any(), any(), any(), any());

        mvc.perform(put(path()).contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isInternalServerError())
                .andExpect(content().string(""));

        List<ILoggingEvent> errors = errorEvents();
        assertThat(errors).hasSize(1);
        ILoggingEvent event = errors.get(0);
        assertThat(event.getFormattedMessage())
                .isEqualTo("carelog_enrollment_unexpected_error exception=IllegalStateException");
        assertThat(event.getThrowableProxy()).isNotNull();
        assertThat(event.getThrowableProxy().getClassName()).isEqualTo(IllegalStateException.class.getName());
        assertThat(event.getFormattedMessage())
                .doesNotContain(PII_USER_ID, PII_EMAIL, PII_NAME, accountId.toString());
    }

    @Test
    void expectedConflictKeeps409AndIsNotLoggedAtError() throws Exception {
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
