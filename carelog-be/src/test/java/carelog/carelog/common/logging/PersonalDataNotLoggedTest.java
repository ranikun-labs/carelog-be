package carelog.carelog.common.logging;

import carelog.carelog.auth.app.CustomUserDetailsService;
import carelog.carelog.auth.app.adapter.IdentityCredentialAdapter;
import carelog.carelog.auth.app.port.CRMIdentityProjectionPort;
import carelog.carelog.auth.web.GatewayHeaderAuthFilter;
import carelog.carelog.auth.web.JwtAccessDeniedHandler;
import carelog.carelog.auth.web.JwtAuthenticationEntryPoint;
import carelog.carelog.common.config.InternalLoopbackOnlyFilter;
import carelog.carelog.common.config.aop.LoggingAspect;
import carelog.carelog.common.web.exception.CustomException;
import carelog.carelog.common.web.exception.ExceptionStatus;
import carelog.carelog.common.web.exception.GlobalExceptionHandler;
import carelog.carelog.identity.domain.PasswordCredential;
import carelog.carelog.identity.domain.PasswordCredentialRepository;
import carelog.carelog.user.app.UserService;
import carelog.carelog.user.domain.UserRepository;
import carelog.carelog.user.web.UserController;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.HandlerMapping;

import java.time.Clock;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 개인정보나 자유 입력 글이 로그에 남지 않는지, 추적에 필요한 오류 종류·내부 ID는 남는지 루트 로거에서 확인한다.
 * 응답 상태와 본문 계약이 그대로인지도 함께 본다. Docker 없이 돈다.
 */
class PersonalDataNotLoggedTest {

    private static final String SENTINEL = "pii-sentinel-7731";
    private static final String EMAIL = SENTINEL + "@example.com";

    private final Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
    private final Logger app = (Logger) LoggerFactory.getLogger("carelog.carelog");
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private final ObjectMapper objectMapper =
            new ObjectMapper().findAndRegisterModules().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private Level previousLevel;
    private Level previousRootLevel;

    @BeforeEach
    void capture() {
        previousLevel = app.getLevel();
        app.setLevel(Level.TRACE);
        // 실행 환경 기본값과 같게 둔다. 프레임워크 DEBUG 로그는 이 시험의 대상이 아니다.
        previousRootLevel = root.getLevel();
        root.setLevel(Level.INFO);
        appender.start();
        root.addAppender(appender);
    }

    @AfterEach
    void release() {
        root.detachAppender(appender);
        root.setLevel(previousRootLevel);
        app.setLevel(previousLevel);
        SecurityContextHolder.clearContext();
    }

    @Test
    void 처리되지_않은_예외는_메시지_없이_종류와_발생_위치만_남긴다() {
        RuntimeException failure = new IllegalStateException(
                "Failing row contains (" + SENTINEL + ")", new IllegalArgumentException("Key (email)=(" + EMAIL + ")"));

        var response = new GlobalExceptionHandler().handleGlobalException(failure);

        assertThat(response.getStatusCode().value()).isEqualTo(500);
        assertThat(response.getBody().getMessage()).isEqualTo("서버에 예상치 못한 오류가 발생했습니다.");
        assertLogged("IllegalStateException", "IllegalArgumentException", "PersonalDataNotLoggedTest");
        assertNoPersonalData();
    }

    @Test
    void 없는_아이디로_로그인하면_입력한_아이디를_남기지_않는다() {
        PasswordCredentialRepository credentials = mock(PasswordCredentialRepository.class);
        when(credentials.findByLoginId(SENTINEL)).thenReturn(Optional.empty());

        assertInvalidCredentials(credentials);

        assertLogged("로그인 실패");
        assertNoPersonalData();
    }

    @Test
    void 비밀번호가_틀리면_아이디_대신_계정_ID를_남긴다() {
        UUID accountId = UUID.randomUUID();
        PasswordCredentialRepository credentials = mock(PasswordCredentialRepository.class);
        when(credentials.findByLoginId(SENTINEL))
                .thenReturn(Optional.of(PasswordCredential.create(accountId, SENTINEL, "hash")));

        assertInvalidCredentials(credentials);

        assertLogged("로그인 실패", accountId.toString());
        assertNoPersonalData();
    }

    @Test
    void 게이트웨이_헤더가_UUID가_아니면_어느_헤더인지만_남긴다() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/users/customers");
        request.addHeader("X-Gateway-Secret", "test-secret");
        request.addHeader("X-Role", "MANAGER");
        request.addHeader("X-User-Id", SENTINEL);
        request.addHeader("X-Organization-Id", UUID.randomUUID().toString());
        request.addHeader("X-Public-Id", UUID.randomUUID().toString());
        MockHttpServletResponse response = new MockHttpServletResponse();

