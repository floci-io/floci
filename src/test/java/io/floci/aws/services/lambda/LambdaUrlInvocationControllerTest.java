package io.floci.aws.services.lambda;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.lambda.model.LambdaAlias;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.lambda.model.LambdaUrlConfig;
import io.floci.aws.services.lambda.model.ResponseStreamListener;
import io.floci.aws.testing.PartitionMatrix;
import io.floci.aws.testing.PartitionMatrix.PartitionCase;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import jakarta.ws.rs.core.GenericEntity;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LambdaUrlInvocationControllerTest {

    private static final String FUNCTION_ARN = "arn:aws:lambda:us-east-1:100000000012:function:my-function";

    private LambdaUrlInvocationController newController(LambdaService lambdaService) {
        RegionResolver regionResolver = mock(RegionResolver.class);
        when(regionResolver.getAccountId()).thenReturn("100000000012");
        return new LambdaUrlInvocationController(
                lambdaService, regionResolver, JacksonConfig.jsonMapper(), new RequestContext(), allowingAuthorizer(), new CurrentVertxRequest());
    }

    /** Lets every invocation through, as with IAM enforcement off. */
    private static LambdaUrlAuthorizer allowingAuthorizer() {
        LambdaUrlAuthorizer authorizer = mock(LambdaUrlAuthorizer.class);
        when(authorizer.decide(any(), any(), any())).thenReturn(LambdaUrlAuthorizer.Decision.INVOKE);
        return authorizer;
    }

    private HttpHeaders headersWith(String contentType) {
        HttpHeaders headers = mock(HttpHeaders.class);
        MultivaluedHashMap<String, String> requestHeaders = new MultivaluedHashMap<>();
        if (contentType != null) {
            requestHeaders.putSingle("content-type", contentType);
        }
        when(headers.getRequestHeaders()).thenReturn(requestHeaders);
        when(headers.getHeaderString(HttpHeaders.CONTENT_TYPE)).thenReturn(contentType);
        return headers;
    }

    private UriInfo uriInfoFor(String uri) {
        UriInfo uriInfo = mock(UriInfo.class);
        when(uriInfo.getRequestUri()).thenReturn(URI.create(uri));
        when(uriInfo.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());
        return uriInfo;
    }

    @Test
    void aliasUrlInvokesOwningAccountAliasArn() {
        String accountId = "100000000012";
        String region = "ap-south-1";
        String aliasArn = "arn:aws:lambda:" + region + ":" + accountId
                + ":function:account-function:live";
        LambdaAlias alias = new LambdaAlias();
        alias.setFunctionName("account-function");
        alias.setName("live");
        alias.setAliasArn(aliasArn);
        LambdaUrlConfig aliasUrlConfig = new LambdaUrlConfig();
        aliasUrlConfig.setCors(corsForOrigin("https://web.example.test"));
        alias.setUrlConfig(aliasUrlConfig);

        LambdaService lambdaService = mock(LambdaService.class);
        when(lambdaService.getTargetByUrlId("url-id")).thenReturn(alias);
        InvokeResult invokeResult = new InvokeResult();
        invokeResult.setStatusCode(200);
        invokeResult.setPayload(("{\"statusCode\":200,\"headers\":{"
                + "\"Access-Control-Allow-Origin\":\"https://function.example.test\","
                + "\"Vary\":\"Accept-Encoding\"},\"body\":\"ok\"}")
                .getBytes(StandardCharsets.UTF_8));
        when(lambdaService.invokeArn(eq(aliasArn), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(invokeResult);

        RegionResolver regionResolver = mock(RegionResolver.class);
        when(regionResolver.getAccountId()).thenReturn(accountId);
        RequestContext requestContext = new RequestContext();
        LambdaUrlInvocationController controller = new LambdaUrlInvocationController(
                lambdaService, regionResolver, JacksonConfig.jsonMapper(), requestContext, allowingAuthorizer(), new CurrentVertxRequest());

        HttpHeaders headers = mock(HttpHeaders.class);
        when(headers.getRequestHeaders()).thenReturn(new MultivaluedHashMap<>());
        when(headers.getHeaderString("Origin")).thenReturn("https://web.example.test");
        UriInfo uriInfo = mock(UriInfo.class);
        when(uriInfo.getRequestUri()).thenReturn(URI.create("http://localhost/lambda-url/url-id/"));
        when(uriInfo.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());

        Response response = controller.handleGet("url-id", "", headers, uriInfo);

        assertEquals(200, response.getStatus());
        List<Object> allowOrigins = response.getHeaders().get("Access-Control-Allow-Origin");
        assertEquals(2, allowOrigins.size());
        assertTrue(allowOrigins.contains("https://function.example.test"));
        assertTrue(allowOrigins.contains("https://web.example.test"));
        List<String> vary = response.getStringHeaders().get("Vary");
        assertTrue(vary.contains("Accept-Encoding"));
        assertTrue(vary.contains("Origin"));
        assertEquals(accountId, requestContext.getAccountId());
        assertEquals(region, requestContext.getRegion());
        ArgumentCaptor<byte[]> event = ArgumentCaptor.forClass(byte[].class);
        verify(lambdaService).invokeArn(eq(aliasArn), event.capture(), eq(InvocationType.RequestResponse));
        assertTrue(new String(event.getValue(), StandardCharsets.UTF_8)
                .contains("\"accountId\":\"" + accountId + "\""));
    }

    /**
     * A function URL names no Region and is not signed, so the request arrives in the deployment's Region and
     * partition; it then runs in the function's Region, and in that Region's partition with it.
     */
    @ParameterizedTest
    @MethodSource(PartitionMatrix.NON_COMMERCIAL_CASES)
    void aUrlOfAFunctionInAnotherPartitionRunsInThatPartition(PartitionCase partitionCase) {
        String accountId = "100000000012";
        String aliasArn = "arn:" + partitionCase.partition() + ":lambda:" + partitionCase.region() + ":" + accountId
                + ":function:account-function:live";
        LambdaAlias alias = new LambdaAlias();
        alias.setFunctionName("account-function");
        alias.setName("live");
        alias.setAliasArn(aliasArn);
        alias.setUrlConfig(new LambdaUrlConfig());
        LambdaService lambdaService = mock(LambdaService.class);
        when(lambdaService.getTargetByUrlId("url-id")).thenReturn(alias);
        InvokeResult invokeResult = new InvokeResult();
        invokeResult.setStatusCode(200);
        invokeResult.setPayload("{\"statusCode\":200,\"body\":\"ok\"}".getBytes(StandardCharsets.UTF_8));
        when(lambdaService.invokeArn(eq(aliasArn), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(invokeResult);
        RequestContext requestContext = new RequestContext();
        RegionResolver commercialDeployment = new RegionResolver("us-east-1", accountId);
        requestContext.applyRegion("us-east-1", commercialDeployment);
        LambdaUrlInvocationController controller = new LambdaUrlInvocationController(lambdaService,
                commercialDeployment, JacksonConfig.jsonMapper(), requestContext, allowingAuthorizer(), new CurrentVertxRequest());

        Response response = controller.handleGet("url-id", "", headersWith(null),
                uriInfoFor("http://localhost/lambda-url/url-id/"));

        assertEquals(200, response.getStatus());
        assertEquals(partitionCase.region(), requestContext.getRegion());
        assertEquals(partitionCase.partition(), requestContext.getPartition());
    }

    @Test
    void binaryRequestBodyIsBase64EncodedInEvent() {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("my-function");
        fn.setFunctionArn(FUNCTION_ARN);
        fn.setAccountId("100000000012");

        LambdaService lambdaService = mock(LambdaService.class);
        when(lambdaService.getTargetByUrlId("url-id")).thenReturn(fn);
        InvokeResult invokeResult = new InvokeResult();
        invokeResult.setStatusCode(200);
        invokeResult.setPayload("{\"statusCode\":200,\"body\":\"ok\"}".getBytes(StandardCharsets.UTF_8));
        when(lambdaService.invokeArn(eq(FUNCTION_ARN), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(invokeResult);

        LambdaUrlInvocationController controller = newController(lambdaService);
        byte[] binaryBody = new byte[] {0x00, (byte) 0xff, (byte) 0x80, 0x0a};

        controller.handlePost("url-id", "", headersWith("application/octet-stream"),
                uriInfoFor("http://localhost/lambda-url/url-id/"), binaryBody);

        ArgumentCaptor<byte[]> event = ArgumentCaptor.forClass(byte[].class);
        verify(lambdaService).invokeArn(eq(FUNCTION_ARN), event.capture(), eq(InvocationType.RequestResponse));
        JsonNode eventNode = readTree(event.getValue());

        assertTrue(eventNode.get("isBase64Encoded").asBoolean());
        assertEquals(Base64.getEncoder().encodeToString(binaryBody), eventNode.get("body").asString());
    }

    @Test
    @ResourceLock(Resources.GLOBAL)
    void requestContextTimeUsesEnglishMonthUnderNonEnglishDefaultLocale() {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("my-function");
        fn.setFunctionArn(FUNCTION_ARN);
        fn.setAccountId("100000000012");

        LambdaService lambdaService = mock(LambdaService.class);
        when(lambdaService.getTargetByUrlId("url-id")).thenReturn(fn);
        InvokeResult invokeResult = new InvokeResult();
        invokeResult.setStatusCode(200);
        invokeResult.setPayload("{\"statusCode\":200,\"body\":\"ok\"}".getBytes(StandardCharsets.UTF_8));
        when(lambdaService.invokeArn(eq(FUNCTION_ARN), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(invokeResult);

        LambdaUrlInvocationController controller = newController(lambdaService);
        Locale original = Locale.getDefault();
        try {
            Locale.setDefault(Locale.JAPAN);
            controller.handlePost("url-id", "", headersWith("text/plain"),
                    uriInfoFor("http://localhost/lambda-url/url-id/"), "hi".getBytes(StandardCharsets.UTF_8));
        } finally {
            Locale.setDefault(original);
        }

        ArgumentCaptor<byte[]> event = ArgumentCaptor.forClass(byte[].class);
        verify(lambdaService).invokeArn(eq(FUNCTION_ARN), event.capture(), eq(InvocationType.RequestResponse));
        String time = readTree(event.getValue()).path("requestContext").path("time").asString();
        assertTrue(time.matches("\\d{2}/[A-Z][a-z]{2}/\\d{4}:\\d{2}:\\d{2}:\\d{2} \\+0000"), time);
    }

    @Test
    void octetStreamBodyIsBase64EncodedEvenWhenValidUtf8() {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("my-function");
        fn.setFunctionArn(FUNCTION_ARN);
        fn.setAccountId("100000000012");

        LambdaService lambdaService = mock(LambdaService.class);
        when(lambdaService.getTargetByUrlId("url-id")).thenReturn(fn);
        InvokeResult invokeResult = new InvokeResult();
        invokeResult.setStatusCode(200);
        invokeResult.setPayload("{\"statusCode\":200,\"body\":\"ok\"}".getBytes(StandardCharsets.UTF_8));
        when(lambdaService.invokeArn(eq(FUNCTION_ARN), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(invokeResult);

        LambdaUrlInvocationController controller = newController(lambdaService);
        byte[] textLookingBody = "hello world".getBytes(StandardCharsets.UTF_8);

        controller.handlePost("url-id", "", headersWith("application/octet-stream"),
                uriInfoFor("http://localhost/lambda-url/url-id/"), textLookingBody);

        ArgumentCaptor<byte[]> event = ArgumentCaptor.forClass(byte[].class);
        verify(lambdaService).invokeArn(eq(FUNCTION_ARN), event.capture(), eq(InvocationType.RequestResponse));
        JsonNode eventNode = readTree(event.getValue());

        assertTrue(eventNode.get("isBase64Encoded").asBoolean());
        assertEquals(Base64.getEncoder().encodeToString(textLookingBody), eventNode.get("body").asString());
    }

    /** Media types are case-insensitive, so a mixed-case Content-Type must still classify as text. */
    @Test
    void mixedCaseJsonContentTypeIsStillPassedThroughAsText() {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("my-function");
        fn.setFunctionArn(FUNCTION_ARN);
        fn.setAccountId("100000000012");

        LambdaService lambdaService = mock(LambdaService.class);
        when(lambdaService.getTargetByUrlId("url-id")).thenReturn(fn);
        InvokeResult invokeResult = new InvokeResult();
        invokeResult.setStatusCode(200);
        invokeResult.setPayload("{\"statusCode\":200,\"body\":\"ok\"}".getBytes(StandardCharsets.UTF_8));
        when(lambdaService.invokeArn(eq(FUNCTION_ARN), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(invokeResult);

        LambdaUrlInvocationController controller = newController(lambdaService);
        byte[] body = "{\"a\":1}".getBytes(StandardCharsets.UTF_8);

        controller.handlePost("url-id", "", headersWith("Application/JSON"),
                uriInfoFor("http://localhost/lambda-url/url-id/"), body);

        ArgumentCaptor<byte[]> event = ArgumentCaptor.forClass(byte[].class);
        verify(lambdaService).invokeArn(eq(FUNCTION_ARN), event.capture(), eq(InvocationType.RequestResponse));
        JsonNode eventNode = readTree(event.getValue());

        assertFalse(eventNode.get("isBase64Encoded").asBoolean());
        assertEquals(new String(body, StandardCharsets.UTF_8), eventNode.get("body").asString());
    }

    @Test
    void textRequestBodyIsPassedThroughUndecoded() {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("my-function");
        fn.setFunctionArn(FUNCTION_ARN);
        fn.setAccountId("100000000012");

        LambdaService lambdaService = mock(LambdaService.class);
        when(lambdaService.getTargetByUrlId("url-id")).thenReturn(fn);
        InvokeResult invokeResult = new InvokeResult();
        invokeResult.setStatusCode(200);
        invokeResult.setPayload("{\"statusCode\":200,\"body\":\"ok\"}".getBytes(StandardCharsets.UTF_8));
        when(lambdaService.invokeArn(eq(FUNCTION_ARN), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(invokeResult);

        LambdaUrlInvocationController controller = newController(lambdaService);

        controller.handlePost("url-id", "", headersWith("application/json"),
                uriInfoFor("http://localhost/lambda-url/url-id/"), "{\"hello\":\"world\"}".getBytes(StandardCharsets.UTF_8));

        ArgumentCaptor<byte[]> event = ArgumentCaptor.forClass(byte[].class);
        verify(lambdaService).invokeArn(eq(FUNCTION_ARN), event.capture(), eq(InvocationType.RequestResponse));
        JsonNode eventNode = readTree(event.getValue());

        assertFalse(eventNode.get("isBase64Encoded").asBoolean());
        assertEquals("{\"hello\":\"world\"}", eventNode.get("body").asString());
    }

    @Test
    void deleteRequestBodyIsPassedToTheFunction() {
        byte[] body = "{\"ids\":[\"a\",\"b\"]}".getBytes(StandardCharsets.UTF_8);
        JsonNode eventNode = eventFor(controller -> controller.handleDelete("url-id", "items",
                headersWith("application/json"), uriInfoFor("http://localhost/lambda-url/url-id/items"), body));

        assertEquals("DELETE", eventNode.get("requestContext").get("http").get("method").asString());
        assertFalse(eventNode.get("isBase64Encoded").asBoolean());
        assertEquals("{\"ids\":[\"a\",\"b\"]}", eventNode.get("body").asString());
    }

    @Test
    void deleteWithoutBodyHasNullBody() {
        JsonNode eventNode = eventFor(controller -> controller.handleDelete("url-id", "items",
                headersWith("application/json"), uriInfoFor("http://localhost/lambda-url/url-id/items"), new byte[0]));

        assertTrue(eventNode.get("body").isNull());
    }

    @Test
    void responseCookiesArrayBecomesMultipleSetCookieHeaders() {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("my-function");
        fn.setFunctionArn(FUNCTION_ARN);
        fn.setAccountId("100000000012");

        LambdaService lambdaService = mock(LambdaService.class);
        when(lambdaService.getTargetByUrlId("url-id")).thenReturn(fn);
        InvokeResult invokeResult = new InvokeResult();
        invokeResult.setStatusCode(200);
        invokeResult.setPayload(("{\"statusCode\":200,\"body\":\"ok\","
                + "\"cookies\":[\"a=1; Path=/\",\"b=2; Max-Age=60\"]}").getBytes(StandardCharsets.UTF_8));
        when(lambdaService.invokeArn(eq(FUNCTION_ARN), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(invokeResult);

        LambdaUrlInvocationController controller = newController(lambdaService);

        Response response = controller.handleGet("url-id", "", headersWith(null),
                uriInfoFor("http://localhost/lambda-url/url-id/"));

        List<Object> setCookieHeaders = response.getHeaders().get("Set-Cookie");
        assertEquals(2, setCookieHeaders.size());
        assertTrue(setCookieHeaders.contains("a=1; Path=/"));
        assertTrue(setCookieHeaders.contains("b=2; Max-Age=60"));
    }

    @Test
    void unhandledFunctionErrorMapsToBadGateway() {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("my-function");
        fn.setFunctionArn(FUNCTION_ARN);
        fn.setAccountId("100000000012");

        LambdaService lambdaService = mock(LambdaService.class);
        when(lambdaService.getTargetByUrlId("url-id")).thenReturn(fn);
        InvokeResult invokeResult = new InvokeResult(200, "Unhandled",
                "{\"errorMessage\":\"boom\",\"errorType\":\"RuntimeException\"}".getBytes(StandardCharsets.UTF_8),
                null, "req-1");
        when(lambdaService.invokeArn(eq(FUNCTION_ARN), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(invokeResult);

        LambdaUrlInvocationController controller = newController(lambdaService);

        Response response = controller.handleGet("url-id", "", headersWith(null),
                uriInfoFor("http://localhost/lambda-url/url-id/"));

        assertEquals(502, response.getStatus());
        assertNull(response.getEntity());
    }

    private JsonNode eventFor(Function<LambdaUrlInvocationController, Response> call) {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("my-function");
        fn.setFunctionArn(FUNCTION_ARN);
        fn.setAccountId("100000000012");

        LambdaService lambdaService = mock(LambdaService.class);
        when(lambdaService.getTargetByUrlId("url-id")).thenReturn(fn);
        InvokeResult invokeResult = new InvokeResult();
        invokeResult.setStatusCode(200);
        invokeResult.setPayload("{\"statusCode\":200}".getBytes(StandardCharsets.UTF_8));
        when(lambdaService.invokeArn(eq(FUNCTION_ARN), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(invokeResult);

        call.apply(newController(lambdaService));

        ArgumentCaptor<byte[]> event = ArgumentCaptor.forClass(byte[].class);
        verify(lambdaService).invokeArn(eq(FUNCTION_ARN), event.capture(), eq(InvocationType.RequestResponse));
        return readTree(event.getValue());
    }

    @Test
    void cookieHeadersBecomeCookiesArray() {
        HttpHeaders headers = headersWith(null);
        headers.getRequestHeaders().add("Cookie", "a=1; b=2;; ");
        headers.getRequestHeaders().add("cookie", " c=3 ");
        headers.getRequestHeaders().putSingle("x-other", "v");

        JsonNode eventNode = eventFor(controller -> controller.handleGet("url-id", "", headers,
                uriInfoFor("http://localhost/lambda-url/url-id/")));

        assertEquals(3, eventNode.get("cookies").size());
        assertEquals("a=1", eventNode.get("cookies").get(0).asString());
        assertEquals("b=2", eventNode.get("cookies").get(1).asString());
        assertEquals("c=3", eventNode.get("cookies").get(2).asString());
        assertTrue(eventNode.get("headers").has("cookie"));
        assertEquals("v", eventNode.get("headers").get("x-other").asString());
    }

    @Test
    void requestWithoutCookiesOmitsCookiesField() {
        JsonNode eventNode = eventFor(controller -> controller.handleGet("url-id", "", headersWith(null),
                uriInfoFor("http://localhost/lambda-url/url-id/")));

        assertFalse(eventNode.has("cookies"));
    }

    @Test
    void responseStreamUrlAnswersWithThePreludeAndStreamsTheBodyAfterIt() throws Exception {
        Response response = invokeResponseStreamUrl(listener -> {
            listener.onStart("application/vnd.awslambda.http-integration-response");
            listener.onChunk(bytes("{\"statusCode\":201,\"headers\":{\"content-type\":\"text/event-stream\"},"
                    + "\"cookies\":[\"a=1\"]}\0\0\0\0"));
            listener.onChunk(bytes("\0\0\0\0data: 1\n\n"));
            listener.onChunk(bytes("data: [DONE]\n\n"));
            return streamedResult();
        });

        assertEquals(201, response.getStatus());
        assertEquals("text/event-stream", response.getHeaderString("content-type"));
        assertEquals("a=1", response.getHeaderString("Set-Cookie"));
        assertEquals("data: 1\n\ndata: [DONE]\n\n", body(response));
    }

    @Test
    void responseStreamUrlAddsConfiguredCorsHeaders() throws Exception {
        Response response = invokeResponseStreamUrl(listener -> {
            listener.onStart("text/plain");
            listener.onChunk(bytes("streamed response"));
            return streamedResult();
        }, corsForOrigin("https://web.example.test"), "https://web.example.test");

        assertEquals(200, response.getStatus());
        assertEquals("https://web.example.test", response.getHeaderString("Access-Control-Allow-Origin"));
        assertEquals("streamed response", body(response));
    }

    @Test
    void responseStreamUrlAnswersBeforeTheFunctionFinishes() throws Exception {
        CountDownLatch finish = new CountDownLatch(1);
        Response response = invokeResponseStreamUrl(listener -> {
            listener.onStart("text/plain");
            listener.onChunk(bytes("first "));
            finish.await();
            listener.onChunk(bytes("last"));
            return streamedResult();
        });

        assertEquals(200, response.getStatus());
        finish.countDown();
        assertEquals("first last", body(response));
    }

    @Test
    void responseStreamUrlWithoutAPreludeKeepsTheStreamsContentType() throws Exception {
        Response response = invokeResponseStreamUrl(listener -> {
            listener.onStart("text/plain");
            listener.onChunk(bytes("{\"statusCode\":418}\0\0\0\0\0\0\0\0hello"));
            return streamedResult();
        });

        assertEquals(200, response.getStatus());
        assertEquals("text/plain", response.getHeaderString("content-type"));
        assertEquals("{\"statusCode\":418}\0\0\0\0\0\0\0\0hello", body(response));
    }

    @Test
    void responseStreamUrlAnswers502WhenTheFunctionFailsBeforeStreaming() throws Exception {
        Response response = invokeResponseStreamUrl(listener -> {
            InvokeResult failed = streamedResult();
            failed.setFunctionError("Unhandled");
            return failed;
        });

        assertEquals(502, response.getStatus());
    }

    @Test
    void responseStreamUrlAnswers502ForAnUnreadablePrelude() throws Exception {
        Response response = invokeResponseStreamUrl(listener -> {
            listener.onStart("application/vnd.awslambda.http-integration-response");
            listener.onChunk(bytes("not json\0\0\0\0\0\0\0\0body"));
            return streamedResult();
        });

        assertEquals(502, response.getStatus());
    }

    private interface StreamingFunction {
        InvokeResult run(ResponseStreamListener listener) throws Exception;
    }

    private Response invokeResponseStreamUrl(StreamingFunction function) {
        return invokeResponseStreamUrl(function, null, null);
    }

    private Response invokeResponseStreamUrl(StreamingFunction function, LambdaUrlConfig.Cors cors, String origin) {
        LambdaUrlConfig urlConfig = new LambdaUrlConfig();
        urlConfig.setInvokeMode("RESPONSE_STREAM");
        urlConfig.setCors(cors);
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("my-function");
        fn.setFunctionArn(FUNCTION_ARN);
        fn.setAccountId("100000000012");
        fn.setUrlConfig(urlConfig);

        LambdaService lambdaService = mock(LambdaService.class);
        when(lambdaService.getTargetByUrlId("url-id")).thenReturn(fn);
        when(lambdaService.invokeArnStreaming(eq(FUNCTION_ARN), any(byte[].class), any(ResponseStreamListener.class)))
                .thenAnswer(invocation -> function.run(invocation.getArgument(2)));

        HttpHeaders headers = headersWith(null);
        if (origin != null) {
            when(headers.getHeaderString("Origin")).thenReturn(origin);
        }
        return newController(lambdaService).handleGet("url-id", "", headers,
                uriInfoFor("http://localhost/lambda-url/url-id/"));
    }

    private static LambdaUrlConfig.Cors corsForOrigin(String origin) {
        LambdaUrlConfig.Cors cors = new LambdaUrlConfig.Cors();
        cors.setAllowOrigins(new String[] {origin});
        return cors;
    }

    private static InvokeResult streamedResult() {
        InvokeResult result = new InvokeResult();
        result.setStatusCode(200);
        result.setPayload(new byte[0]);
        return result;
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static String body(Response response) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Object entity = response.getEntity();
        StreamingOutput stream = entity instanceof GenericEntity<?> generic
                ? (StreamingOutput) generic.getEntity() : (StreamingOutput) entity;
        stream.write(out);
        return out.toString(StandardCharsets.UTF_8);
    }

    private JsonNode readTree(byte[] json) {
        try {
            return JacksonConfig.jsonMapper().readTree(json);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
