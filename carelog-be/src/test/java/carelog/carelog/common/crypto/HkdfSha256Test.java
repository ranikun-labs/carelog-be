package carelog.carelog.common.crypto;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** RFC 5869 부록 A의 SHA-256 시험값(A.1, A.2, A.3)으로 확인한다. */
class HkdfSha256Test {

    private static final HexFormat HEX = HexFormat.of();

    @ParameterizedTest(name = "{0}")
    @CsvSource({
            "A.1,"
                    + "0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b,"
                    + "000102030405060708090a0b0c,"
                    + "f0f1f2f3f4f5f6f7f8f9,"
                    + "077709362c2e32df0ddc3f0dc47bba6390b6c73bb50f9c3122ec844ad7c2b3e5,"
                    + "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865",
            "A.3,"
                    + "0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b,"
                    + "'','',"
                    + "19ef24a32c717b167f33a91d6f648bdf96596776afdb6377ac434c1c293ccb04,"
                    + "8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8"
    })
    void RFC_시험값과_같다(String name, String inputKey, String salt, String info, String prk, String okm) {
        assertThat(HEX.formatHex(HkdfSha256.extract(HEX.parseHex(salt), HEX.parseHex(inputKey)))).isEqualTo(prk);
        assertThat(HEX.formatHex(HkdfSha256.derive(
                HEX.parseHex(inputKey), HEX.parseHex(salt), HEX.parseHex(info), 42))).isEqualTo(okm);
    }

    @Test
    void 여러_블록에_걸친_RFC_시험값과_같다() {
        byte[] okm = HkdfSha256.derive(range(0x00, 80), range(0x60, 80), range(0xb0, 80), 82);

        assertThat(HEX.formatHex(okm)).isEqualTo(
                "b11e398dc80327a1c8e7f78c596a49344f012eda2d4efad8a050cc4c19afa97c"
                        + "59045a99cac7827271cb41c65e590e09da3275600c2f09b8367793a9aca3db71"
                        + "cc30c58179ec3e87c14c01d5c1f3434f1d87");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1, 255 * 32 + 1})
    void 범위를_벗어난_길이는_거부한다(int length) {
        assertThatThrownBy(() -> HkdfSha256.expand(new byte[32], new byte[0], length))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static byte[] range(int start, int length) {
        byte[] bytes = new byte[length];
        for (int i = 0; i < length; i++) {
            bytes[i] = (byte) (start + i);
        }
        return bytes;
    }
}
