package io.floci.aws.services.cloudfront;

import io.floci.aws.services.cloudfront.model.CacheBehavior;
import io.floci.aws.services.cloudfront.model.DefaultCacheBehavior;
import io.floci.aws.services.cloudfront.model.Distribution;
import io.floci.aws.services.cloudfront.model.DistributionConfig;
import io.floci.aws.services.cloudfront.model.Origin;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.s3.S3Service;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Serves distributions whose cache behaviors associate a Lambda@Edge function with the
 * viewer-request event. The function is answered by a mock of {@link LambdaService}, so each test
 * decides what the function returns for the CloudFront event it receives.
 */
@QuarkusTest
class CloudFrontLambdaEdgeServingTest {

    private static final String REGION = "us-east-1";
    private static final String FUNCTION_ARN = "arn:aws:lambda:us-east-1:000000000000:function:edge-gate:1";

    @Inject
    S3Service s3Service;

    @Inject
    CloudFrontService cloudFrontService;

    @Inject
    ObjectMapper objectMapper;

    @InjectMock
    LambdaService lambdaService;

    @Test
    void viewerRequestFunctionReceivesTheViewerRequestAndItsUriDecidesTheObjectServed() {
        String suffix = suffix();
        String bucket = "cf-edge-" + suffix;
        s3Service.createBucket(bucket, REGION);
        putObject(bucket, "index.html", "INDEX-" + suffix);
        putObject(bucket, "static/app.js", "APP-" + suffix);
        when(lambdaService.invokeArn(eq(FUNCTION_ARN), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenAnswer(invocation -> {
                    ObjectNode request = (ObjectNode) objectMapper.readTree((byte[]) invocation.getArgument(1))
                            .path("Records").get(0).path("cf").path("request");
                    request.put("uri", "/index.html");
                    return result(objectMapper.writeValueAsBytes(request));
                });

        DefaultCacheBehavior viewerGated = defaultBehavior("content");
        viewerGated.setLambdaFunctionAssociations(List.of(viewerRequestAssociation()));
        Distribution dist = createDistribution(bucket, viewerGated, List.of(behavior("/static/*", "content")),
                List.of());
        String host = dist.getDomainName();

        given().header("Host", host).header("Cookie", "grant=abc").when().get("/agents/abc?tab=1")
                .then().statusCode(200).body(equalTo("INDEX-" + suffix));
        given().header("Host", host).when().get("/static/app.js")
                .then().statusCode(200).body(equalTo("APP-" + suffix));

        ArgumentCaptor<byte[]> event = ArgumentCaptor.forClass(byte[].class);
        verify(lambdaService).invokeArn(eq(FUNCTION_ARN), event.capture(), eq(InvocationType.RequestResponse));
        JsonNode cf = objectMapper.readTree(event.getValue()).path("Records").get(0).path("cf");
        assertEquals("viewer-request", cf.path("config").path("eventType").asString());
        assertEquals(dist.getId(), cf.path("config").path("distributionId").asString());
        assertEquals(host, cf.path("config").path("distributionDomainName").asString());
        assertEquals("GET", cf.path("request").path("method").asString());
        assertEquals("/agents/abc", cf.path("request").path("uri").asString());
        assertEquals("tab=1", cf.path("request").path("querystring").asString());
        assertEquals(host, cf.path("request").path("headers").path("host").get(0).path("value").asString());
        assertEquals("Cookie", cf.path("request").path("headers").path("cookie").get(0).path("key").asString());
        assertEquals("grant=abc", cf.path("request").path("headers").path("cookie").get(0).path("value").asString());
    }

    @Test
    void generatedResponseGoesToTheViewerWithoutTheCustomErrorResponse() {
        String suffix = suffix();
        String bucket = "cf-edge-generated-" + suffix;
        s3Service.createBucket(bucket, REGION);
        putObject(bucket, "index.html", "INDEX-" + suffix);
        when(lambdaService.invokeArn(eq(FUNCTION_ARN), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenAnswer(invocation -> {
                    String path = objectMapper.readTree((byte[]) invocation.getArgument(1))
                            .path("Records").get(0).path("cf").path("request").path("uri").asString();
                    if (path.equals("/login")) {
                        return result("""
                                {"status":"302","statusDescription":"Found",
                                 "headers":{"location":[{"key":"Location","value":"/refresh"}],
                                            "set-cookie":[{"key":"Set-Cookie","value":"a=1"},
                                                          {"key":"Set-Cookie","value":"b=2"}]}}
                                """);
                    }
                    if (path.equals("/encoded")) {
                        return result("{\"status\":\"200\",\"body\":\"" + Base64.getEncoder().encodeToString(
                                "BINARY-BODY".getBytes(StandardCharsets.UTF_8)) + "\",\"bodyEncoding\":\"base64\"}");
                    }
                    return result("""
                            {"status":"403","statusDescription":"Forbidden",
                             "headers":{"content-type":[{"key":"Content-Type","value":"text/plain"}]},
                             "body":"gate refused"}
                            """);
                });

        DefaultCacheBehavior viewerGated = defaultBehavior("content");
        viewerGated.setLambdaFunctionAssociations(List.of(viewerRequestAssociation()));
        Distribution dist = createDistribution(bucket, viewerGated, List.of(),
                List.of(customError(403, 200, "/index.html")));
        String host = dist.getDomainName();

        given().header("Host", host).when().get("/agents/abc")
                .then().statusCode(403)
                .header("Content-Type", containsString("text/plain"))
                .body(equalTo("gate refused"));
        Response redirect = given().redirects().follow(false)
                .header("Host", host).when().get("/login");
        assertEquals(302, redirect.statusCode());
        assertEquals("/refresh", redirect.header("Location"));
        assertEquals(List.of("a=1", "b=2"), redirect.headers().getValues("Set-Cookie"));
        given().header("Host", host).when().get("/encoded")
                .then().statusCode(200).body(equalTo("BINARY-BODY"));
    }

    @Test
    void failingFunctionAnswers503AndAnInvalidResultAnswers502() {
        String suffix = suffix();
        String bucket = "cf-edge-failing-" + suffix;
        s3Service.createBucket(bucket, REGION);
        putObject(bucket, "index.html", "INDEX-" + suffix);
        when(lambdaService.invokeArn(eq(FUNCTION_ARN), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenAnswer(invocation -> {
                    String path = objectMapper.readTree((byte[]) invocation.getArgument(1))
                            .path("Records").get(0).path("cf").path("request").path("uri").asString();
                    if (path.equals("/invalid")) {
                        return result("{\"unexpected\":true}");
                    }
                    return new InvokeResult(200, "Unhandled",
                            "{\"errorMessage\":\"boom\"}".getBytes(StandardCharsets.UTF_8), null, "edge-request");
                });

        DefaultCacheBehavior viewerGated = defaultBehavior("content");
        viewerGated.setLambdaFunctionAssociations(List.of(viewerRequestAssociation()));
        String host = createDistribution(bucket, viewerGated, List.of(), List.of()).getDomainName();

        given().header("Host", host).when().get("/")
                .then().statusCode(503).body(equalTo(CloudFrontLambdaEdgeInvoker.EXECUTION_ERROR));
        given().header("Host", host).when().get("/invalid")
                .then().statusCode(502).body(equalTo(CloudFrontLambdaEdgeInvoker.VALIDATION_ERROR));
    }

    @Test
    void functionOfAnotherAccountAnswers503() {
        String suffix = suffix();
        String bucket = "cf-edge-foreign-" + suffix;
        s3Service.createBucket(bucket, REGION);
        putObject(bucket, "index.html", "INDEX-" + suffix);
        DefaultCacheBehavior viewerGated = defaultBehavior("content");
        Map<String, Object> foreign = viewerRequestAssociation();
        foreign.put("LambdaFunctionARN", "arn:aws:lambda:us-east-1:111111111111:function:edge-gate:1");
        viewerGated.setLambdaFunctionAssociations(List.of(foreign));
        String host = createDistribution(bucket, viewerGated, List.of(), List.of()).getDomainName();

        given().header("Host", host).when().get("/")
                .then().statusCode(503).body(equalTo(CloudFrontLambdaEdgeInvoker.EXECUTION_ERROR));
    }

    @Test
    void requestResultWithNonStringUriAnswers502() {
        String suffix = suffix();
        String bucket = "cf-edge-invalid-uri-" + suffix;
        s3Service.createBucket(bucket, REGION);
        putObject(bucket, "index.html", "INDEX-" + suffix);
        when(lambdaService.invokeArn(eq(FUNCTION_ARN), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenAnswer(invocation -> {
                    ObjectNode request = (ObjectNode) objectMapper.readTree((byte[]) invocation.getArgument(1))
                            .path("Records").get(0).path("cf").path("request");
                    request.put("uri", 42);
                    return result(objectMapper.writeValueAsBytes(request));
                });

        DefaultCacheBehavior viewerGated = defaultBehavior("content");
        viewerGated.setLambdaFunctionAssociations(List.of(viewerRequestAssociation()));
        String host = createDistribution(bucket, viewerGated, List.of(), List.of()).getDomainName();

        given().header("Host", host).when().get("/")
                .then().statusCode(502).body(equalTo(CloudFrontLambdaEdgeInvoker.VALIDATION_ERROR));
    }

    @Test
    void invalidRequestEditsAnswer502() {
        String suffix = suffix();
        String bucket = "cf-edge-invalid-edit-" + suffix;
        s3Service.createBucket(bucket, REGION);
        putObject(bucket, "index.html", "INDEX-" + suffix);
        when(lambdaService.invokeArn(eq(FUNCTION_ARN), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenAnswer(invocation -> {
                    ObjectNode request = (ObjectNode) objectMapper.readTree((byte[]) invocation.getArgument(1))
                            .path("Records").get(0).path("cf").path("request");
                    String path = request.path("uri").asString();
                    ObjectNode headers = (ObjectNode) request.path("headers");
                    if (path.equals("/headers-type")) {
                        request.put("headers", "invalid");
                    } else if (path.equals("/header-value-type")) {
                        headers.putArray("accept").addObject().put("key", "accept").put("value", 1);
                    } else if (path.equals("/read-only-host")) {
                        headers.putArray("host").addObject().put("key", "Host").put("value", "other.example");
                    } else if (path.equals("/disallowed-header")) {
                        headers.putArray("connection").addObject().put("key", "Connection").put("value", "close");
                    } else if (path.equals("/viewer-country")) {
                        headers.putArray("cloudfront-viewer-country").addObject()
                                .put("key", "CloudFront-Viewer-Country").put("value", "US");
                    } else if (path.equals("/query")) {
                        request.put("querystring", "tab=1#frag");
                    } else {
                        request.put("method", "POST");
                    }
                    return result(objectMapper.writeValueAsBytes(request));
                });

        DefaultCacheBehavior viewerGated = defaultBehavior("content");
        viewerGated.setLambdaFunctionAssociations(List.of(viewerRequestAssociation()));
        String host = createDistribution(bucket, viewerGated, List.of(), List.of()).getDomainName();

        for (String path : List.of("/headers-type", "/header-value-type", "/read-only-host",
                "/disallowed-header", "/viewer-country", "/query", "/method")) {
            given().header("Host", host).when().get(path)
                    .then().statusCode(502).body(equalTo(CloudFrontLambdaEdgeInvoker.VALIDATION_ERROR));
        }
    }

    @Test
    void generatedResponseOver40KbAnswers502AndOneWithinTheLimitReachesTheViewer() {
        String suffix = suffix();
        String bucket = "cf-edge-size-" + suffix;
        s3Service.createBucket(bucket, REGION);
        putObject(bucket, "index.html", "INDEX-" + suffix);
        String within = "a".repeat(39 * 1024);
        String over = "a".repeat(41 * 1024);
        when(lambdaService.invokeArn(eq(FUNCTION_ARN), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenAnswer(invocation -> {
                    String path = objectMapper.readTree((byte[]) invocation.getArgument(1))
                            .path("Records").get(0).path("cf").path("request").path("uri").asString();
                    String body = path.equals("/over") ? over : within;
                    return result("{\"status\":\"200\",\"body\":\"" + body + "\"}");
                });

        DefaultCacheBehavior viewerGated = defaultBehavior("content");
        viewerGated.setLambdaFunctionAssociations(List.of(viewerRequestAssociation()));
        String host = createDistribution(bucket, viewerGated, List.of(), List.of()).getDomainName();

        given().header("Host", host).when().get("/within").then().statusCode(200).body(equalTo(within));
        given().header("Host", host).when().get("/over")
                .then().statusCode(502).body(equalTo(CloudFrontLambdaEdgeInvoker.VALIDATION_ERROR));
    }

    @Test
    void generatedResponseWithUnknownBodyEncodingAnswers502() {
        String suffix = suffix();
        String bucket = "cf-edge-encoding-" + suffix;
        s3Service.createBucket(bucket, REGION);
        putObject(bucket, "index.html", "INDEX-" + suffix);
        when(lambdaService.invokeArn(eq(FUNCTION_ARN), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(result("{\"status\":\"200\",\"body\":\"eA==\",\"bodyEncoding\":\"gzip\"}"));

        DefaultCacheBehavior viewerGated = defaultBehavior("content");
        viewerGated.setLambdaFunctionAssociations(List.of(viewerRequestAssociation()));
        String host = createDistribution(bucket, viewerGated, List.of(), List.of()).getDomainName();

        given().header("Host", host).when().get("/")
                .then().statusCode(502).body(equalTo(CloudFrontLambdaEdgeInvoker.VALIDATION_ERROR));
    }

    @Test
    void generatedResponse204WithoutABodyReachesTheViewerAndWithABodyAnswers502() {
        String suffix = suffix();
        String bucket = "cf-edge-204-" + suffix;
        s3Service.createBucket(bucket, REGION);
        putObject(bucket, "index.html", "INDEX-" + suffix);
        when(lambdaService.invokeArn(eq(FUNCTION_ARN), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenAnswer(invocation -> {
                    String path = objectMapper.readTree((byte[]) invocation.getArgument(1))
                            .path("Records").get(0).path("cf").path("request").path("uri").asString();
                    if (path.equals("/body")) {
                        return result("{\"status\":\"204\",\"body\":\"no content\"}");
                    }
                    return result("{\"status\":\"204\"}");
                });

        DefaultCacheBehavior viewerGated = defaultBehavior("content");
        viewerGated.setLambdaFunctionAssociations(List.of(viewerRequestAssociation()));
        String host = createDistribution(bucket, viewerGated, List.of(), List.of()).getDomainName();

        given().header("Host", host).when().get("/empty").then().statusCode(204);
        given().header("Host", host).when().get("/body")
                .then().statusCode(502).body(equalTo(CloudFrontLambdaEdgeInvoker.VALIDATION_ERROR));
    }

    @Test
    void generatedResponseWithInvalidStatusOrHeadersAnswers502() {
        String suffix = suffix();
        String bucket = "cf-edge-bad-response-" + suffix;
        s3Service.createBucket(bucket, REGION);
        putObject(bucket, "index.html", "INDEX-" + suffix);
        when(lambdaService.invokeArn(eq(FUNCTION_ARN), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenAnswer(invocation -> {
                    String path = objectMapper.readTree((byte[]) invocation.getArgument(1))
                            .path("Records").get(0).path("cf").path("request").path("uri").asString();
                    if (path.equals("/status-type")) {
                        return result("{\"status\":200,\"body\":\"x\"}");
                    }
                    if (path.equals("/headers-type")) {
                        return result("{\"status\":\"200\",\"headers\":[]}");
                    }
                    if (path.equals("/header-value-type")) {
                        return result("{\"status\":\"200\",\"headers\":{\"content-type\":"
                                + "[{\"key\":\"Content-Type\",\"value\":5}]}}");
                    }
                    if (path.equals("/disallowed-header")) {
                        return result("{\"status\":\"200\",\"headers\":{\"connection\":"
                                + "[{\"key\":\"Connection\",\"value\":\"close\"}]}}");
                    }
                    return result("{\"status\":\"200\",\"body\":\"not base64!\",\"bodyEncoding\":\"base64\"}");
                });

        DefaultCacheBehavior viewerGated = defaultBehavior("content");
        viewerGated.setLambdaFunctionAssociations(List.of(viewerRequestAssociation()));
        String host = createDistribution(bucket, viewerGated, List.of(), List.of()).getDomainName();

        for (String path : List.of("/status-type", "/headers-type", "/header-value-type",
                "/disallowed-header", "/base64")) {
            given().header("Host", host).when().get(path)
                    .then().statusCode(502).body(equalTo(CloudFrontLambdaEdgeInvoker.VALIDATION_ERROR));
        }
    }

    @Test
    void s3PreflightUsesTheOriginAndRequestHeadersTheFunctionReturned() {
        String suffix = suffix();
        String bucket = "cf-edge-preflight-" + suffix;
        s3Service.createBucket(bucket, REGION);
        s3Service.putBucketCors(bucket, """
                <CORSConfiguration>
                  <CORSRule>
                    <AllowedOrigin>https://rewritten.example</AllowedOrigin>
                    <AllowedMethod>GET</AllowedMethod>
                    <AllowedHeader>x-rewritten</AllowedHeader>
                  </CORSRule>
                </CORSConfiguration>
                """);
        when(lambdaService.invokeArn(eq(FUNCTION_ARN), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenAnswer(invocation -> {
                    ObjectNode request = (ObjectNode) objectMapper.readTree((byte[]) invocation.getArgument(1))
                            .path("Records").get(0).path("cf").path("request");
                    ObjectNode headers = (ObjectNode) request.path("headers");
                    headers.putArray("origin").addObject().put("key", "Origin")
                            .put("value", "https://rewritten.example");
                    headers.putArray("access-control-request-method")
                            .addObject().put("key", "Access-Control-Request-Method").put("value", "GET");
                    headers.putArray("access-control-request-headers")
                            .addObject().put("key", "Access-Control-Request-Headers").put("value", "x-rewritten");
                    return result(objectMapper.writeValueAsBytes(request));
                });

        DefaultCacheBehavior viewerGated = defaultBehavior("content");
        viewerGated.setAllowedMethods(List.of("GET", "HEAD", "OPTIONS"));
        viewerGated.setLambdaFunctionAssociations(List.of(viewerRequestAssociation()));
        String host = createDistribution(bucket, viewerGated, List.of(), List.of()).getDomainName();

        given().header("Host", host)
                .header("Origin", "https://original.example")
                .header("Access-Control-Request-Method", "POST")
                .header("Access-Control-Request-Headers", "x-original")
                .when().options("/asset.txt")
                .then().statusCode(200)
                .header("Access-Control-Allow-Origin", equalTo("https://rewritten.example"))
                .header("Access-Control-Allow-Methods", equalTo("GET"))
                .header("Access-Control-Allow-Headers", equalTo("x-rewritten"));
    }

    private Distribution createDistribution(String bucket, DefaultCacheBehavior defaultBehavior,
                                            List<CacheBehavior> behaviors, List<Map<String, Object>> errors) {
        DistributionConfig cfg = new DistributionConfig();
        cfg.setEnabled(true);
        cfg.setDefaultRootObject("index.html");
        cfg.setOrigins(List.of(s3Origin("content", bucket)));
        cfg.setDefaultCacheBehavior(defaultBehavior);
        cfg.setCacheBehaviors(behaviors);
        cfg.setCustomErrorResponses(errors);
        Distribution dist = new Distribution();
        dist.setConfig(cfg);
        return cloudFrontService.createDistribution(dist, Map.of());
    }

    private void putObject(String bucket, String key, String body) {
        s3Service.putObject(bucket, key, body.getBytes(StandardCharsets.UTF_8), "text/plain", Map.of());
    }

    private static InvokeResult result(String payload) {
        return result(payload.getBytes(StandardCharsets.UTF_8));
    }

    private static InvokeResult result(byte[] payload) {
        return new InvokeResult(200, null, payload, null, "edge-request");
    }

    private static Map<String, Object> viewerRequestAssociation() {
        Map<String, Object> association = new LinkedHashMap<>();
        association.put("LambdaFunctionARN", FUNCTION_ARN);
        association.put("EventType", "viewer-request");
        association.put("IncludeBody", false);
        return association;
    }

    private static Origin s3Origin(String id, String bucket) {
        Origin origin = new Origin();
        origin.setId(id);
        origin.setDomainName(bucket + ".s3." + REGION + ".amazonaws.com");
        origin.setS3OriginConfig(new LinkedHashMap<>(Map.of("OriginAccessIdentity", "")));
        return origin;
    }

    private static DefaultCacheBehavior defaultBehavior(String originId) {
        DefaultCacheBehavior behavior = new DefaultCacheBehavior();
        behavior.setTargetOriginId(originId);
        behavior.setViewerProtocolPolicy("allow-all");
        return behavior;
    }

    private static CacheBehavior behavior(String pattern, String originId) {
        CacheBehavior behavior = new CacheBehavior();
        behavior.setPathPattern(pattern);
        behavior.setTargetOriginId(originId);
        behavior.setViewerProtocolPolicy("allow-all");
        return behavior;
    }

    private static Map<String, Object> customError(int errorCode, int responseCode, String pagePath) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("ErrorCode", String.valueOf(errorCode));
        error.put("ResponseCode", String.valueOf(responseCode));
        error.put("ResponsePagePath", pagePath);
        return error;
    }

    private static String suffix() {
        return Long.toString(System.nanoTime(), 36);
    }
}
