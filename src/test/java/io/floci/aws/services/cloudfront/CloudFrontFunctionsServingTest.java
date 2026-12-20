package io.floci.aws.services.cloudfront;

import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.cloudfront.model.CloudFrontFunction;
import io.floci.aws.services.cloudfront.model.DefaultCacheBehavior;
import io.floci.aws.services.cloudfront.model.Distribution;
import io.floci.aws.services.cloudfront.model.DistributionConfig;
import io.floci.aws.services.cloudfront.model.DistributionTenant;
import io.floci.aws.services.cloudfront.model.Origin;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Serves distributions whose cache behaviors associate CloudFront Functions with the viewer-request
 * and viewer-response events. The runtime is a mock, so each test decides what the function
 * returns for the event it receives; the Node runtime itself has its own tests.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class CloudFrontFunctionsServingTest {

    private static final String REGION = "us-east-1";

    @Inject
    S3Service s3Service;

    @Inject
    CloudFrontService cloudFrontService;

    @Inject
    ObjectMapper objectMapper;

    @InjectMock
    CloudFrontFunctionsRuntime runtime;

    private HttpServer originServer;

    @BeforeEach
    void enableRuntime() {
        when(runtime.isEnabled()).thenReturn(true);
    }

    @AfterEach
    void stopOrigin() {
        if (originServer != null) {
            originServer.stop(0);
            originServer = null;
        }
    }

    @Test
    void viewerRequestFunctionReceivesTheEventAndItsUriDecidesTheObjectServed() {
        String suffix = suffix();
        String code = "function handler(event) { return event.request; } // " + suffix;
        String functionArn = publishedFunction("rewrite-" + suffix, code);
        String bucket = "cf-fn-" + suffix;
        s3Service.createBucket(bucket, REGION);
        putObject(bucket, "app.html", "APP-" + suffix);
        when(runtime.run(eq(code), any())).thenAnswer(invocation -> {
            ObjectNode request = (ObjectNode) ((JsonNode) invocation.getArgument(1)).path("request").deepCopy();
            request.put("uri", "/app.html");
            return request;
        });
        Distribution dist = createDistribution(bucket, associated(functionArn, "viewer-request"));
        String host = dist.getDomainName();

        given().header("Host", host).header("Cookie", "session=abc; theme=dark")
                .when().get("/agents/abc?tab=1&tab=2")
                .then().statusCode(200).body(equalTo("APP-" + suffix));

        ArgumentCaptor<Object> event = ArgumentCaptor.forClass(Object.class);
        verify(runtime).run(eq(code), event.capture());
        JsonNode sent = (JsonNode) event.getValue();
        assertEquals("1.0", sent.path("version").asString());
        assertEquals("viewer-request", sent.path("context").path("eventType").asString());
        assertEquals(dist.getId(), sent.path("context").path("distributionId").asString());
        assertEquals(host, sent.path("context").path("distributionDomainName").asString());
        assertFalse(sent.path("context").has("endpoint"));
        assertEquals("GET", sent.path("request").path("method").asString());
        assertEquals("/agents/abc", sent.path("request").path("uri").asString());
        assertEquals(host, sent.path("request").path("headers").path("host").path("value").asString());
        assertEquals("1", sent.path("request").path("querystring").path("tab").path("value").asString());
        assertEquals("2", sent.path("request").path("querystring").path("tab").path("multiValue").get(1)
                .path("value").asString());
        assertEquals("abc", sent.path("request").path("cookies").path("session").path("value").asString());
        assertEquals("dark", sent.path("request").path("cookies").path("theme").path("value").asString());
    }

    @Test
    void viewerRequestFunctionResponseGoesToTheViewer() {
        String suffix = suffix();
        String code = "function handler(event) { return {}; } // " + suffix;
        String functionArn = publishedFunction("redirect-" + suffix, code);
        String bucket = "cf-fn-redirect-" + suffix;
        s3Service.createBucket(bucket, REGION);
        when(runtime.run(eq(code), any())).thenAnswer(invocation -> objectMapper.readTree("""
                {"statusCode":301,"statusDescription":"Moved Permanently",
                 "headers":{"location":{"value":"https://example.com/agents"}},
                 "cookies":{"a":{"value":"1","attributes":"Path=/"},"b":{"value":"2"}},
                 "body":{"encoding":"base64","data":"bW92ZWQ="}}
                """));
        String host = createDistribution(bucket, associated(functionArn, "viewer-request")).getDomainName();

        Response response = given().redirects().follow(false).header("Host", host).when().get("/agents");

        assertEquals(301, response.statusCode());
        assertEquals("https://example.com/agents", response.header("Location"));
        assertEquals(List.of("a=1; Path=/", "b=2"), response.headers().getValues("Set-Cookie"));
        assertEquals("moved", response.body().asString());
    }

    @Test
    void viewerResponseFunctionEditsTheStatusAndHeadersOfTheOriginResponse() {
        String suffix = suffix();
        String code = "function handler(event) { return event.response; } // " + suffix;
        String functionArn = publishedFunction("headers-" + suffix, code);
        String bucket = "cf-fn-response-" + suffix;
        s3Service.createBucket(bucket, REGION);
        putObject(bucket, "index.html", "INDEX-" + suffix);
        when(runtime.run(eq(code), any())).thenAnswer(invocation -> {
            JsonNode event = invocation.getArgument(1);
            ObjectNode response = (ObjectNode) event.path("response").deepCopy();
            response.put("statusCode", 203);
            ((ObjectNode) response.path("headers")).putObject("x-served-for")
                    .put("value", event.path("request").path("uri").asString());
            ((ObjectNode) response.path("cookies")).putObject("seen").put("value", "yes");
            return response;
        });
        String host = createDistribution(bucket, associated(functionArn, "viewer-response")).getDomainName();

        given().header("Host", host).when().get("/index.html")
                .then().statusCode(203)
                .header("x-served-for", equalTo("/index.html"))
                .header("Set-Cookie", equalTo("seen=yes"))
                .header("Content-Type", equalTo("text/plain"))
                .body(equalTo("INDEX-" + suffix));

        ArgumentCaptor<Object> event = ArgumentCaptor.forClass(Object.class);
        verify(runtime).run(eq(code), event.capture());
        JsonNode sent = (JsonNode) event.getValue();
        assertEquals("viewer-response", sent.path("context").path("eventType").asString());
        assertEquals(200, sent.path("response").path("statusCode").asInt());
        assertEquals("text/plain", sent.path("response").path("headers").path("content-type").path("value").asString());
    }

    @Test
    void failingFunctionAnswers503AndAnInvalidResultAnswers502() {
        String suffix = suffix();
        String failing = "function handler(event) { throw new Error('boom'); } // " + suffix;
        String invalid = "function handler(event) { return 1; } // " + suffix;
        String bucket = "cf-fn-failing-" + suffix;
        s3Service.createBucket(bucket, REGION);
        when(runtime.run(eq(failing), any())).thenThrow(new CloudFrontFunctionException("boom"));
        when(runtime.run(eq(invalid), any())).thenAnswer(invocation -> objectMapper.readTree("1"));
        String failingHost = createDistribution(bucket,
                associated(publishedFunction("failing-" + suffix, failing), "viewer-request")).getDomainName();
        String invalidHost = createDistribution(bucket,
                associated(publishedFunction("invalid-" + suffix, invalid), "viewer-request")).getDomainName();

        given().header("Host", failingHost).when().get("/")
                .then().statusCode(503).body(equalTo(CloudFrontFunctionInvoker.EXECUTION_ERROR));
        given().header("Host", invalidHost).when().get("/")
                .then().statusCode(502).body(equalTo(CloudFrontFunctionInvoker.VALIDATION_ERROR));
    }

    @Test
    void theLiveStageOfTheFunctionIsTheCodeThatRuns() {
        String suffix = suffix();
        String name = "staged-" + suffix;
        String live = "function handler(event) { return event.request; } // live " + suffix;
        String functionArn = publishedFunction(name, live);
        CloudFrontFunction development = new CloudFrontFunction();
        development.setRuntime("cloudfront-js-2.0");
        development.setFunctionCode(encoded("// development " + suffix));
        cloudFrontService.updateFunction(name, cloudFrontService.describeFunction(name, "DEVELOPMENT").getEtag(),
                development);
        String bucket = "cf-fn-live-" + suffix;
        s3Service.createBucket(bucket, REGION);
        putObject(bucket, "index.html", "INDEX-" + suffix);
        when(runtime.run(anyString(), any())).thenAnswer(invocation -> ((JsonNode) invocation.getArgument(1))
                .path("request"));
        String host = createDistribution(bucket, associated(functionArn, "viewer-request")).getDomainName();

        given().header("Host", host).when().get("/index.html").then().statusCode(200);

        verify(runtime).run(eq(live), any());
    }

    @Test
    void functionOfAnotherAccountAnswers503() {
        String suffix = suffix();
        String name = "shared-" + suffix;
        String code = "function handler(event) { return event.request; } // " + suffix;
        publishedFunction(name, code);
        String foreignArn = "arn:aws:cloudfront::111111111111:function:" + name;
        String bucket = "cf-fn-foreign-" + suffix;
        s3Service.createBucket(bucket, REGION);
        putObject(bucket, "index.html", "INDEX-" + suffix);
        when(runtime.run(eq(code), any())).thenAnswer(invocation -> ((JsonNode) invocation.getArgument(1))
                .path("request"));
        String host = createDistribution(bucket, associated(foreignArn, "viewer-request")).getDomainName();

        given().header("Host", host).when().get("/index.html")
                .then().statusCode(503).body(equalTo(CloudFrontFunctionInvoker.EXECUTION_ERROR));
        verify(runtime, never()).run(eq(code), any());
    }

    @Test
    void distributionRunsTheLiveFunctionOfItsOwnAccountRegardlessOfTheCallerAccount() throws IOException {
        String suffix = suffix();
        String name = "account-bound-" + suffix;
        String codeA = "function handler(event) { return event.request; } // a " + suffix;
        String codeB = "function handler(event) { return event.request; } // b " + suffix;
        String functionArnA = publishedFunction(name, codeA);
        String functionArnB = publishedFunctionInAccount("111111111111", name, codeB);
        assertTrue(functionArnA.startsWith("arn:aws:cloudfront::000000000000:function/"), functionArnA);
        assertTrue(functionArnB.startsWith("arn:aws:cloudfront::111111111111:function/"), functionArnB);
        startOrigin(exchange -> {
            byte[] body = "OK".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            } finally {
                exchange.close();
            }
        });
        when(runtime.run(eq(codeA), any())).thenAnswer(invocation -> ((JsonNode) invocation.getArgument(1))
                .path("request"));
        when(runtime.run(eq(codeB), any())).thenAnswer(invocation -> ((JsonNode) invocation.getArgument(1))
                .path("request"));
        Distribution dist = createCustomOriginDistribution(associated(functionArnA, "viewer-request"));
        assertEquals("arn:aws:cloudfront::000000000000:distribution/" + dist.getId(), dist.getArn());

        given().header("Host", dist.getDomainName())
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=111111111111/20261020/us-east-1/"
                        + "cloudfront/aws4_request, SignedHeaders=host, Signature=local-signature")
                .when().get("/").then().statusCode(200).body(equalTo("OK"));

        verify(runtime).run(eq(codeA), any());
        verify(runtime, never()).run(eq(codeB), any());
    }

    @Test
    void viewerResponseBodyReplacesOrKeepsTheOriginBody() throws IOException {
        String suffix = suffix();
        String code = "function handler(event) { return event.response; } // body " + suffix;
        String functionArn = publishedFunction("body-" + suffix, code);
        String originBody = "ORIGIN-" + suffix;
        startOrigin(exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/plain");
            byte[] body = originBody.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            } finally {
                exchange.close();
            }
        });
        String textBody = "TEXT-" + suffix;
        String objectBody = "OBJECT-" + suffix;
        byte[] binaryBody = {0, 1, 2, (byte) 0x80, (byte) 0xff};
        when(runtime.run(eq(code), any())).thenAnswer(invocation -> {
            JsonNode event = invocation.getArgument(1);
            ObjectNode response = (ObjectNode) event.path("response").deepCopy();
            String uri = event.path("request").path("uri").asString();
            if ("/empty".equals(uri)) {
                response.put("body", "");
            } else if ("/text".equals(uri)) {
                response.put("body", textBody);
            } else if ("/object".equals(uri)) {
                ObjectNode body = response.putObject("body");
                body.put("encoding", "text");
                body.put("data", objectBody);
            } else if ("/base64".equals(uri)) {
                ObjectNode body = response.putObject("body");
                body.put("encoding", "base64");
                body.put("data", Base64.getEncoder().encodeToString(binaryBody));
            }
            return response;
        });
        Distribution dist = createCustomOriginDistribution(associated(functionArn, "viewer-response"));
        String host = dist.getDomainName();

        Response kept = given().header("Host", host).when().get("/keep");
        assertEquals(200, kept.statusCode());
        assertEquals(originBody, kept.asString());
        assertEquals(String.valueOf(originBody.getBytes(StandardCharsets.UTF_8).length),
                kept.header("Content-Length"));

        Response empty = given().header("Host", host).when().get("/empty");
        assertEquals(200, empty.statusCode());
        assertEquals("", empty.asString());
        assertEquals("0", empty.header("Content-Length"));

        Response text = given().header("Host", host).when().get("/text");
        assertEquals(200, text.statusCode());
        assertEquals(textBody, text.asString());
        assertEquals(String.valueOf(textBody.getBytes(StandardCharsets.UTF_8).length),
                text.header("Content-Length"));

        Response object = given().header("Host", host).when().get("/object");
        assertEquals(200, object.statusCode());
        assertEquals(objectBody, object.asString());
        assertEquals(String.valueOf(objectBody.getBytes(StandardCharsets.UTF_8).length),
                object.header("Content-Length"));

        Response base64 = given().header("Host", host).when().get("/base64");
        assertEquals(200, base64.statusCode());
        assertArrayEquals(binaryBody, base64.asByteArray());
        assertEquals(String.valueOf(binaryBody.length), base64.header("Content-Length"));
    }

    @Test
    void viewerRequestReadOnlyAndDisallowedHeaderEditsAnswer502() {
        String suffix = suffix();
        String hostEdit = "function handler(event) { return event.request; } // host " + suffix;
        String disallowed = "function handler(event) { return event.request; } // disallowed " + suffix;
        String bucket = "cf-fn-request-headers-" + suffix;
        s3Service.createBucket(bucket, REGION);
        putObject(bucket, "index.html", "INDEX-" + suffix);
        when(runtime.run(eq(hostEdit), any())).thenAnswer(invocation -> {
            ObjectNode request = (ObjectNode) ((JsonNode) invocation.getArgument(1)).path("request").deepCopy();
            ((ObjectNode) request.path("headers").path("host")).put("value", "other.example.com");
            return request;
        });
        when(runtime.run(eq(disallowed), any())).thenAnswer(invocation -> {
            ObjectNode request = (ObjectNode) ((JsonNode) invocation.getArgument(1)).path("request").deepCopy();
            ((ObjectNode) request.path("headers")).putObject("connection").put("value", "close");
            return request;
        });
        String hostEditHost = createDistribution(bucket,
                associated(publishedFunction("host-edit-" + suffix, hostEdit), "viewer-request")).getDomainName();
        String disallowedHost = createDistribution(bucket,
                associated(publishedFunction("disallowed-" + suffix, disallowed), "viewer-request")).getDomainName();

        given().header("Host", hostEditHost).when().get("/index.html")
                .then().statusCode(502).body(equalTo(CloudFrontFunctionInvoker.VALIDATION_ERROR));
        given().header("Host", disallowedHost).when().get("/index.html")
                .then().statusCode(502).body(equalTo(CloudFrontFunctionInvoker.VALIDATION_ERROR));
    }

    @Test
    void viewerResponseReadOnlyAndDisallowedHeaderEditsAnswer502() throws IOException {
        String suffix = suffix();
        String code = "function handler(event) { return event.response; } // response headers " + suffix;
        String functionArn = publishedFunction("response-headers-" + suffix, code);
        startOrigin(exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/plain");
            exchange.getResponseHeaders().add("Warning", "199 origin");
            exchange.getResponseHeaders().add("Via", "1.1 origin");
            byte[] body = "OK".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            } finally {
                exchange.close();
            }
        });
        when(runtime.run(eq(code), any())).thenAnswer(invocation -> {
            JsonNode event = invocation.getArgument(1);
            ObjectNode response = (ObjectNode) event.path("response").deepCopy();
            String uri = event.path("request").path("uri").asString();
            if ("/disallowed".equals(uri)) {
                ((ObjectNode) response.path("headers")).putObject("x-cache").put("value", "Hit from elsewhere");
            } else if ("/read-only".equals(uri)) {
                ((ObjectNode) response.path("headers").path("warning")).put("value", "200 changed");
            }
            return response;
        });
        Distribution dist = createCustomOriginDistribution(associated(functionArn, "viewer-response"));
        String host = dist.getDomainName();

        given().header("Host", host).when().get("/keep").then().statusCode(200);
        given().header("Host", host).when().get("/disallowed")
                .then().statusCode(502).body(equalTo(CloudFrontFunctionInvoker.VALIDATION_ERROR));
        given().header("Host", host).when().get("/read-only")
                .then().statusCode(502).body(equalTo(CloudFrontFunctionInvoker.VALIDATION_ERROR));
    }

    @Test
    void multiTenantDistributionEventContextCarriesEndpoint() throws IOException {
        String suffix = suffix();
        String code = "function handler(event) { return event.request; } // tenant " + suffix;
        String functionArn = publishedFunction("tenant-" + suffix, code);
        startOrigin(exchange -> {
            byte[] body = "OK".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            } finally {
                exchange.close();
            }
        });
        Origin origin = new Origin();
        origin.setId("content");
        origin.setDomainName("127.0.0.1");
        Map<String, Object> customOriginConfig = new LinkedHashMap<>();
        customOriginConfig.put("HTTPPort", String.valueOf(originServer.getAddress().getPort()));
        customOriginConfig.put("HTTPSPort", "443");
        customOriginConfig.put("OriginProtocolPolicy", "http-only");
        origin.setCustomOriginConfig(customOriginConfig);
        DistributionConfig cfg = new DistributionConfig();
        cfg.setEnabled(true);
        cfg.setConnectionMode("tenant-only");
        cfg.setOrigins(List.of(origin));
        cfg.setDefaultCacheBehavior(associated(functionArn, "viewer-request"));
        Distribution parent = new Distribution();
        parent.setConfig(cfg);
        Distribution stored = cloudFrontService.createDistribution(parent, Map.of());
        String domain = "tenant-" + suffix + ".example.com";
        DistributionTenant tenant = cloudFrontService.createDistributionTenant(stored.getId(), "t-" + suffix,
                List.of(domain), Map.of(), null, null, null, null);
        String routingEndpoint = cloudFrontService.getConnectionGroup(tenant.getConnectionGroupId())
                .getRoutingEndpoint();
        when(runtime.run(eq(code), any())).thenAnswer(invocation -> ((JsonNode) invocation.getArgument(1))
                .path("request"));

        given().header("Host", domain).when().get("/").then().statusCode(200);

        ArgumentCaptor<Object> event = ArgumentCaptor.forClass(Object.class);
        verify(runtime).run(eq(code), event.capture());
        JsonNode context = ((JsonNode) event.getValue()).path("context");
        assertEquals(routingEndpoint, context.path("endpoint").asString());
        assertFalse(context.has("distributionDomainName"));
        assertEquals(stored.getId(), context.path("distributionId").asString());
        assertEquals("viewer-request", context.path("eventType").asString());
    }

    @Test
    void viewerResponseFunctionDoesNotRunForAnOriginError() {
        String suffix = suffix();
        String code = "function handler(event) { return event.response; } // " + suffix;
        String functionArn = publishedFunction("origin-error-" + suffix, code);
        String bucket = "cf-fn-origin-error-" + suffix;
        s3Service.createBucket(bucket, REGION);
        putObject(bucket, "index.html", "INDEX-" + suffix);
        when(runtime.run(eq(code), any())).thenAnswer(invocation -> {
            ObjectNode response = (ObjectNode) ((JsonNode) invocation.getArgument(1)).path("response").deepCopy();
            ((ObjectNode) response.path("headers")).putObject("x-from-function").put("value", "yes");
            return response;
        });
        String host = createDistribution(bucket, associated(functionArn, "viewer-response")).getDomainName();

        given().header("Host", host).when().get("/missing")
                .then().statusCode(404).header("x-from-function", nullValue());
        verify(runtime, never()).run(eq(code), any());
    }

    @Test
    void viewerResponseFunctionDoesNotRunForACustomErrorPage() {
        String suffix = suffix();
        String code = "function handler(event) { return event.response; } // " + suffix;
        String functionArn = publishedFunction("custom-error-" + suffix, code);
        String bucket = "cf-fn-custom-error-" + suffix;
        s3Service.createBucket(bucket, REGION);
        putObject(bucket, "index.html", "INDEX-" + suffix);
        when(runtime.run(eq(code), any())).thenAnswer(invocation -> {
            ObjectNode response = (ObjectNode) ((JsonNode) invocation.getArgument(1)).path("response").deepCopy();
            ((ObjectNode) response.path("headers")).putObject("x-from-function").put("value", "yes");
            return response;
        });
        Distribution dist = createDistribution(bucket, associated(functionArn, "viewer-response"),
                List.of(customError(404, 200, "/index.html")));

        given().header("Host", dist.getDomainName()).when().get("/missing")
                .then().statusCode(200).header("x-from-function", nullValue())
                .body(equalTo("INDEX-" + suffix));
        verify(runtime, never()).run(eq(code), any());
    }

    @Test
    void stringStatusCodeAndEmptyRequestResultAnswer502() {
        String suffix = suffix();
        String stringStatus = "function handler(event) { return { statusCode: '301' }; } // " + suffix;
        String empty = "function handler(event) { return {}; } // " + suffix;
        String bucket = "cf-fn-invalid-shape-" + suffix;
        s3Service.createBucket(bucket, REGION);
        putObject(bucket, "index.html", "INDEX-" + suffix);
        when(runtime.run(eq(stringStatus), any())).thenAnswer(invocation -> objectMapper.readTree("""
                {"statusCode":"301","headers":{"location":{"value":"/other"}}}
                """));
        when(runtime.run(eq(empty), any())).thenAnswer(invocation -> objectMapper.readTree("{}"));
        String stringHost = createDistribution(bucket,
                associated(publishedFunction("string-status-" + suffix, stringStatus), "viewer-request"))
                .getDomainName();
        String emptyHost = createDistribution(bucket,
                associated(publishedFunction("empty-" + suffix, empty), "viewer-request")).getDomainName();

        given().header("Host", stringHost).when().get("/index.html")
                .then().statusCode(502).body(equalTo(CloudFrontFunctionInvoker.VALIDATION_ERROR));
        given().header("Host", emptyHost).when().get("/index.html")
                .then().statusCode(502).body(equalTo(CloudFrontFunctionInvoker.VALIDATION_ERROR));
    }

    @Test
    void stringStatusCodeFromViewerResponseAnswers502() {
        String suffix = suffix();
        String code = "function handler(event) { return event.response; } // " + suffix;
        String functionArn = publishedFunction("response-status-" + suffix, code);
        String bucket = "cf-fn-response-status-" + suffix;
        s3Service.createBucket(bucket, REGION);
        putObject(bucket, "index.html", "INDEX-" + suffix);
        when(runtime.run(eq(code), any())).thenAnswer(invocation -> objectMapper.readTree("""
                {"statusCode":"203","headers":{},"cookies":{}}
                """));
        Distribution dist = createDistribution(bucket, associated(functionArn, "viewer-response"));

        given().header("Host", dist.getDomainName()).when().get("/index.html")
                .then().statusCode(502).body(equalTo(CloudFrontFunctionInvoker.VALIDATION_ERROR));
    }

    @Test
    void viewerRequestValueAndMultiValueEditsFollowCloudFrontRules() throws IOException {
        String suffix = suffix();
        String code = "function handler(event) { return event.request; } // " + suffix;
        String functionArn = publishedFunction("request-multi-" + suffix, code);
        AtomicReference<String> receivedQuery = new AtomicReference<>();
        startOrigin(exchange -> {
            receivedQuery.set(exchange.getRequestURI().getRawQuery());
            byte[] body = "OK".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            } finally {
                exchange.close();
            }
        });
        when(runtime.run(eq(code), any())).thenAnswer(invocation -> {
            ObjectNode event = (ObjectNode) ((JsonNode) invocation.getArgument(1)).deepCopy();
            ObjectNode request = (ObjectNode) event.path("request");
            ObjectNode parameter = (ObjectNode) request.path("querystring").path("a");
            if ("/edit-value".equals(request.path("uri").asString())) {
                parameter.put("value", "edited");
            } else {
                ((ObjectNode) parameter.path("multiValue").get(0)).put("value", "first");
                parameter.put("value", "ignored");
            }
            return request;
        });
        DefaultCacheBehavior behavior = associated(functionArn, "viewer-request");
        behavior.setForwardedValues(Map.of("QueryString", true));
        Distribution dist = createCustomOriginDistribution(behavior);
        String host = dist.getDomainName();

        given().header("Host", host).queryParam("a", "1", "2")
                .when().get("/edit-value").then().statusCode(200);
        assertEquals("a=edited&a=2", receivedQuery.get());
        given().header("Host", host).queryParam("a", "1", "2")
                .when().get("/edit-multi").then().statusCode(200);
        assertEquals("a=first&a=2", receivedQuery.get());

        ArgumentCaptor<Object> event = ArgumentCaptor.forClass(Object.class);
        verify(runtime, times(2)).run(eq(code), event.capture());
        JsonNode sent = (JsonNode) event.getAllValues().get(0);
        assertEquals("1", sent.path("request").path("querystring").path("a").path("value").asString());
        assertEquals("2", sent.path("request").path("querystring").path("a").path("multiValue").get(1)
                .path("value").asString());
    }

    @Test
    void viewerResponseValueAndMultiValueHeaderEditsFollowCloudFrontRules() throws IOException {
        String suffix = suffix();
        String code = "function handler(event) { return event.response; } // " + suffix;
        String functionArn = publishedFunction("response-multi-" + suffix, code);
        startOrigin(exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/plain");
            exchange.getResponseHeaders().add("x-multi", "one");
            exchange.getResponseHeaders().add("x-multi", "two");
            byte[] body = "OK".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            } finally {
                exchange.close();
            }
        });
        when(runtime.run(eq(code), any())).thenAnswer(invocation -> {
            ObjectNode event = (ObjectNode) ((JsonNode) invocation.getArgument(1)).deepCopy();
            ObjectNode response = (ObjectNode) event.path("response");
            ObjectNode header = (ObjectNode) response.path("headers").path("x-multi");
            if ("/value".equals(event.path("request").path("uri").asString())) {
                header.put("value", "edited");
            } else {
                ((ObjectNode) header.path("multiValue").get(0)).put("value", "first");
                header.put("value", "ignored");
            }
            return response;
        });
        Distribution dist = createCustomOriginDistribution(associated(functionArn, "viewer-response"));
        String host = dist.getDomainName();

        Response valueResponse = given().header("Host", host).when().get("/value");
        assertEquals(200, valueResponse.statusCode());
        assertEquals(List.of("edited", "two"), valueResponse.headers().getValues("x-multi"));
        Response multiResponse = given().header("Host", host).when().get("/multi");
        assertEquals(List.of("first", "two"), multiResponse.headers().getValues("x-multi"));

        ArgumentCaptor<Object> event = ArgumentCaptor.forClass(Object.class);
        verify(runtime, times(2)).run(eq(code), event.capture());
        JsonNode sent = (JsonNode) event.getAllValues().get(0);
        assertEquals("one", sent.path("response").path("headers").path("x-multi").path("value").asString());
        assertEquals("two", sent.path("response").path("headers").path("x-multi").path("multiValue").get(1)
                .path("value").asString());
    }

    @Test
    void repeatedSetCookieNamesBecomeMultiValueAndKeepBothHeaders() throws IOException {
        String suffix = suffix();
        String code = "function handler(event) { return event.response; } // " + suffix;
        String functionArn = publishedFunction("cookies-" + suffix, code);
        startOrigin(exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/plain");
            exchange.getResponseHeaders().add("Set-Cookie", "sid=one; Path=/");
            exchange.getResponseHeaders().add("Set-Cookie", "sid=two; Path=/admin");
            byte[] body = "OK".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            } finally {
                exchange.close();
            }
        });
        when(runtime.run(eq(code), any())).thenAnswer(invocation -> {
            ObjectNode event = (ObjectNode) ((JsonNode) invocation.getArgument(1)).deepCopy();
            if ("/edit".equals(event.path("request").path("uri").asString())) {
                ((ObjectNode) event.path("response").path("cookies").path("sid")).put("value", "changed");
            }
            return event.path("response");
        });
        Distribution dist = createCustomOriginDistribution(associated(functionArn, "viewer-response"));
        String host = dist.getDomainName();

        Response unchanged = given().header("Host", host).when().get("/");
        assertEquals(200, unchanged.statusCode());
        assertEquals(List.of("sid=one; Path=/", "sid=two; Path=/admin"),
                unchanged.headers().getValues("Set-Cookie"));
        Response edited = given().header("Host", host).when().get("/edit");
        assertEquals(List.of("sid=changed; Path=/", "sid=two; Path=/admin"),
                edited.headers().getValues("Set-Cookie"));

        ArgumentCaptor<Object> event = ArgumentCaptor.forClass(Object.class);
        verify(runtime, times(2)).run(eq(code), event.capture());
        JsonNode sentCookie = ((JsonNode) event.getAllValues().get(0))
                .path("response").path("cookies").path("sid");
        assertEquals("one", sentCookie.path("value").asString());
        assertEquals("Path=/", sentCookie.path("attributes").asString());
        JsonNode multi = sentCookie.path("multiValue");
        assertEquals(2, multi.size());
        assertEquals("one", multi.get(0).path("value").asString());
        assertEquals("Path=/", multi.get(0).path("attributes").asString());
        assertEquals("two", multi.get(1).path("value").asString());
        assertEquals("Path=/admin", multi.get(1).path("attributes").asString());
    }

    @Test
    void viewerRequestAndViewerResponseShareOneRequestId() {
        String suffix = suffix();
        String requestCode = "function handler(event) { return event.request; } // req " + suffix;
        String responseCode = "function handler(event) { return event.response; } // resp " + suffix;
        String requestArn = publishedFunction("request-id-req-" + suffix, requestCode);
        String responseArn = publishedFunction("request-id-resp-" + suffix, responseCode);
        String bucket = "cf-fn-request-id-" + suffix;
        s3Service.createBucket(bucket, REGION);
        putObject(bucket, "index.html", "INDEX-" + suffix);
        when(runtime.run(eq(requestCode), any())).thenAnswer(invocation -> ((JsonNode) invocation.getArgument(1))
                .path("request"));
        when(runtime.run(eq(responseCode), any())).thenAnswer(invocation -> ((JsonNode) invocation.getArgument(1))
                .path("response"));
        DefaultCacheBehavior behavior = new DefaultCacheBehavior();
        behavior.setTargetOriginId("content");
        behavior.setViewerProtocolPolicy("allow-all");
        behavior.setFunctionAssociations(List.of(
                association(requestArn, "viewer-request"),
                association(responseArn, "viewer-response")));
        Distribution dist = createDistribution(bucket, behavior);

        given().header("Host", dist.getDomainName()).when().get("/index.html").then().statusCode(200);

        ArgumentCaptor<Object> requestEvent = ArgumentCaptor.forClass(Object.class);
        verify(runtime).run(eq(requestCode), requestEvent.capture());
        ArgumentCaptor<Object> responseEvent = ArgumentCaptor.forClass(Object.class);
        verify(runtime).run(eq(responseCode), responseEvent.capture());
        JsonNode sentRequest = (JsonNode) requestEvent.getValue();
        JsonNode sentResponse = (JsonNode) responseEvent.getValue();
        String requestEventId = sentRequest.path("context").path("requestId").asString();
        String responseEventId = sentResponse.path("context").path("requestId").asString();
        assertFalse(requestEventId.isBlank());
        assertEquals(requestEventId, responseEventId);
        assertEquals("viewer-request", sentRequest.path("context").path("eventType").asString());
        assertEquals("viewer-response", sentResponse.path("context").path("eventType").asString());
    }

    private String publishedFunction(String name, String code) {
        CloudFrontFunction function = new CloudFrontFunction();
        function.setName(name);
        function.setRuntime("cloudfront-js-2.0");
        function.setFunctionCode(encoded(code));
        CloudFrontFunction created = cloudFrontService.createFunction(function);
        cloudFrontService.publishFunction(name, created.getEtag());
        return cloudFrontService.functionArn(name);
    }

    private String publishedFunctionInAccount(String account, String name, String code) {
        return RequestScopes.callAs(account, () -> {
            CloudFrontFunction function = new CloudFrontFunction();
            function.setName(name);
            function.setRuntime("cloudfront-js-2.0");
            function.setFunctionCode(encoded(code));
            CloudFrontFunction created = cloudFrontService.createFunction(function);
            cloudFrontService.publishFunction(name, created.getEtag());
            return cloudFrontService.functionArn(name);
        });
    }

    private static String encoded(String code) {
        return Base64.getEncoder().encodeToString(code.getBytes(StandardCharsets.UTF_8));
    }

    private static DefaultCacheBehavior associated(String functionArn, String eventType) {
        DefaultCacheBehavior behavior = new DefaultCacheBehavior();
        behavior.setTargetOriginId("content");
        behavior.setViewerProtocolPolicy("allow-all");
        behavior.setFunctionAssociations(List.of(association(functionArn, eventType)));
        return behavior;
    }

    private static Map<String, String> association(String functionArn, String eventType) {
        Map<String, String> association = new LinkedHashMap<>();
        association.put("FunctionARN", functionArn);
        association.put("EventType", eventType);
        return association;
    }

    private Distribution createDistribution(String bucket, DefaultCacheBehavior defaultBehavior) {
        return createDistribution(bucket, defaultBehavior, List.of());
    }

    private Distribution createDistribution(String bucket, DefaultCacheBehavior defaultBehavior,
                                            List<Map<String, Object>> customErrors) {
        DistributionConfig cfg = new DistributionConfig();
        cfg.setEnabled(true);
        cfg.setDefaultRootObject("index.html");
        Origin origin = new Origin();
        origin.setId("content");
        origin.setDomainName(bucket + ".s3." + REGION + ".amazonaws.com");
        origin.setS3OriginConfig(new LinkedHashMap<>(Map.of("OriginAccessIdentity", "")));
        cfg.setOrigins(List.of(origin));
        cfg.setDefaultCacheBehavior(defaultBehavior);
        if (!customErrors.isEmpty()) {
            cfg.setCustomErrorResponses(customErrors);
        }
        Distribution dist = new Distribution();
        dist.setConfig(cfg);
        return cloudFrontService.createDistribution(dist, Map.of());
    }

    private Distribution createCustomOriginDistribution(DefaultCacheBehavior defaultBehavior) {
        Origin origin = new Origin();
        origin.setId("content");
        origin.setDomainName("127.0.0.1");
        Map<String, Object> customOriginConfig = new LinkedHashMap<>();
        customOriginConfig.put("HTTPPort", String.valueOf(originServer.getAddress().getPort()));
        customOriginConfig.put("HTTPSPort", "443");
        customOriginConfig.put("OriginProtocolPolicy", "http-only");
        origin.setCustomOriginConfig(customOriginConfig);
        DistributionConfig cfg = new DistributionConfig();
        cfg.setEnabled(true);
        cfg.setOrigins(List.of(origin));
        cfg.setDefaultCacheBehavior(defaultBehavior);
        Distribution dist = new Distribution();
        dist.setConfig(cfg);
        return cloudFrontService.createDistribution(dist, Map.of());
    }

    private void startOrigin(HttpHandler handler) throws IOException {
        originServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        originServer.createContext("/", handler);
        originServer.start();
    }

    private static Map<String, Object> customError(int errorCode, int responseCode, String pagePath) {
        Map<String, Object> cer = new LinkedHashMap<>();
        cer.put("ErrorCode", String.valueOf(errorCode));
        cer.put("ResponseCode", String.valueOf(responseCode));
        cer.put("ResponsePagePath", pagePath);
        return cer;
    }

    private void putObject(String bucket, String key, String body) {
        s3Service.putObject(bucket, key, body.getBytes(StandardCharsets.UTF_8), "text/plain", Map.of());
    }

    private static String suffix() {
        return Long.toString(System.nanoTime(), 36);
    }
}
