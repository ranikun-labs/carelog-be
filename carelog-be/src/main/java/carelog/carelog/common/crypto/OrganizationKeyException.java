package carelog.carelog.common.crypto;

/**
 * 조직 키를 쓸 수 없다. 호출자는 새 키를 만들어 대신하지 않고 요청을 실패시킨다.
 * 이유마다 대응이 달라 구분한다. 메시지에는 이유만 담는다.
 */
public class OrganizationKeyException extends RuntimeException {

    public enum Reason {
        /** 이 조직의 항목이 하나도 없다. 만든 적이 없는지 모두 사라졌는지는 이 표만으로 알 수 없다. */
        NO_KEY_ITEMS,
        /** 키 항목은 있는데 어느 키를 쓸지 알려 주는 항목이 없다. 잃어버린 상태로 보고 운영에서 복구한다. */
        ACTIVE_MISSING,
        /** 찾는 키 ID의 항목이 없다. */
        KEY_NOT_FOUND,
        /** 항목은 있지만 내용을 읽을 수 없다. */
        CORRUPTED,
        /** 저장소가 응답하지 않거나 거절했다. 키가 없다는 뜻이 아니다. */
        STORE_UNAVAILABLE
    }

    private final Reason reason;

    OrganizationKeyException(Reason reason) {
        this(reason, null);
    }

    OrganizationKeyException(Reason reason, Throwable cause) {
        super("조직 키를 쓸 수 없다: " + reason, cause);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
