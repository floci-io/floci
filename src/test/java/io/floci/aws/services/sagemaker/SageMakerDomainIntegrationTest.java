package io.floci.aws.services.sagemaker;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sagemaker.SageMakerClient;
import software.amazon.awssdk.services.sagemaker.model.CreateDomainResponse;

import java.util.ArrayList;
import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class SageMakerDomainIntegrationTest {
    private static final String AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/sagemaker/aws4_request";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void domainAndUserProfileHaveAControlPlaneLifecycle() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String name = "sm-domain-" + suffix;
        String profile = "user-" + suffix;
        String domainId = post("CreateDomain", """
                {"DomainName":"%s","AuthMode":"IAM",
                 "DefaultUserSettings":{"ExecutionRole":"arn:aws:iam::000000000000:role/SageMakerExecution"}}
                """.formatted(name)).then().statusCode(200)
                .body("DomainId", notNullValue())
                .extract().path("DomainId");

        try {
            post("DescribeDomain", "{\"DomainId\":\"%s\"}".formatted(domainId))
                    .then().statusCode(200)
                    .body("DomainName", equalTo(name))
                    .body("Status", equalTo("InService"));
            post("CreateUserProfile", """
                    {"DomainId":"%s","UserProfileName":"%s"}
                    """.formatted(domainId, profile)).then().statusCode(200)
                    .body("UserProfileArn", notNullValue());
            post("DescribeUserProfile", """
                    {"DomainId":"%s","UserProfileName":"%s"}
                    """.formatted(domainId, profile)).then().statusCode(200)
                    .body("Status", equalTo("InService"));
        } finally {
            post("DeleteUserProfile", """
                    {"DomainId":"%s","UserProfileName":"%s"}
                    """.formatted(domainId, profile));
            post("DeleteDomain", "{\"DomainId\":\"%s\"}".formatted(domainId));
        }
    }

    @Test
    void describeUnknownDomainUsesTheDocumentedResourceNotFoundError() {
        post("DescribeDomain", "{\"DomainId\":\"d-missing\"}")
                .then().statusCode(400).body("__type", equalTo("ResourceNotFound"));
    }

    @Test
    void describeUnknownUserProfileUsesTheDocumentedResourceNotFoundError() {
        post("DescribeUserProfile", """
                {"DomainId":"d-missing","UserProfileName":"missing"}
                """).then().statusCode(400).body("__type", equalTo("ResourceNotFound"));
    }

    @Test
    void sdkDomainAndProfileRoundTripIncludesUpdatesAndListOperations() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String name = "sdk-domain-" + suffix;
        String profile = "sdk-user-" + suffix;
        String role = "arn:aws:iam::111111111111:role/SageMakerExecution";
        try (SageMakerClient client = AwsTestClients.create(SageMakerClient.builder(),
                "111111111111", Region.US_EAST_1)) {
            CreateDomainResponse created = client.createDomain(request -> request.domainName(name).authMode("IAM")
                    .defaultUserSettings(settings -> settings.executionRole(role)));
            String domainId = created.domainId();
            assertNotNull(domainId);
            try {
                assertEquals(name, client.describeDomain(request -> request.domainId(domainId)).domainName());
                assertEquals(domainId, client.listDomains(request -> {}).domains().stream()
                        .filter(domain -> name.equals(domain.domainName())).findFirst().orElseThrow().domainId());
                client.createUserProfile(request -> request.domainId(domainId).userProfileName(profile));
                assertEquals(role, client.describeUserProfile(request -> request.domainId(domainId)
                        .userProfileName(profile)).userSettings().executionRole());
                assertEquals(profile, client.listUserProfiles(request -> request.domainIdEquals(domainId))
                        .userProfiles().get(0).userProfileName());
                client.updateUserProfile(request -> request.domainId(domainId).userProfileName(profile)
                        .userSettings(settings -> settings.executionRole(role + "Updated")));
                assertEquals(role + "Updated", client.describeUserProfile(request -> request.domainId(domainId)
                        .userProfileName(profile)).userSettings().executionRole());
                client.updateDomain(request -> request.domainId(domainId)
                        .defaultUserSettings(settings -> settings.executionRole(role + "Default")));
                assertEquals(role + "Default", client.describeDomain(request -> request.domainId(domainId))
                        .defaultUserSettings().executionRole());
                client.updateDomain(request -> request.domainId(domainId)
                        .appSecurityGroupManagement("Customer"));
                assertEquals("Customer", client.describeDomain(request -> request.domainId(domainId))
                        .appSecurityGroupManagementAsString());
                String auth = "AWS4-HMAC-SHA256 Credential=111111111111/20260205/us-east-1/sagemaker/aws4_request";
                post("UpdateDomain", """
                        {"DomainId":"%s","DomainSettingsForUpdate":
                         {"RStudioServerProDomainSettingsForUpdate":{"DomainExecutionRoleArn":"%s"}}}
                        """.formatted(domainId, role), auth).then().statusCode(200);
                post("DescribeDomain", "{\"DomainId\":\"%s\"}".formatted(domainId), auth)
                        .then().statusCode(200)
                        .body("DomainSettings.RStudioServerProDomainSettings.DomainExecutionRoleArn", equalTo(role));
            } finally {
                client.deleteUserProfile(request -> request.domainId(domainId).userProfileName(profile));
                client.deleteDomain(request -> request.domainId(domainId));
            }
        }
    }

    @Test
    void domainAndProfileTagsAreAvailableThroughSageMakerTagOperations() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String domainId = post("CreateDomain", """
                {"DomainName":"tag-domain-%s","AuthMode":"IAM","DefaultUserSettings":{},
                 "Tags":[{"Key":"team","Value":"blue"}]}
                """.formatted(suffix)).then().statusCode(200).extract().path("DomainId");
        String domainArn = post("DescribeDomain", "{\"DomainId\":\"%s\"}".formatted(domainId))
                .then().statusCode(200).extract().path("DomainArn");
        String profile = "tag-user-" + suffix;
        String profileArn = post("CreateUserProfile", """
                {"DomainId":"%s","UserProfileName":"%s","Tags":[{"Key":"stage","Value":"dev"}]}
                """.formatted(domainId, profile)).then().statusCode(200).extract().path("UserProfileArn");
        try {
            post("ListTags", "{\"ResourceArn\":\"%s\"}".formatted(domainArn))
                    .then().statusCode(200).body("Tags.find { it.Key == 'team' }.Value", equalTo("blue"));
            post("AddTags", """
                    {"ResourceArn":"%s","Tags":[{"Key":"owner","Value":"sdk"}]}
                    """.formatted(profileArn)).then().statusCode(200);
            post("ListTags", "{\"ResourceArn\":\"%s\"}".formatted(profileArn))
                    .then().statusCode(200).body("Tags", hasSize(2));
            post("DeleteTags", "{\"ResourceArn\":\"%s\",\"TagKeys\":[\"stage\"]}"
                    .formatted(profileArn)).then().statusCode(200);
            post("ListTags", "{\"ResourceArn\":\"%s\"}".formatted(profileArn))
                    .then().statusCode(200).body("Tags", hasSize(1))
                    .body("Tags[0].Key", equalTo("owner"));
        } finally {
            post("DeleteUserProfile", """
                    {"DomainId":"%s","UserProfileName":"%s"}
                    """.formatted(domainId, profile)).then().statusCode(200);
            post("DeleteDomain", "{\"DomainId\":\"%s\"}".formatted(domainId)).then().statusCode(200);
        }
    }

    @Test
    void malformedDomainResourceArnReturnsValidationErrorsForTagOperations() {
        String arn = "arn:aws:sagemaker:us-east-1:123456789012:domain:x";
        Response listed = post("ListTags", "{\"ResourceArn\":\"%s\"}".formatted(arn));
        Response added = post("AddTags", """
                {"ResourceArn":"%s","Tags":[{"Key":"forged","Value":"invalid"}]}
                """.formatted(arn));
        Response deleted = post("DeleteTags", "{\"ResourceArn\":\"%s\",\"TagKeys\":[\"forged\"]}"
                .formatted(arn));
        assertAll(
                () -> assertEquals(400, listed.statusCode()),
                () -> assertEquals(400, added.statusCode()),
                () -> assertEquals(400, deleted.statusCode()));
    }

    @Test
    void domainTypedArnCannotReachUserProfileTags() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String domainId = post("CreateDomain", """
                {"DomainName":"cross-type-%s","AuthMode":"IAM","DefaultUserSettings":{}}
                """.formatted(suffix)).then().statusCode(200).extract().path("DomainId");
        String profileName = "cross-type-user-" + suffix;
        String profileArn = post("CreateUserProfile", """
                {"DomainId":"%s","UserProfileName":"%s","Tags":[{"Key":"team","Value":"blue"}]}
                """.formatted(domainId, profileName)).then().statusCode(200).extract().path("UserProfileArn");
        String forgedArn = profileArn.replace("user-profile/", "domain:123456");
        try {
            Response listed = post("ListTags", "{\"ResourceArn\":\"%s\"}".formatted(forgedArn));
            Response added = post("AddTags", """
                    {"ResourceArn":"%s","Tags":[{"Key":"forged","Value":"invalid"}]}
                    """.formatted(forgedArn));
            Response deleted = post("DeleteTags", "{\"ResourceArn\":\"%s\",\"TagKeys\":[\"team\"]}"
                    .formatted(forgedArn));
            Response real = post("ListTags", "{\"ResourceArn\":\"%s\"}".formatted(profileArn));
            assertAll(
                    () -> assertEquals(400, listed.statusCode()),
                    () -> assertEquals(400, added.statusCode()),
                    () -> assertEquals(400, deleted.statusCode()),
                    () -> assertEquals(200, real.statusCode()),
                    () -> assertEquals(1, real.jsonPath().getList("Tags").size()),
                    () -> assertEquals("team", real.jsonPath().getString("Tags[0].Key")),
                    () -> assertEquals("blue", real.jsonPath().getString("Tags[0].Value")));
        } finally {
            post("DeleteUserProfile", """
                    {"DomainId":"%s","UserProfileName":"%s"}
                    """.formatted(domainId, profileName)).then().statusCode(200);
            post("DeleteDomain", "{\"DomainId\":\"%s\"}".formatted(domainId)).then().statusCode(200);
        }
    }

    @Test
    void domainDeletionRefusesLiveProfilesAndListTokensStayWithinTheirAccount() {
        String account = "222222222222";
        String auth = "AWS4-HMAC-SHA256 Credential=" + account
                + "/20260205/us-east-1/sagemaker/aws4_request";
        String suffix = Long.toString(System.nanoTime(), 36);
        String first = post("CreateDomain", """
                {"DomainName":"a-%s","AuthMode":"IAM","DefaultUserSettings":{}}
                """.formatted(suffix), auth).then().statusCode(200).extract().path("DomainId");
        String second = post("CreateDomain", """
                {"DomainName":"b-%s","AuthMode":"IAM","DefaultUserSettings":{}}
                """.formatted(suffix), auth).then().statusCode(200).extract().path("DomainId");
        String profile = "member-" + suffix;
        try {
            post("CreateUserProfile", """
                    {"DomainId":"%s","UserProfileName":"%s"}
                    """.formatted(first, profile), auth).then().statusCode(200);
            post("DeleteDomain", "{\"DomainId\":\"%s\"}".formatted(first), auth)
                    .then().statusCode(400).body("__type", equalTo("ResourceInUse"));
            post("DescribeDomain", "{\"DomainId\":\"%s\"}".formatted(first))
                    .then().statusCode(400).body("__type", equalTo("ResourceNotFound"));
            String token = post("ListDomains", "{\"MaxResults\":1}", auth)
                    .then().statusCode(200).body("Domains", hasSize(1))
                    .body("NextToken", notNullValue()).extract().path("NextToken");
            post("ListDomains", "{\"MaxResults\":1,\"NextToken\":\"%s\"}".formatted(token), auth)
                    .then().statusCode(200).body("Domains", hasSize(1));
            post("ListDomains", "{\"NextToken\":\"%s\"}".formatted(token))
                    .then().statusCode(400).body("__type", equalTo("ValidationException"));
        } finally {
            post("DeleteUserProfile", """
                    {"DomainId":"%s","UserProfileName":"%s"}
                    """.formatted(first, profile), auth).then().statusCode(200);
            post("DeleteDomain", "{\"DomainId\":\"%s\"}".formatted(first), auth)
                    .then().statusCode(200);
            post("DeleteDomain", "{\"DomainId\":\"%s\"}".formatted(second), auth)
                    .then().statusCode(200);
        }
    }

    @Test
    void listOperationsDefaultToTenResults() {
        String suffix = Long.toString(System.nanoTime(), 36);
        List<String> domains = new ArrayList<>();
        List<String> profiles = new ArrayList<>();
        try {
            for (int i = 0; i < 11; i++) {
                String id = post("CreateDomain", """
                        {"DomainName":"page-%s-%d","AuthMode":"IAM","DefaultUserSettings":{}}
                        """.formatted(suffix, i)).then().statusCode(200).extract().path("DomainId");
                domains.add(id);
            }
            String domainId = domains.get(0);
            for (int i = 0; i < 11; i++) {
                String name = "profile-" + suffix + "-" + i;
                post("CreateUserProfile", """
                        {"DomainId":"%s","UserProfileName":"%s"}
                        """.formatted(domainId, name)).then().statusCode(200);
                profiles.add(name);
            }
            Response domainPage = post("ListDomains", "{}");
            Response profilePage = post("ListUserProfiles", "{\"DomainIdEquals\":\"%s\"}"
                    .formatted(domainId));
            assertAll(
                    () -> assertEquals(10, domainPage.jsonPath().getList("Domains").size()),
                    () -> assertNotNull(domainPage.jsonPath().getString("NextToken")),
                    () -> assertEquals(10, profilePage.jsonPath().getList("UserProfiles").size()),
                    () -> assertNotNull(profilePage.jsonPath().getString("NextToken")));
        } finally {
            if (!domains.isEmpty()) {
                for (String name : profiles) {
                    post("DeleteUserProfile", """
                            {"DomainId":"%s","UserProfileName":"%s"}
                            """.formatted(domains.get(0), name)).then().statusCode(200);
                }
            }
            for (String id : domains) {
                post("DeleteDomain", "{\"DomainId\":\"%s\"}".formatted(id)).then().statusCode(200);
            }
        }
    }

    @Test
    void tagOperationsDoNotReachAnotherRegion() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String id = post("CreateDomain", """
                {"DomainName":"region-%s","AuthMode":"IAM","DefaultUserSettings":{},
                 "Tags":[{"Key":"team","Value":"blue"}]}
                """.formatted(suffix)).then().statusCode(200).extract().path("DomainId");
        String arn = post("DescribeDomain", "{\"DomainId\":\"%s\"}".formatted(id))
                .then().statusCode(200).extract().path("DomainArn");
        String west = "AWS4-HMAC-SHA256 Credential=test/20260205/us-west-2/sagemaker/aws4_request";
        try {
            Response listed = post("ListTags", "{\"ResourceArn\":\"%s\"}".formatted(arn), west);
            Response added = post("AddTags", """
                    {"ResourceArn":"%s","Tags":[{"Key":"owner","Value":"other-region"}]}
                    """.formatted(arn), west);
            Response deleted = post("DeleteTags", """
                    {"ResourceArn":"%s","TagKeys":["team"]}
                    """.formatted(arn), west);
            Response east = post("ListTags", "{\"ResourceArn\":\"%s\"}".formatted(arn));
            assertAll(
                    () -> assertEquals(400, listed.statusCode()),
                    () -> assertEquals(400, added.statusCode()),
                    () -> assertEquals(400, deleted.statusCode()),
                    () -> assertEquals(1, east.jsonPath().getList("Tags").size()),
                    () -> assertEquals("team", east.jsonPath().getString("Tags[0].Key")));
        } finally {
            post("DeleteDomain", "{\"DomainId\":\"%s\"}".formatted(id)).then().statusCode(200);
        }
    }

    @Test
    void forgedPartitionCannotReachDomainOrProfileTags() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String domainId = post("CreateDomain", """
                {"DomainName":"partition-%s","AuthMode":"IAM","DefaultUserSettings":{},
                 "Tags":[{"Key":"team","Value":"blue"}]}
                """.formatted(suffix)).then().statusCode(200).extract().path("DomainId");
        String domainArn = post("DescribeDomain", "{\"DomainId\":\"%s\"}".formatted(domainId))
                .then().statusCode(200).extract().path("DomainArn");
        String profileName = "partition-user-" + suffix;
        String profileArn = post("CreateUserProfile", """
                {"DomainId":"%s","UserProfileName":"%s",
                 "Tags":[{"Key":"stage","Value":"dev"}]}
                """.formatted(domainId, profileName)).then().statusCode(200)
                .extract().path("UserProfileArn");
        try {
            assertTrue(domainArn.startsWith("arn:aws:sagemaker:us-east-1:"));
            assertTrue(profileArn.startsWith("arn:aws:sagemaker:us-east-1:"));
            assertForgedPartitionRejected(domainArn, "team", "blue");
            assertForgedPartitionRejected(profileArn, "stage", "dev");
        } finally {
            post("DeleteUserProfile", """
                    {"DomainId":"%s","UserProfileName":"%s"}
                    """.formatted(domainId, profileName)).then().statusCode(200);
            post("DeleteDomain", "{\"DomainId\":\"%s\"}".formatted(domainId)).then().statusCode(200);
        }
    }

    @Test
    void actualGovCloudPartitionCanTagDomainsAndProfiles() {
        String govAuth = "AWS4-HMAC-SHA256 Credential=333333333333/20260205/us-gov-west-1/sagemaker/aws4_request";
        String suffix = Long.toString(System.nanoTime(), 36);
        String domainId = post("CreateDomain", """
                {"DomainName":"gov-%s","AuthMode":"IAM","DefaultUserSettings":{}}
                """.formatted(suffix), govAuth).then().statusCode(200).extract().path("DomainId");
        String domainArn = post("DescribeDomain", "{\"DomainId\":\"%s\"}".formatted(domainId), govAuth)
                .then().statusCode(200).extract().path("DomainArn");
        String profileName = "gov-user-" + suffix;
        String profileArn = post("CreateUserProfile", """
                {"DomainId":"%s","UserProfileName":"%s"}
                """.formatted(domainId, profileName), govAuth).then().statusCode(200)
                .extract().path("UserProfileArn");
        try {
            assertTrue(domainArn.startsWith("arn:aws-us-gov:sagemaker:us-gov-west-1:"));
            assertTrue(profileArn.startsWith("arn:aws-us-gov:sagemaker:us-gov-west-1:"));
            for (String arn : List.of(domainArn, profileArn)) {
                post("AddTags", """
                        {"ResourceArn":"%s","Tags":[{"Key":"partition","Value":"gov"}]}
                        """.formatted(arn), govAuth).then().statusCode(200);
                post("ListTags", "{\"ResourceArn\":\"%s\"}".formatted(arn), govAuth)
                        .then().statusCode(200).body("Tags[0].Value", equalTo("gov"));
                post("DeleteTags", "{\"ResourceArn\":\"%s\",\"TagKeys\":[\"partition\"]}"
                        .formatted(arn), govAuth).then().statusCode(200);
                post("ListTags", "{\"ResourceArn\":\"%s\"}".formatted(arn), govAuth)
                        .then().statusCode(200).body("Tags", hasSize(0));
            }
        } finally {
            post("DeleteUserProfile", """
                    {"DomainId":"%s","UserProfileName":"%s"}
                    """.formatted(domainId, profileName), govAuth).then().statusCode(200);
            post("DeleteDomain", "{\"DomainId\":\"%s\"}".formatted(domainId), govAuth).then().statusCode(200);
        }
    }

    private void assertForgedPartitionRejected(String realArn, String originalKey, String originalValue) {
        String forgedArn = realArn.replace("arn:aws:", "arn:aws-us-gov:");
        Response listed = post("ListTags", "{\"ResourceArn\":\"%s\"}".formatted(forgedArn));
        Response added = post("AddTags", """
                {"ResourceArn":"%s","Tags":[{"Key":"forged","Value":"invalid"}]}
                """.formatted(forgedArn));
        Response deleted = post("DeleteTags", "{\"ResourceArn\":\"%s\",\"TagKeys\":[\"%s\"]}"
                .formatted(forgedArn, originalKey));
        Response real = post("ListTags", "{\"ResourceArn\":\"%s\"}".formatted(realArn));
        assertAll(
                () -> assertEquals(400, listed.statusCode()),
                () -> assertEquals(400, added.statusCode()),
                () -> assertEquals(400, deleted.statusCode()),
                () -> assertEquals(200, real.statusCode()),
                () -> assertEquals(1, real.jsonPath().getList("Tags").size()),
                () -> assertEquals(originalKey, real.jsonPath().getString("Tags[0].Key")),
                () -> assertEquals(originalValue, real.jsonPath().getString("Tags[0].Value")));
    }

    @Test
    void userProfileNamesAreCaseInsensitive() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String domainId = post("CreateDomain", """
                {"DomainName":"name-%s","AuthMode":"IAM","DefaultUserSettings":{}}
                """.formatted(suffix)).then().statusCode(200).extract().path("DomainId");
        String original = "Alice-" + suffix;
        String lower = "alice-" + suffix;
        try {
            post("CreateUserProfile", """
                    {"DomainId":"%s","UserProfileName":"%s"}
                    """.formatted(domainId, original)).then().statusCode(200);
            Response duplicate = post("CreateUserProfile", """
                    {"DomainId":"%s","UserProfileName":"%s"}
                    """.formatted(domainId, lower));
            Response described = post("DescribeUserProfile", """
                    {"DomainId":"%s","UserProfileName":"%s"}
                    """.formatted(domainId, lower));
            assertAll(
                    () -> assertEquals(400, duplicate.statusCode()),
                    () -> assertEquals(200, described.statusCode()),
                    () -> assertEquals(original, described.jsonPath().getString("UserProfileName")));
        } finally {
            post("DeleteUserProfile", """
                    {"DomainId":"%s","UserProfileName":"%s"}
                    """.formatted(domainId, original));
            post("DeleteUserProfile", """
                    {"DomainId":"%s","UserProfileName":"%s"}
                    """.formatted(domainId, lower));
            post("DeleteDomain", "{\"DomainId\":\"%s\"}".formatted(domainId)).then().statusCode(200);
        }
    }

    private Response post(String action, String body) {
        return post(action, body, AUTH);
    }

    private Response post(String action, String body, String auth) {
        return given().header("Authorization", auth)
                .header("X-Amz-Target", "SageMaker." + action)
                .contentType("application/x-amz-json-1.1")
                .body(body)
                .when().post("/");
    }
}
