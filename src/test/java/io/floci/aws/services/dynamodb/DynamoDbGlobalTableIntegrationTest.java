package io.floci.aws.services.dynamodb;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import io.restassured.parsing.Parser;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static io.floci.aws.testing.DynamoDbRequests.assertEpochMillisBetween;
import static io.floci.aws.testing.DynamoDbRequests.decimalAt;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;

/** CreateGlobalTable and its Describe, Update and List siblings, the 2017.11.29 API. */
@QuarkusTest
class DynamoDbGlobalTableIntegrationTest {

    @BeforeAll
    static void readTheJson10ResponsesAsJson() {
        RestAssured.registerParser("application/x-amz-json-1.0", Parser.JSON);
    }

    private static Response call(String target, String body) {
        return given()
            .header("X-Amz-Target", "DynamoDB_20120810." + target)
            .contentType("application/x-amz-json-1.0")
            .body(body.getBytes(StandardCharsets.UTF_8))
        .when().post("/");
    }

    private static void createTable(String name, boolean streams, String viewType) {
        String stream = streams
                ? ",\"StreamSpecification\":{\"StreamEnabled\":true,\"StreamViewType\":\"" + viewType + "\"}"
                : "";
        call("CreateTable", "{\"TableName\":\"" + name + "\","
                + "\"AttributeDefinitions\":[{\"AttributeName\":\"pk\",\"AttributeType\":\"S\"}],"
                + "\"KeySchema\":[{\"AttributeName\":\"pk\",\"KeyType\":\"HASH\"}],"
                + "\"BillingMode\":\"PAY_PER_REQUEST\"" + stream + "}")
            .then().statusCode(200);
    }

    @Test
    void createDescribeAndUpdateAGlobalTable() {
        String name = "gt-lifecycle-" + Long.toString(System.nanoTime(), 36);
        createTable(name, true, "NEW_AND_OLD_IMAGES");

        call("CreateGlobalTable", "{\"GlobalTableName\":\"" + name + "\","
                + "\"ReplicationGroup\":[{\"RegionName\":\"eu-west-1\"}]}")
            .then().statusCode(200)
            .body("GlobalTableDescription.GlobalTableName", is(name))
            .body("GlobalTableDescription.GlobalTableStatus", is("ACTIVE"))
            .body("GlobalTableDescription.ReplicationGroup.RegionName",
                    containsInAnyOrder("eu-west-1", "us-east-1"))
            .body("GlobalTableDescription.ReplicationGroup.ReplicaStatus", hasItem("ACTIVE"));

        call("DescribeGlobalTable", "{\"GlobalTableName\":\"" + name + "\"}")
            .then().statusCode(200)
            .body("GlobalTableDescription.ReplicationGroup.RegionName", hasItem("eu-west-1"));

        call("UpdateGlobalTable", "{\"GlobalTableName\":\"" + name + "\","
                + "\"ReplicaUpdates\":[{\"Create\":{\"RegionName\":\"ap-south-1\"}},"
                + "{\"Delete\":{\"RegionName\":\"eu-west-1\"}}]}")
            .then().statusCode(200)
            .body("GlobalTableDescription.ReplicationGroup.RegionName", hasItem("ap-south-1"))
            .body("GlobalTableDescription.ReplicationGroup.RegionName", not(hasItem("eu-west-1")));

        call("ListGlobalTables", "{}")
            .then().statusCode(200)
            .body("GlobalTables.GlobalTableName", hasItem(name));
    }

    @Test
    void updateGlobalTableKeepsTheGlobalTableWithoutOtherReplicas() {
        String name = "gt-last-" + Long.toString(System.nanoTime(), 36);
        createTable(name, true, "NEW_AND_OLD_IMAGES");
        call("CreateGlobalTable", "{\"GlobalTableName\":\"" + name + "\","
                + "\"ReplicationGroup\":[{\"RegionName\":\"eu-west-1\"}]}").then().statusCode(200);

        call("UpdateGlobalTable", "{\"GlobalTableName\":\"" + name + "\","
                + "\"ReplicaUpdates\":[{\"Delete\":{\"RegionName\":\"eu-west-1\"}}]}")
            .then().statusCode(200)
            .body("GlobalTableDescription.ReplicationGroup.RegionName", contains("us-east-1"));

        call("DescribeGlobalTable", "{\"GlobalTableName\":\"" + name + "\"}")
            .then().statusCode(200)
            .body("GlobalTableDescription.ReplicationGroup.RegionName", contains("us-east-1"));
    }