        new GatewayHeaderAuthFilter("test-secret").doFilter(request, response, new MockFilterChain());

        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(response.getErrorMessage()).isEqualTo("Malformed auth headers");
        assertLogged("X-User-Id");
        assertThat(messages()).doesNotContain("X-Organization-Id").doesNotContain("X-Public-Id");
        assertNoPersonalData();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/api/v1/users/user-id/" + SENTINEL,
            "/api/v1/users/email/" + EMAIL,
            "/api/v1/users/email/pii-sentinel-7731%40example.com",
            "/api/v1/users/em%61il/" + SENTINEL
    })
    void 인증과_인가_실패는_경로의_개인정보와_예외_메시지를_남기지_않고_응답은_그대로다(String uri) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", uri);
        request.setQueryString("name=" + SENTINEL);
        MockHttpServletResponse unauthorized = new MockHttpServletResponse();
        MockHttpServletResponse forbidden = new MockHttpServletResponse();

        new JwtAuthenticationEntryPoint(objectMapper, Clock.systemUTC())
                .commence(request, unauthorized, new BadCredentialsException(EMAIL));
        new JwtAccessDeniedHandler(objectMapper, Clock.systemUTC())
                .handle(request, forbidden, new AccessDeniedException(EMAIL));

        assertThat(unauthorized.getStatus()).isEqualTo(401);
        assertThat(forbidden.getStatus()).isEqualTo(403);
        assertThat(objectMapper.readTree(unauthorized.getContentAsString()).get("path").asText()).isEqualTo(uri);
        assertThat(objectMapper.readTree(forbidden.getContentAsString()).get("path").asText()).isEqualTo(uri);
        assertLogged("[GET] (route unknown) - BadCredentialsException", "[GET] (route unknown) - AccessDeniedException");
        assertNoPersonalData();
    }

    @Test
    void 내부_경계_거부_로그도_경로의_개인정보를_남기지_않는다() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/internal/email/" + EMAIL);
        request.setRemoteAddr("10.0.0.9");
        MockHttpServletResponse response = new MockHttpServletResponse();

        new InternalLoopbackOnlyFilter(true).doFilter(request, response, new MockFilterChain());

        assertThat(response.getStatus()).isEqualTo(403);
        assertLogged("loopback-only", "10.0.0.9");
        assertNoPersonalData();
    }

    @Test
    void 실제_요청의_컨트롤러_로그는_주소와_쿼리_대신_경로_틀을_남긴다() throws Exception {
        UserService users = mock(UserService.class);
        when(users.findUserByUserId(any(), any())).thenThrow(new CustomException(ExceptionStatus.USER_NOT_FOUND));
        AspectJProxyFactory factory = new AspectJProxyFactory(new UserController(users));
        factory.setProxyTargetClass(true);
        factory.addAspect(new LoggingAspect());
        MockMvc mvc = MockMvcBuilders.standaloneSetup((Object) factory.getProxy())
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
                .setControllerAdvice(new GlobalExceptionHandler()).build();

        mvc.perform(get("/users/email/{email}", EMAIL).queryParam("name", SENTINEL)).andExpect(status().isOk());
        mvc.perform(get("/users/user-id/{userId}", SENTINEL)).andExpect(status().isNotFound());

        assertLogged("[GET] /users/email/{email}", "[GET] /users/user-id/{userId}", "SUCCESS", "FAILED", "CustomException");
        assertNoPersonalData();
    }

    @Test
    void 경로_틀이_정해진_뒤의_인가_실패는_틀을_남긴다() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/users/email/" + EMAIL);
        request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/users/email/{email}");

        new JwtAccessDeniedHandler(objectMapper, Clock.systemUTC())
                .handle(request, new MockHttpServletResponse(), new AccessDeniedException(EMAIL));

        assertLogged("[GET] /users/email/{email} - AccessDeniedException");
        assertNoPersonalData();
    }

    @Test
    void 사용자를_못_찾은_예외_메시지에_아이디를_담지_않는다() {
        UserRepository users = mock(UserRepository.class);
        when(users.findByUserId(SENTINEL)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> new CustomUserDetailsService(users).loadUserByUsername(SENTINEL))
                .isInstanceOf(UsernameNotFoundException.class)
                .hasMessageNotContaining(SENTINEL);
    }

    private void assertInvalidCredentials(PasswordCredentialRepository credentials) {
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        when(encoder.matches(any(), any())).thenReturn(false);
        IdentityCredentialAdapter adapter =
                new IdentityCredentialAdapter(credentials, encoder, mock(CRMIdentityProjectionPort.class));
        assertThatThrownBy(() -> adapter.authenticate(SENTINEL, "raw-" + SENTINEL))
                .isInstanceOfSatisfying(CustomException.class,
                        e -> assertThat(e.getExceptionStatus()).isEqualTo(ExceptionStatus.INVALID_CREDENTIALS));
    }

    private String messages() {
        return appender.list.stream().map(ILoggingEvent::getFormattedMessage).reduce("", (a, b) -> a + "\n" + b);
    }

    private void assertLogged(String... expected) {
        assertThat(messages()).contains(expected);
    }

    private void assertNoPersonalData() {
        assertThat(appender.list).isNotEmpty().allSatisfy(event -> {
            assertThat(event.getFormattedMessage()).doesNotContain(SENTINEL);
            assertThat(event.getThrowableProxy()).isNull();
            for (Object argument : Objects.requireNonNullElse(event.getArgumentArray(), new Object[0])) {
                assertThat(Objects.toString(argument)).doesNotContain(SENTINEL);
            }
        });
    }
}
