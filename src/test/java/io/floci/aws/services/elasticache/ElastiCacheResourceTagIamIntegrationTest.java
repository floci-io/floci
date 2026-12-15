package io.floci.aws.services.elasticache;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.util.Locale;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;

/**
 * A condition on {@code aws:ResourceTag} reads the tags ElastiCache keeps on a user and a parameter group, types the
 * request-resources table gives resource-tag keys: a caller allowed {@code elasticache:DeleteUser} and
 * {@code elasticache:DeleteCacheParameterGroup} only on resources tagged {@code team=blue} deletes the blue one and is
 * refused the red one.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class ElastiCacheResourceTagIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aUserIsCheckedWithItsTags() {
        String admin = auth(ACCOUNT, REGION, "elasticache");
        String[] ids = new String[2];
        for (int i = 0; i < 2; i++) {
            String team = i == 0 ? "blue" : "red";
            String id = team + "-" + suffix();
            query("CreateUser", admin).formParam("UserId", id).formParam("UserName", id)
                    .formParam("Engine", "redis").formParam("AccessString", "on ~* +@all")
                    .formParam("AuthenticationMode.Type", "password")
                    .formParam("AuthenticationMode.Passwords.member.1", "password-0123456789")
                    .formParam("Tags.Tag.1.Key", "team").formParam("Tags.Tag.1.Value", team)
                    .when().post("/").then().statusCode(200);
            cleanup.register(() -> query("DeleteUser", admin).formParam("UserId", id).when().post("/"));
            ids[i] = id;
        }
        String caller = auth(blueOnly("elasticache:DeleteUser").accessKeyId(), REGION, "elasticache");
        query("DeleteUser", caller).formParam("UserId", ids[1]).when().post("/").then()
                .statusCode(403).body(containsString("AccessDenied"))
                .body(containsString("not authorized to perform: elasticache:DeleteUser"));
        query("DeleteUser", caller).formParam("UserId", ids[0]).when().post("/").then().statusCode(200);
    }

    @Test
    void aParameterGroupIsCheckedWithItsTags() {
        String admin = auth(ACCOUNT, REGION, "elasticache");
        String[] names = new String[2];
        for (int i = 0; i < 2; i++) {
            String team = i == 0 ? "blue" : "red";
            String name = team + "-" + suffix();
            query("CreateCacheParameterGroup", admin).formParam("CacheParameterGroupName", name)
                    .formParam("CacheParameterGroupFamily", "redis7").formParam("Description", "tags")
                    .formParam("Tags.Tag.1.Key", "team").formParam("Tags.Tag.1.Value", team)
                    .when().post("/").then().statusCode(200);
            cleanup.register(() -> query("DeleteCacheParameterGroup", admin)
                    .formParam("CacheParameterGroupName", name).when().post("/"));
            names[i] = name;
        }
        String caller = auth(blueOnly("elasticache:DeleteCacheParameterGroup").accessKeyId(), REGION, "elasticache");
        query("DeleteCacheParameterGroup", caller).formParam("CacheParameterGroupName", names[1]).when().post("/")
                .then().statusCode(403).body(containsString("AccessDenied"))
                .body(containsString("not authorized to perform: elasticache:DeleteCacheParameterGroup"));
        query("DeleteCacheParameterGroup", caller).formParam("CacheParameterGroupName", names[0]).when().post("/")
                .then().statusCode(200);
    }

    /**
     * ElastiCache's handlers find a user by its id whatever Region a request is signed for, so IAM checks that user
     * with its tags: a Deny on {@code team=red} refuses a delete of the red user signed for another Region.
     */
    @Test
    void aUserNamedFromAnotherRegionIsCheckedWithItsTags() {
        String admin = auth(ACCOUNT, REGION, "elasticache");
        String id = "red-" + suffix();
        query("CreateUser", admin).formParam("UserId", id).formParam("UserName", id)
                .formParam("Engine", "redis").formParam("AccessString", "on ~* +@all")
                .formParam("AuthenticationMode.Type", "password")
                .formParam("AuthenticationMode.Passwords.member.1", "password-0123456789")
                .formParam("Tags.Tag.1.Key", "team").formParam("Tags.Tag.1.Value", "red")
                .when().post("/").then().statusCode(200);
        cleanup.register(() -> query("DeleteUser", admin).formParam("UserId", id).when().post("/"));
        String name = "tags-" + suffix();
        String iam = auth(ACCOUNT, REGION, "iam");
        UserCredentials user = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), iam, name);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), iam, name, "not-red", """
                {"Version":"2012-10-17","Statement":[
                {"Effect":"Allow","Action":"elasticache:DeleteUser","Resource":"*"},
                {"Effect":"Deny","Action":"elasticache:DeleteUser","Resource":"*",
                 "Condition":{"StringEquals":{"aws:ResourceTag/team":"red"}}}]}""");

        query("DeleteUser", auth(user.accessKeyId(), "eu-west-1", "elasticache")).formParam("UserId", id)
                .when().post("/").then()
                .statusCode(403).body(containsString("not authorized to perform: elasticache:DeleteUser"));
    }

    /**
     * ElastiCache reads a user group's id in lower case, whatever case a request spells it in, and IAM checks the group
     * it finds: a caller allowed {@code elasticache:DeleteUserGroup} only on groups tagged {@code team=blue} deletes
     * the blue one named in upper case and is refused the red one.
     */
    @Test
    void aUserGroupSpelledInAnotherCaseIsCheckedWithItsTags() {
        String admin = auth(ACCOUNT, REGION, "elasticache");
        String[] ids = new String[2];
        for (int i = 0; i < 2; i++) {
            String team = i == 0 ? "blue" : "red";
            String id = team + "-" + suffix();
            query("CreateUserGroup", admin).formParam("UserGroupId", id).formParam("Engine", "redis")
                    .formParam("UserIds.member.1", "default")
                    .formParam("Tags.Tag.1.Key", "team").formParam("Tags.Tag.1.Value", team)
                    .when().post("/").then().statusCode(200);
            cleanup.register(() -> query("DeleteUserGroup", admin).formParam("UserGroupId", id).when().post("/"));
            ids[i] = id;
        }
        String caller = auth(blueOnly("elasticache:DeleteUserGroup").accessKeyId(), REGION, "elasticache");
        query("DeleteUserGroup", caller).formParam("UserGroupId", ids[1].toUpperCase(Locale.ROOT)).when().post("/")
                .then().statusCode(403).body(containsString("not authorized to perform: elasticache:DeleteUserGroup"));
        query("DeleteUserGroup", caller).formParam("UserGroupId", ids[0].toUpperCase(Locale.ROOT)).when().post("/")
                .then().statusCode(200);
    }

    private UserCredentials blueOnly(String action) {
        String name = "tags-" + suffix();
        String authorization = auth(ACCOUNT, REGION, "iam");
        UserCredentials user = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), authorization, name);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), authorization, name, "blue", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"%s","Resource":"*",
                "Condition":{"StringEquals":{"aws:ResourceTag/team":"blue"}}}]}""".formatted(action));
        return user;
    }

    /**
     * A Query call on the test's port: a cleanup runs after the test method, once Quarkus has reset RestAssured's port,
     * so every call names it.
     */
    private RequestSpecification query(String action, String authorization) {
        return given().port(endpoint.getPort()).formParam("Action", action).header("Authorization", authorization);
    }

    private static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