    @Test
    void creationDateTimeHasMilliseconds() throws Exception {
        String name = "gt-created-" + Long.toString(System.nanoTime(), 36);
        long before = System.currentTimeMillis();
        createTable(name, true, "NEW_AND_OLD_IMAGES");

        BigDecimal created = decimalAt(call("CreateGlobalTable", "{\"GlobalTableName\":\"" + name + "\","
                + "\"ReplicationGroup\":[{\"RegionName\":\"eu-west-1\"}]}")
            .then().statusCode(200), "/GlobalTableDescription/CreationDateTime");
        long after = System.currentTimeMillis();
        assertEpochMillisBetween(before, created, after);
    }

    @Test
    void aSecondCreateOnTheSameTableIsRefused() {
        String name = "gt-dup-" + Long.toString(System.nanoTime(), 36);
        createTable(name, true, "NEW_AND_OLD_IMAGES");

        call("CreateGlobalTable", "{\"GlobalTableName\":\"" + name + "\","
                + "\"ReplicationGroup\":[{\"RegionName\":\"eu-west-1\"}]}").then().statusCode(200);

        call("CreateGlobalTable", "{\"GlobalTableName\":\"" + name + "\","
                + "\"ReplicationGroup\":[{\"RegionName\":\"eu-west-1\"}]}")
            .then().statusCode(400)
            .body("__type", is("GlobalTableAlreadyExistsException"));
    }

    @Test
    void aTableThatDoesNotExistIsTableNotFound() {
        call("CreateGlobalTable", "{\"GlobalTableName\":\"gt-missing-table\","
                + "\"ReplicationGroup\":[{\"RegionName\":\"eu-west-1\"}]}")
            .then().statusCode(400)
            .body("__type", is("TableNotFoundException"));
    }

    @Test
    void aTableWithoutBothStreamImagesCannotJoin() {
        String noStream = "gt-nostream-" + Long.toString(System.nanoTime(), 36);
        createTable(noStream, false, null);
        call("CreateGlobalTable", "{\"GlobalTableName\":\"" + noStream + "\","
                + "\"ReplicationGroup\":[{\"RegionName\":\"eu-west-1\"}]}")
            .then().statusCode(400)
            // The code matters: this file raises ValidationException everywhere else, so a
            // different shape here would slip past a client catching that one.
            .body("__type", is("ValidationException"));

        String newOnly = "gt-newonly-" + Long.toString(System.nanoTime(), 36);
        createTable(newOnly, true, "NEW_IMAGE");
        call("CreateGlobalTable", "{\"GlobalTableName\":\"" + newOnly + "\","
                + "\"ReplicationGroup\":[{\"RegionName\":\"eu-west-1\"}]}")
            .then().statusCode(400)
            .body("__type", is("ValidationException"));
    }

    @Test
    void describingATableThatIsNotGlobalIsNotFound() {
        String name = "gt-plain-" + Long.toString(System.nanoTime(), 36);
        createTable(name, true, "NEW_AND_OLD_IMAGES");
        call("DescribeGlobalTable", "{\"GlobalTableName\":\"" + name + "\"}")
            .then().statusCode(400)
            .body("__type", is("GlobalTableNotFoundException"));
    }

