package io.floci.aws.services.cognito;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

/**
 * A user pool sending as Amazon Cognito from an SES identity, under IAM enforcement: the identity's sending
 * authorization policy must allow {@code email.cognito-idp.amazonaws.com} to send for that user pool, as the Amazon
 * Cognito developer guide's policy does, and the identity must be in an SES Region the user pool's Region sends from.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CognitoSesSenderAuthorizationIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String OWNER = "363636363636";
    private static final String NOT_ALLOWED = "Cognito is not allowed to use your email identity";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI baseUri;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aUserPoolSendsFromAnIdentityOnlyWhileItsPolicyAllowsCognitoForThatUserPool() {
        String address = identity();
        String identityArn = "arn:aws:ses:" + REGION + ":" + OWNER + ":identity/" + address;
        String poolId = userPool();
        String poolArn = "arn:aws:cognito-idp:" + REGION + ":" + OWNER + ":userpool/" + poolId;

        sendFrom(poolId, identityArn).statusCode(400)
                .body("__type", equalTo("InvalidEmailRoleAccessPolicyException"))
                .body("message", equalTo(NOT_ALLOWED));

        // A grant for a sibling user pool admits no other.
        putPolicy(address, grant(identityArn, poolArn + "-sibling", ""));
        sendFrom(poolId, identityArn).statusCode(400).body("message", equalTo(NOT_ALLOWED));

        putPolicy(address, grant(identityArn, poolArn, ""));
        sendFrom(poolId, identityArn).statusCode(200);
        cognito("DescribeUserPool", "{\"UserPoolId\":\"" + poolId + "\"}").statusCode(200)
                .body("UserPool.EmailConfiguration.SourceArn", equalTo(identityArn));

        // An explicit Deny for the user pool wins over the Allow.
        putPolicy(address, grant(identityArn, poolArn, """
                ,{"Effect":"Deny","Principal":{"Service":"email.cognito-idp.amazonaws.com"},"Action":"ses:SendRawEmail",
                  "Resource":"%s","Condition":{"ArnEquals":{"aws:SourceArn":"%s"}}}""".formatted(identityArn, poolArn)));
        sendFrom(poolId, identityArn).statusCode(400).body("message", equalTo(NOT_ALLOWED));

        query("DeleteIdentityPolicy", Map.of("Identity", address, "PolicyName", "cognito")).statusCode(200);
        sendFrom(poolId, identityArn).statusCode(400).body("message", equalTo(NOT_ALLOWED));
    }

    @Test
    void anIdentityOutsideTheUserPoolsSesRegionsIsRefusedNamingThem() {
        String address = identity();
        String poolId = userPool();

        for (String region : new String[] {"ap-northeast-3", "*"}) {
            sendFrom(poolId, "arn:aws:ses:" + region + ":" + OWNER + ":identity/" + address).statusCode(400)
                    .body("__type", equalTo("InvalidParameterException"))
                    .body("message", equalTo("Invalid EmailConfiguration.SourceArn. Provided SourceArn must be in one"
                            + " of the following SES regions: us-east-1, us-west-2, eu-west-1."));
        }
    }

    private static String grant(String identityArn, String poolArn, String more) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Principal":{"Service":["email.cognito-idp.amazonaws.com"]},"Action":["SES:SendEmail","SES:SendRawEmail"],
                  "Resource":"%s","Condition":{"StringEquals":{"aws:SourceAccount":"%s"},
                  "ArnLike":{"aws:SourceArn":"%s"}}}%s]}""".formatted(identityArn, OWNER, poolArn, more);
    }

    private String identity() {
        String address = "sender-" + suffix() + "@example.com";
        query("VerifyEmailIdentity", Map.of("EmailAddress", address)).statusCode(200);
        cleanup.register(() -> query("DeleteIdentity", Map.of("Identity", address)).statusCode(200));
        return address;
    }

    private String userPool() {
        String poolId = cognito("CreateUserPool", "{\"PoolName\":\"sender-" + suffix() + "\"}").statusCode(200)
                .extract().path("UserPool.Id");
        cleanup.register(() -> cognito("DeleteUserPool", "{\"UserPoolId\":\"" + poolId + "\"}").statusCode(200));
        return poolId;
    }

    private static ValidatableResponse sendFrom(String poolId, String sourceArn) {
        return cognito("UpdateUserPool", """
                {"UserPoolId":"%s","EmailConfiguration":{"EmailSendingAccount":"COGNITO_DEFAULT","SourceArn":"%s"}}"""
                .formatted(poolId, sourceArn));
    }

    private static void putPolicy(String address, String policy) {
        query("PutIdentityPolicy", Map.of("Identity", address, "PolicyName", "cognito", "Policy", policy))
                .statusCode(200);
    }

    private static ValidatableResponse cognito(String operation, String body) {
        return given()
                .header("Authorization", EnforcementFixtures.auth(OWNER, "cognito-idp"))
                .header("X-Amz-Target", "AWSCognitoIdentityProviderService." + operation)
                .contentType("application/x-amz-json-1.1")
                .body(body)
                .when().post("/").then();
    }

    private static ValidatableResponse query(String action, Map<String, String> params) {
        RequestSpecification spec = given()
                .header("Authorization", EnforcementFixtures.auth(OWNER, "ses"))
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", action);
        params.forEach(spec::formParam);
        return spec.when().post("/").then();
    }

    private static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
