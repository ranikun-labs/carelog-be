package carelog.carelog.common.idempotency;

import carelog.carelog.common.web.exception.CustomException;
import carelog.carelog.common.web.exception.ExceptionStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class IdempotencyKeyValidatorTest {

    private final IdempotencyKeyValidator validator = new IdempotencyKeyValidator();

    @Test
    @DisplayName("형식에 맞는 단일 키는 그대로 반환한다")
    void validKey_isReturned() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Idempotency-Key", "abc-123._~");

        assertThat(validator.validate(request)).isEqualTo("abc-123._~");
    }

    @Test
    @DisplayName("키가 없거나 여러 개이거나 형식이 틀리면 400이다")
    void missingMultipleOrMalformed_isBadRequest() {
        assertInvalid(new MockHttpServletRequest());

        MockHttpServletRequest multiple = new MockHttpServletRequest();
        multiple.addHeader("Idempotency-Key", "a");
        multiple.addHeader("Idempotency-Key", "b");
        assertInvalid(multiple);

        assertInvalid(withKey(""));
        assertInvalid(withKey("   "));
        assertInvalid(withKey("-leading-dash"));
        assertInvalid(withKey("has space"));
        assertInvalid(withKey("한글키"));
        assertInvalid(withKey("a".repeat(129)));
    }

    @Test
    @DisplayName("최대 128자 키는 허용한다")
    void maxLengthKey_isAccepted() {
        assertThat(validator.validate(withKey("a".repeat(128)))).hasSize(128);
    }

    private static MockHttpServletRequest withKey(String value) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Idempotency-Key", value);
        return request;
    }

    private void assertInvalid(MockHttpServletRequest request) {
        assertThatThrownBy(() -> validator.validate(request))
                .isInstanceOf(CustomException.class)
                .hasFieldOrPropertyWithValue("exceptionStatus", ExceptionStatus.INVALID_IDEMPOTENCY_KEY);
    }
}