    @Test
    void updateRefusesADuplicateAddAndAnAbsentRemove() {
        String name = "gt-replicafault-" + Long.toString(System.nanoTime(), 36);
        createTable(name, true, "NEW_AND_OLD_IMAGES");
        call("CreateGlobalTable", "{\"GlobalTableName\":\"" + name + "\","
                + "\"ReplicationGroup\":[{\"RegionName\":\"eu-west-1\"}]}").then().statusCode(200);

        call("UpdateGlobalTable", "{\"GlobalTableName\":\"" + name + "\","
                + "\"ReplicaUpdates\":[{\"Create\":{\"RegionName\":\"eu-west-1\"}}]}")
            .then().statusCode(400)
            .body("__type", is("ReplicaAlreadyExistsException"));

        // The home region is a replica of its own global table, so re-adding it clashes too.
        call("UpdateGlobalTable", "{\"GlobalTableName\":\"" + name + "\","
                + "\"ReplicaUpdates\":[{\"Create\":{\"RegionName\":\"us-east-1\"}}]}")
            .then().statusCode(400)
            .body("__type", is("ReplicaAlreadyExistsException"));

        call("UpdateGlobalTable", "{\"GlobalTableName\":\"" + name + "\","
                + "\"ReplicaUpdates\":[{\"Delete\":{\"RegionName\":\"ap-northeast-1\"}}]}")
            .then().statusCode(400)
            .body("__type", is("ReplicaNotFoundException"));

        // UpdateTable keeps its idempotent behaviour: the same re-add is accepted there, because
        // the model declares neither fault for it.
        call("UpdateTable", "{\"TableName\":\"" + name + "\","
                + "\"ReplicaUpdates\":[{\"Create\":{\"RegionName\":\"eu-west-1\"}}]}")
            .then().statusCode(200);
    }

    @Test
    void listFiltersByRegion() {
        String name = "gt-filter-" + Long.toString(System.nanoTime(), 36);
        createTable(name, true, "NEW_AND_OLD_IMAGES");
        call("CreateGlobalTable", "{\"GlobalTableName\":\"" + name + "\","
                + "\"ReplicationGroup\":[{\"RegionName\":\"sa-east-1\"}]}").then().statusCode(200);

        call("ListGlobalTables", "{\"RegionName\":\"sa-east-1\"}")
            .then().statusCode(200)
            .body("GlobalTables.GlobalTableName", hasItem(name));

        call("ListGlobalTables", "{\"RegionName\":\"me-south-1\"}")
            .then().statusCode(200)
            .body("GlobalTables.GlobalTableName", not(hasItem(name)));
    }

    @Test
    void listReturnsPages() {
        String prefix = "gt-page-" + Long.toString(System.nanoTime(), 36);
        for (String suffix : List.of("-a", "-b", "-c")) {
            createTable(prefix + suffix, true, "NEW_AND_OLD_IMAGES");
            call("CreateGlobalTable", "{\"GlobalTableName\":\"" + prefix + suffix + "\","
                    + "\"ReplicationGroup\":[{\"RegionName\":\"ap-northeast-3\"}]}").then().statusCode(200);
        }

        listAfter(prefix, 2)
            .body("GlobalTables.GlobalTableName", contains(prefix + "-a", prefix + "-b"))
            .body("LastEvaluatedGlobalTableName", equalTo(prefix + "-b"));
        listAfter(prefix + "-b", 2)
            .body("GlobalTables.GlobalTableName", contains(prefix + "-c"))
            .body("$", not(hasKey("LastEvaluatedGlobalTableName")));
        listAfter(prefix, 3)
            .body("GlobalTables", hasSize(3))
            .body("$", not(hasKey("LastEvaluatedGlobalTableName")));
    }

    private static ValidatableResponse listAfter(String name, int limit) {
        return call("ListGlobalTables", "{\"RegionName\":\"ap-northeast-3\",\"Limit\":" + limit
                + ",\"ExclusiveStartGlobalTableName\":\"" + name + "\"}").then().statusCode(200);
    }

    @Test
    void listRefusesABadLimitAndStartName() {
        call("ListGlobalTables", "{\"Limit\":0,\"ExclusiveStartGlobalTableName\":\"a!\"}")
            .then().statusCode(400)
            .body("message", equalTo("3 validation errors detected: Value '0' at 'limit' failed to satisfy constraint: "
                    + "Member must have value greater than or equal to 1; Value 'a!' at 'exclusiveStartGlobalTableName' "
                    + "failed to satisfy constraint: Member must have length greater than or equal to 3; Value 'a!' at "
                    + "'exclusiveStartGlobalTableName' failed to satisfy constraint: Member must satisfy regular "
                    + "expression pattern: [a-zA-Z0-9_.-]+"));

        call("ListGlobalTables", "{\"Limit\":-4294967295}")
            .then().statusCode(400)
            .body("message", equalTo("1 validation error detected: Value '-2147483648' at 'limit' failed to satisfy "
                    + "constraint: Member must have value greater than or equal to 1"));

        for (String limit : List.of("1000", "4294967296", "null")) {
            call("ListGlobalTables", "{\"Limit\":" + limit + ",\"ExclusiveStartGlobalTableName\":null}")
                .then().statusCode(200);
        }
    }

