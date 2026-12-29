package io.floci.aws.services.rds;

import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.DBParameterGroup;
import software.amazon.awssdk.services.rds.model.RdsException;

import java.util.List;

import static io.floci.aws.testing.RdsRequests.rdsClient;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestProfile(RdsMockProfile.class)
class RdsDefaultDbParameterGroupIntegrationTest {

    @Test
    void namedDefaultGroupIsDescribable() {
        try (RdsClient client = rdsClient("us-east-1", "111111111111")) {
            List<DBParameterGroup> groups = client.describeDBParameterGroups(r ->
                    r.dbParameterGroupName("default.mysql5.7")).dbParameterGroups();
            assertEquals(1, groups.size());
            assertEquals("mysql5.7", groups.get(0).dbParameterGroupFamily());
            assertTrue(groups.get(0).dbParameterGroupArn().endsWith(":pg:default.mysql5.7"));
        }
    }

    @Test
    void defaultGroupsAreListed() {
        try (RdsClient client = rdsClient("us-east-1", "111111111111")) {
            List<String> names = client.describeDBParameterGroups().dbParameterGroups().stream()
                    .map(DBParameterGroup::dbParameterGroupName).toList();
            assertTrue(names.containsAll(List.of("default.mysql5.7", "default.mysql8.0", "default.postgres16")));
            assertTrue(names.stream().noneMatch(n -> n.startsWith("default.docdb")));
        }
    }

    private static void assertRefused(Runnable call, String code, String message) {
        RdsException e = assertThrows(RdsException.class, call::run);
        assertEquals(code, e.awsErrorDetails().errorCode());
        assertEquals(message, e.awsErrorDetails().errorMessage());
    }

    @Test
    void defaultGroupCannotBeModifiedOrReset() {
        try (RdsClient client = rdsClient("us-east-1", "111111111111")) {
            // default.postgres12 is outside the listed families: still AWS's, still refused, never NotFound
            for (String name : List.of("default.mysql5.7", "default.postgres12", "default.mariadb10.6")) {
                assertRefused(() -> client.modifyDBParameterGroup(r -> r.dbParameterGroupName(name)
                                .parameters(p -> p.parameterName("max_connections").parameterValue("10")
                                        .applyMethod("immediate"))),
                        "InvalidParameterValue", "Cannot modify a default parameter group.");
                assertRefused(() -> client.resetDBParameterGroup(r -> r.dbParameterGroupName(name)
                                .resetAllParameters(true)),
                        "InvalidParameterValue", "Cannot modify a default parameter group.");
            }
        }
    }

    @Test
    void defaultGroupCannotBeDeleted() {
        try (RdsClient client = rdsClient("us-east-1", "111111111111")) {
            for (String name : List.of("default.mysql5.7", "default.postgres12", "default.anything")) {
                assertRefused(() -> client.deleteDBParameterGroup(r -> r.dbParameterGroupName(name)),
                        "InvalidDBParameterGroupState", "Default DBParameterGroup cannot be deleted: " + name);
            }
        }
    }

    @Test
    void createWithADottedNameIsAnInvalidIdentifier() {
        try (RdsClient client = rdsClient("us-east-1", "111111111111")) {
            RdsException e = assertThrows(RdsException.class, () ->
                    client.createDBParameterGroup(r -> r.dbParameterGroupName("default.mysql5.7")
                            .dbParameterGroupFamily("mysql5.7").description("x")));
            assertEquals("InvalidParameterValue", e.awsErrorDetails().errorCode());
        }
    }

    @Test
    void anyEngineVersionFamilyResolvesAndListIsSortedByName() {
        try (RdsClient client = rdsClient("us-east-1", "111111111111")) {
            assertEquals("postgres12", client.describeDBParameterGroups(r ->
                    r.dbParameterGroupName("default.postgres12")).dbParameterGroups().get(0)
                    .dbParameterGroupFamily());
            List<String> names = client.describeDBParameterGroups().dbParameterGroups().stream()
                    .map(DBParameterGroup::dbParameterGroupName).toList();
            assertEquals(names.stream().sorted().toList(), names);
        }
    }

    @Test
    void missingGroupUsesAwsMessageAndDefaultGroupCannotBeTagged() {
        try (RdsClient client = rdsClient("us-east-1", "111111111111")) {
            assertRefused(() -> client.describeDBParameterGroups(r -> r.dbParameterGroupName("no-such-pg")),
                    "DBParameterGroupNotFound", "DBParameterGroup not found: no-such-pg");
            // default groups are not stored records, so tagging one cannot store a shadow copy
            assertThrows(RdsException.class, () -> client.addTagsToResource(r -> r
                    .resourceName("arn:aws:rds:us-east-1:111111111111:pg:default.mysql5.7")
                    .tags(t -> t.key("k").value("v"))));
            assertEquals("default.mysql5.7", client.describeDBParameterGroups(r ->
                    r.dbParameterGroupName("default.mysql5.7")).dbParameterGroups().get(0)
                    .dbParameterGroupName());
        }
    }

    @Test
    void unknownDefaultStillNotFound() {
        try (RdsClient client = rdsClient("us-east-1", "111111111111")) {
            assertEquals("DBParameterGroupNotFound", assertThrows(RdsException.class, () ->
                    client.describeDBParameterGroups(r -> r.dbParameterGroupName("default.not-a-family")))
                    .awsErrorDetails().errorCode());
        }
    }

    @Test
    void instanceCanNameADefaultGroup() {
        try (RdsClient client = rdsClient("us-east-1", "111111111111")) {
            client.createDBInstance(r -> r.dbInstanceIdentifier("default-pg-db").engine("mysql")
                    .engineVersion("5.7.44").dbInstanceClass("db.t3.micro").masterUsername("admin")
                    .masterUserPassword("password123").allocatedStorage(20)
                    .dbParameterGroupName("default.mysql5.7"));
            assertEquals("default.mysql5.7", client.describeDBInstances(r ->
                    r.dbInstanceIdentifier("default-pg-db")).dbInstances().get(0)
                    .dbParameterGroups().get(0).dbParameterGroupName());
            client.deleteDBInstance(r -> r.dbInstanceIdentifier("default-pg-db").skipFinalSnapshot(true));
        }
    }
}
