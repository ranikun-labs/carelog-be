package carelog.carelog.common.ci;

import static org.junit.jupiter.api.Assertions.fail;

import org.junit.jupiter.api.Test;

// RPL-672 증거용, 병합 금지.
// carelog-required 집계가 product-test 실패를 실패로 잡는지 보려고 항상 실패하도록 만든 시험이다.
// 외부 의존(DB·네트워크·Testcontainers)이 없다. 기존 시험은 고치지 않는다.
class Rpl672RequiredCheckEvidenceFailureTest {

    @Test
    void alwaysFailsForRequiredCheckEvidence() {
        fail("RPL-672 증거용, 병합 금지: 필수 검사 실패 경로 확인을 위한 의도된 실패다.");
    }
}
