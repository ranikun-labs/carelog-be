package carelog.carelog.common.crypto;

/**
 * 암호화·복호화 실패. 호출자는 빈 값이나 원문으로 대신하지 않고 요청을 실패시킨다.
 *
 * <p>고정된 이유만 담는다. 평문·암호문·키, 원인 예외의 메시지는 담지 않는다.
 */
public class FieldEncryptionException extends RuntimeException {

    public enum Reason {
        /** 알 수 없는 형식이거나 암호문이 아니다. */
        MALFORMED_CIPHERTEXT,
        /** 값이 바뀌었거나, 다른 자리 또는 다른 키의 암호문이다. */
        AUTHENTICATION_FAILED,
        /** 주어진 키 ID가 암호문에 적힌 키 ID와 다르다. */
        KEY_MISMATCH,
        /** UTF-8로 바꿀 수 없는 글자가 있다. 바꿔서 저장하면 원문이 조용히 달라진다. */
        INVALID_TEXT,
        /** 감싼 키를 풀 수 없다. */
        UNWRAP_FAILED,
        /** 암호화 기능을 쓸 수 없다(실행 환경 문제). */
        CRYPTO_UNAVAILABLE
    }

    private final Reason reason;

    FieldEncryptionException(Reason reason) {
        super("필드 암호화 처리 실패: " + reason);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