    private static String provisionedGlobalTable() {
        String name = "gt-settings-" + Long.toString(System.nanoTime(), 36);
        call("CreateTable", "{\"TableName\":\"" + name + "\","
                + "\"AttributeDefinitions\":[{\"AttributeName\":\"pk\",\"AttributeType\":\"S\"}],"
                + "\"KeySchema\":[{\"AttributeName\":\"pk\",\"KeyType\":\"HASH\"}],"
                + "\"ProvisionedThroughput\":{\"ReadCapacityUnits\":5,\"WriteCapacityUnits\":5},"
                + "\"StreamSpecification\":{\"StreamEnabled\":true,\"StreamViewType\":\"NEW_AND_OLD_IMAGES\"}}")
            .then().statusCode(200);
        call("CreateGlobalTable", "{\"GlobalTableName\":\"" + name + "\","
                + "\"ReplicationGroup\":[{\"RegionName\":\"eu-west-1\"}]}")
            .then().statusCode(200);
        return name;
    }

    @Test
    void settingsShareWriteCapacityAndKeepReadCapacityPerReplica() {
        String name = provisionedGlobalTable();

        call("UpdateGlobalTableSettings", "{\"GlobalTableName\":\"" + name + "\","
                + "\"GlobalTableProvisionedWriteCapacityUnits\":20,"
                + "\"ReplicaSettingsUpdate\":[{\"RegionName\":\"eu-west-1\","
                + "\"ReplicaProvisionedReadCapacityUnits\":11,\"ReplicaTableClass\":\"STANDARD_INFREQUENT_ACCESS\"}]}")
            .then().statusCode(200);

        call("DescribeGlobalTableSettings", "{\"GlobalTableName\":\"" + name + "\"}")
            .then().statusCode(200)
            .body("ReplicaSettings.RegionName", contains("eu-west-1", "us-east-1"))
            .body("ReplicaSettings.ReplicaProvisionedReadCapacityUnits", contains(11, 5))
            .body("ReplicaSettings.ReplicaProvisionedWriteCapacityUnits", contains(20, 20))
            .body("ReplicaSettings.ReplicaTableClassSummary.TableClass",
                    contains("STANDARD_INFREQUENT_ACCESS", "STANDARD"))
            .body("ReplicaSettings[0].ReplicaProvisionedReadCapacityAutoScalingSettings.AutoScalingDisabled",
                    is(true));
    }

    @Test
    void aSettingsUpdateNamingNoReplicaChangesNothing() {
        String name = provisionedGlobalTable();

        call("UpdateGlobalTableSettings", "{\"GlobalTableName\":\"" + name + "\","
                + "\"GlobalTableProvisionedWriteCapacityUnits\":20,"
                + "\"ReplicaSettingsUpdate\":[{\"RegionName\":\"ap-south-1\","
                + "\"ReplicaProvisionedReadCapacityUnits\":11}]}")
            .then().statusCode(400)
            .body("__type", containsString("ReplicaNotFoundException"));

        call("DescribeGlobalTableSettings", "{\"GlobalTableName\":\"" + name + "\"}")
            .then().statusCode(200)
            .body("ReplicaSettings.ReplicaProvisionedWriteCapacityUnits", contains(5, 5));
    }

    @Test
    void aChangeToTheHomeReplicaLeavesTheOtherReplicasAsTheyWere() {
        String name = provisionedGlobalTable();

        call("UpdateGlobalTableSettings", "{\"GlobalTableName\":\"" + name + "\","
                + "\"ReplicaSettingsUpdate\":[{\"RegionName\":\"us-east-1\","
                + "\"ReplicaProvisionedReadCapacityUnits\":11,\"ReplicaTableClass\":\"STANDARD_INFREQUENT_ACCESS\"}]}")
            .then().statusCode(200);

        call("DescribeGlobalTableSettings", "{\"GlobalTableName\":\"" + name + "\"}")
            .then().statusCode(200)
            .body("ReplicaSettings.ReplicaProvisionedReadCapacityUnits", contains(5, 11))
            .body("ReplicaSettings.ReplicaTableClassSummary.TableClass",
                    contains("STANDARD", "STANDARD_INFREQUENT_ACCESS"));
    }

