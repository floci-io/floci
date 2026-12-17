package io.floci.aws.services.sagemaker;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.sagemaker.model.SageMakerDomainEntities.DomainResource;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.core.storage.StorageBackend;
import io.quarkus.arc.ClientProxy;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sagemaker.SageMakerClient;
import software.amazon.awssdk.services.sagemaker.model.CreateDomainResponse;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;

import static io.floci.aws.core.storage.AccountAwareStorageBackend.getInAccount;
import static io.floci.aws.core.storage.AccountAwareStorageBackend.putInAccount;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class SageMakerDomainIntegrationTest {
    private static final String AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/sagemaker/aws4_request";

    @Inject
    SageMakerDomainService domainService;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void domainAndUserProfileHaveAControlPlaneLifecycle() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String name = "sm-domain-" + suffix;
        String profile = "user-" + suffix;
        String domainId = null;
        boolean profileCreated = false;
        try {
            domainId = post("CreateDomain", """
                    {"DomainName":"%s","AuthMode":"IAM",
                     "DefaultUserSettings":{"ExecutionRole":"arn:aws:iam::000000000000:role/SageMakerExecution"}}
                    """.formatted(name)).then().statusCode(200)
                    .body("DomainId", notNullValue())
                    .extract().path("DomainId");
            post("DescribeDomain", "{\"DomainId\":\"%s\"}".formatted(domainId))
                    .then().statusCode(200)
                    .body("DomainName", equalTo(name))
                    .body("Status", equalTo("InService"));
            post("CreateUserProfile", """
                    {"DomainId":"%s","UserProfileName":"%s"}
                    """.formatted(domainId, profile)).then().statusCode(200)
                    .body("UserProfileArn", notNullValue());
            profileCreated = true;
            post("DescribeUserProfile", """
                    {"DomainId":"%s","UserProfileName":"%s"}
                    """.formatted(domainId, profile)).then().statusCode(200)
                    .body("Status", equalTo("InService"));
        } finally {
            if (domainId != null) {
                if (profileCreated) {
                    post("DeleteUserProfile", """
                            {"DomainId":"%s","UserProfileName":"%s"}
                            """.formatted(domainId, profile)).then().statusCode(200);
                }
                post("DeleteDomain", "{\"DomainId\":\"%s\"}".formatted(domainId))
                        .then().statusCode(200);
            }
        }
    }

    @Test
    void profileDescribeDoesNotEchoDomainDefaultsAsProfileSettings() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String domainId = null;
        String profile = "settings-" + suffix;
        boolean profileCreated = false;
        try {
            domainId = post("CreateDomain", """
                    {"DomainName":"settings-domain-%s","AuthMode":"IAM",
                     "DefaultUserSettings":{"ExecutionRole":"arn:aws:iam::000000000000:role/DomainDefault"}}
                    """.formatted(suffix)).then().statusCode(200).extract().path("DomainId");
            post("CreateUserProfile", """
                    {"DomainId":"%s","UserProfileName":"%s"}
                    """.formatted(domainId, profile)).then().statusCode(200);
            profileCreated = true;
            post("DescribeUserProfile", """
                    {"DomainId":"%s","UserProfileName":"%s"}
                    """.formatted(domainId, profile)).then().statusCode(200)
                    .body("UserSettings.ExecutionRole", equalTo(null));
        } finally {
            if (domainId != null) {
                if (profileCreated) {
                    post("DeleteUserProfile", """
                            {"DomainId":"%s","UserProfileName":"%s"}
                            """.formatted(domainId, profile)).then().statusCode(200);
                }
                post("DeleteDomain", "{\"DomainId\":\"%s\"}".formatted(domainId))
                        .then().statusCode(200);
            }
        }
    }

    @Test
    void profileErrorsNameMissingDomainAndStoredProfileArn() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String missing = "d-missing";
        post("CreateUserProfile", """
                {"DomainId":"%s","UserProfileName":"missing-%s"}
                """.formatted(missing, suffix)).then().statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("Domain [" + missing + "] does not exist"));
        String domainId = null;
        String profile = "error-profile-" + suffix;
        boolean profileCreated = false;
        try {
            domainId = post("CreateDomain", """
                    {"DomainName":"error-domain-%s","AuthMode":"IAM","DefaultUserSettings":{}}
                    """.formatted(suffix)).then().statusCode(200).extract().path("DomainId");
            String arn = post("CreateUserProfile", """
                    {"DomainId":"%s","UserProfileName":"%s"}
                    """.formatted(domainId, profile)).then().statusCode(200)
                    .extract().path("UserProfileArn");
            profileCreated = true;
            post("CreateUserProfile", """
                    {"DomainId":"%s","UserProfileName":"%s"}
                    """.formatted(domainId, profile)).then().statusCode(400)
                    .body("message", containsString(arn));
            post("DeleteUserProfile", """
                    {"DomainId":"%s","UserProfileName":"%s"}
                    """.formatted(domainId, profile)).then().statusCode(200);
            profileCreated = false;
            post("DescribeUserProfile", """
                    {"DomainId":"%s","UserProfileName":"%s"}
                    """.formatted(domainId, profile)).then().statusCode(400)
                    .body("message", containsString(arn));
        } finally {
            if (domainId != null) {
                if (profileCreated) {
                    post("DeleteUserProfile", """
                            {"DomainId":"%s","UserProfileName":"%s"}
                            """.formatted(domainId, profile)).then().statusCode(200);
                }
                post("DeleteDomain", "{\"DomainId\":\"%s\"}".formatted(domainId))
                        .then().statusCode(200);
            }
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
                assertEquals(null, client.describeUserProfile(request -> request.domainId(domainId)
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
        String domainId = null;
        String profile = "tag-user-" + suffix;
        boolean profileCreated = false;
        try {
            domainId = post("CreateDomain", """
                    {"DomainName":"tag-domain-%s","AuthMode":"IAM","DefaultUserSettings":{},
                     "Tags":[{"Key":"team","Value":"blue"}]}
                    """.formatted(suffix)).then().statusCode(200).extract().path("DomainId");
            String domainArn = post("DescribeDomain", "{\"DomainId\":\"%s\"}".formatted(domainId))
                    .then().statusCode(200).extract().path("DomainArn");
            String profileArn = post("CreateUserProfile", """
                    {"DomainId":"%s","UserProfileName":"%s","Tags":[{"Key":"stage","Value":"dev"}]}
                    """.formatted(domainId, profile)).then().statusCode(200).extract().path("UserProfileArn");
            profileCreated = true;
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
            if (domainId != null) {
                if (profileCreated) {
                    post("DeleteUserProfile", """
                            {"DomainId":"%s","UserProfileName":"%s"}
                            """.formatted(domainId, profile)).then().statusCode(200);
                }
                post("DeleteDomain", "{\"DomainId\":\"%s\"}".formatted(domainId))
                        .then().statusCode(200);
            }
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
    void domainArnRecognitionRequiresCompleteResourcePaths() {
        String prefix = "arn:aws:sagemaker:us-east-1:123456789012:";
        assertTrue(domainService.supportsArn(prefix + "domain/d-123"));
        assertTrue(domainService.supportsArn(prefix + "user-profile/d-123/Alice"));
        assertFalse(domainService.supportsArn(prefix + "domain/"));
        assertFalse(domainService.supportsArn(prefix + "domain/d-123/extra"));
        assertFalse(domainService.supportsArn(prefix + "user-profile/d-123"));
        assertFalse(domainService.supportsArn(prefix + "user-profile/d-123/"));
        assertFalse(domainService.supportsArn(prefix + "user-profile/d-123/Alice/extra"));
        assertFalse(domainService.supportsArn(prefix + "domain:d-123"));
        assertTrue(domainService.resolveStoredArn(prefix + "user-profile/d-123").isEmpty());
    }

    @Test
    void domainTypedArnCannotReachUserProfileTags() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String domainId = null;
        String profileName = "cross-type-user-" + suffix;
        boolean profileCreated = false;
        try {
            domainId = post("CreateDomain", """
                    {"DomainName":"cross-type-%s","AuthMode":"IAM","DefaultUserSettings":{}}
                    """.formatted(suffix)).then().statusCode(200).extract().path("DomainId");
            String profileArn = post("CreateUserProfile", """
                    {"DomainId":"%s","UserProfileName":"%s","Tags":[{"Key":"team","Value":"blue"}]}
                    """.formatted(domainId, profileName)).then().statusCode(200).extract().path("UserProfileArn");
            profileCreated = true;
            String forgedArn = profileArn.replace("user-profile/", "domain:123456");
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
            if (domainId != null) {
                if (profileCreated) {
                    post("DeleteUserProfile", """
                            {"DomainId":"%s","UserProfileName":"%s"}
                            """.formatted(domainId, profileName)).then().statusCode(200);
                }
                post("DeleteDomain", "{\"DomainId\":\"%s\"}".formatted(domainId))
                        .then().statusCode(200);
            }
        }
    }

    @Test
    void domainDeletionRefusesLiveProfilesAndListTokensStayWithinTheirAccount() {
        String account = "222222222222";
        String auth = "AWS4-HMAC-SHA256 Credential=" + account
                + "/20260205/us-east-1/sagemaker/aws4_request";
        String suffix = Long.toString(System.nanoTime(), 36);
        String first = null;
        String second = null;
        String profile = "member-" + suffix;
        boolean profileCreated = false;
        try {
            first = post("CreateDomain", """
                    {"DomainName":"a-%s","AuthMode":"IAM","DefaultUserSettings":{}}
                    """.formatted(suffix), auth).then().statusCode(200).extract().path("DomainId");
            second = post("CreateDomain", """
                    {"DomainName":"b-%s","AuthMode":"IAM","DefaultUserSettings":{}}
                    """.formatted(suffix), auth).then().statusCode(200).extract().path("DomainId");
            post("CreateUserProfile", """
                    {"DomainId":"%s","UserProfileName":"%s"}
                    """.formatted(first, profile), auth).then().statusCode(200);
            profileCreated = true;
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
            if (first != null) {
                if (profileCreated) {
                    post("DeleteUserProfile", """
                            {"DomainId":"%s","UserProfileName":"%s"}
                            """.formatted(first, profile), auth).then().statusCode(200);
                }
                post("DeleteDomain", "{\"DomainId\":\"%s\"}".formatted(first), auth)
                        .then().statusCode(200);
            }
            if (second != null) {
                post("DeleteDomain", "{\"DomainId\":\"%s\"}".formatted(second), auth)
                        .then().statusCode(200);
            }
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
    void listDomainsContinuesAfterItsPageAnchorIsDeleted() {
        String auth = "AWS4-HMAC-SHA256 Credential=343434343434/20260205/us-east-1/sagemaker/aws4_request";
        String suffix = Long.toString(System.nanoTime(), 36);
        List<String> created = new ArrayList<>();
        try {
            for (int i = 0; i < 2; i++) {
                String id = post("CreateDomain", """
                        {"DomainName":"cursor-%s-%d","AuthMode":"IAM","DefaultUserSettings":{}}
                        """.formatted(suffix, i), auth).then().statusCode(200).extract().path("DomainId");
                created.add(id);
            }
            Response first = post("ListDomains", "{\"MaxResults\":1}", auth);
            first.then().statusCode(200).body("Domains", hasSize(1)).body("NextToken", notNullValue());
            String anchor = first.jsonPath().getString("Domains[0].DomainId");
            String token = first.jsonPath().getString("NextToken");
            post("DeleteDomain", "{\"DomainId\":\"%s\"}".formatted(anchor), auth)
                    .then().statusCode(200);
            created.remove(anchor);
            post("ListDomains", "{\"MaxResults\":1,\"NextToken\":\"%s\"}".formatted(token), auth)
                    .then().statusCode(200).body("Domains", hasSize(1))
                    .body("Domains[0].DomainId", equalTo(created.getFirst()));
        } finally {
            for (String id : created) {
                post("DeleteDomain", "{\"DomainId\":\"%s\"}".formatted(id), auth)
                        .then().statusCode(200);
            }
        }
    }

    @Test
    void listUserProfilesKeepsItsSortPositionWhenAnchorIsUpdated() throws InterruptedException {
        String suffix = Long.toString(System.nanoTime(), 36);
        String domainId = null;
        List<String> profiles = new ArrayList<>();
        try {
            domainId = post("CreateDomain", """
                    {"DomainName":"profile-cursor-%s","AuthMode":"IAM","DefaultUserSettings":{}}
                    """.formatted(suffix)).then().statusCode(200).extract().path("DomainId");
            for (int i = 0; i < 3; i++) {
                String name = "cursor-user-" + suffix + "-" + i;
                post("CreateUserProfile", """
                        {"DomainId":"%s","UserProfileName":"%s"}
                        """.formatted(domainId, name)).then().statusCode(200);
                profiles.add(name);
            }
            String request = """
                    {"DomainIdEquals":"%s","SortBy":"LastModifiedTime","SortOrder":"Ascending","MaxResults":1}
                    """.formatted(domainId);
            Response first = post("ListUserProfiles", request);
            first.then().statusCode(200).body("UserProfiles", hasSize(1)).body("NextToken", notNullValue());
            String anchor = first.jsonPath().getString("UserProfiles[0].UserProfileName");
            String token = first.jsonPath().getString("NextToken");
            Thread.sleep(50);
            post("UpdateUserProfile", """
                    {"DomainId":"%s","UserProfileName":"%s","UserSettings":{}}
                    """.formatted(domainId, anchor)).then().statusCode(200);
            String nextRequest = """
                    {"DomainIdEquals":"%s","SortBy":"LastModifiedTime","SortOrder":"Ascending",
                     "MaxResults":1,"NextToken":"%s"}
                    """.formatted(domainId, token);
            Response next = post("ListUserProfiles", nextRequest);
            next.then().statusCode(200).body("UserProfiles", hasSize(1));
            String returned = next.jsonPath().getString("UserProfiles[0].UserProfileName");
            assertTrue(profiles.contains(returned) && !anchor.equals(returned));
        } finally {
            if (domainId != null) {
                for (String name : profiles) {
                    post("DeleteUserProfile", """
                            {"DomainId":"%s","UserProfileName":"%s"}
                            """.formatted(domainId, name)).then().statusCode(200);
                }
                post("DeleteDomain", "{\"DomainId\":\"%s\"}".formatted(domainId))
                        .then().statusCode(200);
            }
        }
    }

    @Test
    void tagOperationsDoNotReachAnotherRegion() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String id = null;
        String west = "AWS4-HMAC-SHA256 Credential=test/20260205/us-west-2/sagemaker/aws4_request";
        try {
            id = post("CreateDomain", """
                    {"DomainName":"region-%s","AuthMode":"IAM","DefaultUserSettings":{},
                     "Tags":[{"Key":"team","Value":"blue"}]}
                    """.formatted(suffix)).then().statusCode(200).extract().path("DomainId");
            String arn = post("DescribeDomain", "{\"DomainId\":\"%s\"}".formatted(id))
                    .then().statusCode(200).extract().path("DomainArn");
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
            if (id != null) {
                post("DeleteDomain", "{\"DomainId\":\"%s\"}".formatted(id)).then().statusCode(200);
            }
        }
    }

    @Test
    void forgedPartitionCannotReachDomainOrProfileTags() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String domainId = null;
        String profileName = "partition-user-" + suffix;
        boolean profileCreated = false;
        try {
            domainId = post("CreateDomain", """
                    {"DomainName":"partition-%s","AuthMode":"IAM","DefaultUserSettings":{},
                     "Tags":[{"Key":"team","Value":"blue"}]}
                    """.formatted(suffix)).then().statusCode(200).extract().path("DomainId");
            String domainArn = post("DescribeDomain", "{\"DomainId\":\"%s\"}".formatted(domainId))
                    .then().statusCode(200).extract().path("DomainArn");
            String profileArn = post("CreateUserProfile", """
                    {"DomainId":"%s","UserProfileName":"%s",
                     "Tags":[{"Key":"stage","Value":"dev"}]}
                    """.formatted(domainId, profileName)).then().statusCode(200)
                    .extract().path("UserProfileArn");
            profileCreated = true;
            assertTrue(domainArn.startsWith("arn:aws:sagemaker:us-east-1:"));
            assertTrue(profileArn.startsWith("arn:aws:sagemaker:us-east-1:"));
            assertForgedPartitionRejected(domainArn, "team", "blue");
            assertForgedPartitionRejected(profileArn, "stage", "dev");
        } finally {
            if (domainId != null) {
                if (profileCreated) {
                    post("DeleteUserProfile", """
                            {"DomainId":"%s","UserProfileName":"%s"}
                            """.formatted(domainId, profileName)).then().statusCode(200);
                }
                post("DeleteDomain", "{\"DomainId\":\"%s\"}".formatted(domainId))
                        .then().statusCode(200);
            }
        }
    }

    @Test
    void actualGovCloudPartitionCanTagDomainsAndProfiles() {
        String govAuth = "AWS4-HMAC-SHA256 Credential=333333333333/20260205/us-gov-west-1/sagemaker/aws4_request";
        String suffix = Long.toString(System.nanoTime(), 36);
        String domainId = null;
        String profileName = "gov-user-" + suffix;
        boolean profileCreated = false;
        try {
            domainId = post("CreateDomain", """
                    {"DomainName":"gov-%s","AuthMode":"IAM","DefaultUserSettings":{}}
                    """.formatted(suffix), govAuth).then().statusCode(200).extract().path("DomainId");
            String domainArn = post("DescribeDomain", "{\"DomainId\":\"%s\"}".formatted(domainId), govAuth)
                    .then().statusCode(200).extract().path("DomainArn");
            String profileArn = post("CreateUserProfile", """
                    {"DomainId":"%s","UserProfileName":"%s"}
                    """.formatted(domainId, profileName), govAuth).then().statusCode(200)
                    .extract().path("UserProfileArn");
            profileCreated = true;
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
            if (domainId != null) {
                if (profileCreated) {
                    post("DeleteUserProfile", """
                            {"DomainId":"%s","UserProfileName":"%s"}
                            """.formatted(domainId, profileName), govAuth).then().statusCode(200);
                }
                post("DeleteDomain", "{\"DomainId\":\"%s\"}".formatted(domainId), govAuth)
                        .then().statusCode(200);
            }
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
    void domainNamesRejectInvalidArnSegments() {
        for (String name : List.of("invalid/name", "a".repeat(64))) {
            Response created = post("CreateDomain", """
                    {"DomainName":"%s","AuthMode":"IAM","DefaultUserSettings":{}}
                    """.formatted(name));
            try {
                created.then().statusCode(400).body("__type", equalTo("ValidationException"));
            } finally {
                if (created.statusCode() == 200) {
                    String domainId = created.jsonPath().getString("DomainId");
                    post("DeleteDomain", "{\"DomainId\":\"%s\"}".formatted(domainId))
                            .then().statusCode(200);
                }
            }
        }
    }

    @Test
    void userProfileNamesRejectInvalidArnSegments() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String domainId = null;
        try {
            domainId = post("CreateDomain", """
                    {"DomainName":"valid-%s","AuthMode":"IAM","DefaultUserSettings":{}}
                    """.formatted(suffix)).then().statusCode(200).extract().path("DomainId");
            for (String name : List.of("invalid/name", "a".repeat(64))) {
                Response created = post("CreateUserProfile", """
                        {"DomainId":"%s","UserProfileName":"%s"}
                        """.formatted(domainId, name));
                try {
                    created.then().statusCode(400).body("__type", equalTo("ValidationException"));
                } finally {
                    if (created.statusCode() == 200) {
                        post("DeleteUserProfile", """
                                {"DomainId":"%s","UserProfileName":"%s"}
                                """.formatted(domainId, name)).then().statusCode(200);
                    }
                }
            }
        } finally {
            if (domainId != null) {
                post("DeleteDomain", "{\"DomainId\":\"%s\"}".formatted(domainId))
                        .then().statusCode(200);
            }
        }
    }

    @Test
    void domainOptionsRejectUnknownEnumValuesOnCreateAndUpdate() {
        String suffix = Long.toString(System.nanoTime(), 36);
        List<String> fields = List.of("AppNetworkAccessType", "AppSecurityGroupManagement",
                "HomeEfsFileSystemCreation", "TagPropagation");
        for (int i = 0; i < fields.size(); i++) {
            String name = "invalid-option-" + suffix + "-" + i;
            String field = fields.get(i);
            Response created = post("CreateDomain", """
                    {"DomainName":"%s","AuthMode":"IAM","DefaultUserSettings":{},"%s":"Invalid"}
                    """.formatted(name, field));
            try {
                created.then().statusCode(400).body("__type", equalTo("ValidationException"));
            } finally {
                if (created.statusCode() == 200) {
                    post("DeleteDomain", "{\"DomainId\":\"%s\"}"
                            .formatted(created.jsonPath().getString("DomainId"))).then().statusCode(200);
                }
            }
        }
        String domainId = null;
        try {
            domainId = post("CreateDomain", """
                    {"DomainName":"valid-options-%s","AuthMode":"IAM","DefaultUserSettings":{}}
                    """.formatted(suffix)).then().statusCode(200).extract().path("DomainId");
            for (String field : fields) {
                String before = post("DescribeDomain", "{\"DomainId\":\"%s\"}".formatted(domainId))
                        .then().statusCode(200).extract().path(field);
                post("UpdateDomain", """
                        {"DomainId":"%s","%s":"Invalid"}
                        """.formatted(domainId, field)).then().statusCode(400)
                        .body("__type", equalTo("ValidationException"));
                String after = post("DescribeDomain", "{\"DomainId\":\"%s\"}".formatted(domainId))
                        .then().statusCode(200).extract().path(field);
                assertEquals(before, after);
            }
        } finally {
            if (domainId != null) {
                post("DeleteDomain", "{\"DomainId\":\"%s\"}".formatted(domainId))
                        .then().statusCode(200);
            }
        }
    }

    @Test
    void vpcOnlyDomainsRequireVpcAndSubnets() {
        String suffix = Long.toString(System.nanoTime(), 36);
        List<String> tooManySubnets = new ArrayList<>();
        for (int i = 0; i < 17; i++) {
            tooManySubnets.add("\"subnet-" + i + "\"");
        }
        List<String> requests = List.of(
                "{\"DomainName\":\"vpc-no-vpc-%s\",\"AuthMode\":\"IAM\",\"DefaultUserSettings\":{},"
                        + "\"AppNetworkAccessType\":\"VpcOnly\",\"SubnetIds\":[\"subnet-123\"]}",
                "{\"DomainName\":\"vpc-no-subnet-%s\",\"AuthMode\":\"IAM\",\"DefaultUserSettings\":{},"
                        + "\"AppNetworkAccessType\":\"VpcOnly\",\"VpcId\":\"vpc-123\"}",
                "{\"DomainName\":\"public-empty-subnets-%s\",\"AuthMode\":\"IAM\","
                        + "\"DefaultUserSettings\":{},\"SubnetIds\":[]}",
                "{\"DomainName\":\"public-many-subnets-%s\",\"AuthMode\":\"IAM\","
                        + "\"DefaultUserSettings\":{},\"SubnetIds\":["
                        + String.join(",", tooManySubnets) + "]}");
        for (String request : requests) {
            Response created = post("CreateDomain", request.formatted(suffix));
            try {
                created.then().statusCode(400).body("__type", equalTo("ValidationException"));
            } finally {
                if (created.statusCode() == 200) {
                    post("DeleteDomain", "{\"DomainId\":\"%s\"}"
                            .formatted(created.jsonPath().getString("DomainId"))).then().statusCode(200);
                }
            }
        }
        String domainId = null;
        try {
            domainId = post("CreateDomain", """
                    {"DomainName":"update-vpc-%s","AuthMode":"IAM","DefaultUserSettings":{}}
                    """.formatted(suffix)).then().statusCode(200).extract().path("DomainId");
            post("UpdateDomain", """
                    {"DomainId":"%s","AppNetworkAccessType":"VpcOnly","DefaultUserSettings":{"ExecutionRole":"bad"}}
                    """.formatted(domainId)).then().statusCode(400)
                    .body("__type", equalTo("ValidationException"));
            post("DescribeDomain", "{\"DomainId\":\"%s\"}".formatted(domainId))
                    .then().statusCode(200)
                    .body("AppNetworkAccessType", equalTo("PublicInternetOnly"))
                    .body("DefaultUserSettings.ExecutionRole", equalTo(null));
        } finally {
            if (domainId != null) {
                post("DeleteDomain", "{\"DomainId\":\"%s\"}".formatted(domainId))
                        .then().statusCode(200);
            }
        }
    }

    @Test
    void signOnFieldsFollowDomainAuthMode() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String iamDomain = null;
        String ssoDomain = null;
        String valid = "sso-valid-" + suffix;
        boolean validCreated = false;
        try {
            iamDomain = post("CreateDomain", """
                    {"DomainName":"iam-sign-on-%s","AuthMode":"IAM","DefaultUserSettings":{}}
                    """.formatted(suffix)).then().statusCode(200).extract().path("DomainId");
            ssoDomain = post("CreateDomain", """
                    {"DomainName":"sso-sign-on-%s","AuthMode":"SSO","DefaultUserSettings":{}}
                    """.formatted(suffix)).then().statusCode(200).extract().path("DomainId");
            assertUserProfileCreateRejected(iamDomain, "iam-sso-" + suffix,
                    ",\"SingleSignOnUserIdentifier\":\"UserName\",\"SingleSignOnUserValue\":\"alice\"");
            assertUserProfileCreateRejected(ssoDomain, "sso-missing-" + suffix, "");
            assertUserProfileCreateRejected(ssoDomain, "sso-no-value-" + suffix,
                    ",\"SingleSignOnUserIdentifier\":\"UserName\"");
            assertUserProfileCreateRejected(ssoDomain, "sso-wrong-identifier-" + suffix,
                    ",\"SingleSignOnUserIdentifier\":\"Email\",\"SingleSignOnUserValue\":\"alice\"");
            post("CreateUserProfile", """
                    {"DomainId":"%s","UserProfileName":"%s",
                     "SingleSignOnUserIdentifier":"UserName","SingleSignOnUserValue":"alice"}
                    """.formatted(ssoDomain, valid)).then().statusCode(200);
            validCreated = true;
        } finally {
            if (ssoDomain != null) {
                if (validCreated) {
                    post("DeleteUserProfile", """
                            {"DomainId":"%s","UserProfileName":"%s"}
                            """.formatted(ssoDomain, valid)).then().statusCode(200);
                }
                post("DeleteDomain", "{\"DomainId\":\"%s\"}".formatted(ssoDomain))
                        .then().statusCode(200);
            }
            if (iamDomain != null) {
                post("DeleteDomain", "{\"DomainId\":\"%s\"}".formatted(iamDomain))
                        .then().statusCode(200);
            }
        }
    }

    private void assertUserProfileCreateRejected(String domainId, String name, String extraFields) {
        Response created = post("CreateUserProfile", """
                {"DomainId":"%s","UserProfileName":"%s"%s}
                """.formatted(domainId, name, extraFields));
        try {
            created.then().statusCode(400).body("__type", equalTo("ValidationException"));
        } finally {
            if (created.statusCode() == 200) {
                post("DeleteUserProfile", """
                        {"DomainId":"%s","UserProfileName":"%s"}
                        """.formatted(domainId, name)).then().statusCode(200);
            }
        }
    }

    @Test
    void domainDefaultsAreVisibleAndTagInputsRespectModelBounds() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String domainId = null;
        try {
            domainId = post("CreateDomain", """
                    {"DomainName":"defaults-%s","AuthMode":"IAM","DefaultUserSettings":{}}
                    """.formatted(suffix)).then().statusCode(200).extract().path("DomainId");
            Response described = post("DescribeDomain", "{\"DomainId\":\"%s\"}".formatted(domainId));
            described.then().statusCode(200)
                    .body("AppNetworkAccessType", equalTo("PublicInternetOnly"))
                    .body("HomeEfsFileSystemCreation", equalTo("Enabled"))
                    .body("TagPropagation", equalTo("DISABLED"));
            String arn = described.jsonPath().getString("DomainArn");
            List<String> tags = new ArrayList<>();
            for (int i = 0; i < 51; i++) {
                tags.add("{\"Key\":\"tag-" + i + "\",\"Value\":\"value\"}");
            }
            post("AddTags", "{\"ResourceArn\":\"%s\",\"Tags\":[%s]}"
                    .formatted(arn, String.join(",", tags))).then().statusCode(400)
                    .body("__type", equalTo("ValidationException"));
            post("ListTags", "{\"ResourceArn\":\"%s\"}".formatted(arn))
                    .then().statusCode(200).body("Tags", hasSize(0));
            post("ListTags", "{\"ResourceArn\":\"%s\",\"MaxResults\":49}"
                    .formatted(arn)).then().statusCode(400)
                    .body("__type", equalTo("ValidationException"));
            post("AddTags", "{\"ResourceArn\":\"%s\",\"Tags\":[%s]}"
                    .formatted(arn, String.join(",", tags.subList(0, 50))))
                    .then().statusCode(200).body("Tags", hasSize(50));
            post("AddTags", "{\"ResourceArn\":\"%s\",\"Tags\":[%s]}"
                    .formatted(arn, tags.get(50))).then().statusCode(400)
                    .body("__type", equalTo("ValidationException"));
            post("ListTags", "{\"ResourceArn\":\"%s\"}".formatted(arn))
                    .then().statusCode(200).body("Tags", hasSize(50));
        } finally {
            if (domainId != null) {
                post("DeleteDomain", "{\"DomainId\":\"%s\"}".formatted(domainId))
                        .then().statusCode(200);
            }
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void listTagsPaginatesAnOversizedStoredDomain() throws ReflectiveOperationException {
        String suffix = Long.toString(System.nanoTime(), 36);
        String domainId = null;
        try {
            domainId = post("CreateDomain", """
                    {"DomainName":"legacy-tags-%s","AuthMode":"IAM","DefaultUserSettings":{}}
                    """.formatted(suffix)).then().statusCode(200).extract().path("DomainId");
            Field field = SageMakerDomainService.class.getDeclaredField("domains");
            field.setAccessible(true);
            StorageBackend<String, DomainResource> store =
                    (StorageBackend<String, DomainResource>) field.get(ClientProxy.unwrap(domainService));
            String key = "us-east-1::" + domainId;
            String arn = post("DescribeDomain", "{\"DomainId\":\"%s\"}".formatted(domainId))
                    .then().statusCode(200).extract().path("DomainArn");
            String account = AwsArnUtils.parse(arn).accountId();
            synchronized (domainService) {
                DomainResource domain = getInAccount(store, account, key).orElseThrow();
                for (int i = 0; i < 51; i++) {
                    domain.tags.put("tag-" + i, "value");
                }
                putInAccount(store, account, key, domain);
            }
            Response first = post("ListTags", "{\"ResourceArn\":\"%s\",\"MaxResults\":100}"
                    .formatted(arn));
            first.then().statusCode(200).body("Tags", hasSize(50)).body("NextToken", notNullValue());
            String token = first.jsonPath().getString("NextToken");
            post("ListTags", "{\"ResourceArn\":\"%s\",\"MaxResults\":50,\"NextToken\":\"%s\"}"
                    .formatted(arn, token)).then().statusCode(200).body("Tags", hasSize(1))
                    .body("Tags[0].Key", equalTo("tag-9"));
            post("ListTags", "{\"ResourceArn\":\"%s\",\"MaxResults\":50,\"NextToken\":\"bad\"}"
                    .formatted(arn)).then().statusCode(400)
                    .body("__type", equalTo("ValidationException"));
        } finally {
            if (domainId != null) {
                post("DeleteDomain", "{\"DomainId\":\"%s\"}".formatted(domainId))
                        .then().statusCode(200);
            }
        }
    }

    @Test
    void userProfileNamesAreCaseInsensitive() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String domainId = null;
        String original = "Alice-" + suffix;
        String lower = "alice-" + suffix;
        boolean profileCreated = false;
        try {
            domainId = post("CreateDomain", """
                    {"DomainName":"name-%s","AuthMode":"IAM","DefaultUserSettings":{}}
                    """.formatted(suffix)).then().statusCode(200).extract().path("DomainId");
            post("CreateUserProfile", """
                    {"DomainId":"%s","UserProfileName":"%s"}
                    """.formatted(domainId, original)).then().statusCode(200);
            profileCreated = true;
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
            if (domainId != null) {
                if (profileCreated) {
                    post("DeleteUserProfile", """
                            {"DomainId":"%s","UserProfileName":"%s"}
                            """.formatted(domainId, original)).then().statusCode(200);
                }
                post("DeleteDomain", "{\"DomainId\":\"%s\"}".formatted(domainId))
                        .then().statusCode(200);
            }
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
