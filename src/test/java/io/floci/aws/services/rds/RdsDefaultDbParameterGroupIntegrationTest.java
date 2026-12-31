package io.floci.aws.services.rds;

import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.DBParameterGroup;
import software.amazon.awssdk.services.rds.model.DescribeDbParameterGroupsResponse;
import software.amazon.awssdk.services.rds.model.Parameter;
import software.amazon.awssdk.services.rds.model.RdsException;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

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
            assertTrue(names.containsAll(List.of("default.mysql5.7", "default.mysql8.0", "default.postgres16",
                    "default.sqlserver-se-15.0")));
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
            String arn = client.describeDBParameterGroups(r -> r.dbParameterGroupName("default.mysql5.7"))
                    .dbParameterGroups().get(0).dbParameterGroupArn();
            assertThrows(RdsException.class, () -> client.addTagsToResource(r -> r
                    .resourceName(arn)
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
            try {
                assertEquals("default.mysql5.7", client.describeDBInstances(r ->
                        r.dbInstanceIdentifier("default-pg-db")).dbInstances().get(0)
                        .dbParameterGroups().get(0).dbParameterGroupName());
            } finally {
                client.deleteDBInstance(r -> r.dbInstanceIdentifier("default-pg-db").skipFinalSnapshot(true));
            }
        }
    }

    @Test
    void mixedCaseNameResolvesToTheLowercaseGroup() {
        try (RdsClient client = rdsClient("us-east-1", "111111111111")) {
            DBParameterGroup group = client.describeDBParameterGroups(r ->
                    r.dbParameterGroupName("Default.MySQL8.0")).dbParameterGroups().get(0);
            assertEquals("default.mysql8.0", group.dbParameterGroupName());
            assertEquals("mysql8.0", group.dbParameterGroupFamily());
        }
    }

    @Test
    void everyPublishedEngineFamilyResolves() {
        try (RdsClient client = rdsClient("us-east-1", "111111111111")) {
            for (String family : List.of("custom-oracle-ee-19", "custom-oracle-se2-19", "custom-oracle-se2-cdb-19",
                    "custom-oracle-ee-cdb-19", "custom-sqlserver-dev-15.0", "custom-sqlserver-ee-15.0",
                    "custom-sqlserver-se-15.0", "custom-sqlserver-web-15.0", "db2-ce", "db2-ae", "db2-se",
                    "db2-ae-11.5", "sqlserver-dev-ee-16.0", "sqlserver-dev-se-16.0", "sqlserver-ex-15.0",
                    "oracle-ee-cdb-21", "oracle-se2-19", "aurora-postgresql16", "docdb5.0", "neptune1.3")) {
                assertEquals(family, client.describeDBParameterGroups(r ->
                        r.dbParameterGroupName("default." + family)).dbParameterGroups().get(0)
                        .dbParameterGroupFamily());
            }
        }
    }

    @Test
    void malformedFamiliesAreNotDefaultGroups() {
        try (RdsClient client = rdsClient("us-east-1", "111111111111")) {
            for (String name : List.of("default.mysql-8", "default.mysql8.", "default.mysql8..0",
                    "default.sqlserver15", "default.sqlserver16.0", "default.sqlserver-16.0", "default.mysql", "default.db2-ae-", "default.mysql8.0.36")) {
                assertRefused(() -> client.describeDBParameterGroups(r -> r.dbParameterGroupName(name)),
                        "DBParameterGroupNotFound", "DBParameterGroup not found: " + name);
            }
        }
    }

    @Test
    void defaultGroupExistsInEveryRegion() {
        try (RdsClient client = rdsClient("eu-west-1", "111111111111")) {
            DBParameterGroup group = client.describeDBParameterGroups(r ->
                    r.dbParameterGroupName("default.postgres16")).dbParameterGroups().get(0);
            assertTrue(group.dbParameterGroupArn().contains(":rds:eu-west-1:111111111111:pg:"));
            assertTrue(client.describeDBParameterGroups().dbParameterGroups().stream()
                    .anyMatch(g -> g.dbParameterGroupName().equals("default.mysql8.0")));
        }
    }

    @Test
    void defaultGroupCannotBeCopied() {
        try (RdsClient client = rdsClient("us-east-1", "111111111111")) {
            RdsException e = assertThrows(RdsException.class, () -> client.copyDBParameterGroup(r -> r
                    .sourceDBParameterGroupIdentifier("default.mysql8.0")
                    .targetDBParameterGroupIdentifier("copy-of-default")
                    .targetDBParameterGroupDescription("x")));
            assertEquals("InvalidParameterValue", e.awsErrorDetails().errorCode());
        }
    }

    @Test
    void createRefusesANameOver255Characters() {
        try (RdsClient client = rdsClient("us-east-1", "111111111111")) {
            for (int length : List.of(256, 255)) {
                String name = "a".repeat(length);
                Runnable create = () -> client.createDBParameterGroup(r -> r.dbParameterGroupName(name)
                        .dbParameterGroupFamily("mysql8.0").description("x"));
                if (length > 255) {
                    assertEquals("InvalidParameterValue", assertThrows(RdsException.class, create::run)
                            .awsErrorDetails().errorCode());
                } else {
                    create.run();
                    client.deleteDBParameterGroup(r -> r.dbParameterGroupName(name));
                }
            }
        }
    }

    @Test
    void resetChecksItsScopeBeforeRefusingADefaultGroup() {
        try (RdsClient client = rdsClient("us-east-1", "111111111111")) {
            assertEquals("InvalidParameterCombination", assertThrows(RdsException.class, () ->
                    client.resetDBParameterGroup(r -> r.dbParameterGroupName("default.mysql8.0")
                            .resetAllParameters(true)
                            .parameters(p -> p.parameterName("max_connections").applyMethod("immediate"))))
                    .awsErrorDetails().errorCode());
            List<Parameter> many = IntStream.range(0, 21)
                    .mapToObj(i -> Parameter.builder()
                            .parameterName("p" + i).applyMethod("immediate").build()).toList();
            RdsException tooMany = assertThrows(RdsException.class, () ->
                    client.resetDBParameterGroup(r -> r.dbParameterGroupName("default.mysql8.0")
                            .resetAllParameters(false).parameters(many)));
            assertEquals("InvalidParameterValue", tooMany.awsErrorDetails().errorCode());
            assertTrue(tooMany.awsErrorDetails().errorMessage().contains("maximum of 20"));
        }
    }

    @Test
    void exactlyTwentyParametersPassTheResetLimit() {
        try (RdsClient client = rdsClient("us-east-1", "111111111111")) {
            client.createDBParameterGroup(r -> r.dbParameterGroupName("reset-limit-pg")
                    .dbParameterGroupFamily("mysql8.0").description("x"));
            List<Parameter> twenty = IntStream.range(0, 20)
                    .mapToObj(i -> Parameter.builder().parameterName("p" + i).applyMethod("immediate").build())
                    .toList();
            client.resetDBParameterGroup(r -> r.dbParameterGroupName("reset-limit-pg").parameters(twenty));
            client.deleteDBParameterGroup(r -> r.dbParameterGroupName("reset-limit-pg"));
        }
    }

    @Test
    void groupNameAnInstanceReportsResolvesForEveryEngine() {
        try (RdsClient client = rdsClient("us-east-1", "111111111111")) {
            Map<String, String> engines = new LinkedHashMap<>();
            engines.put("mysql", "8.0.36");
            engines.put("postgres", "16.3");
            engines.put("mariadb", "10.6.14");
            engines.put("sqlserver-se", "15.00.4073.23.v1");
            Map<String, String> expected = Map.of("mysql", "default.mysql8.0", "postgres", "default.postgres16",
                    "mariadb", "default.mariadb10.6", "sqlserver-se", "default.sqlserver-se-15.0");
            engines.forEach((engine, version) -> {
                String id = "pg-name-" + engine;
                client.createDBInstance(r -> r.dbInstanceIdentifier(id).engine(engine).engineVersion(version)
                        .dbInstanceClass("db.t3.micro").masterUsername("admin").masterUserPassword("password123")
                        .allocatedStorage(20));
                String reported = client.describeDBInstances(r -> r.dbInstanceIdentifier(id)).dbInstances().get(0)
                        .dbParameterGroups().get(0).dbParameterGroupName();
                try {
                    assertEquals(expected.get(engine), reported);
                    assertEquals(reported, client.describeDBParameterGroups(r -> r.dbParameterGroupName(reported))
                            .dbParameterGroups().get(0).dbParameterGroupName());
                } finally {
                    client.deleteDBInstance(r -> r.dbInstanceIdentifier(id).skipFinalSnapshot(true));
                }
            });
        }
    }

    @Test
    void defaultGroupOfAnotherVersionFamilyIsRefusedOnCreateAndModify() {
        try (RdsClient client = rdsClient("us-east-1", "111111111111")) {
            assertRefused(() -> client.createDBInstance(r -> r.dbInstanceIdentifier("family-mismatch-db")
                            .engine("mysql").engineVersion("5.7.44").dbInstanceClass("db.t3.micro")
                            .masterUsername("admin").masterUserPassword("password123").allocatedStorage(20)
                            .dbParameterGroupName("default.mysql8.0")),
                    "InvalidParameterCombination", "The parameter group default.mysql8.0 with DBParameterGroupFamily "
                            + "mysql8.0 can't be used for this instance. Use a parameter group with "
                            + "DBParameterGroupFamily mysql5.7.");
            client.createDBInstance(r -> r.dbInstanceIdentifier("family-match-db").engine("mysql")
                    .engineVersion("8.0.36").dbInstanceClass("db.t3.micro").masterUsername("admin")
                    .masterUserPassword("password123").allocatedStorage(20)
                    .dbParameterGroupName("default.mysql8.0"));
            try {
                assertEquals("InvalidParameterCombination", assertThrows(RdsException.class, () ->
                        client.modifyDBInstance(r -> r.dbInstanceIdentifier("family-match-db")
                                .dbParameterGroupName("default.mysql5.7"))).awsErrorDetails().errorCode());
                client.modifyDBInstance(r -> r.dbInstanceIdentifier("family-match-db")
                        .dbParameterGroupName("default.mysql8.0"));
            } finally {
                client.deleteDBInstance(r -> r.dbInstanceIdentifier("family-match-db").skipFinalSnapshot(true));
            }
        }
    }

    @Test
    void groupOfTheNewVersionIsAcceptedAlongsideAMajorVersionUpgrade() {
        try (RdsClient client = rdsClient("us-east-1", "111111111111")) {
            client.createDBInstance(r -> r.dbInstanceIdentifier("upgrade-pg-db").engine("mysql")
                    .engineVersion("5.7.44").dbInstanceClass("db.t3.micro").masterUsername("admin")
                    .masterUserPassword("password123").allocatedStorage(20)
                    .dbParameterGroupName("default.mysql5.7"));
            try {
                assertEquals("InvalidParameterCombination", assertThrows(RdsException.class, () ->
                        client.modifyDBInstance(r -> r.dbInstanceIdentifier("upgrade-pg-db").engineVersion("8.0.36")
                                .allowMajorVersionUpgrade(true).applyImmediately(true)
                                .dbParameterGroupName("default.mysql5.7"))).awsErrorDetails().errorCode());
                client.modifyDBInstance(r -> r.dbInstanceIdentifier("upgrade-pg-db").engineVersion("8.0.36")
                        .allowMajorVersionUpgrade(true).applyImmediately(true)
                        .dbParameterGroupName("default.mysql8.0"));
                assertEquals("default.mysql8.0", client.describeDBInstances(r ->
                        r.dbInstanceIdentifier("upgrade-pg-db")).dbInstances().get(0)
                        .dbParameterGroups().get(0).dbParameterGroupName());
            } finally {
                client.deleteDBInstance(r -> r.dbInstanceIdentifier("upgrade-pg-db").skipFinalSnapshot(true));
            }
        }
    }

    @Test
    void sqlServerInstanceCanNameItsOwnDefaultGroup() {
        try (RdsClient client = rdsClient("us-east-1", "111111111111")) {
            client.createDBInstance(r -> r.dbInstanceIdentifier("sqlserver-pg-db").engine("sqlserver-se")
                    .engineVersion("15.00.4073.23.v1").dbInstanceClass("db.t3.micro").masterUsername("admin")
                    .masterUserPassword("password123").allocatedStorage(20)
                    .dbParameterGroupName("default.sqlserver-se-15.0"));
            try {
                assertEquals("default.sqlserver-se-15.0", client.describeDBInstances(r ->
                        r.dbInstanceIdentifier("sqlserver-pg-db")).dbInstances().get(0)
                        .dbParameterGroups().get(0).dbParameterGroupName());
            } finally {
                client.deleteDBInstance(r -> r.dbInstanceIdentifier("sqlserver-pg-db").skipFinalSnapshot(true));
            }
        }
    }

    @Test
    void upgradeWithoutAGroupMovesAnInstanceToTheNewVersionsDefault() {
        try (RdsClient client = rdsClient("us-east-1", "111111111111")) {
            client.createDBInstance(r -> r.dbInstanceIdentifier("follow-pg-db").engine("mysql")
                    .engineVersion("5.7.44").dbInstanceClass("db.t3.micro").masterUsername("admin")
                    .masterUserPassword("password123").allocatedStorage(20)
                    .dbParameterGroupName("default.mysql5.7"));
            try {
                client.modifyDBInstance(r -> r.dbInstanceIdentifier("follow-pg-db").engineVersion("8.0.36")
                        .allowMajorVersionUpgrade(true).applyImmediately(true));
                assertEquals("default.mysql8.0", client.describeDBInstances(r ->
                        r.dbInstanceIdentifier("follow-pg-db")).dbInstances().get(0)
                        .dbParameterGroups().get(0).dbParameterGroupName());
            } finally {
                client.deleteDBInstance(r -> r.dbInstanceIdentifier("follow-pg-db").skipFinalSnapshot(true));
            }
        }
    }

    @Test
    void listIsPagedByMaxRecordsAndMarker() {
        try (RdsClient client = rdsClient("us-east-1", "111111111111")) {
            DescribeDbParameterGroupsResponse first = client.describeDBParameterGroups(r -> r.maxRecords(20));
            assertEquals(20, first.dbParameterGroups().size());
            assertTrue(first.marker() != null);
            DescribeDbParameterGroupsResponse second = client.describeDBParameterGroups(r -> r.maxRecords(20).marker(first.marker()));
            assertTrue(second.dbParameterGroups().stream().map(DBParameterGroup::dbParameterGroupName)
                    .noneMatch(first.dbParameterGroups().stream().map(DBParameterGroup::dbParameterGroupName)
                            .toList()::contains));
            assertRefused(() -> client.describeDBParameterGroups(r -> r.maxRecords(5)),
                    "InvalidParameterValue", "MaxRecords must be between 20 and 100.");
        }
    }

    @Test
    void majorOnlyVersionDoesNotSlipAnOldFamilyGroupPast() {
        try (RdsClient client = rdsClient("us-east-1", "111111111111")) {
            client.createDBInstance(r -> r.dbInstanceIdentifier("major-only-db").engine("mysql")
                    .engineVersion("5.7.44").dbInstanceClass("db.t3.micro").masterUsername("admin")
                    .masterUserPassword("password123").allocatedStorage(20)
                    .dbParameterGroupName("default.mysql5.7"));
            try {
                assertThrows(RdsException.class, () -> client.modifyDBInstance(r -> r
                        .dbInstanceIdentifier("major-only-db").engineVersion("8").allowMajorVersionUpgrade(true)
                        .applyImmediately(true).dbParameterGroupName("default.mysql5.7")));
            } finally {
                client.deleteDBInstance(r -> r.dbInstanceIdentifier("major-only-db").skipFinalSnapshot(true));
            }
        }
    }

    @Test
    void clusterResetRefusesResetAllTogetherWithNames() {
        try (RdsClient client = rdsClient("us-east-1", "111111111111")) {
            client.createDBClusterParameterGroup(r -> r.dbClusterParameterGroupName("reset-scope-cpg")
                    .dbParameterGroupFamily("aurora-mysql8.0").description("d"));
            try {
                assertEquals("InvalidParameterCombination", assertThrows(RdsException.class, () ->
                        client.resetDBClusterParameterGroup(r -> r.dbClusterParameterGroupName("reset-scope-cpg")
                                .resetAllParameters(true)
                                .parameters(p -> p.parameterName("max_connections").applyMethod("immediate"))))
                        .awsErrorDetails().errorCode());
            } finally {
                client.deleteDBClusterParameterGroup(r -> r.dbClusterParameterGroupName("reset-scope-cpg"));
            }
        }
    }
}
