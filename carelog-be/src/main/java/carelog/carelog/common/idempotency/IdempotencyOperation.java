package carelog.carelog.common.idempotency;

/** Idempotency-Key 범위를 구분하는 작업 식별자. 값은 DB CHECK 제약과 일치해야 한다. */
public final class IdempotencyOperation {

    public static final String CUSTOMER_CREATE = "customer.create.v1";
    public static final String CUSTOMER_EVENT_CREATE = "customer-event.create.v1";

    private IdempotencyOperation() {
    }
}
