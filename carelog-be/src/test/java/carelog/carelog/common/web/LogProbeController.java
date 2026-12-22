package carelog.carelog.common.web;

/** LoggingAspect의 Controller 로그를 시험하는 대상. 빈으로 등록되지 않도록 스테레오타입을 붙이지 않는다. */
public class LogProbeController {

    public void call(String failureMessage) {
        if (failureMessage != null) {
            throw new IllegalStateException(failureMessage);
        }
    }
}
