package carelog.carelog.lambda;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 시험 전용 TLS 자료(RPL-638). 실행할 때마다 임시 폴더에 CA와 서버 인증서를 만든다.
 * 개인키와 인증서는 저장소에 두지 않는다. 도구는 openssl이다(CI 실행기에 있다).
 * SAN은 localhost와 127.0.0.1이다. {@link #wrongCaFile()}은 서버 인증서와 다른 CA로, 신뢰 실패 시험에 쓴다.
 */
final class TestTlsFixture {

    private final Path serverCert;
    private final Path serverKey;
    private final Path caFile;
    private final Path wrongCaFile;

    private TestTlsFixture(Path serverCert, Path serverKey, Path caFile, Path wrongCaFile) {
        this.serverCert = serverCert;
        this.serverKey = serverKey;
        this.caFile = caFile;
        this.wrongCaFile = wrongCaFile;
    }

    Path serverCert() {
        return serverCert;
    }

    Path serverKey() {
        return serverKey;
    }

    Path caFile() {
        return caFile;
    }

    Path wrongCaFile() {
        return wrongCaFile;
    }

    static TestTlsFixture create() throws IOException {
        Path dir = Files.createTempDirectory("carelog-lambda-tls-");
        dir.toFile().deleteOnExit();
        Path ext = dir.resolve("ext.cnf");
        Files.writeString(ext,
                "subjectAltName=DNS:localhost,IP:127.0.0.1\nbasicConstraints=CA:FALSE\n"
                        + "keyUsage=digitalSignature,keyEncipherment\nextendedKeyUsage=serverAuth\n",
                StandardCharsets.UTF_8);
        Path ca = dir.resolve("ca.crt");
        Path caKey = dir.resolve("ca.key");
        Path wrongCa = dir.resolve("wrong-ca.crt");
        Path serverKey = dir.resolve("server.key");
        Path serverCsr = dir.resolve("server.csr");
        Path serverCert = dir.resolve("server.crt");

        run(dir, "openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "2",
                "-keyout", caKey.toString(), "-out", ca.toString(), "-subj", "/CN=carelog-lambda-test-ca");
        run(dir, "openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "2",
                "-keyout", dir.resolve("wrong.key").toString(), "-out", wrongCa.toString(),
                "-subj", "/CN=carelog-lambda-wrong-ca");
        run(dir, "openssl", "req", "-newkey", "rsa:2048", "-nodes",
                "-keyout", serverKey.toString(), "-out", serverCsr.toString(), "-subj", "/CN=localhost");
        run(dir, "openssl", "x509", "-req", "-in", serverCsr.toString(), "-CA", ca.toString(),
                "-CAkey", caKey.toString(), "-CAcreateserial", "-days", "2",
                "-extfile", ext.toString(), "-out", serverCert.toString());
        return new TestTlsFixture(serverCert, serverKey, ca, wrongCa);
    }

    private static void run(Path dir, String... command) throws IOException {
        Process process = new ProcessBuilder(command)
                .directory(dir.toFile())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
        try {
            if (process.waitFor() != 0) {
                // 어느 단계가 실패했는지만 남긴다.
                throw new IllegalStateException("openssl step failed: " + command[1]);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("openssl step interrupted", e);
        }
    }
}
