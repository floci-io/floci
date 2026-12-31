package io.floci.aws.services.identitystore;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;

@QuarkusTest
class IdentityStoreIntegrationTest {
    private static final String TYPE = "application/x-amz-json-1.1";
    private static final String AUTH = "AWS4-HMAC-SHA256 Credential=AKID/20260904/us-east-1/identitystore/aws4_request";
    private static final String STORE = "d-1234567890";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void completeLifecycleUsesAwsJson11Shapes() {
        String group = json("AWSIdentityStore.CreateGroup",
                "{\"IdentityStoreId\":\"" + STORE + "\",\"DisplayName\":\"PlatformAdmins\",\"Description\":\"Initial\"}")
                .statusCode(200).body("IdentityStoreId", equalTo(STORE)).extract().path("GroupId");
        String user = json("AWSIdentityStore.CreateUser",
                "{\"IdentityStoreId\":\"" + STORE + "\",\"UserName\":\"admin@example.com\",\"DisplayName\":\"Admin\"}")
                .statusCode(200).body("IdentityStoreId", equalTo(STORE)).extract().path("UserId");

        json("AWSIdentityStore.DescribeGroup",
                "{\"IdentityStoreId\":\"" + STORE + "\",\"GroupId\":\"" + group + "\"}")
                .statusCode(200)
                .body("DisplayName", equalTo("PlatformAdmins"))
                .body("CreatedAt", notNullValue());
        json("AWSIdentityStore.DescribeUser",
                "{\"IdentityStoreId\":\"" + STORE + "\",\"UserId\":\"" + user + "\"}")
                .statusCode(200)
                .body("UserName", equalTo("admin@example.com"))
                .body("CreatedAt", notNullValue());

        json("AWSIdentityStore.GetGroupId",
                "{\"IdentityStoreId\":\"" + STORE + "\",\"AlternateIdentifier\":{\"UniqueAttribute\":{\"AttributePath\":\"displayName\",\"AttributeValue\":\"PlatformAdmins\"}}}")
                .statusCode(200).body("GroupId", equalTo(group));
        json("AWSIdentityStore.GetUserId",
                "{\"IdentityStoreId\":\"" + STORE + "\",\"AlternateIdentifier\":{\"UniqueAttribute\":{\"AttributePath\":\"userName\",\"AttributeValue\":\"admin@example.com\"}}}")
                .statusCode(200).body("UserId", equalTo(user));

        json("AWSIdentityStore.UpdateGroup",
                "{\"IdentityStoreId\":\"" + STORE + "\",\"GroupId\":\"" + group + "\",\"Operations\":[{\"AttributePath\":\"description\",\"AttributeValue\":\"Updated\"}]}")
                .statusCode(200);
        json("AWSIdentityStore.UpdateUser",
                "{\"IdentityStoreId\":\"" + STORE + "\",\"UserId\":\"" + user + "\",\"Operations\":[{\"AttributePath\":\"displayName\",\"AttributeValue\":\"Updated Admin\"}]}")
                .statusCode(200);

        String membershipBody = "{\"IdentityStoreId\":\"" + STORE + "\",\"GroupId\":\"" + group
                + "\",\"MemberId\":{\"UserId\":\"" + user + "\"}}";
        String memberQuery = "{\"IdentityStoreId\":\"" + STORE + "\",\"GroupIds\":[\"" + group
                + "\"],\"MemberId\":{\"UserId\":\"" + user + "\"}}";
        json("AWSIdentityStore.IsMemberInGroups", memberQuery)
                .statusCode(200).body("Results[0].MembershipExists", equalTo(false));
        String membership = json("AWSIdentityStore.CreateGroupMembership", membershipBody)
                .statusCode(200).extract().path("MembershipId");
        json("AWSIdentityStore.DescribeGroupMembership",
                "{\"IdentityStoreId\":\"" + STORE + "\",\"MembershipId\":\"" + membership + "\"}")
                .statusCode(200).body("GroupId", equalTo(group)).body("CreatedAt", notNullValue());
        json("AWSIdentityStore.GetGroupMembershipId", membershipBody)
                .statusCode(200).body("MembershipId", equalTo(membership));
        json("AWSIdentityStore.ListGroupMemberships",
                "{\"IdentityStoreId\":\"" + STORE + "\",\"GroupId\":\"" + group + "\"}")
                .statusCode(200).body("GroupMemberships", hasSize(1));
        json("AWSIdentityStore.ListGroupMembershipsForMember",
                "{\"IdentityStoreId\":\"" + STORE + "\",\"MemberId\":{\"UserId\":\"" + user + "\"}}")
                .statusCode(200).body("GroupMemberships", hasSize(1));
        json("AWSIdentityStore.IsMemberInGroups", memberQuery)
                .statusCode(200).body("Results[0].MembershipExists", equalTo(true));

        json("AWSIdentityStore.DeleteGroupMembership",
                "{\"IdentityStoreId\":\"" + STORE + "\",\"MembershipId\":\"" + membership + "\"}")
                .statusCode(200);
        json("AWSIdentityStore.DeleteUser",
                "{\"IdentityStoreId\":\"" + STORE + "\",\"UserId\":\"" + user + "\"}")
                .statusCode(200);
        json("AWSIdentityStore.DeleteGroup",
                "{\"IdentityStoreId\":\"" + STORE + "\",\"GroupId\":\"" + group + "\"}")
                .statusCode(200);

        json("AWSIdentityStore.ListUsers", "{\"IdentityStoreId\":\"" + STORE + "\"}")
                .statusCode(200).body("Users", hasSize(0));
        json("AWSIdentityStore.ListGroups", "{\"IdentityStoreId\":\"" + STORE + "\"}")
                .statusCode(200).body("Groups", hasSize(0));
    }

