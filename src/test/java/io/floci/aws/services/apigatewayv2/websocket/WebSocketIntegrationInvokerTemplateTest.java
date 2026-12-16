package io.floci.aws.services.apigatewayv2.websocket;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.apigateway.AwsServiceRouter;
import io.floci.aws.services.apigateway.VtlTemplateEngine;
import io.floci.aws.services.apigatewayv2.model.Integration;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** What an {@code AWS} Lambda integration hands its mapping templates. */
class WebSocketIntegrationInvokerTemplateTest {

    private static final String FUNCTION = "arn:aws:lambda:us-east-1:000000000000:function:fn";

    private final LambdaService lambdaService = mock(LambdaService.class);
    private final VtlTemplateEngine vtlEngine = mock(VtlTemplateEngine.class);
    private final ArgumentCaptor<VtlTemplateEngine.VtlContext> context =
            ArgumentCaptor.forClass(VtlTemplateEngine.VtlContext.class);
    private WebSocketIntegrationInvoker invoker;

    @BeforeEach
    void setUp() {
        invoker = new WebSocketIntegrationInvoker(lambdaService, mock(AwsServiceRouter.class), JacksonConfig.jsonMapper(),
                vtlEngine);
        when(vtlEngine.evaluate(any(), any()))
                .thenReturn(new VtlTemplateEngine.EvaluateResult("rendered", null, Map.of()));
        when(lambdaService.invokeTarget(any(), any(), any(), any())).thenReturn(new InvokeResult(
                200, null, "reply".getBytes(StandardCharsets.UTF_8), null, "id"));
    }

    @Test
    void requestTemplateSeesTheMessageAndItsRenderingIsTheLambdaPayload() {
        invoke(Map.of("$default", "request"), null,
                "{\"requestContext\":{\"connectionId\":\"c1\"},\"body\":\"hi\"}");

        verify(vtlEngine).evaluate(eq("request"), context.capture());
        assertEquals("hi", context.getValue().body());
        assertEquals(Map.of("connectionId", "c1"), context.getValue().requestContext());
        ArgumentCaptor<byte[]> payload = ArgumentCaptor.forClass(byte[].class);
        verify(lambdaService).invokeTarget(eq("us-east-1"), any(), payload.capture(),
                eq(InvocationType.RequestResponse));
        assertArrayEquals("rendered".getBytes(StandardCharsets.UTF_8), payload.getValue());
    }

    @Test
    void responseTemplateSeesTheLambdaReplyAndTheRequestContext() {
        invoke(null, Map.of("$default", "response"),
                "{\"requestContext\":{\"connectionId\":\"c1\"},\"body\":\"hi\"}");

        verify(vtlEngine).evaluate(eq("response"), context.capture());
        assertEquals("reply", context.getValue().body());
        assertEquals(Map.of("connectionId", "c1"), context.getValue().requestContext());
    }

    @Test
    void connectRouteTemplateSeesTheAuthorizerContext() {
        invoke(Map.of("$default", "request"), null,
                "{\"requestContext\":{\"authorizer\":{\"tenantId\":\"t1\"}}}");

        verify(vtlEngine).evaluate(eq("request"), context.capture());
        assertEquals("", context.getValue().body());
        assertEquals(Map.of("authorizer", Map.of("tenantId", "t1")), context.getValue().requestContext());
    }

    private void invoke(Map<String, String> requestTemplates, Map<String, String> responseTemplates, String event) {
        Integration integration = new Integration();
        integration.setIntegrationType("AWS");
        integration.setIntegrationUri(FUNCTION);
        integration.setTemplateSelectionExpression("$default");
        integration.setRequestTemplates(requestTemplates);
        integration.setResponseTemplates(responseTemplates);
        invoker.invoke("us-east-1", integration, "$default", event, Map.of(), Map.of(), Map.of());
    }
}
