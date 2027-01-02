package carelog.carelog.lambda;

import carelog.carelog.CarelogApplication;
import com.amazonaws.serverless.exceptions.ContainerInitializationException;
import com.amazonaws.serverless.proxy.model.AwsProxyRequest;
import com.amazonaws.serverless.proxy.model.AwsProxyResponse;
import com.amazonaws.serverless.proxy.spring.SpringBootLambdaContainerHandler;
import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestStreamHandler;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * AWS Lambda 진입점(API Gateway REST 프록시 이벤트). 핸들러: {@code carelog.carelog.lambda.StreamLambdaHandler::handleRequest}.
 *
 * <p>외부 주소는 ECS와 같은 {@code /api/v1/...}이다. Gateway와 HTTP API는 접두사를 떼지 않고 그대로 보낸다.
 * 그래서 이 핸들러가 접두사를 직접 처리한다(도메인 매핑을 두지 않는다).
 * <ul>
 *   <li>경계 검사: path가 {@code /api/v1} 또는 {@code /api/v1/}로 시작할 때만 받는다. {@code /api/v10/...}처럼 글자만
 *       겹치는 주소는 라이브러리의 단순 startsWith로는 잘못 잘리므로, 여기서 404로 닫는다.</li>
 *   <li>접두사 제거: 라이브러리의 {@code stripBasePath}로 {@code /api/v1}을 뗀 주소를 Spring이 받는다.
 *       그래서 Spring의 context-path는 비운다.</li>
 * </ul>
 * 이 클래스는 lambda source set에만 있어 ECS 이미지와 bootJar에 들어가지 않는다.
 */
public class StreamLambdaHandler implements RequestStreamHandler {

    static final String LAMBDA_PROFILE = "lambda";
    static final String API_PREFIX = ApiPrefixBoundary.API_PREFIX;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final SpringBootLambdaContainerHandler<AwsProxyRequest, AwsProxyResponse> HANDLER;

    static {
        try {
            HANDLER = SpringBootLambdaContainerHandler.getAwsProxyHandler(CarelogApplication.class, LAMBDA_PROFILE);
        } catch (ContainerInitializationException e) {
            // 절반만 만들어진 컨텍스트로 요청을 받지 않도록 초기화 단계에서 실패시킨다.
            throw new IllegalStateException("Lambda용 Spring 컨텍스트를 초기화하지 못했다", e);
        }
        HANDLER.stripBasePath(API_PREFIX);
    }

    @Override
    public void handleRequest(InputStream input, OutputStream output, Context context) throws IOException {
        byte[] event = input.readAllBytes();
        if (!ApiPrefixBoundary.accepts(pathOf(event))) {
            writeNotFound(output);
            return;
        }
        HANDLER.proxyStream(new ByteArrayInputStream(event), output, context);
    }

    private static String pathOf(byte[] event) {
        try {
            JsonNode root = MAPPER.readTree(event);
            JsonNode path = root == null ? null : root.get("path");
            return path == null || !path.isTextual() ? null : path.asText();
        } catch (IOException e) {
            // 읽을 수 없는 이벤트는 주소를 판정할 수 없으므로 닫는다.
            return null;
        }
    }

    private static void writeNotFound(OutputStream output) throws IOException {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("statusCode", 404);
        response.put("headers", Map.of("Content-Type", "application/json; charset=UTF-8"));
        response.put("body", "{\"status\":404,\"message\":\"요청한 경로를 찾을 수 없습니다.\"}");
        response.put("isBase64Encoded", false);
        MAPPER.writeValue(output, response);
    }
}
