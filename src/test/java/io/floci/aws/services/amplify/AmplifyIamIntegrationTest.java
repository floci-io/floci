package io.floci.aws.services.amplify;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.path.json.JsonPath;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.WafV2Requests.waf;
import static io.restassured.RestAssured.given;

/** What the callers of the four Amplify services may do under IAM enforcement. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class AmplifyIamIntegrationTest {

    private static final String ACCOUNT = "741681410047";
    private static final String TRUSTING = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"sts:AssumeRole",
              "Principal":{"Service":["amplify.amazonaws.com","amplifygen3.amazonaws.com"]}}]}""";
    private static final String NOTHING = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Action":"*","Resource":"*"}]}""";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String user = "amplify-" + UUID.randomUUID();
    private UserCredentials credentials;

    @BeforeEach
    void createUser() {
        credentials = EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(ACCOUNT, "iam"), user);
    }

    @Test
    void appAndItsBranchAreReadByTheirTags() {
        String tagged = app("{\"name\":\"tagged\",\"tags\":{\"team\":\"data\"}}");
        String other = app("{\"name\":\"other\",\"tags\":{\"team\":\"web\"}}");
        for (String app : new String[] {tagged, other}) {
            owner("amplify").body("{\"branchName\":\"main\",\"tags\":{\"team\":\"data\"}}")
                    .when().post("/apps/" + app + "/branches").then().statusCode(200);
        }
        allow("\"amplify:GetApp\",\"amplify:GetBranch\"", "*",
                "{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}");

        caller("amplify").when().get("/apps/" + tagged).then().statusCode(200);
        caller("amplify").when().get("/apps/" + other).then().statusCode(403);
        caller("amplify").when().get("/apps/" + other + "/branches/main").then().statusCode(200);
        caller("amplify").when().delete("/apps/" + tagged).then().statusCode(403);
    }

    @Test
    void appIsMadeWithTheTagsAndTheRoleItsCallerMayGiveIt() {
        String role = EnforcementFixtures.createRole(cleanup, RestAssured.port, ACCOUNT, "/",
                "site-" + UUID.randomUUID(), TRUSTING, NOTHING);
        allow("\"amplify:CreateApp\",\"amplify:TagResource\"", "*",
                "{\"StringEquals\":{\"aws:RequestTag/team\":\"data\"}}");

        caller("amplify").body("{\"name\":\"web\",\"tags\":{\"team\":\"web\"}}").when().post("/apps")
                .then().statusCode(403);
        created(caller("amplify").body("{\"name\":\"data\",\"tags\":{\"team\":\"data\"}}"));
        String withRole = "{\"name\":\"role\",\"computeRoleArn\":\"" + role + "\",\"tags\":{\"team\":\"data\"}}";
        caller("amplify").body(withRole).when().post("/apps").then().statusCode(403);

        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), user, "pass",
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"iam:PassRole\","
                        + "\"Resource\":\"" + role + "\"}]}");
        created(caller("amplify").body(withRole));
    }

    @Test
    void roleThatDoesNotTrustAmplifyCannotBeAdded() {
        String role = EnforcementFixtures.createRole(cleanup, RestAssured.port, ACCOUNT, "/",
                "site-" + UUID.randomUUID(), TRUSTING.replace("amplify", "lambda"), NOTHING);

        owner("amplify").body("{\"name\":\"role\",\"computeRoleArn\":\"" + role + "\"}").when().post("/apps")
                .then().statusCode(400);
    }

    @Test
    void componentsAndBackendsAreOfTheirApp() {
        String mine = app("{\"name\":\"mine\"}");
        String other = app("{\"name\":\"other\"}");
        allow("\"amplifyuibuilder:GetTheme\"",
                "arn:aws:amplifyuibuilder:us-east-1:" + ACCOUNT + ":app/" + mine + "/*", null);
        caller("amplifyuibuilder").when().get("/app/" + mine + "/environment/dev/themes/none").then().statusCode(404);
        caller("amplifyuibuilder").when().get("/app/" + other + "/environment/dev/themes/none").then().statusCode(403);

        caller("amplifybackend").body("{}").when().post("/backend/" + mine + "/details").then().statusCode(403);
    }

    @Test
    void webhookIsReadByTheActionAsIamSpellsIt() {
        String app = app("{\"name\":\"hooked\"}");
        owner("amplify").body("{\"branchName\":\"main\"}").when().post("/apps/" + app + "/branches")
                .then().statusCode(200);
        String webhook = owner("amplify").body("{\"branchName\":\"main\"}").when()
                .post("/apps/" + app + "/webhooks").then().statusCode(200).extract().path("webhook.webhookId");
        caller("amplify").when().get("/webhooks/" + webhook).then().statusCode(403);
        allow("\"amplify:GetWebHook\"", "*", null);

        caller("amplify").when().get("/webhooks/" + webhook).then().statusCode(200);
        caller("amplify").when().delete("/webhooks/" + webhook).then().statusCode(403);
    }

    @Test
    void gen3AppIsReadByItsTags() {
        String tagged = gen3App("data");
        String other = gen3App("web");
        allow("\"amplifygen3:GetApp\"", "*", "{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}");

        caller("amplifygen3").when().get("/apps/" + tagged).then().statusCode(200);
        caller("amplifygen3").when().get("/apps/" + other).then().statusCode(403);
        caller("amplifygen3").when().delete("/apps/" + tagged).then().statusCode(403);
    }

    @Test
    void webAclIsPutOnAnAppByWhoMayChangeBoth() {
        String app = "arn:aws:amplify:us-east-1:" + ACCOUNT + ":apps/" + app("{\"name\":\"guarded\"}");
        String name = "\"Name\":\"amplify-" + UUID.randomUUID() + "\",\"Scope\":\"CLOUDFRONT\"";
        JsonPath acl = waf(owner("wafv2"), "CreateWebACL", "{" + name + ",\"DefaultAction\":{\"Allow\":{}},"
                + "\"VisibilityConfig\":{\"SampledRequestsEnabled\":true,\"CloudWatchMetricsEnabled\":true,"
                + "\"MetricName\":\"amplify\"}}").statusCode(200).extract().jsonPath();
        cleanup.register(() -> waf(owner("wafv2"), "DeleteWebACL", "{" + name + ",\"Id\":\""
                + acl.getString("Summary.Id") + "\",\"LockToken\":\"" + acl.getString("Summary.LockToken") + "\"}")
                .statusCode(200));
        String resource = "\"ResourceArn\":\"" + app + "\"";
        String associate = "{\"WebACLArn\":\"" + acl.getString("Summary.ARN") + "\"," + resource + "}";

        allow("\"wafv2:*\"", "*", null);
        waf(caller("wafv2"), "AssociateWebACL", associate).statusCode(400);
        allow("\"wafv2:*\",\"amplify:AssociateWebACL\"", "*", null);
        waf(caller("wafv2"), "AssociateWebACL", associate).statusCode(200);
        waf(owner("wafv2"), "DisassociateWebACL", "{" + resource + "}").statusCode(200);
    }

    private String gen3App(String team) {
        String name = "gen3-" + UUID.randomUUID().toString().substring(0, 8);
        String role = EnforcementFixtures.createRole(cleanup, RestAssured.port, ACCOUNT, "/",
                "site-" + UUID.randomUUID(), TRUSTING, NOTHING);
        String environment = "{\"EnvironmentType\":\"%s\",\"EnvironmentPermissionsConfig\":{\"ExecutionRoleArn\":\""
                + role + "\"}}";
        owner("amplifygen3").body("{\"AppName\":\"" + name + "\",\"Tags\":{\"team\":\"" + team + "\"},"
                        + "\"DefaultEnvironmentsConfiguration\":[" + environment.formatted("PRODUCTION") + ","
                        + environment.formatted("PREVIEW") + "]}")
                .when().post("/apps").then().statusCode(200);
        cleanup.register(() -> owner("amplifygen3").when().delete("/apps/" + name));
        return name;
    }

    private String app(String body) {
        return created(owner("amplify").body(body));
    }

    private String created(RequestSpecification request) {
        String id = request.when().post("/apps").then().statusCode(200).extract().path("app.appId");
        cleanup.register(() -> owner("amplify").when().delete("/apps/" + id).then().statusCode(200));
        return id;
    }

    private void allow(String actions, String resource, String condition) {
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), user, "amplify",
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":[" + actions
                        + "],\"Resource\":\"" + resource + "\""
                        + (condition == null ? "" : ",\"Condition\":" + condition) + "}]}");
    }

    private static RequestSpecification owner(String service) {
        return given().filter(AwsRequestSigner.signedAs(ACCOUNT, "test", service)).contentType("application/json");
    }

    private RequestSpecification caller(String service) {
        return given().filter(AwsRequestSigner.signedAs(credentials.accessKeyId(), credentials.secretAccessKey(),
                service)).contentType("application/json");
    }
}