    @Test
    void anUnknownReplicaTableClassIsRefused() {
        String name = provisionedGlobalTable();

        call("UpdateGlobalTableSettings", "{\"GlobalTableName\":\"" + name + "\","
                + "\"ReplicaSettingsUpdate\":[{\"RegionName\":\"eu-west-1\",\"ReplicaTableClass\":\"BOGUS\"}]}")
            .then().statusCode(400)
            .body("__type", containsString("ValidationException"));
    }

    @Test
    void aBadAutoScalingSettingIsReportedUnderTheSettingsMemberName() {
        String name = provisionedGlobalTable();

        call("UpdateGlobalTableSettings", "{\"GlobalTableName\":\"" + name + "\","
                + "\"GlobalTableProvisionedWriteCapacityAutoScalingSettingsUpdate\":{\"MinimumUnits\":0}}")
            .then().statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", containsString(
                    "globalTableProvisionedWriteCapacityAutoScalingSettingsUpdate.minimumUnits"));
    }

    @Test
    void aReplicaReadCapacityAboveTheTableQuotaIsRefused() {
        String name = provisionedGlobalTable();

        call("UpdateGlobalTableSettings", "{\"GlobalTableName\":\"" + name + "\","
                + "\"ReplicaSettingsUpdate\":[{\"RegionName\":\"eu-west-1\","
                + "\"ReplicaProvisionedReadCapacityUnits\":40001}]}")
            .then().statusCode(400)
            .body("__type", containsString("LimitExceededException"));

        call("DescribeGlobalTableSettings", "{\"GlobalTableName\":\"" + name + "\"}")
            .then().statusCode(200)
            .body("ReplicaSettings.ReplicaProvisionedReadCapacityUnits", contains(5, 5));
    }

    @Test
    void provisioningAnOnDemandTableTakesCapacityForEveryIndex() {
        String name = "gt-settings-" + Long.toString(System.nanoTime(), 36);
        call("CreateTable", "{\"TableName\":\"" + name + "\",\"BillingMode\":\"PAY_PER_REQUEST\","
                + "\"AttributeDefinitions\":[{\"AttributeName\":\"pk\",\"AttributeType\":\"S\"}],"
                + "\"KeySchema\":[{\"AttributeName\":\"pk\",\"KeyType\":\"HASH\"}],"
                + "\"GlobalSecondaryIndexes\":[{\"IndexName\":\"by-pk\","
                + "\"KeySchema\":[{\"AttributeName\":\"pk\",\"KeyType\":\"HASH\"}],"
                + "\"Projection\":{\"ProjectionType\":\"ALL\"}}],"
                + "\"StreamSpecification\":{\"StreamEnabled\":true,\"StreamViewType\":\"NEW_AND_OLD_IMAGES\"}}")
            .then().statusCode(200);
        call("CreateGlobalTable", "{\"GlobalTableName\":\"" + name + "\","
                + "\"ReplicationGroup\":[{\"RegionName\":\"eu-west-1\"}]}")
            .then().statusCode(200);

        call("UpdateGlobalTableSettings", "{\"GlobalTableName\":\"" + name + "\","
                + "\"GlobalTableBillingMode\":\"PROVISIONED\","
                + "\"GlobalTableProvisionedWriteCapacityUnits\":5,"
                + "\"ReplicaSettingsUpdate\":[{\"RegionName\":\"us-east-1\","
                + "\"ReplicaProvisionedReadCapacityUnits\":5}]}")
            .then().statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", containsString("by-pk"));
    }

    @Test
    void settingsOfATableThatIsNotGlobalAreNotFound() {
        call("DescribeGlobalTableSettings", "{\"GlobalTableName\":\"gt-settings-absent\"}")
            .then().statusCode(400)
            .body("__type", containsString("GlobalTableNotFoundException"));
    }
}
