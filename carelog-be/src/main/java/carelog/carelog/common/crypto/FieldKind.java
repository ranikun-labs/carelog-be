package carelog.carelog.common.crypto;

/**
 * 암호화할 수 있는 필드 목록. 종류, 필드, 소유자 이름은 암호문에 묶이는 값이다.
 * 저장된 암호문을 읽으려면 같은 값이 필요하므로, 한 번 쓰기 시작한 이름은 바꾸지 않는다.
 * 표나 열 이름과는 관계가 없다.
 */
public enum FieldKind {
    CUSTOMER_NAME("customer", "name", Owner.NONE),
    CUSTOMER_MEMO("customer", "memo", Owner.NONE),
    CUSTOMER_EVENT_DESCRIPTOR("customer-event", "descriptor", Owner.CUSTOMER),
    CUSTOMER_EVENT_NOTE("customer-event", "note", Owner.CUSTOMER),
    JOURNAL_TITLE("journal", "title", Owner.RELATION),
    JOURNAL_CASE_DATA("journal", "caseData", Owner.RELATION),
    JOURNAL_PRIVATE_DATA("journal", "privateData", Owner.RELATION),
    MANAGER_NAME("manager", "name", Owner.NONE),
    MANAGER_EMAIL("manager", "email", Owner.NONE),
    MANAGER_ENROLLMENT_RECEIPT("manager", "enrollmentReceipt", Owner.NONE);

    /** 행이 속한 상위 항목의 종류. 생성 뒤 바뀌지 않는 연결만 쓴다. */
    enum Owner {
        NONE("none"),
        CUSTOMER("customer"),
        RELATION("relation");

        private final String label;

        Owner(String label) {
            this.label = label;
        }

        String label() {
            return label;
        }
    }

    private final String entity;
    private final String field;
    private final Owner owner;

    FieldKind(String entity, String field, Owner owner) {
        this.entity = entity;
        this.field = field;
        this.owner = owner;
    }

    String entity() {
        return entity;
    }

    String field() {
        return field;
    }

    Owner owner() {
        return owner;
    }
}
