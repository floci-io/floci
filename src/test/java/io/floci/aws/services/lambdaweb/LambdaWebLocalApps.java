package io.floci.aws.services.lambdaweb;

import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.lambdaweb.LambdaWebEnvironmentManager.Environment;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.InlineMocks;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.restassured.RestAssured;
import io.restassured.response.ValidatableResponse;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * Web Functions whose environment is a local HTTP server, for tests that send requests through the data plane
 * without Docker.
 */
public final class LambdaWebLocalApps {

    /** The name of the endpoint every function made here has. */
    public static final String ENDPOINT = "dev";

    private static final String BASE = "/2025-03-07";
    private static final String ACCOUNT = "000000000000";

    private LambdaWebLocalApps() {
    }

    /** A function made by {@link #create}: its name, its ARN, and its endpoint's domain. */
    public record LocalApp(String functionName, String functionArn, String domain) {
    }

    /**
     * Starts a local server that answers with {@code app}, has {@code environments} (the test's mock) hand it out as
     * every environment, and creates a function named {@code namePrefix} and a unique suffix, with a role and a code
     * bucket of its own, whose endpoint {@link #ENDPOINT} has {@code authType}. The control-plane calls are signed
     * with {@code authorization}; everything made is undone through {@code cleanup}, the function first.
     */
    public static LocalApp create(PartitionCleanup cleanup, LambdaWebEnvironmentManager environments,
            IamService iamService, S3Service s3Service, String authorization, String namePrefix, String authType,
            HttpHandler app) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", app);
        server.start();
        cleanup.register(() -> server.stop(0));
        Environment environment = InlineMocks.inlineMock(Environment.class);
        when(environment.host()).thenReturn("127.0.0.1");
        when(environment.port()).thenReturn(server.getAddress().getPort());
        when(environment.logStream()).thenReturn("stream");
        when(environments.acquire(anyString(), anyString(), any(), anyString(), any(), any()))
                .thenReturn(environment);

        String functionName = namePrefix + Long.toString(System.nanoTime(), 36);
        String bucket = "web-code-" + functionName;
        String role = "arn:aws:iam::" + ACCOUNT + ":role/" + functionName;
        LambdaWebRoles.trustLambda(iamService, role);
        cleanup.register(() -> iamService.deleteRole(functionName));
        LambdaWebCodeBuckets.create(s3Service, bucket);
        cleanup.register(() -> s3Service.deleteBucket(bucket));
        s3Service.putObject(bucket, "app.zip", LambdaCodeFixtures.nodeJsZip(""), "application/zip", Map.of());
        cleanup.register(() -> s3Service.deleteObject(bucket, "app.zip",
                s3Service.headObject(bucket, "app.zip").getVersionId()));
        int port = RestAssured.port;
        cleanup.register(() -> given().port(port).header("Authorization", authorization)
                .delete(BASE + "/web-functions/" + functionName).then().statusCode(204));
        ValidatableResponse created = given().header("Authorization", authorization).contentType("application/json")
                .body("""
                        {"functionName": "%s",
                         "revisionConfig": {
                           "buildConfig": {"codeConfig": {"s3Object": {"bucket": "%s", "key": "app.zip"}},
                                           "runtimeConfig": {"runtime": "nodejs24.x"}},
                           "serviceConfig": {"executionRoleArn": "%s"}},
                         "endpointConfig": {"endpointName": "%s", "endpointType": "HomeRegion",
                                            "authType": "%s", "autoDeploymentMode": "LatestRevision"}}
                        """.formatted(functionName, bucket, role, ENDPOINT, authType))
                .when().put(BASE + "/web-functions")
                .then().statusCode(202);
        return new LocalApp(functionName, created.extract().path("functionArn"),
                created.extract().path("endpoint.domainName"));
    }
}
