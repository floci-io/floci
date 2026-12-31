package io.floci.aws.services.s3;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.S3EnforceAuthProfile;
import io.floci.aws.testutil.S3RequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.util.UUID;

import static io.floci.aws.testing.GatewayEndpointFixtures.routeThroughNoEndpoint;
import static io.floci.aws.testing.GatewayEndpointFixtures.routeThroughTheEndpoint;
import static io.floci.aws.testing.GatewayEndpointFixtures.routeThroughTheEndpointIn;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

/**
 * S3's own check, under {@code enforce-auth} without IAM enforcement, has the policy of the VPC endpoint a request was
 * made through decide the requests no bucket policy can, ListBuckets and CreateBucket, as it decides those on a bucket
 * ({@link S3GatewayEndpointIntegrationTest}).
 */
@QuarkusTest
@TestProfile(S3EnforceAuthProfile.class)
class S3GatewayEndpointAuthEnforcementIntegrationTest {

    private static final S3RequestSigner ROOT = S3RequestSigner.signedAs("test", "test");
    /** Allows listing the buckets only in the Region {@code %s}. */
    private static final String LIST_CALLED_IN = """
            {"Statement":[{"Effect":"Allow","Principal":"*","Action":"s3:ListAllMyBuckets","Resource":"*",
            "Condition":{"StringEquals":{"aws:RequestedRegion":"%s"}}}]}""";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    /** Runs before {@link #cleanup}, which then deletes as the owner, through no endpoint. */
    @AfterEach
    void cleanUpThroughNoEndpoint() {
        routeThroughNoEndpoint();
    }

    @Test
    void anEndpointPolicyDecidesListBucketsAndCreateBucket() {
        String bucket = "gateway-auth-" + UUID.randomUUID().toString().substring(0, 8);
        routeThroughTheEndpoint("""
                {"Statement":[{"Effect":"Allow","Principal":"*","Action":"*","Resource":"*"},
                {"Effect":"Deny","Principal":"*","Action":["s3:ListAllMyBuckets","s3:CreateBucket"],
                "Resource":"*"}]}""");

        given().filter(ROOT).when().get("/").then().statusCode(403).body("Error.Code", equalTo("AccessDenied"));
        given().filter(ROOT).when().put("/" + bucket)
                .then().statusCode(403).body("Error.Code", equalTo("AccessDenied"));

        routeThroughTheEndpoint(null);
        given().filter(ROOT).when().get("/").then().statusCode(200);
        given().filter(ROOT).when().put("/" + bucket).then().statusCode(200);
        cleanup.register(() -> EnforcementFixtures.removeBucket(endpoint.getPort(), ROOT, bucket));
    }

    @Test
    void anEndpointPolicyReadsTheRegionAListBucketsIsCalledIn() {
        routeThroughTheEndpoint(LIST_CALLED_IN.formatted("us-east-1"));
        given().filter(ROOT).when().get("/").then().statusCode(200);

        routeThroughTheEndpoint(LIST_CALLED_IN.formatted("us-west-2"));
        given().filter(ROOT).when().get("/").then().statusCode(403).body("Error.Code", equalTo("AccessDenied"));
    }

    /** A presigned request is routed in the Region its query credential is scoped to, which its headers do not name. */
    @Test
    void aPresignedListBucketsIsRoutedInTheRegionItIsSignedFor() throws Exception {
        routeThroughTheEndpointIn("us-west-2", """
                {"Statement":[{"Effect":"Deny","Principal":"*","Action":"s3:ListAllMyBuckets","Resource":"*"}]}""");

        String query = ROOT.inRegion("us-west-2").presignedQuery("GET", URI.create(endpoint.toString()), 300);
        given().urlEncodingEnabled(false).when().get("/?" + query)
        .then()
            .statusCode(403)
            .body("Error.Code", equalTo("AccessDenied"));
    }
}
