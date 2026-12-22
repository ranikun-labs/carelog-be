package carelog.carelog.common.logging;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ExceptionTypeChainTest {

    @Test
    void noCauseGivesEmptyChain() {
        assertThat(ExceptionTypeChain.causeChain(new IllegalStateException("x"))).isEmpty();
    }

    @Test
    void chainContainsOnlyCauseTypeNamesNotMessages() {
        Throwable ex = new IllegalStateException("outer PII-SENTINEL",
                new IllegalArgumentException("inner PII-SENTINEL x@y.com",
                        new java.io.UncheckedIOException(new java.io.IOException("io PII-SENTINEL"))));

        String chain = ExceptionTypeChain.causeChain(ex);

        assertThat(chain).isEqualTo("IllegalArgumentException>UncheckedIOException>IOException");
        assertThat(chain).doesNotContain("PII-SENTINEL", "x@y.com");
    }

    @Test
    void causeChainIsCappedAtTenLevels() {
        RuntimeException head = new RuntimeException("level-0");
        Throwable current = head;
        for (int i = 1; i <= 15; i++) {
            RuntimeException next = new RuntimeException("level-" + i);
            current.initCause(next);
            current = next;
        }
        assertThat(ExceptionTypeChain.causeChain(head))
                .isEqualTo(String.join(">", java.util.Collections.nCopies(ExceptionTypeChain.MAX_CAUSE_DEPTH, "RuntimeException")));
    }

    @Test
    void causeChainStopsOnCycle() {
        CyclicException a = new CyclicException();
        CyclicException b = new CyclicException();
        a.next = b;
        b.next = a;

        assertThat(ExceptionTypeChain.causeChain(a)).isEqualTo("CyclicException");
    }

    /** 원인 체인 순환을 만들기 위한 테스트 전용 예외. */
    private static final class CyclicException extends RuntimeException {
        private Throwable next;

        @Override
        public synchronized Throwable getCause() {
            return next;
        }
    }

    @Test
    void 발생_위치는_가장_안쪽_원인의_애플리케이션_코드이고_프록시는_건너뛴다() {
        RuntimeException cause = new IllegalStateException("값");
        cause.setStackTrace(new StackTraceElement[]{
                new StackTraceElement("org.postgresql.Driver", "execute", "Driver.java", 1),
                new StackTraceElement("carelog.carelog.common.metrics.JdbcMetricsDataSource", "invoke", "J.java", 2),
                new StackTraceElement("carelog.carelog.customer.app.CustomerServiceImpl", "create", "C.java", 42)});

        assertThat(ExceptionTypeChain.location(new RuntimeException("감쌈", cause)))
                .isEqualTo("CustomerServiceImpl.create:42");
    }

    @Test
    void 발생_위치를_알_수_없거나_원인이_순환해도_끝난다() {
        RuntimeException first = new RuntimeException("a");
        RuntimeException second = new RuntimeException("b", first);
        first.initCause(second);
        first.setStackTrace(new StackTraceElement[0]);
        second.setStackTrace(new StackTraceElement[0]);

        assertThat(ExceptionTypeChain.location(first)).isEqualTo("unknown");
    }
}
