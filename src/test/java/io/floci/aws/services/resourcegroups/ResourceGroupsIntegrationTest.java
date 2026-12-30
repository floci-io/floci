package io.floci.aws.services.resourcegroups;

import io.floci.aws.core.common.ServiceRegistry;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class ResourceGroupsIntegrationTest {
    private static final String ACCOUNT = "111122223333";
    private static final String REGION = "eu-west-1";

    @Inject
    ServiceRegistry registry;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void standardServiceRegistrationIncludesResourceGroups() {
        assertTrue(registry.getEnabledServices().contains("resource-groups"));
    }

    private static String auth(String service, String account) {
        return "AWS4-HMAC-SHA256 Credential=" + account + "/20261008/" + REGION + "/" + service + "/aws4_request";
    }

    private static ValidatableResponse call(String path, Object body) {
        return given().header("Authorization", auth("resource-groups", ACCOUNT))
                .contentType("application/json").body(body).post(path).then();
    }

    @Test
    void publicCapacityPoolLifecycleUsesRealEc2Records() {
        String name = "pool-" + UUID.randomUUID();
        String reservation = given().header("Authorization", auth("ec2", ACCOUNT))
                .formParam("Action", "CreateCapacityReservation").formParam("InstanceType", "t3.micro")
                .formParam("InstancePlatform", "Linux/UNIX").formParam("AvailabilityZone", REGION + "a")
                .formParam("InstanceCount", 1).post("/").then().statusCode(200)
                .extract().xmlPath().getString("CreateCapacityReservationResponse.capacityReservation.capacityReservationArn");
        String id = reservation.substring(reservation.lastIndexOf('/') + 1);
        try {
            String arn = call("/groups", "{\"Name\":\"" + name + "\",\"Configuration\":"
                    + ResourceGroupsServiceTest.CONFIGURATION + "}").statusCode(200)
                    .body("GroupConfiguration.Status", equalTo("UPDATE_COMPLETE"))
                    .extract().path("Group.GroupArn");
            try {
                call("/get-group", Map.of("GroupName", name)).statusCode(200).body("Group.GroupArn", equalTo(arn));
                call("/group-resources", Map.of("Group", arn, "ResourceArns", new String[]{reservation}))
                        .statusCode(200).body("Succeeded", contains(reservation)).body("Failed", empty())
                        .body("Pending", empty());
                call("/list-group-resources", Map.of("Group", arn)).statusCode(200)
                        .body("ResourceIdentifiers[0].ResourceArn", equalTo(reservation))
                        .body("Resources[0].Identifier.ResourceType", equalTo(ResourceGroupsService.RESOURCE_TYPE));
                given().header("Authorization", auth("resource-groups", "444455556666"))
                        .contentType("application/json").body(Map.of("GroupName", name))
                        .post("/get-group").then().statusCode(404).body("__type", equalTo("NotFoundException"));
            } finally {
                call("/delete-group", Map.of("GroupName", name)).statusCode(200).body("Group.GroupArn", equalTo(arn));
            }
            call("/get-group", Map.of("GroupName", name)).statusCode(404);
            given().header("Authorization", auth("ec2", ACCOUNT))
                    .formParam("Action", "DescribeCapacityReservations").formParam("CapacityReservationId.1", id)
                    .post("/").then().statusCode(200)
                    .body("DescribeCapacityReservationsResponse.capacityReservationSet.item.state", equalTo("active"));
        } finally {
            given().header("Authorization", auth("ec2", ACCOUNT))
                    .formParam("Action", "CancelCapacityReservation").formParam("CapacityReservationId", id)
                    .post("/").then().statusCode(200);
        }
    }

    @Test
    void tagQueryGroupIsListedAndResolvesTheResourcesItsTagsMatch() {
        String name = "tagged-" + UUID.randomUUID();
        String value = "value-" + UUID.randomUUID();
        String resource = "arn:aws:ec2:" + REGION + ":" + ACCOUNT + ":instance/i-" + UUID.randomUUID();
        String query = "{\"ResourceTypeFilters\":[\"AWS::AllSupported\"],"
                + "\"TagFilters\":[{\"Key\":\"rg-env\",\"Values\":[\"" + value + "\"]}]}";
        Map<String, String> resourceQuery = Map.of("Type", "TAG_FILTERS_1_0", "Query", query);
        tagging("TagResources", "{\"ResourceARNList\":[\"" + resource + "\"],\"Tags\":{\"rg-env\":\"" + value + "\"}}");
        try {
            String arn = call("/groups", Map.of("Name", name, "Description", "tagged resources",
                    "ResourceQuery", resourceQuery)).statusCode(200)
                    .body("Group.Name", equalTo(name))
                    .body("ResourceQuery.Type", equalTo("TAG_FILTERS_1_0"))
                    .body("ResourceQuery.Query", equalTo(query))
                    .body("$", not(hasKey("GroupConfiguration")))
                    .extract().path("Group.GroupArn");
            try {
                call("/get-group-query", Map.of("Group", arn)).statusCode(200)
                        .body("GroupQuery.GroupName", equalTo(name))
                        .body("GroupQuery.ResourceQuery.Query", equalTo(query));
                call("/groups-list", Map.of("Filters", new Object[]{
                        Map.of("Name", "resource-type", "Values", new String[]{"AWS::AllSupported"})}))
                        .statusCode(200)
                        .body("GroupIdentifiers.find { it.GroupName == '" + name + "' }.GroupArn", equalTo(arn))
                        .body("GroupIdentifiers.find { it.GroupName == '" + name + "' }.Description",
                                equalTo("tagged resources"))
                        .body("Groups.find { it.Name == '" + name + "' }.GroupArn", equalTo(arn));
                call("/groups-list", Map.of("Filters", new Object[]{Map.of("Name", "configuration-type",
                        "Values", new String[]{"AWS::EC2::CapacityReservationPool"})})).statusCode(200)
                        .body("GroupIdentifiers.GroupName", not(hasItem(name)));
                call("/list-group-resources", Map.of("Group", arn)).statusCode(200)
                        .body("ResourceIdentifiers.ResourceArn", contains(resource))
                        .body("Resources.Identifier.ResourceArn", contains(resource));
                call("/group-resources", Map.of("Group", arn, "ResourceArns", new String[]{resource}))
                        .statusCode(400).body("__type", equalTo("BadRequestException"));
                tagging("UntagResources", "{\"ResourceARNList\":[\"" + resource + "\"],\"TagKeys\":[\"rg-env\"]}");
                call("/list-group-resources", Map.of("Group", arn)).statusCode(200)
                        .body("ResourceIdentifiers", empty());
            } finally {
                call("/delete-group", Map.of("Group", arn)).statusCode(200);
            }
            call("/groups-list", "{}").statusCode(200).body("GroupIdentifiers.GroupName", not(hasItem(name)));
        } finally {
            tagging("UntagResources", "{\"ResourceARNList\":[\"" + resource + "\"],\"TagKeys\":[\"rg-env\"]}");
        }
    }

    @Test
    void listGroupsPagesWithTheQueryStringMembersOfItsModel() {
        String prefix = "paged-" + UUID.randomUUID() + "-";
        for (String suffix : new String[]{"a", "b"}) {
            call("/groups", "{\"Name\":\"" + prefix + suffix + "\",\"Configuration\":"
                    + ResourceGroupsServiceTest.CONFIGURATION + "}").statusCode(200);
        }
        try {
            String account = "777788889999";
            given().header("Authorization", auth("resource-groups", account)).contentType("application/json")
                    .body("{}").post("/groups-list").then().statusCode(200).body("GroupIdentifiers", empty())
                    .body("$", not(hasKey("NextToken")));
            String token = given().header("Authorization", auth("resource-groups", ACCOUNT))
                    .contentType("application/json").queryParam("maxResults", 1).post("/groups-list").then()
                    .statusCode(200).body("GroupIdentifiers", hasSize(1)).body("Groups", hasSize(1))
                    .extract().path("NextToken");
            given().header("Authorization", auth("resource-groups", ACCOUNT)).contentType("application/json")
                    .queryParam("maxResults", 1).queryParam("nextToken", token).body("{}").post("/groups-list")
                    .then().statusCode(200).body("GroupIdentifiers", hasSize(1));
            given().header("Authorization", auth("resource-groups", ACCOUNT)).contentType("application/json")
                    .queryParam("maxResults", 51).body("{}").post("/groups-list").then().statusCode(400)
                    .body("__type", equalTo("BadRequestException"));
        } finally {
            for (String suffix : new String[]{"a", "b"}) {
                call("/delete-group", Map.of("Group", prefix + suffix)).statusCode(200);
            }
        }
    }

    private static void tagging(String operation, String body) {
        given().header("Authorization", auth("tagging", ACCOUNT))
                .header("X-Amz-Target", "ResourceGroupsTaggingAPI_20170126." + operation)
                .contentType("application/x-amz-json-1.1").body(body).post("/").then().statusCode(200)
                .body(containsString("\"FailedResourcesMap\":{}"));
    }

    @Test
    void standardRestErrorsRefuseUnsupportedAndMalformedRequests() {
        call("/groups", Map.of("Name", "unsupported", "ResourceQuery", Map.of())).statusCode(400)
                .body("__type", equalTo("BadRequestException"));
        call("/groups", Map.of("Name", "unsupported", "ResourceQuery",
                Map.of("Type", "CLOUDFORMATION_STACK_1_0", "Query", "{}"))).statusCode(400)
                .body("__type", equalTo("BadRequestException"));
        call("/get-group-query", Map.of("Group", "missing-" + UUID.randomUUID())).statusCode(404)
                .body("__type", equalTo("NotFoundException"));
        call("/groups", "[]").statusCode(400);
        call("/groups", "{").statusCode(400);
        call("/get-group", Map.of("GroupName", "missing-" + UUID.randomUUID())).statusCode(404);
    }

    @ParameterizedTest
    @ValueSource(strings = {"groups", "groups-list", "get-group", "get-group-query", "delete-group", "group-resources",
            "list-group-resources"})
    void s3BucketPostsKeepTheirOwnRoutes(String bucket) {
        String authorization = auth("s3", ACCOUNT);
        given().header("Authorization", authorization).contentType("application/xml")
                .body("<CreateBucketConfiguration><LocationConstraint>" + REGION
                        + "</LocationConstraint></CreateBucketConfiguration>")
                .put("/" + bucket).then().statusCode(200);
        try {
            given().header("Authorization", authorization).body("value").put("/" + bucket + "/key")
                    .then().statusCode(200);
            given().header("Authorization", authorization).contentType("application/xml")
                    .body("<Delete><Object><Key>key</Key></Object></Delete>").post("/" + bucket + "?delete")
                    .then().statusCode(200).body("DeleteResult.Deleted.Key", equalTo("key"));
            given().header("Authorization", authorization).get("/" + bucket + "/key")
                    .then().statusCode(404);
        } finally {
            given().header("Authorization", authorization).delete("/" + bucket + "/key");
            given().header("Authorization", authorization).delete("/" + bucket).then().statusCode(204);
        }
    }

    @Test
    void querySignedResourceGroupsRequestsReachTheSameController() {
        given().queryParam("X-Amz-Credential", ACCOUNT + "/20261020/" + REGION + "/resource-groups/aws4_request")
                .contentType("application/json").body(Map.of("Group", "missing-" + UUID.randomUUID()))
                .post("/get-group").then().statusCode(404).body("__type", equalTo("NotFoundException"));
        given().contentType("application/json").body("{}").post("/_rg/groups").then().statusCode(400)
                .body(containsString("<Code>InvalidBucketName</Code>"));
    }

    @Test
    void groupIsUpdatedTaggedSearchedAndUngroupedOverItsPublicRoutes() {
        String name = "updated-" + UUID.randomUUID();
        String query = "{\"ResourceTypeFilters\":[\"AWS::AllSupported\"],"
                + "\"TagFilters\":[{\"Key\":\"" + name + "\"}]}";
        Map<String, String> resourceQuery = Map.of("Type", "TAG_FILTERS_1_0", "Query", query);
        String arn = call("/groups", "{\"Name\":\"" + name + "\",\"Configuration\":"
                + ResourceGroupsServiceTest.CONFIGURATION + "}").statusCode(200).extract().path("Group.GroupArn");
        try {
            call("/update-group", Map.of("Group", name, "Description", "new text")).statusCode(200)
                    .body("Group.Description", equalTo("new text")).body("Group.GroupArn", equalTo(arn));
            call("/put-group-configuration", "{\"Group\":\"" + name + "\",\"Configuration\":"
                    + ResourceGroupsServiceTest.CONFIGURATION + "}").statusCode(202).body(emptyString());
            call("/get-group-configuration", Map.of("Group", name)).statusCode(200)
                    .body("GroupConfiguration.Status", equalTo("UPDATE_COMPLETE"))
                    .body("GroupConfiguration.Configuration.Type", hasItem("AWS::EC2::CapacityReservationPool"));
            call("/update-group-query", Map.of("Group", name, "ResourceQuery", resourceQuery)).statusCode(400)
                    .body("__type", equalTo("BadRequestException"));
            String resource = "arn:aws:ec2:" + REGION + ":" + ACCOUNT + ":capacity-reservation/cr-00000000000000001";
            call("/ungroup-resources", Map.of("Group", name, "ResourceArns", new String[]{resource})).statusCode(200)
                    .body("Succeeded", empty()).body("Failed[0].ResourceArn", equalTo(resource))
                    .body("Pending", empty());
            call("/resources/search", Map.of("ResourceQuery", resourceQuery)).statusCode(200)
                    .body("ResourceIdentifiers", empty()).body("QueryErrors", empty());

            json().body(Map.of("Tags", Map.of("env", "dev", "team", "one"))).put("/resources/{arn}/tags", arn)
                    .then().statusCode(200).body("Arn", equalTo(arn)).body("Tags.env", equalTo("dev"));
            json().body(Map.of("Keys", new String[]{"team"})).patch("/resources/{arn}/tags", arn)
                    .then().statusCode(200).body("Arn", equalTo(arn)).body("Keys", contains("team"));
            json().get("/resources/{arn}/tags", arn).then().statusCode(200)
                    .body("Arn", equalTo(arn)).body("Tags", equalTo(Map.of("env", "dev")));
        } finally {
            call("/delete-group", Map.of("Group", name)).statusCode(200);
        }
        json().get("/resources/{arn}/tags", arn).then().statusCode(404)
                .body("__type", equalTo("NotFoundException"));
    }

    @Test
    void accountSettingsReportLifecycleEventsOff() {
        json().post("/get-account-settings").then()
                .statusCode(200).body("AccountSettings.GroupLifecycleEventsStatus", equalTo("INACTIVE"))
                .body("AccountSettings.GroupLifecycleEventsDesiredStatus", equalTo("INACTIVE"));
        call("/update-account-settings", Map.of("GroupLifecycleEventsDesiredStatus", "INACTIVE")).statusCode(200)
                .body("AccountSettings.GroupLifecycleEventsDesiredStatus", equalTo("INACTIVE"));
        call("/update-account-settings", Map.of("GroupLifecycleEventsDesiredStatus", "ACTIVE")).statusCode(400)
                .body("__type", equalTo("BadRequestException"));
    }

    private static RequestSpecification json() {
        return given().header("Authorization", auth("resource-groups", ACCOUNT)).contentType("application/json");
    }
}