    @Test
    void extensionsAreReturnedOnlyWhenRequested() {
        String store = "d-0987654321";
        String user = json("AWSIdentityStore.CreateUser",
                "{\"IdentityStoreId\":\"" + store + "\",\"UserName\":\"extensions@example.com\","
                        + "\"Extensions\":{\"aws:identitystore:enterprise\":{\"department\":\"Platform\"}}}")
                .statusCode(200).extract().path("UserId");

        String describe = "{\"IdentityStoreId\":\"" + store + "\",\"UserId\":\"" + user + "\"}";
        json("AWSIdentityStore.DescribeUser", describe)
                .statusCode(200).body("Extensions", nullValue());
        json("AWSIdentityStore.DescribeUser",
                "{\"IdentityStoreId\":\"" + store + "\",\"UserId\":\"" + user
                        + "\",\"Extensions\":[\"aws:identitystore:enterprise\"]}")
                .statusCode(200)
                .body("Extensions.'aws:identitystore:enterprise'.department", equalTo("Platform"));
    }

    @Test
    void createdUserIsEnabledAndUpdateUserCanDisableIt() {
        String store = "d-3333333333";
        String user = json("AWSIdentityStore.CreateUser",
                "{\"IdentityStoreId\":\"" + store + "\",\"UserName\":\"status-" + UUID.randomUUID() + "@example.com\"}")
                .statusCode(200).extract().path("UserId");
        try {
            String describe = "{\"IdentityStoreId\":\"" + store + "\",\"UserId\":\"" + user + "\"}";
            json("AWSIdentityStore.DescribeUser", describe)
                    .statusCode(200).body("UserStatus", equalTo("ENABLED"));
            json("AWSIdentityStore.ListUsers", "{\"IdentityStoreId\":\"" + store + "\"}")
                    .statusCode(200).body("Users.find { it.UserId == '" + user + "' }.UserStatus", equalTo("ENABLED"));

            json("AWSIdentityStore.UpdateUser",
                    "{\"IdentityStoreId\":\"" + store + "\",\"UserId\":\"" + user
                            + "\",\"Operations\":[{\"AttributePath\":\"userStatus\",\"AttributeValue\":\"DISABLED\"}]}")
                    .statusCode(200);
            json("AWSIdentityStore.DescribeUser", describe)
                    .statusCode(200).body("UserStatus", equalTo("DISABLED"));
        } finally {
            json("AWSIdentityStore.DeleteUser",
                    "{\"IdentityStoreId\":\"" + store + "\",\"UserId\":\"" + user + "\"}");
        }
    }

