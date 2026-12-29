package io.floci.aws.services.memorydb;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;

/**
 * A condition on {@code aws:ResourceTag} reads the tags MemoryDB keeps on a user, a type the request-resources table
 * gives resource-tag keys: a caller allowed {@code memorydb:DeleteUser} only on users tagged {@code team=blue} deletes
 * the blue user and is refused the red one. A parameter group is decided the same way.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class MemoryDbResourceTagIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aUserIsCheckedWithItsTags() {
        String admin = auth(ACCOUNT, REGION, "memorydb");
        String blue = user(admin, "blue");
        String red = user(admin, "red");
        String name = "tags-" + suffix();
        String iam = auth(ACCOUNT, REGION, "iam");
        UserCredentials caller = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), iam, name);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), iam, name, "blue", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"memorydb:DeleteUser","Resource":"*",
                "Condition":{"StringEquals":{"aws:ResourceTag/team":"blue"}}}]}""");
        String signed = auth(caller.accessKeyId(), REGION, "memorydb");

        memorydb("DeleteUser", "{\"UserName\":\"" + red + "\"}", signed).statusCode(400)
                .body(containsString("AccessDenied"))
                .body(containsString("not authorized to perform: memorydb:DeleteUser"));
        memorydb("DeleteUser", "{\"UserName\":\"" + blue + "\"}", signed).statusCode(200);
    }

    @Test
    void aCallerDeletesOnlyInTheRegionItsPolicyNames() {
        String other = "eu-west-1";
        String admin = auth(ACCOUNT, other, "memorydb");
        String user = user(admin, "blue");
        String name = "region-" + suffix();
        String iam = auth(ACCOUNT, REGION, "iam");
        UserCredentials caller = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), iam, name);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), iam, name, "home", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"memorydb:DeleteUser",
                "Resource":"arn:aws:memorydb:us-east-1:*:user/*"}]}""");

        memorydb("DeleteUser", "{\"UserName\":\"" + user + "\"}", auth(caller.accessKeyId(), other, "memorydb"))
                .statusCode(400).body(containsString("AccessDenied"));
        memorydb("DeleteUser", "{\"UserName\":\"" + other + ":" + user + "\"}",
                auth(caller.accessKeyId(), REGION, "memorydb"))
                .statusCode(400).body(containsString("UserNotFoundFault"));
        memorydb("DescribeUsers", "{\"UserName\":\"" + user + "\"}", admin).statusCode(200)
                .body(containsString("arn:aws:memorydb:eu-west-1:" + ACCOUNT + ":user/" + user));
    }

    @Test
    void aParameterGroupIsCheckedWithItsTags() {
        String admin = auth(ACCOUNT, REGION, "memorydb");
        String blue = parameterGroup(admin, "blue");
        String red = parameterGroup(admin, "red");
        String name = "tags-" + suffix();
        String iam = auth(ACCOUNT, REGION, "iam");
        UserCredentials caller = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), iam, name);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), iam, name, "blue", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"memorydb:DescribeParameters",
                "Resource":"arn:aws:memorydb:*:*:parametergroup/*",
                "Condition":{"StringEquals":{"aws:ResourceTag/team":"blue"}}}]}""");
        String signed = auth(caller.accessKeyId(), REGION, "memorydb");

        memorydb("DescribeParameters", "{\"ParameterGroupName\":\"" + red + "\"}", signed).statusCode(400)
                .body(containsString("AccessDenied"));
        memorydb("DescribeParameters", "{\"ParameterGroupName\":\"" + blue + "\"}", signed).statusCode(200);
    }

    private String parameterGroup(String authorization, String team) {
        String name = team + "-" + suffix();
        memorydb("CreateParameterGroup", """
                {"ParameterGroupName":"%s","Family":"memorydb_valkey7","Tags":[{"Key":"team","Value":"%s"}]}"""
                .formatted(name, team), authorization).statusCode(200);
        cleanup.register(() -> given().port(endpoint.getPort()).contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", "AmazonMemoryDB.DeleteParameterGroup").header("Authorization", authorization)
                .body("{\"ParameterGroupName\":\"" + name + "\"}").when().post("/"));
        return name;
    }

    private String user(String authorization, String team) {
        String name = team + "-" + suffix();
        memorydb("CreateUser", """
                {"UserName":"%s","AccessString":"on ~* +@all",
                 "AuthenticationMode":{"Type":"password","Passwords":["a-long-enough-password-1"]},
                 "Tags":[{"Key":"team","Value":"%s"}]}""".formatted(name, team), authorization).statusCode(200);
        // A cleanup runs after the test method, once Quarkus has reset RestAssured's port, so it names the port.
        cleanup.register(() -> given().port(endpoint.getPort()).contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", "AmazonMemoryDB.DeleteUser").header("Authorization", authorization)
                .body("{\"UserName\":\"" + name + "\"}").when().post("/"));
        return name;
    }

    private static ValidatableResponse memorydb(String action, String body, String authorization) {
        return given().contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", "AmazonMemoryDB." + action)
                .header("Authorization", authorization)
                .body(body)
                .when().post("/")
                .then();
    }

    private static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
