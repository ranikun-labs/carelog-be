package carelog.carelog.common.config.aop;

import carelog.carelog.common.logging.ExceptionTypeChain;
import carelog.carelog.common.logging.RequestRoute;
import jakarta.servlet.http.*;
import lombok.extern.slf4j.*;
import org.aspectj.lang.*;
import org.aspectj.lang.annotation.*;
import org.springframework.stereotype.*;
import org.springframework.web.context.request.*;

import java.util.*;
import java.util.stream.*;

@Slf4j
@Aspect
@Component
public class LoggingAspect {

    /**
     * Controller 메서드 실행 로깅
     */
    @Around("execution(* carelog.carelog..web.*Controller.*(..))")
    public Object logController(ProceedingJoinPoint joinPoint) throws Throwable {
        HttpServletRequest request = getCurrentRequest();

        String method = request.getMethod();
        // 실제 주소에는 로그인 ID·이메일이 들어갈 수 있어 경로 틀만 남긴다.
        String route = RequestRoute.of(request);
        String className = getSimpleClassName(joinPoint);
        String methodName = joinPoint.getSignature().getName();

        log.info("=====> [{}] {} - {}.{}", method, route, className, methodName);

        // Request 파라미터 로깅(민감정보 제외)
        Object[] args = joinPoint.getArgs();
        if (args.length > 0) {
            String argsStr = Arrays.stream(args)
                    .map(arg -> arg == null ? "null" : arg.getClass().getSimpleName())
                    .collect(Collectors.joining(", "));
            log.debug("Request Args Types: [{}]", argsStr);
        }

        long startTime = System.currentTimeMillis();
        Object result = null;
        try {
            result = joinPoint.proceed();
            long duration = System.currentTimeMillis() - startTime;
            log.info("<===== [{}] {} - ✅ SUCCESS ({}ms)", method, route, duration);
            return result;
        } catch (Exception e) {
            long duration = System.currentTimeMillis() - startTime;
            // 예외 메시지는 개인정보를 담을 수 있어 로그에 남기지 않는다. 타입 이름 체인만 기록한다.
            log.error("<===== [{}] {} -  ❌ FAILED ({}ms) - {} causes={}",
                    method, route, duration, e.getClass().getSimpleName(), ExceptionTypeChain.causeChain(e));
            throw e;
        }
    }

    /**
     * 서비스 메서드 실행 로깅
     */
    @Around("execution(* carelog.carelog..app.*ServiceImpl.*(..))")
    public Object logService(ProceedingJoinPoint joinPoint) throws Throwable {
        String className = getSimpleClassName(joinPoint);
        String methodName = joinPoint.getSignature().getName();

        log.debug("[Service] {}.{} - START", className, methodName);

        long startTime = System.currentTimeMillis();
        try {
            Object result = joinPoint.proceed();
            long duration = System.currentTimeMillis() - startTime;

            if (duration > 1000) {
                log.warn("[Service] {}.{} - SLOW EXECUTION ({}ms)",
                        className, methodName, duration);
            } else {
                log.debug("[Service] {}.{} - END ({}ms)", className, methodName, duration);
            }

            return result;
        } catch (Exception e) {
            long duration = System.currentTimeMillis() - startTime;
            // 예외 메시지는 로그에 남기지 않는다(개인정보 보호). 타입 이름 체인만 기록한다.
            log.error("[Service] {}.{} - EXCEPTION ({}ms) - {} causes={}",
                    className, methodName, duration, e.getClass().getSimpleName(), ExceptionTypeChain.causeChain(e));
            throw e;
        }
    }

    /**
     * Repository 메서드 실행 로깅 (선택적)
     */
    @Around("execution(* carelog.carelog..domain.*Repository.*(..))")
    public Object logRepository(ProceedingJoinPoint joinPoint) throws Throwable {
        String className = getSimpleClassName(joinPoint);
        String methodName = joinPoint.getSignature().getName();

        log.trace("[Repository] {}.{}", className, methodName);

        return joinPoint.proceed();
    }

    /**
     * 예외 발생 로깅
     *
     * <p>RPL-55: {@code carelog.carelog.auth.web.internal} 패키지(ADR-0019 internal
     * service-auth 경계)도 {@code @ConfigurationProperties} record와 동일한 이유로 제외한다 —
     * 이 패키지의 {@code InternalServiceCredentialVerifier}/{@code InternalServiceForbiddenHandler}
     * 등은 immutable/final 형태를 유지해야 하는 보안 경계 컴포넌트이므로, 개별 클래스마다 final을
     * 해제하는 대신 패키지 단위로 이 광범위한 pointcut의 CGLIB 대상에서 제외한다.
     *
     * <p>RPL-606: 조직 키를 다루는 {@code carelog.carelog.common.crypto} 패키지도 같은 이유로 제외한다.
     * 이 패키지의 실패는 {@code OrganizationKeys}가 이유와 함께 직접 기록한다.
     */
    @AfterThrowing(
            pointcut = "execution(* carelog.carelog..*(..))"
                    + " && !within(*..*Filter)"
                    + " && !@within(org.springframework.boot.context.properties.ConfigurationProperties)"
                    + " && !within(carelog.carelog.auth.web.internal..*)"
                    + " && !within(carelog.carelog.common.crypto..*)",
            throwing = "ex")
    public void logException(JoinPoint joinPoint, Exception ex) {
        String className = getSimpleClassName(joinPoint);
        String methodName = joinPoint.getSignature().getName();

        // 예외 메시지·stack trace는 로그에 남기지 않는다(개인정보 보호). 타입과 원인 체인만 기록한다.
        log.error("❌ [Exception] {}.{} - {} causes={}",
                className, methodName,
                ex.getClass().getSimpleName(),
                ExceptionTypeChain.causeChain(ex));
    }

    // === Helper Methods ===
    private HttpServletRequest getCurrentRequest() {
        ServletRequestAttributes attributes =
                (ServletRequestAttributes) RequestContextHolder.currentRequestAttributes();
        return attributes.getRequest();
    }

    private String getSimpleClassName(JoinPoint joinPoint) {
        String fullClassName = joinPoint.getSignature().getDeclaringTypeName();
        return fullClassName.substring(fullClassName.lastIndexOf('.') + 1);
    }
}
