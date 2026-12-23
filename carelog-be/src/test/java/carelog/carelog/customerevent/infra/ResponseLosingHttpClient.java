package carelog.carelog.customerevent.infra;

import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.http.ExecutableHttpRequest;
import software.amazon.awssdk.http.HttpExecuteRequest;
import software.amazon.awssdk.http.HttpExecuteResponse;
import software.amazon.awssdk.http.SdkHttpClient;
import software.amazon.awssdk.http.SdkHttpService;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.ServiceLoader;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 쓰기 요청은 저장소에 실제로 반영하고 응답만 버린다. "저장됨 + 응답 유실"을 SDK 재시도까지 포함해 재현한다. */
public final class ResponseLosingHttpClient implements SdkHttpClient {

    private static final Pattern TOKEN = Pattern.compile("\"ClientRequestToken\":\"([^\"]+)\"");

    private final SdkHttpClient delegate =
            ServiceLoader.load(SdkHttpService.class).findFirst().orElseThrow().createHttpClientBuilder().build();
    private final AtomicInteger responsesToLose = new AtomicInteger();

    /** 전송된 쓰기 요청마다의 요청 토큰(없으면 빈 문자열). SDK 재시도도 한 건으로 센다. */
    public final List<String> writeTokens = new CopyOnWriteArrayList<>();

    public void loseNextWriteResponses(int count) {
        writeTokens.clear();
        responsesToLose.set(count);
    }

    @Override
    public ExecutableHttpRequest prepareRequest(HttpExecuteRequest request) {
        ExecutableHttpRequest prepared = delegate.prepareRequest(request);
        String operation = request.httpRequest().firstMatchingHeader("X-Amz-Target").orElse("");
        if (!operation.endsWith(".TransactWriteItems") && !operation.endsWith(".PutItem")) {
            return prepared;
        }
        writeTokens.add(token(request));
        return new ExecutableHttpRequest() {
            @Override
            public HttpExecuteResponse call() throws IOException {
                HttpExecuteResponse response = prepared.call();
                if (responsesToLose.getAndUpdate(left -> Math.max(0, left - 1)) == 0) {
                    return response;
                }
                response.responseBody().ifPresent(AbortableInputStream::abort);
                throw new IOException("시험용 응답 유실");
            }

            @Override
            public void abort() {
                prepared.abort();
            }
        };
    }

    private static String token(HttpExecuteRequest request) {
        try (InputStream body = request.contentStreamProvider().orElseThrow().newStream()) {
            Matcher matcher = TOKEN.matcher(new String(body.readAllBytes(), StandardCharsets.UTF_8));
            return matcher.find() ? matcher.group(1) : "";
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void close() {
        delegate.close();
    }
}
