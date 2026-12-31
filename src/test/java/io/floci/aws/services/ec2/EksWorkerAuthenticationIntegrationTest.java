package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.Ec2InstanceCredentials.RoleDelivery;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.eks.EksService;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.SessionCredential;
import io.floci.aws.testutil.SigV4TokenTestHelper;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.IamTestPolicies.EMPTY_POLICY_DOCUMENT;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;

@QuarkusTest
class EksWorkerAuthenticationIntegrationTest {
    @Inject IamService iam;
    @Inject Ec2Service ec2;
    @Inject EksService eks;

    @Test
    void instanceCredentialsAuthenticateOnlyWithMatchingLiveAccessEntry() throws Exception {
        String account = "246813579012";
        String name = "worker-auth-" + UUID.randomUUID().toString().substring(0, 8);
        String roleArn = "arn:aws:iam::" + account + ":role/path/" + name;
        String profileArn = "arn:aws:iam::" + account + ":instance-profile/" + name;
        given().header("Authorization", auth(account, "iam"))
                .formParam("Action", "CreateRole").formParam("RoleName", name).formParam("Path", "/path/")
                .formParam("AssumeRolePolicyDocument", EMPTY_POLICY_DOCUMENT).post("/").then().statusCode(200);
        given().header("Authorization", auth(account, "iam"))
                .formParam("Action", "CreateInstanceProfile").formParam("InstanceProfileName", name)
                .post("/").then().statusCode(200);
        given().header("Authorization", auth(account, "iam"))
                .formParam("Action", "AddRoleToInstanceProfile").formParam("InstanceProfileName", name)
                .formParam("RoleName", name).post("/").then().statusCode(200);
        String instanceId = given().header("Authorization", auth(account, "ec2"))
                .formParam("Action", "RunInstances").formParam("ImageId", "ami-0abcdef1234567890")
                .formParam("InstanceType", "t3.micro").formParam("MinCount", "1").formParam("MaxCount", "1")
                .formParam("IamInstanceProfile.Arn", profileArn).post("/").then().statusCode(200)
                .extract().path("RunInstancesResponse.instancesSet.item.instanceId");
        given().header("Authorization", auth(account, "eks")).contentType("application/json")
                .body(Map.of("name", name, "roleArn", roleArn, "accessConfig",
                        Map.of("authenticationMode", "API", "bootstrapClusterCreatorAdminPermissions", false)))
                .post("/clusters").then().statusCode(200);
        Ec2InstanceCredentials credentials = new Ec2InstanceCredentials(iam);
        try {
            Instance instance = ec2.findInstanceForAccount(account, "us-east-1", instanceId).orElseThrow();
            // Mock EC2 launches remain pending because no container manager runs in this profile.
            instance.setState(InstanceState.running());
            credentials.register(instance);
            SessionCredential session = credentials.get(instance, name, RoleDelivery.IMDS_V2, Instant.now()).orElseThrow();
            String token = SigV4TokenTestHelper.createEksToken(name, session.getAccessKeyId(),
                    session.getSecretAccessKey(), Instant.now(), 60, session.getSessionToken());
            String incarnation = eks.findAuthenticationCluster(account, name).orElseThrow().getCreatedAt().toString();
            String path = "/_floci/eks/clusters/" + name + "/token-webhook";
            Map<String, Object> review = Map.of("apiVersion", "authentication.k8s.io/v1", "kind", "TokenReview",
                    "spec", Map.of("token", token));
            given().queryParam("accountId", account).queryParam("region", "us-east-1")
                    .queryParam("createdAt", incarnation).contentType("application/json").body(review)
                    .post(path).then().statusCode(200).body("status.authenticated", equalTo(false));
            given().header("Authorization", auth(account, "eks")).contentType("application/json")
                    .body(Map.of("principalArn", roleArn, "type", "EC2_LINUX"))
                    .post("/clusters/" + name + "/access-entries").then().statusCode(200);
            given().queryParam("accountId", account).queryParam("region", "us-east-1")
                    .queryParam("createdAt", incarnation).contentType("application/json").body(review)
                    .post(path).then().statusCode(200).body("status.authenticated", equalTo(true))
                    .body("status.user.username", equalTo("system:node:" + instance.getPrivateDnsName()))
                    .body("status.user.groups", contains("system:bootstrappers", "system:nodes"));
            given().queryParam("accountId", "999999999999").queryParam("region", "us-east-1")
                    .queryParam("createdAt", incarnation).contentType("application/json").body(review)
                    .post(path).then().statusCode(200).body("status.authenticated", equalTo(false));
            String scopedPath = path + "/scope/" + account + "/us-east-1/" + incarnation;
            // No scope query parameters: client-go replaces the webhook server URL query.
            given().contentType("application/json").body(review).post(scopedPath).then().statusCode(200)
                    .body("status.authenticated", equalTo(true))
                    .body("status.user.username", equalTo("system:node:" + instance.getPrivateDnsName()))
                    .body("status.user.groups", contains("system:bootstrappers", "system:nodes"));
            // Query values cannot override the scoped route's cluster identity.
            given().queryParam("accountId", "999999999999").queryParam("region", "us-west-2")
                    .queryParam("createdAt", "2000-01-01T00:00:00Z")
                    .contentType("application/json").body(review).post(scopedPath).then().statusCode(200)
                    .body("status.authenticated", equalTo(true));
            for (String invalidPath : new String[]{
                    path,
                    path + "/scope/999999999999/us-east-1/" + incarnation,
                    path + "/scope/" + account + "/us-west-2/" + incarnation,
                    path + "/scope/" + account + "/us-east-1/2000-01-01T00:00:00Z"}) {
                given().contentType("application/json").body(review).post(invalidPath).then().statusCode(200)
                        .body("status.authenticated", equalTo(false));
            }
            credentials.unregister(instance);
            given().contentType("application/json").body(review).post(scopedPath).then().statusCode(200)
                    .body("status.authenticated", equalTo(false));
            given().queryParam("accountId", account).queryParam("region", "us-east-1")
                    .queryParam("createdAt", incarnation).contentType("application/json").body(review)
                    .post(path).then().statusCode(200).body("status.authenticated", equalTo(false));
        } finally {
            credentials.clear();
            given().header("Authorization", auth(account, "eks")).delete("/clusters/" + name).then().statusCode(200);
            given().header("Authorization", auth(account, "ec2")).formParam("Action", "TerminateInstances")
                    .formParam("InstanceId.1", instanceId).post("/").then().statusCode(200);
            given().header("Authorization", auth(account, "iam")).formParam("Action", "RemoveRoleFromInstanceProfile")
                    .formParam("InstanceProfileName", name).formParam("RoleName", name).post("/").then().statusCode(200);
            given().header("Authorization", auth(account, "iam")).formParam("Action", "DeleteInstanceProfile")
                    .formParam("InstanceProfileName", name).post("/").then().statusCode(200);
            given().header("Authorization", auth(account, "iam")).formParam("Action", "DeleteRole")
                    .formParam("RoleName", name).post("/").then().statusCode(200);
        }
    }

