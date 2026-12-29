package io.floci.aws.core.common;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A role a request passes that its caller's account does not hold is refused where the operation's service refuses
 * it, with the answer AWS's evaluation suite records, IAM enforcement off: an ARN of another account, or a value that
 * is no ARN where the operation refuses that too, in the envelope the service's protocol reads.
 */
@QuarkusTest
class CrossAccountPassRoleIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String OTHER_ACCOUNTS_ROLE = "arn:aws:iam::111122223333:role/passed";
    private static final String OWN_ROLE = "arn:aws:iam::" + ACCOUNT + ":role/passed";
    private static final String REFUSED = "Cross-account pass role is not allowed.";
    private static final String JSON = "application/json";
    private static final String JSON_11 = "application/x-amz-json-1.1";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    // Catches: an EKS cluster taking a role of another account, or a role's bare name, where the account's own role is
    // taken.
    @Test
    void anEksClusterRefusesAnotherAccountsRoleAndAValueThatIsNoArn() {
        String name = "cross-account-" + UUID.randomUUID().toString().substring(0, 8);
        for (String role : new String[] {OTHER_ACCOUNTS_ROLE, "passed"}) {
            given().contentType(JSON)
                    .body("{\"name\":\"" + name + "\",\"roleArn\":\"" + role + "\"}")
                    .when().post("/clusters")
                    .then().statusCode(403)
                    .body("__type", equalTo("AccessDeniedException"))
                    .body("message", equalTo(REFUSED));
        }

        try {
            given().contentType(JSON)
                    .body("{\"name\":\"" + name + "\",\"roleArn\":\"" + OWN_ROLE + "\"}")
                    .when().post("/clusters")
                    .then().statusCode(200);
        } finally {
            given().when().delete("/clusters/" + name);
        }
    }

    // Catches: an SNS topic taking a delivery feedback role of another account, refused in SNS's own Query error,
    // where its own account's role is taken and an attribute that names no role keeps whatever value it is given.
    @Test
    void anSnsTopicRefusesAFeedbackRoleOfAnotherAccountInItsQueryError() {
        String topicArn = given().contentType("application/x-www-form-urlencoded")
                .formParam("Action", "CreateTopic")
                .formParam("Name", "cross-account-" + UUID.randomUUID().toString().substring(0, 8))
                .when().post("/")
                .then().statusCode(200)
                .extract().xmlPath().getString("CreateTopicResponse.CreateTopicResult.TopicArn");
        try {
            String refused = given().contentType("application/x-www-form-urlencoded")
                    .formParam("Action", "SetTopicAttributes")
                    .formParam("TopicArn", topicArn)
                    .formParam("AttributeName", "HTTPSuccessFeedbackRoleArn")
                    .formParam("AttributeValue", OTHER_ACCOUNTS_ROLE)
                    .when().post("/")
                    .then().statusCode(403)
                    .extract().asString();
            XmlPath error = new XmlPath(refused);
            assertEquals("AuthorizationError", error.getString("ErrorResponse.Error.Code"));
            assertEquals(REFUSED, error.getString("ErrorResponse.Error.Message"));

            given().contentType("application/x-www-form-urlencoded")
                    .formParam("Action", "SetTopicAttributes")
                    .formParam("TopicArn", topicArn)
                    .formParam("AttributeName", "HTTPSuccessFeedbackRoleArn")
                    .formParam("AttributeValue", OWN_ROLE)
                    .when().post("/")
                    .then().statusCode(200);
            given().contentType("application/x-www-form-urlencoded")
                    .formParam("Action", "SetTopicAttributes")
                    .formParam("TopicArn", topicArn)
                    .formParam("AttributeName", "DisplayName")
                    .formParam("AttributeValue", OTHER_ACCOUNTS_ROLE)
                    .when().post("/")
                    .then().statusCode(200);
        } finally {
            given().contentType("application/x-www-form-urlencoded")
                    .formParam("Action", "DeleteTopic")
                    .formParam("TopicArn", topicArn)
                    .when().post("/");
        }
    }

    // Catches: an identity pool taking a role of another account, refused over JSON 1.1 with the status Floci answers
    // a refusal of that protocol with, as nothing AWS publishes gives this one's.
    @Test
    void anIdentityPoolRefusesARoleOfAnotherAccountOverJson11() {
        String poolId = given().contentType(JSON_11)
                .header("X-Amz-Target", "AWSCognitoIdentityService.CreateIdentityPool")
                .body("{\"IdentityPoolName\":\"cross_account\",\"AllowUnauthenticatedIdentities\":false}")
                .when().post("/")
                .then().statusCode(200)
                .extract().path("IdentityPoolId");
        try {
            given().contentType(JSON_11)
                    .header("X-Amz-Target", "AWSCognitoIdentityService.SetIdentityPoolRoles")
                    .body("{\"IdentityPoolId\":\"" + poolId + "\",\"Roles\":{\"authenticated\":\""
                            + OTHER_ACCOUNTS_ROLE + "\"}}")
                    .when().post("/")
                    .then().statusCode(400)
                    .body("__type", equalTo("AccessDeniedException"))
                    .body("message", equalTo(REFUSED));

            given().contentType(JSON_11)
                    .header("X-Amz-Target", "AWSCognitoIdentityService.SetIdentityPoolRoles")
                    .body("{\"IdentityPoolId\":\"" + poolId + "\",\"Roles\":{\"authenticated\":\"" + OWN_ROLE
                            + "\"}}")
                    .when().post("/")
                    .then().statusCode(200);
        } finally {
            given().contentType(JSON_11)
                    .header("X-Amz-Target", "AWSCognitoIdentityService.DeleteIdentityPool")
                    .body("{\"IdentityPoolId\":\"" + poolId + "\"}")
                    .when().post("/");
        }
    }
}
