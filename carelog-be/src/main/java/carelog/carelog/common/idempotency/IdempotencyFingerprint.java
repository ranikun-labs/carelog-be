package carelog.carelog.common.idempotency;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.util.HexFormat;

/**
 * 요청 본문의 fingerprint. 필드를 길이 접두 방식으로 인코딩하므로 필드 경계가 모호해지지 않는다.
 * null과 빈 문자열은 서로 다른 값이다. 시각은 offset 표기와 무관하게 같은 순간이면 같은 값이다.
 */
public final class IdempotencyFingerprint {

    private static final String FORMAT = "carelog-idempotency-fingerprint";
    private static final int NULL_MARKER = 0;
    private static final int PRESENT_MARKER = 1;

    private IdempotencyFingerprint() {
    }

    public static String calculate(String operation, String... fields) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bytes);
            writeField(out, FORMAT);
            writeField(out, operation);
            for (String field : fields) {
                writeField(out, field);
            }
            out.flush();
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray());
            return "v1:sha256:" + HexFormat.of().formatHex(digest);
        } catch (IOException | NoSuchAlgorithmException exception) {
            throw new IllegalStateException("Idempotency fingerprint 계산에 실패했습니다.", exception);
        }
    }

    public static String canonicalTime(OffsetDateTime value) {
        return value == null ? null : value.toInstant().toString();
    }

    private static void writeField(DataOutputStream out, String value) throws IOException {
        if (value == null) {
            out.writeByte(NULL_MARKER);
            return;
        }
        byte[] encoded = value.getBytes(StandardCharsets.UTF_8);
        out.writeByte(PRESENT_MARKER);
        out.writeInt(encoded.length);
        out.write(encoded);
    }
}
