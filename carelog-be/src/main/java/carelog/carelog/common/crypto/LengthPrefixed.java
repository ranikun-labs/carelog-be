package carelog.carelog.common.crypto;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** 암호문에 묶는 값들을 "길이 4바이트 + UTF-8"로 이어 붙인다. 값의 경계가 달라도 같은 바이트가 되는 일이 없다. */
final class LengthPrefixed {

    private LengthPrefixed() {
    }

    static byte[] join(String... parts) {
        byte[][] encoded = Arrays.stream(parts)
                .map(part -> part.getBytes(StandardCharsets.UTF_8))
                .toArray(byte[][]::new);
        ByteBuffer buffer = ByteBuffer.allocate(Arrays.stream(encoded).mapToInt(part -> 4 + part.length).sum());
        for (byte[] part : encoded) {
            buffer.putInt(part.length).put(part);
        }
        return buffer.array();
    }
}
