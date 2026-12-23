package carelog.carelog.common.crypto;

/**
 * 암호화할 수 있는 필드 목록. 두 이름은 암호문에 묶이는 값이다.
 * 저장된 암호문을 읽으려면 같은 값이 필요하므로, 한 번 쓰기 시작한 이름은 바꾸지 않는다.
 * 표나 열 이름과는 관계가 없다.
 */
public enum FieldKind {
    CUSTOMER_NAME("customer", "name"),
    CUSTOMER_MEMO("customer", "memo"),
    CUSTOMER_EVENT_DESCRIPTOR("customer-event", "descriptor"),
    CUSTOMER_EVENT_NOTE("customer-event", "note"),
    JOURNAL_TITLE("journal", "title"),
    JOURNAL_CASE_DATA("journal", "caseData"),
    JOURNAL_PRIVATE_DATA("journal", "privateData");

    private final String entity;
    private final String field;

    FieldKind(String entity, String field) {
        this.entity = entity;
        this.field = field;
    }

    String entity() {
        return entity;
    }

    String field() {
        return field;
    }
}