    @Test
    void duplicateUserReturnsConflict() {
        String body = "{\"IdentityStoreId\":\"d-1111111111\",\"UserName\":\"duplicate@example.com\"}";
        json("AWSIdentityStore.CreateUser", body).statusCode(200);
        json("AWSIdentityStore.CreateUser", body)
                .statusCode(400).body("__type", equalTo("ConflictException"));
    }

    @Test
    void updatesRejectImmutableAndResourceSpecificAttributePaths() {
        String store = "d-2222222222";
        String user = json("AWSIdentityStore.CreateUser",
                "{\"IdentityStoreId\":\"" + store + "\",\"UserName\":\"immutable@example.com\"}")
                .statusCode(200).extract().path("UserId");
        String group = json("AWSIdentityStore.CreateGroup",
                "{\"IdentityStoreId\":\"" + store + "\",\"DisplayName\":\"ImmutableGroup\"}")
                .statusCode(200).extract().path("GroupId");

        json("AWSIdentityStore.UpdateUser",
                "{\"IdentityStoreId\":\"" + store + "\",\"UserId\":\"" + user
                        + "\",\"Operations\":[{\"AttributePath\":\"UserId\",\"AttributeValue\":\"forbidden\"}]}")
                .statusCode(400).body("__type", equalTo("ValidationException"));
        json("AWSIdentityStore.UpdateGroup",
                "{\"IdentityStoreId\":\"" + store + "\",\"GroupId\":\"" + group
                        + "\",\"Operations\":[{\"AttributePath\":\"aws:identitystore:enterprise.department\","
                        + "\"AttributeValue\":\"forbidden\"}]}")
                .statusCode(400).body("__type", equalTo("ValidationException"));

        json("AWSIdentityStore.DescribeUser",
                "{\"IdentityStoreId\":\"" + store + "\",\"UserId\":\"" + user + "\"}")
                .statusCode(200)
                .body("UserId", equalTo(user))
                .body("UserName", equalTo("immutable@example.com"));
    }

    @Test
    void anIdentityStoreIsListedDescribedAndUpdatedByIdOrArn() {
        String store = "d-9067f2a3c1";
        String arn = "arn:aws:identitystore::000000000000:identitystore/" + store;
        json("AWSIdentityStore.ListIdentityStores", "{}")
                .statusCode(200)
                .body("IdentityStores", hasSize(1))
                .body("IdentityStores[0].IdentityStoreId", equalTo(store))
                .body("IdentityStores[0].IdentityStoreArn", equalTo(arn));
        json("AWSIdentityStore.UpdateIdentityStore", "{\"IdentityStoreId\":\"" + arn
                + "\",\"NetworkConfiguration\":{\"VpceAccessRequired\":false,\"ScimAllowSourceIps\":[\"0.0.0.0/0\"]}}")
                .statusCode(200)
                .body("IdentityStoreId", equalTo(store))
                .body("IdentityStoreArn", equalTo(arn))
                .body("NetworkConfiguration", nullValue());
        json("AWSIdentityStore.DescribeIdentityStore", "{\"IdentityStoreId\":\"" + store + "\"}")
                .statusCode(200)
                .body("IdentityStoreArn", equalTo(arn))
                .body("NetworkConfiguration.VpceAccessRequired", equalTo(false))
                .body("NetworkConfiguration.ScimAllowSourceIps[0]", equalTo("0.0.0.0/0"));
        json("AWSIdentityStore.ListUsers", "{\"IdentityStoreId\":\"" + arn + "\"}").statusCode(200);
        json("AWSIdentityStore.DescribeIdentityStore",
                "{\"IdentityStoreId\":\"" + arn.replace("000000000000", "210987654321") + "\"}")
                .statusCode(400).body("__type", equalTo("ResourceNotFoundException"));
        for (String malformed : List.of(arn + "x", "arn:aws:s3:::" + store)) {
            json("AWSIdentityStore.ListUsers", "{\"IdentityStoreId\":\"" + malformed + "\"}")
                    .statusCode(400).body("__type", equalTo("ValidationException"));
        }
        json("AWSIdentityStore.DescribeIdentityStore", "{\"IdentityStoreId\":\"store\"}")
                .statusCode(400).body("__type", equalTo("ValidationException"));
    }

