package io.floci.aws.services.amplify;

import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.startsWith;

/** A visitor of a site has no AWS credentials, so under IAM enforcement the site alone decides who may see it. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class AmplifySiteIamIntegrationTest {

    @Test
    void visitorsAreCheckedByTheSiteAndNotByIam() {
        String appId = amplify().body("{\"name\":\"site-iam\"}").when().post("/apps")
                .then().statusCode(200).extract().path("app.appId");
        try {
            amplify().body("{\"branchName\":\"main\",\"enableBasicAuth\":true,"
                            + "\"basicAuthCredentials\":\"dXNlcjpwYXNz\"}")
                    .when().post("/apps/" + appId + "/branches").then().statusCode(200);
            String host = "main." + appId + ".amplifyapp.com";

            given().header("Host", host).when().get("/index.html")
                    .then().statusCode(401).header("WWW-Authenticate", startsWith("Basic"));
            // Let in, to a branch that nothing was deployed to.
            given().header("Host", host).header("Authorization", "Basic dXNlcjpwYXNz").when().get("/index.html")
                    .then().statusCode(404);
        } finally {
            amplify().when().delete("/apps/" + appId).then().statusCode(200);
        }
    }

    private static RequestSpecification amplify() {
        return given().filter(AwsRequestSigner.signedAs("test", "test", "amplify")).contentType("application/json");
    }
}
