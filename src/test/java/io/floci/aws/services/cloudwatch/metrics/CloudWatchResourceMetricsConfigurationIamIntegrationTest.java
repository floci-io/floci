package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A condition on {@code cloudwatch:ResourceArn} reads the ARN a resource metrics configuration request names, in each
 * protocol CloudWatch takes: a caller allowed the operations only for replication groups named {@code allowed-*}
 * configures those, and is refused any other, over JSON, CBOR and Query; and a caller allowed them everywhere but
 * denied them for groups named {@code denied-*} is refused those alone.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudWatchResourceMetricsConfigurationIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final ObjectMapper CBOR = JacksonConfig.cborMapper();

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureAwsJson() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aConditionOnTheResourceArnReadsTheArnTheRequestNamesInEachProtocol() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String allowed = group("allowed-" + suffix);
        String other = group("other-" + suffix);
        deleteAfterwards(allowed);
        AwsRequestSigner caller = signedAs("rmc-" + suffix, """
                {"Effect":"Allow","Action":"cloudwatch:*ResourceMetricsConfiguration","Resource":"*",
                "Condition":{"ArnLike":{"cloudwatch:ResourceArn":"arn:aws:elasticache:*:*:replicationgroup:allowed-*"}}}
                """);

        json(caller, "CreateResourceMetricsConfiguration", allowed).then().statusCode(200);
        denied(json(caller, "CreateResourceMetricsConfiguration", other));
        cbor(caller, "GetResourceMetricsConfiguration", allowed).then().statusCode(200);
        denied(cbor(caller, "GetResourceMetricsConfiguration", other));
        cbor(caller, "UpdateResourceMetricsConfiguration", allowed).then().statusCode(200);
        denied(cbor(caller, "UpdateResourceMetricsConfiguration", other));
        denied(query(caller, "DeleteResourceMetricsConfiguration", other));
        query(caller, "DeleteResourceMetricsConfiguration", allowed).then().statusCode(200);
    }

    @Test
    void aDenyOnTheResourceArnOverridesABroadAllow() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String refused = group("denied-" + suffix);
        String other = group("other-" + suffix);
        deleteAfterwards(other);
        AwsRequestSigner caller = signedAs("rmc-deny-" + suffix, """
                {"Effect":"Allow","Action":"cloudwatch:*ResourceMetricsConfiguration","Resource":"*"},
                {"Effect":"Deny","Action":"cloudwatch:*ResourceMetricsConfiguration","Resource":"*",
                "Condition":{"ArnLike":{"cloudwatch:ResourceArn":"arn:aws:elasticache:*:*:replicationgroup:denied-*"}}}
                """);

        denied(json(caller, "CreateResourceMetricsConfiguration", refused));
        denied(cbor(caller, "UpdateResourceMetricsConfiguration", refused));
        denied(query(caller, "GetResourceMetricsConfiguration", refused));
        denied(query(caller, "DeleteResourceMetricsConfiguration", refused));
        json(caller, "CreateResourceMetricsConfiguration", other).then().statusCode(200);
        cbor(caller, "UpdateResourceMetricsConfiguration", other).then().statusCode(200);
        query(caller, "GetResourceMetricsConfiguration", other).then().statusCode(200);
    }

    /** Deletes the configuration of {@code arn} as the account's root, whatever the test left. */
    private void deleteAfterwards(String arn) {
        cleanup.register(() -> given().port(endpoint.getPort()).contentType("application/x-amz-json-1.0")
                .header("Authorization", auth(ACCOUNT, REGION, "monitoring"))
                .header("X-Amz-Target", "GraniteServiceVersion20100801.DeleteResourceMetricsConfiguration")
                .body("{\"ResourceArn\":\"" + arn + "\"}").post("/"));
    }

    /** A new user with the policy of {@code statements}, signing CloudWatch requests. */
    private AwsRequestSigner signedAs(String name, String statements) {
        String authorization = auth(ACCOUNT, REGION, "iam");
        UserCredentials user = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), authorization, name);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), authorization, name, "groups",
                "{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}");
        return AwsRequestSigner.signedAs(user.accessKeyId(), user.secretAccessKey(), "monitoring").inRegion(REGION);
    }

    private Response json(AwsRequestSigner caller, String operation, String arn) {
        return given().port(endpoint.getPort()).filter(caller).contentType("application/x-amz-json-1.0")
                .header("X-Amz-Target", "GraniteServiceVersion20100801." + operation)
                .body("{\"ResourceArn\":\"" + arn + "\"}").post("/");
    }

    private Response cbor(AwsRequestSigner caller, String operation, String arn) throws Exception {
        return given().port(endpoint.getPort()).filter(caller).contentType("application/cbor")
                .accept("application/cbor").header("smithy-protocol", "rpc-v2-cbor")
                .body(CBOR.writeValueAsBytes(Map.of("ResourceArn", arn)))
                .post("/service/GraniteServiceVersion20100801/operation/" + operation);
    }

    private Response query(AwsRequestSigner caller, String action, String arn) {
        return given().port(endpoint.getPort()).filter(caller).contentType("application/x-www-form-urlencoded")
                .formParam("Action", action).formParam("Version", "2010-08-01").formParam("ResourceArn", arn)
                .post("/");
    }

    /** Refused by IAM, in whichever shape the protocol writes the denial. */
    private static void denied(Response response) {
        assertNotEquals(200, response.statusCode());
        assertTrue(response.asString().contains("AccessDenied"), response.statusCode() + " " + response.asString());
    }

    private static String group(String name) {
        return "arn:aws:elasticache:" + REGION + ":" + ACCOUNT + ":replicationgroup:" + name;
    }
}
