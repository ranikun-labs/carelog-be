package carelog.carelog.common.idempotency;

import carelog.carelog.common.web.exception.CustomException;
import carelog.carelog.common.web.exception.ExceptionStatus;

/** 같은 Idempotency-Key로 다른 본문을 보냈을 때 발생한다. 응답 code는 idempotency_key_reused다. */
public class IdempotencyKeyReusedException extends CustomException {

    public static final String CODE = "idempotency_key_reused";

    public IdempotencyKeyReusedException() {
        super(ExceptionStatus.IDEMPOTENCY_KEY_REUSED);
    }
}
