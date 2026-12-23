package carelog.carelog.lambda;

import carelog.carelog.CarelogApplication;
import com.amazonaws.serverless.exceptions.ContainerInitializationException;
import com.amazonaws.serverless.proxy.model.AwsProxyRequest;
import com.amazonaws.serverless.proxy.model.AwsProxyResponse;
import com.amazonaws.serverless.proxy.spring.SpringBootLambdaContainerHandler;
import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestStreamHandler;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * AWS Lambda 진입점(API Gateway REST 프록시 이벤트). 핸들러: {@code carelog.carelog.lambda.StreamLambdaHandler::handleRequest}.
 *
 * <p>{@code lambda} 프로필을 고정으로 켠다. 이 클래스는 lambda source set에만 있어 ECS 이미지와 bootJar에 들어가지 않는다.
 * Spring 컨텍스트는 클래스 초기화 때 한 번 만든다. 실행 환경 재사용 때문에 요청 사이에 남으면 안 되는 상태(TenantContext,
 * SecurityContext)는 요청 필터가 매 요청 정리한다.
 */
public class StreamLambdaHandler implements RequestStreamHandler {

    static final String LAMBDA_PROFILE = "lambda";

    private static final SpringBootLambdaContainerHandler<AwsProxyRequest, AwsProxyResponse> HANDLER;

    static {
        try {
            HANDLER = SpringBootLambdaContainerHandler.getAwsProxyHandler(CarelogApplication.class, LAMBDA_PROFILE);
        } catch (ContainerInitializationException e) {
            // 절반만 만들어진 컨텍스트로 요청을 받지 않도록 초기화 단계에서 실패시킨다.
            throw new IllegalStateException("Lambda용 Spring 컨텍스트를 초기화하지 못했다", e);
        }
    }

    @Override
    public void handleRequest(InputStream input, OutputStream output, Context context) throws IOException {
        HANDLER.proxyStream(input, output, context);
    }
}
