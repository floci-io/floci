package io.floci.aws.services.s3;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testutil.S3RequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.GatewayEndpointFixtures.ENDPOINT;
import static io.floci.aws.testing.GatewayEndpointFixtures.REGION;
import static io.floci.aws.testing.GatewayEndpointFixtures.VPC;
import static io.floci.aws.testing.GatewayEndpointFixtures.routeThroughNoEndpoint;
import static io.floci.aws.testing.GatewayEndpointFixtures.routeThroughTheEndpoint;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/**
 * A request from a client whose route sends it through an S3 gateway endpoint carries what the IAM user guide says
 * such a request does, the endpoint's identifier, its VPC and the client's address in the VPC, and no
 * {@code aws:SourceIp}, and is decided by the endpoint's policy beside the others, for the account's root as for
 * anyone. A request to DynamoDB is made through its own gateway endpoint the same way. The client is the test's
 * loopback one, which {@link io.floci.aws.testing.GatewayEndpointFixtures} puts in a VPC and routes through the
 * endpoint; without it the client is routed through none, as a client outside any VPC is.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class S3GatewayEndpointIntegrationTest {

    private static final String ACCOUNT = "111111111111";
    private static final String OWNER = auth(ACCOUNT, "s3");
    /** The default account's root, whose buckets an anonymous request is served from. */
    private static final String DEFAULT_ROOT = auth("test", "s3");
    private static final String BODY = "connectivity";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void sendDynamoDbsJson() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    /** Runs before {@link #cleanup}, which then deletes as the owner, through no endpoint. */
    @AfterEach
    void cleanUpThroughNoEndpoint() {
        routeThroughNoEndpoint();
    }

    @Test
    void anIdentityPolicyGrantsOnlyThroughTheEndpointItNames() {
        String bucket = bucketHoldingAnObject();
        UserCredentials keys = userAllowedToRead(bucket, "StringEquals", "aws:SourceVpce", ENDPOINT);

        read(bucket, keys).statusCode(403).body("Error.Code", equalTo("AccessDenied"));

        routeThroughTheEndpoint(null);
        read(bucket, keys).statusCode(200).body(equalTo(BODY));
    }

    @Test
    void theEndpointGivesItsVpcItsOwnerAndTheAddressInTheVpcAndNoSourceIp() {
        String bucket = bucketHoldingAnObject();
        routeThroughTheEndpoint(null);

        read(bucket, userAllowedToRead(bucket, "StringEquals", "aws:SourceVpc", VPC)).statusCode(200);
        read(bucket, userAllowedToRead(bucket, "StringEquals", "aws:VpceAccount", ACCOUNT)).statusCode(200);
        read(bucket, userAllowedToRead(bucket, "StringEquals", "aws:SourceVpcArn",
                "arn:aws:ec2:us-east-1:111111111111:vpc/" + VPC)).statusCode(200);
        read(bucket, userAllowedToRead(bucket, "IpAddress", "aws:VpcSourceIp", "10.0.1.0/24")).statusCode(200);
        read(bucket, userAllowedToRead(bucket, "IpAddress", "aws:SourceIp", "127.0.0.0/8")).statusCode(403);
    }

    @Test
    void anExplicitDenyInTheEndpointPolicyRefusesWhatTheCallersPolicyAllows() {
        String bucket = bucketHoldingAnObject();
        UserCredentials keys = userAllowedToRead(bucket, "StringEquals", "aws:SourceVpce", ENDPOINT);
        routeThroughTheEndpoint("""
                {"Statement":[{"Effect":"Allow","Principal":"*","Action":"*","Resource":"*"},
                {"Effect":"Deny","Principal":"*","Action":"s3:GetObject","Resource":"*"}]}""");

        read(bucket, keys).statusCode(403)
                .body("Error.Code", equalTo("AccessDenied"))
                .body("Error.Message", containsString("with an explicit deny in a VPC endpoint policy"));
    }

    @Test
    void anEndpointPolicyAllowingOtherActionsRefusesTheRest() {
        String bucket = bucketHoldingAnObject();
        UserCredentials keys = userAllowedToRead(bucket, "StringEquals", "aws:SourceVpce", ENDPOINT);
        routeThroughTheEndpoint("""
                {"Statement":[{"Effect":"Allow","Principal":"*","Action":"s3:ListBucket","Resource":"*"}]}""");

        read(bucket, keys).statusCode(403)
                .body("Error.Message", containsString("because no VPC endpoint policy allows the s3:GetObject action"));
    }

    /** S3 decides an anonymous request itself, from the bucket policy, with the keys the endpoint gives it too. */
    @Test
    void aBucketPolicyServesAnAnonymousReadOnlyThroughTheEndpointItNames() {
        String bucket = bucketHoldingAnObject(DEFAULT_ROOT);
        given().header("Authorization", DEFAULT_ROOT).contentType("application/json").body("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":"*","Action":"s3:GetObject",
                "Resource":"arn:aws:s3:::%s/*","Condition":{"StringEquals":{"aws:SourceVpce":"%s"}}}]}"""
                .formatted(bucket, ENDPOINT))
        .when()
            .put("/" + bucket + "?policy")
        .then()
            .statusCode(200);

        given().when().get("/" + bucket + "/object.txt").then().statusCode(403);

        routeThroughTheEndpoint(null);
        given().when().get("/" + bucket + "/object.txt").then().statusCode(200).body(equalTo(BODY));

        routeThroughTheEndpoint("""
                {"Statement":[{"Effect":"Deny","Principal":"*","Action":"s3:GetObject","Resource":"*"}]}""");
        given().when().get("/" + bucket + "/object.txt").then().statusCode(403);
    }

    /** The endpoint's policy limits the account's root user too, whom no policy of its own does. */
    @Test
    void anEndpointPolicyLimitsTheAccountRootToo() {
        String bucket = bucketHoldingAnObject();
        given().header("Authorization", OWNER).when().get("/" + bucket + "/object.txt").then().statusCode(200);

        routeThroughTheEndpoint("""
                {"Statement":[{"Effect":"Allow","Principal":"*","Action":"*","Resource":"*"},
                {"Effect":"Deny","Principal":"*","Action":"s3:GetObject","Resource":"*"}]}""");
        given().header("Authorization", OWNER).when().get("/" + bucket + "/object.txt")
        .then()
            .statusCode(403)
            .body("Error.Code", equalTo("AccessDenied"))
            .body("Error.Message", containsString("with an explicit deny in a VPC endpoint policy"));
    }

    /**
     * A request is made through the endpoint of the Region its bucket is in, S3 serving a bucket only there, so a URL
     * presigned for another Region, which S3 serves without redirecting it, is decided by the endpoint's policy all the
     * same, for a user as for the account's root, and is called in the bucket's Region, which the policy reads.
     */
    @Test
    void aUrlPresignedForAnotherRegionIsMadeThroughTheEndpointOfItsBucketsRegion() throws Exception {
        String bucket = bucketHoldingAnObject();
        UserCredentials keys = userAllowed("gateway-presigner-", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:GetObject","Resource":"*"}]}""");
        URI object = URI.create(endpoint + bucket + "/object.txt");
        List<S3RequestSigner> signers = List.of(S3RequestSigner.signedAs(keys.accessKeyId(), keys.secretAccessKey()),
                S3RequestSigner.signedAs(ACCOUNT, "test"));

        for (String deny : List.of("", """
                ,"Condition":{"StringEquals":{"aws:RequestedRegion":"%s"}}""".formatted(REGION))) {
            routeThroughTheEndpoint("""
                    {"Statement":[{"Effect":"Allow","Principal":"*","Action":"*","Resource":"*"},
                    {"Effect":"Deny","Principal":"*","Action":"s3:GetObject","Resource":"*"%s}]}""".formatted(deny));
            for (S3RequestSigner signer : signers) {
                String query = signer.inRegion("us-west-2").presignedQuery("GET", object, 300);
                given().urlEncodingEnabled(false).when().get("/" + bucket + "/object.txt?" + query)
                .then()
                    .statusCode(403)
                    .body("Error.Code", equalTo("AccessDenied"));
            }
        }
    }

    /**
     * A role the request passes is checked with the keys of the endpoint the request was made through, that of its
     * bucket's Region for a URL presigned for another, and the endpoint's policy, which decides S3's actions, has no
     * say on {@code iam:PassRole}.
     */
    @Test
    void aRoleTheRequestPassesIsCheckedWithTheKeysOfItsEndpoint() throws Exception {
        String bucket = bucketHoldingAnObject();
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String role = EnforcementFixtures.createRole(cleanup, endpoint.getPort(), ACCOUNT, "/",
                "gateway-replication-" + suffix, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"s3.amazonaws.com"},
                "Action":"sts:AssumeRole"}]}""", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:GetObject","Resource":"*"}]}""");
        UserCredentials keys = userAllowed("gateway-replicator-", """
                {"Version":"2012-10-17","Statement":[
                {"Effect":"Allow","Action":"s3:PutReplicationConfiguration","Resource":"*"},
                {"Effect":"Allow","Action":"iam:PassRole","Resource":"%s",
                "Condition":{"StringEquals":{"aws:SourceVpce":"%s"}}}]}""".formatted(role, ENDPOINT));
        String configuration = """
                <ReplicationConfiguration xmlns="http://s3.amazonaws.com/doc/2006-03-01/"><Role>%s</Role>\
                <Rule><ID>r</ID><Status>Enabled</Status><Destination><Bucket>arn:aws:s3:::%s-target</Bucket>\
                </Destination></Rule></ReplicationConfiguration>""".formatted(role, bucket);

        replicate(bucket, keys, configuration).statusCode(403).body("Error.Code", equalTo("AccessDenied"));

        routeThroughTheEndpoint("""
                {"Statement":[{"Effect":"Allow","Principal":"*","Action":"s3:*","Resource":"*"}]}""");
        replicate(bucket, keys, configuration).statusCode(200);

        String query = S3RequestSigner.signedAs(keys.accessKeyId(), keys.secretAccessKey()).inRegion("us-west-2")
                .presignedQuery("PUT", URI.create(endpoint + bucket + "?replication"), 300);
        given().urlEncodingEnabled(false).body(configuration).when().put("/" + bucket + "?" + query)
        .then()
            .statusCode(200);
    }

    @Test
    void aDynamoDbRequestIsMadeThroughItsOwnGatewayEndpoint() {
        String table = "gateway-endpoint-" + UUID.randomUUID().toString().substring(0, 8);
        String owner = auth(ACCOUNT, "dynamodb");
        dynamoDb(owner, "CreateTable", """
                {"TableName":"%s","AttributeDefinitions":[{"AttributeName":"id","AttributeType":"S"}],
                "KeySchema":[{"AttributeName":"id","KeyType":"HASH"}],"BillingMode":"PAY_PER_REQUEST"}"""
                .formatted(table)).statusCode(200);
        String describe = "{\"TableName\":\"%s\"}".formatted(table);
        cleanup.register(() -> dynamoDb(owner, "DeleteTable", describe));
        UserCredentials keys = userAllowed("gateway-describer-", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"dynamodb:DescribeTable",
                "Resource":"arn:aws:dynamodb:%s:%s:table/%s",
                "Condition":{"StringEquals":{"aws:SourceVpce":"%s"}}}]}""".formatted(REGION, ACCOUNT, table, ENDPOINT));
        String caller = auth(keys.accessKeyId(), "dynamodb");

        // DynamoDB answers a denial with 400 and its AccessDeniedException.
        dynamoDb(caller, "DescribeTable", describe).statusCode(400).body("__type", equalTo("AccessDeniedException"));

        routeThroughTheEndpoint(null);
        dynamoDb(caller, "DescribeTable", describe).statusCode(200);

        routeThroughTheEndpoint("""
                {"Statement":[{"Effect":"Deny","Principal":"*","Action":"dynamodb:DescribeTable","Resource":"*"}]}""");
        dynamoDb(caller, "DescribeTable", describe).statusCode(400).body("__type", equalTo("AccessDeniedException"));
    }

    private ValidatableResponse read(String bucket, UserCredentials keys) {
        return given().header("Authorization", auth(keys.accessKeyId(), "s3"))
                .when().get("/" + bucket + "/object.txt").then();
    }

    private ValidatableResponse replicate(String bucket, UserCredentials keys, String configuration) {
        return given().header("Authorization", auth(keys.accessKeyId(), "s3")).body(configuration)
                .when().put("/" + bucket + "?replication").then();
    }

    private static ValidatableResponse dynamoDb(String authorization, String operation, String body) {
        return given().header("Authorization", authorization)
                .header("X-Amz-Target", "DynamoDB_20120810." + operation)
                .contentType("application/x-amz-json-1.0").body(body)
                .when().post("/").then();
    }

    /** A user of {@link #ACCOUNT} whose policy allows reading {@code bucket}'s objects where {@code key} matches. */
    private UserCredentials userAllowedToRead(String bucket, String operator, String key, String value) {
        return userAllowed("gateway-reader-", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:GetObject",
                "Resource":"arn:aws:s3:::%s/*","Condition":{"%s":{"%s":"%s"}}}]}"""
                .formatted(bucket, operator, key, value));
    }

    /** A user of {@link #ACCOUNT}, named from {@code prefix}, whose inline policy is {@code policy}. */
    private UserCredentials userAllowed(String prefix, String policy) {
        String name = prefix + UUID.randomUUID().toString().substring(0, 8);
        UserCredentials keys = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), auth(ACCOUNT, "iam"), name);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), auth(ACCOUNT, "iam"), name, "policy", policy);
        return keys;
    }

    private String bucketHoldingAnObject() {
        return bucketHoldingAnObject(OWNER);
    }

    private String bucketHoldingAnObject(String owner) {
        int port = endpoint.getPort();
        String bucket = "gateway-endpoint-" + UUID.randomUUID().toString().substring(0, 8);
        given().header("Authorization", owner).when().put("/" + bucket).then().statusCode(200);
        cleanup.register(() -> EnforcementFixtures.removeBucket(port, owner, bucket));
        given().header("Authorization", owner).contentType("text/plain").body(BODY)
        .when()
            .put("/" + bucket + "/object.txt")
        .then()
            .statusCode(200);
        return bucket;
    }
}