    @Test
    void anAssumedRolesSessionAuthenticatesOnlyOnClustersOfItsRolesAccount() throws Exception {
        String roleAccount = "246813579013";
        String callerAccount = "246813579014";
        String name = "session-auth-" + UUID.randomUUID().toString().substring(0, 8);
        given().header("Authorization", auth(roleAccount, "iam"))
                .formParam("Action", "CreateRole").formParam("RoleName", name)
                .formParam("AssumeRolePolicyDocument", "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                        + "\"Principal\":{\"AWS\":\"" + callerAccount + "\"},\"Action\":\"sts:AssumeRole\"}]}")
                .post("/").then().statusCode(200);
        try {
            XmlPath assumed = given().header("Authorization", auth(callerAccount, "sts"))
                    .formParam("Action", "AssumeRole").formParam("RoleSessionName", "kubectl")
                    .formParam("RoleArn", "arn:aws:iam::" + roleAccount + ":role/" + name)
                    .post("/").then().statusCode(200).extract().xmlPath()
                    .setRootPath("AssumeRoleResponse.AssumeRoleResult.Credentials");
            String token = SigV4TokenTestHelper.createEksToken(name, assumed.getString("AccessKeyId"),
                    assumed.getString("SecretAccessKey"), Instant.now(), 60, assumed.getString("SessionToken"));
            Map<String, Object> review = Map.of("apiVersion", "authentication.k8s.io/v1", "kind", "TokenReview",
                    "spec", Map.of("token", token));
            String scope = "/_floci/eks/clusters/" + name + "/token-webhook/scope/";

            given().contentType("application/json").body(review)
                    .post(scope + roleAccount + "/us-east-1/2026-09-17T00:00:00Z").then().statusCode(200)
                    .body("status.authenticated", equalTo(true))
                    .body("status.user.groups", contains("system:masters"));
            given().contentType("application/json").body(review)
                    .post(scope + callerAccount + "/us-east-1/2026-09-17T00:00:00Z").then().statusCode(200)
                    .body("status.authenticated", equalTo(false));
        } finally {
            given().header("Authorization", auth(roleAccount, "iam")).formParam("Action", "DeleteRole")
                    .formParam("RoleName", name).post("/").then().statusCode(200);
        }
    }

    private static String auth(String account, String service) {
        return "AWS4-HMAC-SHA256 Credential=" + account
                + "/20260917/us-east-1/" + service + "/aws4_request, SignedHeaders=host, Signature=abc";
    }
}