    /**
     * The default account's IAM Identity Center instance holds its identity store, which an account outside that
     * account's organization cannot see, and a store no instance holds stays usable by any account. The refused
     * requests leave that account with no instance of its own.
     */
    @Test
    void anotherAccountCannotSeeTheDefaultAccountsIdentityStore() {
        String outsiderAccount = "210987654321";
        String outsider = "AWS4-HMAC-SHA256 Credential=" + outsiderAccount
                + "/20260904/us-east-1/identitystore/aws4_request";
        String owned = "d-9067f2a3c1";
        String userId = json("AWSIdentityStore.CreateUser",
                "{\"IdentityStoreId\":\"" + owned + "\",\"UserName\":\"owner-only-" + UUID.randomUUID()
                        + "@example.com\",\"DisplayName\":\"Owner Only\"}")
                .statusCode(200).extract().path("UserId");
        try {
            json(outsider, "AWSIdentityStore.DescribeUser",
                    "{\"IdentityStoreId\":\"" + owned + "\",\"UserId\":\"" + userId + "\"}")
                    .statusCode(400)
                    .body("__type", equalTo("ResourceNotFoundException"))
                    .body("ResourceType", equalTo("IDENTITY_STORE"));
            json(outsider, "AWSIdentityStore.ListIdentityStores", "{}")
                    .statusCode(200).body("IdentityStores", hasSize(0));
            json(outsider, "AWSIdentityStore.ListUsers", "{\"IdentityStoreId\":\"" + owned + "\"}")
                    .statusCode(400).body("__type", equalTo("ResourceNotFoundException"));
            json(outsider, "AWSIdentityStore.CreateUser",
                    "{\"IdentityStoreId\":\"" + owned + "\",\"UserName\":\"intruder-" + UUID.randomUUID()
                            + "@example.com\",\"DisplayName\":\"Intruder\"}")
                    .statusCode(400).body("__type", equalTo("ResourceNotFoundException"));
            json(outsider, "AWSIdentityStore.ListUsers", "{\"IdentityStoreId\":\"" + STORE + "\"}")
                    .statusCode(200);
            given()
                    .contentType(TYPE)
                    .header("Authorization", "AWS4-HMAC-SHA256 Credential=" + outsiderAccount
                            + "/20260904/us-east-1/sso/aws4_request")
                    .header("X-Amz-Target", "SWBExternalService.ListInstances")
                    .body("{}")
                    .post("/")
                    .then()
                    .statusCode(200)
                    .body("Instances", hasSize(0));
        } finally {
            json("AWSIdentityStore.DeleteUser",
                    "{\"IdentityStoreId\":\"" + owned + "\",\"UserId\":\"" + userId + "\"}");
        }
    }

    private static ValidatableResponse json(String target, String body) {
        return json(AUTH, target, body);
    }

    private static ValidatableResponse json(String auth, String target, String body) {
        return given()
                .contentType(TYPE)
                .header("Authorization", auth)
                .header("X-Amz-Target", target)
                .body(body)
                .post("/")
                .then();
    }
}
