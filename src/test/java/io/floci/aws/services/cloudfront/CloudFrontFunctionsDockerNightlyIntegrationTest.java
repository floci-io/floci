package io.floci.aws.services.cloudfront;

import io.floci.aws.services.cloudfront.model.CloudFrontFunction;
import io.floci.aws.services.cloudfront.model.DefaultCacheBehavior;
import io.floci.aws.services.cloudfront.model.Distribution;
import io.floci.aws.services.cloudfront.model.DistributionConfig;
import io.floci.aws.services.cloudfront.model.Origin;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.SidecarContainersProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs real {@code cloudfront-js-2.0} functions in the Node sidecar, the way a distribution's
 * viewer requests and responses reach them. Needs Docker for the sidecar.
 */
@QuarkusTest
@TestProfile(SidecarContainersProfile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class CloudFrontFunctionsDockerNightlyIntegrationTest {

    private static final String REGION = "us-east-1";

    private static final String ROUTING = """
            var APP_ROUTES = ['/agents', '/settings'];
            var PRIMARY_HOST = '{{primary}}';

            function handler(event) {
              var request = event.request;
              var host = request.headers.host && request.headers.host.value;
              if (host === 'www.' + PRIMARY_HOST) {
                return {
                  statusCode: 301,
                  statusDescription: 'Moved Permanently',
                  headers: { location: { value: 'https://' + PRIMARY_HOST + request.uri + queryString(request) } },
                };
              }
              var last = request.uri.substring(request.uri.lastIndexOf('/') + 1);
              if (last.indexOf('.') !== -1) return request;
              for (var i = 0; i < APP_ROUTES.length; i++) {
                if (request.uri === APP_ROUTES[i] || request.uri.indexOf(APP_ROUTES[i] + '/') === 0) {
                  request.uri = '/app.html';
                }
              }
              return request;
            }

            function queryString(request) {
              var qs = request.querystring;
              var pairs = [];
              for (var key in qs) {
                if (qs[key].multiValue) {
                  for (var i = 0; i < qs[key].multiValue.length; i++) {
                    pairs.push(encodeURIComponent(key) + '=' + encodeURIComponent(qs[key].multiValue[i].value));
                  }
                } else {
                  pairs.push(encodeURIComponent(key) + '=' + encodeURIComponent(qs[key].value));
                }
              }
              return pairs.length ? '?' + pairs.join('&') : '';
            }
            """;

    private static final String SECURITY_HEADERS = """
            async function handler(event) {
              var crypto = require('crypto');
              var response = event.response;
              response.headers['x-content-type-options'] = { value: 'nosniff' };
              response.headers['x-uri-digest'] = {
                value: crypto.createHash('sha256').update(event.request.uri).digest('hex').slice(0, 8),
              };
              return response;
            }
            """;

    @Inject
    S3Service s3Service;

    @Inject
    CloudFrontService cloudFrontService;

    @Test
    void viewerFunctionsRewriteRedirectAndEditTheResponse() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String bucket = "cf-fn-nightly-" + suffix;
        s3Service.createBucket(bucket, REGION);
        s3Service.putObject(bucket, "app.html", ("APP-" + suffix).getBytes(StandardCharsets.UTF_8),
                "text/html", Map.of());
        s3Service.putObject(bucket, "assets/app.js", ("JS-" + suffix).getBytes(StandardCharsets.UTF_8),
                "application/javascript", Map.of());
        String primary = suffix + ".example.com";

        DefaultCacheBehavior behavior = new DefaultCacheBehavior();
        behavior.setTargetOriginId("content");
        behavior.setViewerProtocolPolicy("allow-all");
        behavior.setFunctionAssociations(List.of(
                association(published("routing-" + suffix, ROUTING.replace("{{primary}}", primary)), "viewer-request"),
                association(published("headers-" + suffix, SECURITY_HEADERS), "viewer-response")));
        DistributionConfig cfg = new DistributionConfig();
        cfg.setEnabled(true);
        cfg.setAliases(List.of("www." + primary));
        Origin origin = new Origin();
        origin.setId("content");
        origin.setDomainName(bucket + ".s3." + REGION + ".amazonaws.com");
        origin.setS3OriginConfig(new LinkedHashMap<>(Map.of("OriginAccessIdentity", "")));
        cfg.setOrigins(List.of(origin));
        cfg.setDefaultCacheBehavior(behavior);
        Distribution dist = new Distribution();
        dist.setConfig(cfg);
        String host = cloudFrontService.createDistribution(dist, Map.of()).getDomainName();

        given().header("Host", host).when().get("/agents/abc")
                .then().statusCode(200)
                .header("x-content-type-options", equalTo("nosniff"))
                .body(equalTo("APP-" + suffix));
        given().header("Host", host).when().get("/assets/app.js")
                .then().statusCode(200).body(equalTo("JS-" + suffix));

        Response redirect = given().redirects().follow(false).header("Host", "www." + primary)
                .when().get("/settings?tab=a&tab=b");
        assertEquals(301, redirect.statusCode());
        assertEquals("https://" + primary + "/settings?tab=a&tab=b", redirect.header("Location"));
    }

    @Test
    void aFunctionPastTheDeadlineAnswers503AndTheSidecarKeepsServing() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String bucket = "cf-fn-deadline-" + suffix;
        s3Service.createBucket(bucket, REGION);
        s3Service.putObject(bucket, "index.html", ("INDEX-" + suffix).getBytes(StandardCharsets.UTF_8),
                "text/html", Map.of());
        DefaultCacheBehavior loopBehavior = new DefaultCacheBehavior();
        loopBehavior.setTargetOriginId("content");
        loopBehavior.setViewerProtocolPolicy("allow-all");
        loopBehavior.setFunctionAssociations(List.of(
                association(published("loop-" + suffix, "function handler(event) { while (true) {} }"),
                        "viewer-request")));
        DefaultCacheBehavior goodBehavior = new DefaultCacheBehavior();
        goodBehavior.setTargetOriginId("content");
        goodBehavior.setViewerProtocolPolicy("allow-all");
        goodBehavior.setFunctionAssociations(List.of(
                association(published("good-" + suffix, "function handler(event) { return event.request; }"),
                        "viewer-request")));
        String loopHost = createDistribution(bucket, loopBehavior).getDomainName();
        String goodHost = createDistribution(bucket, goodBehavior).getDomainName();

        long started = System.nanoTime();
        given().header("Host", loopHost).when().get("/index.html")
                .then().statusCode(503).body(equalTo(CloudFrontFunctionInvoker.EXECUTION_ERROR));
        long elapsedMillis = (System.nanoTime() - started) / 1_000_000;
        assertTrue(elapsedMillis < 10_000, "the deadline did not end the function in " + elapsedMillis + " ms");
        given().header("Host", goodHost).when().get("/index.html")
                .then().statusCode(200).body(equalTo("INDEX-" + suffix));
    }

    @Test
    void viewerResponseFunctionReplacesTheBodyAndRunsStrictWithRuntime20Globals() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String bucket = "cf-fn-body-" + suffix;
        s3Service.createBucket(bucket, REGION);
        s3Service.putObject(bucket, "index.html", ("ORIGIN-" + suffix).getBytes(StandardCharsets.UTF_8),
                "text/plain", Map.of());
        for (String key : List.of("text", "strict", "base64")) {
            s3Service.putObject(bucket, key, ("ORIGIN-" + suffix).getBytes(StandardCharsets.UTF_8),
                    "text/plain", Map.of());
        }
        String code = """
                function handler(event) {
                  var response = event.response;
                  if (event.request.uri === '/base64') {
                    response.body = { encoding: 'base64', data: 'AAECgP8=' };
                  } else if (event.request.uri === '/strict') {
                    var strict = false;
                    try {
                      undeclaredValue = 1;
                    } catch (error) {
                      strict = error.name === 'ReferenceError';
                    }
                    response.body = { encoding: 'text', data: strict ? 'STRICT' : 'SLOPPY' };
                  } else {
                    var decoded = atob('b2s=');
                    var encoded = new TextEncoder().encode(decoded);
                    response.body = { encoding: 'text', data: 'BODY-' + new TextDecoder().decode(encoded) };
                  }
                  return response;
                }
                """;
        DefaultCacheBehavior behavior = new DefaultCacheBehavior();
        behavior.setTargetOriginId("content");
        behavior.setViewerProtocolPolicy("allow-all");
        behavior.setFunctionAssociations(List.of(
                association(published("body-" + suffix, code), "viewer-response")));
        String host = createDistribution(bucket, behavior).getDomainName();

        given().header("Host", host).when().get("/text")
                .then().statusCode(200).body(equalTo("BODY-ok"));
        given().header("Host", host).when().get("/strict")
                .then().statusCode(200).body(equalTo("STRICT"));
        Response binary = given().header("Host", host).when().get("/base64");
        assertEquals(200, binary.statusCode());
        assertEquals("5", binary.header("Content-Length"));
        assertArrayEquals(new byte[] {0, 1, 2, (byte) 0x80, (byte) 0xff}, binary.asByteArray());
    }

    private Distribution createDistribution(String bucket, DefaultCacheBehavior behavior) {
        DistributionConfig cfg = new DistributionConfig();
        cfg.setEnabled(true);
        Origin origin = new Origin();
        origin.setId("content");
        origin.setDomainName(bucket + ".s3." + REGION + ".amazonaws.com");
        origin.setS3OriginConfig(new LinkedHashMap<>(Map.of("OriginAccessIdentity", "")));
        cfg.setOrigins(List.of(origin));
        cfg.setDefaultCacheBehavior(behavior);
        Distribution dist = new Distribution();
        dist.setConfig(cfg);
        return cloudFrontService.createDistribution(dist, Map.of());
    }

    private String published(String name, String code) {
        CloudFrontFunction function = new CloudFrontFunction();
        function.setName(name);
        function.setRuntime("cloudfront-js-2.0");
        function.setFunctionCode(Base64.getEncoder().encodeToString(code.getBytes(StandardCharsets.UTF_8)));
        CloudFrontFunction created = cloudFrontService.createFunction(function);
        cloudFrontService.publishFunction(name, created.getEtag());
        return cloudFrontService.functionArn(name);
    }

    private static Map<String, String> association(String functionArn, String eventType) {
        Map<String, String> association = new LinkedHashMap<>();
        association.put("FunctionARN", functionArn);
        association.put("EventType", eventType);
        return association;
    }
}
