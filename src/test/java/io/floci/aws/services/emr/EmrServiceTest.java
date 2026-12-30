package io.floci.aws.services.emr;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.emr.model.EmrCluster;
import io.floci.aws.services.emr.model.EmrInstanceFleet;
import io.floci.aws.services.emr.model.EmrInstanceGroup;
import io.floci.aws.services.emr.model.EmrStep;
import io.floci.aws.services.emr.model.SecurityConfiguration;
import io.floci.aws.testing.MutableClock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PrimitiveIterator;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.LongStream;

import static io.floci.aws.services.emr.EmrServiceFixture.REGION;
import static io.floci.aws.services.emr.EmrServiceFixture.cluster;
import static io.floci.aws.services.emr.EmrServiceFixture.group;
import static io.floci.aws.services.emr.EmrServiceFixture.step;
import static io.floci.aws.services.emr.EmrServiceFixture.stepStates;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * The timed lifecycle: the durations {@code cluster-startup-delay-seconds}, {@code step-duration-seconds}
 * and {@code cluster-termination-delay-seconds} hold a cluster and its steps in each state of the
 * Management Guide's lifecycle, a call finds them as they stand when it is made, and the service sends
 * each change's event when it falls due, without anyone asking.
 */
class EmrServiceTest {

    private static final String SHUT_DOWN =
            "A job flow that is shutting down, terminated, or finished may not be modified.";
    private static final String MANAGED_SCALING =
            "{\"ComputeLimits\":{\"UnitType\":\"Instances\",\"MinimumCapacityUnits\":1,\"MaximumCapacityUnits\":5}}";
    private static final String AUTO_TERMINATION = "{\"IdleTimeout\":3600}";
    /** The role a cluster that takes an automatic scaling policy is created with. */
    private static final String AUTO_SCALING_ROLE = "EMR_AutoScaling_DefaultRole";
    private static final String AUTO_SCALING = """
            {"Constraints":{"MinCapacity":1,"MaxCapacity":4},"Rules":[{"Name":"scale-out",
             "Action":{"SimpleScalingPolicyConfiguration":{"ScalingAdjustment":1}},
             "Trigger":{"CloudWatchAlarmDefinition":{"ComparisonOperator":"LESS_THAN",
              "MetricName":"YARNMemoryAvailablePercentage","Period":300,"Threshold":15,
              "Dimensions":[{"Key":"JobFlowId","Value":"%s"}]}}}]}""";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    /**
     * A tag call's {@code ResourceId} is the cluster the tag handlers find by it: one in the request's Region, or one
     * stored with no Region, which they find in any.
     */
    /** A MERGE keeps the classifications it does not name, and merges the ones it does, nested ones included. */
    @Test
    void aMergeReconfigurationMergesNestedConfigurationsByClassification() {
        String merged = EmrService.mergedConfigurations("""
                [{"Classification":"hadoop-env","Configurations":[{"Classification":"export",
                  "Properties":{"JAVA_HOME":"/usr/lib/jvm/java-17"}}]},
                 {"Classification":"spark","Properties":{"maximizeResourceAllocation":"true"}}]""", """
                [{"Classification":"hadoop-env","Configurations":[{"Classification":"export",
                  "Properties":{"HADOOP_HEAPSIZE":"2048"}}]}]""");

        assertEquals("[{\"Classification\":\"hadoop-env\",\"Configurations\":[{\"Classification\":\"export\","
                + "\"Properties\":{\"JAVA_HOME\":\"/usr/lib/jvm/java-17\",\"HADOOP_HEAPSIZE\":\"2048\"}}]},"
                + "{\"Classification\":\"spark\",\"Properties\":{\"maximizeResourceAllocation\":\"true\"}}]", merged);
        assertEquals("[{\"Classification\":\"spark\"}]", EmrService.mergedConfigurations(null,
                "[{\"Classification\":\"spark\"}]"));
    }

    /**
     * The primary node runs with the cluster's configurations and its master group's over them, a property the group
     * names in the place of the cluster's, and the cluster's alone where its master group has none; another group's
     * reach it in neither case.
     */
    @Test
    void aClustersPrimaryNodeRunsWithItsMasterGroupsConfigurationsOverTheClustersAndNoOtherGroups() {
        EmrCluster cluster = new EmrCluster();
        cluster.setConfigurations("""
                [{"Classification":"spark-defaults","Properties":{"spark.driver.memory":"1g",\
                "spark.executor.memory":"2g"}}]""");
        EmrInstanceGroup master = group("MASTER", 1);
        EmrInstanceGroup core = group("CORE", 2);
        core.setConfigurations("""
                [{"Classification":"spark-defaults","Properties":{"spark.executor.memory":"8g"}}]""");
        cluster.setInstanceGroups(new ArrayList<>(List.of(core, master)));

        assertEquals(cluster.getConfigurations(), EmrService.primaryConfigurations(cluster));
        master.setConfigurations("""
                [{"Classification":"spark-defaults","Properties":{"spark.executor.memory":"4g"}},\
                {"Classification":"livy-conf","Properties":{"livy.server.port":"8999"}}]""");
        assertEquals("[{\"Classification\":\"spark-defaults\",\"Properties\":{\"spark.driver.memory\":\"1g\","
                + "\"spark.executor.memory\":\"4g\"}},"
                + "{\"Classification\":\"livy-conf\",\"Properties\":{\"livy.server.port\":\"8999\"}}]",
                EmrService.primaryConfigurations(cluster));
        // A cluster created with none takes its master group's.
        cluster.setConfigurations(null);
        assertEquals(master.getConfigurations(), EmrService.primaryConfigurations(cluster));
    }

    @Test
    void aSecurityConfigurationsInstanceMetadataSettingsStayWithinTheBoundsTheGuideGivesThem() {
        EmrService service = new EmrServiceFixture(0, 0, 0).service;
        // Each an integer, as the guide has them: no fraction, string, boolean or number past an int's range, each of
        // which would read as one. A hop limit of 65 in EMR's own words, which AWS's evaluation suite records.
        Map<String, String> refusals = new LinkedHashMap<>();
        refusals.put("{\"MinimumInstanceMetadataServiceVersion\": 2, \"HttpPutResponseHopLimit\": 65}",
                "instance value (65) is not allowed; maximum allowed value is: 64.");
        refusals.put("{\"MinimumInstanceMetadataServiceVersion\": 3}",
                "instance value (3) is not allowed; maximum allowed value is: 2.");
        refusals.put("{\"MinimumInstanceMetadataServiceVersion\": 0}",
                "instance value (0) is not allowed; minimum allowed value is: 1.");
        refusals.put("{\"MinimumInstanceMetadataServiceVersion\": 2.9}",
                "instance value (2.9) is not allowed; an integer is required.");
        refusals.put("{\"MinimumInstanceMetadataServiceVersion\": \"2\"}",
                "instance value (2) is not allowed; an integer is required.");
        refusals.put("{\"HttpPutResponseHopLimit\": 0}",
                "instance value (0) is not allowed; minimum allowed value is: 1.");
        refusals.put("{\"HttpPutResponseHopLimit\": true}",
                "instance value (true) is not allowed; an integer is required.");
        refusals.put("{\"HttpPutResponseHopLimit\": 1.5}",
                "instance value (1.5) is not allowed; an integer is required.");
        refusals.put("{\"HttpPutResponseHopLimit\": 4294967297}",
                "instance value (4294967297) is not allowed; maximum allowed value is: 64.");
        refusals.forEach((imds, message) -> {
            AwsException refused = assertThrows(AwsException.class, () -> service.createSecurityConfiguration("imds",
                    "{\"InstanceMetadataServiceConfiguration\": " + imds + "}", REGION));
            assertInvalidSecurityConfiguration(message, refused);
            // And none is kept.
            assertThrows(AwsException.class, () -> service.describeSecurityConfiguration("imds", REGION));
        });
        // Its bounds themselves, and a configuration naming neither.
        service.createSecurityConfiguration("imds-low", "{\"InstanceMetadataServiceConfiguration\": "
                + "{\"MinimumInstanceMetadataServiceVersion\": 1, \"HttpPutResponseHopLimit\": 1}}", REGION);
        service.createSecurityConfiguration("imds-high", "{\"InstanceMetadataServiceConfiguration\": "
                + "{\"MinimumInstanceMetadataServiceVersion\": 2, \"HttpPutResponseHopLimit\": 64}}", REGION);
        service.createSecurityConfiguration("imds-none", "{\"InstanceMetadataServiceConfiguration\": {}}", REGION);
    }

    @Test
    void aSecurityConfigurationsS3EncryptionNeedsTheSettingsItsModeDoesAsEmrRefusesThem() {
        EmrService service = new EmrServiceFixture(0, 0, 0).service;
        Map<String, String> refusals = new LinkedHashMap<>();
        refusals.put("{\"EncryptionMode\": \"SSE-XYZ\"}", "instance value (SSE-XYZ) is not allowed; allowed values: "
                + "[SSE-S3, SSE-KMS, CSE-KMS, CSE-Custom].");
        refusals.put("{\"EncryptionMode\": \"SSE-KMS\"}",
                "AwsKmsKey are required for 'SSE-KMS' or 'CSE-KMS' EncryptionMode.");
        refusals.put("{\"EncryptionMode\": \"CSE-KMS\", \"AwsKmsKey\": null}",
                "AwsKmsKey are required for 'SSE-KMS' or 'CSE-KMS' EncryptionMode.");
        refusals.put("{\"EncryptionMode\": \"CSE-Custom\", \"S3Object\": \"s3://keys/provider.jar\"}",
                "S3Object and EncryptionKeyProviderClass are required for 'CSE-Custom' EncryptionMode.");
        refusals.put("{\"EncryptionMode\": \"CSE-Custom\", \"EncryptionKeyProviderClass\": \"com.example.Keys\"}",
                "S3Object and EncryptionKeyProviderClass are required for 'CSE-Custom' EncryptionMode.");
        // An override's, as the configuration's own.
        refusals.put("{\"EncryptionMode\": \"SSE-S3\", \"Overrides\": [{\"BucketName\": \"b\", "
                + "\"EncryptionMode\": \"SSE-KMS\"}]}",
                "AwsKmsKey are required for 'SSE-KMS' or 'CSE-KMS' EncryptionMode.");
        refusals.forEach((s3, message) -> {
            AwsException refused = assertThrows(AwsException.class, () -> service.createSecurityConfiguration("s3",
                    atRestS3(s3), REGION));
            assertInvalidSecurityConfiguration(message, refused);
            assertThrows(AwsException.class, () -> service.describeSecurityConfiguration("s3", REGION));
        });
        // JSON EMR cannot read, none at all, or JSON that is no object.
        for (String unreadable : List.of("{not valid json", "", "   ", "[]")) {
            assertInvalidSecurityConfiguration("Malformed Json string.", assertThrows(AwsException.class,
                    () -> service.createSecurityConfiguration("s3", unreadable, REGION)));
        }
        // Each mode with what it needs.
        service.createSecurityConfiguration("sse-s3", atRestS3("{\"EncryptionMode\": \"SSE-S3\"}"), REGION);
        service.createSecurityConfiguration("sse-kms", atRestS3("{\"EncryptionMode\": \"SSE-KMS\", "
                + "\"AwsKmsKey\": \"arn:aws:kms:us-east-1:111122223333:key/k\"}"), REGION);
        service.createSecurityConfiguration("cse-custom", atRestS3("{\"EncryptionMode\": \"CSE-Custom\", "
                + "\"S3Object\": \"s3://keys/provider.jar\", \"EncryptionKeyProviderClass\": \"com.example.Keys\"}"),
                REGION);
    }

    @Test
    void aSecurityConfigurationsNameHoldsOneConfigurationAsEmrAnswersForItAndPagesOfFifty() {
        EmrService service = new EmrServiceFixture(0, 0, 0).service;
        String json = "{\"EncryptionConfiguration\":{\"EnableInTransitEncryption\":false,"
                + "\"EnableAtRestEncryption\":false}}";
        SecurityConfiguration created = service.createSecurityConfiguration("sec", json, REGION);
        // The same again is accepted and leaves the one created, its members in another order or spacing too; another
        // under its name is refused.
        assertEquals(created.getCreationDateTime(),
                service.createSecurityConfiguration("sec", json, REGION).getCreationDateTime());
        String reordered = "{ \"EncryptionConfiguration\": { \"EnableAtRestEncryption\": false, "
                + "\"EnableInTransitEncryption\": false } }";
        assertEquals(created.getCreationDateTime(),
                service.createSecurityConfiguration("sec", reordered, REGION).getCreationDateTime());
        AwsException duplicate = assertThrows(AwsException.class,
                () -> service.createSecurityConfiguration("sec", "{}", REGION));
        assertEquals("InvalidRequestException", duplicate.getErrorCode());
        assertEquals("SecurityConfiguration with name 'sec' already exists.", duplicate.getMessage());
        assertEquals(json, service.describeSecurityConfiguration("sec", REGION).getSecurityConfiguration());
        assertEquals(1, service.listSecurityConfigurations(REGION).size());
        // A name none has, described or deleted.
        service.deleteSecurityConfiguration("sec", REGION);
        for (AwsException missing : List.of(
                assertThrows(AwsException.class, () -> service.describeSecurityConfiguration("sec", REGION)),
                assertThrows(AwsException.class, () -> service.deleteSecurityConfiguration("sec", REGION)))) {
            assertEquals("InvalidRequestException", missing.getErrorCode());
            assertEquals("Security configuration with name \"sec\" does not exist.", missing.getMessage());
            assertEquals(Map.of("ErrorCode", "ResourceNotFound"), missing.getExtendedData());
        }

        // 50 to a page, each once, by name, whatever order they were created in.
        for (int i = 50; i >= 0; i--) {
            service.createSecurityConfiguration(String.format("sec-%02d", i), "{}", REGION);
        }
        PaginatedResult<SecurityConfiguration> first = service.listSecurityConfigurations(REGION, null);
        assertEquals(50, first.items().size());
        assertEquals("sec-00", first.items().getFirst().getName());
        PaginatedResult<SecurityConfiguration> second = service.listSecurityConfigurations(REGION,
                first.nextToken());
        assertEquals(List.of("sec-50"), second.items().stream().map(SecurityConfiguration::getName).toList());
        assertNull(second.nextToken());
        AwsException marker = assertThrows(AwsException.class,
                () -> service.listSecurityConfigurations(REGION, "unissued"));
        assertEquals("InvalidRequestException", marker.getErrorCode());
        assertEquals("Marker 'unissued' is not valid.", marker.getMessage());
        assertEquals(Map.of("ErrorCode", "MalformedMarker"), marker.getExtendedData());
        // Nor one made up from a name, an empty one, or one given for another Region's list.
        String madeUp = Base64.getUrlEncoder().withoutPadding().encodeToString(
                "security-configurations:sec-10".getBytes(StandardCharsets.UTF_8));
        for (String unissued : List.of(madeUp, "")) {
            assertEquals("MalformedMarker", assertThrows(AwsException.class,
                    () -> service.listSecurityConfigurations(REGION, unissued)).getExtendedData().get("ErrorCode"));
        }
        assertEquals("MalformedMarker", assertThrows(AwsException.class,
                () -> service.listSecurityConfigurations("eu-west-1", first.nextToken())).getExtendedData()
                .get("ErrorCode"));
    }

    // A security configuration whose at rest encryption has this S3EncryptionConfiguration.
    private static String atRestS3(String s3) {
        return "{\"EncryptionConfiguration\": {\"EnableAtRestEncryption\": true, \"EnableInTransitEncryption\": false, "
                + "\"AtRestEncryptionConfiguration\": {\"S3EncryptionConfiguration\": " + s3 + "}}}";
    }

    private static void assertInvalidSecurityConfiguration(String detail, AwsException refused) {
        assertEquals("InvalidRequestException", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertEquals("Invalid security configuration; " + detail, refused.getMessage());
        assertEquals(Map.of("ErrorCode", "INVALID_SECURITY_CONFIGURATION"), refused.getExtendedData());
    }

    @Test
    void aClustersKerberosAttributesMatchTheKerberosSettingsOfItsSecurityConfigurationOrItIsNotCreated() {
        EmrService service = new EmrServiceFixture(0, 0, 0).service;
        service.createSecurityConfiguration("dedicated", "{\"AuthenticationConfiguration\": "
                + "{\"KerberosConfiguration\": {\"Provider\": \"ClusterDedicatedKdc\", "
                + "\"ClusterDedicatedKdcConfiguration\": {\"TicketLifetimeInHours\": 24}}}}", REGION);
        service.createSecurityConfiguration("trusting", "{\"AuthenticationConfiguration\": {\"KerberosConfiguration\": "
                + "{\"Provider\": \"ClusterDedicatedKdc\", \"ClusterDedicatedKdcConfiguration\": "
                + "{\"TicketLifetimeInHours\": 24, \"CrossRealmTrustConfiguration\": {\"Realm\": \"AD.EXAMPLE.COM\", "
                + "\"Domain\": \"ad.example.com\", \"AdminServer\": \"ad.example.com\", "
                + "\"KdcServer\": \"ad.example.com\"}}}}}", REGION);
        service.createSecurityConfiguration("external", "{\"AuthenticationConfiguration\": {\"KerberosConfiguration\": "
                + "{\"Provider\": \"ExternalKdc\", \"ExternalKdcConfiguration\": {\"KdcServerType\": \"Single\", "
                + "\"AdminServer\": \"kdc.example.com:749\", \"KdcServer\": \"kdc.example.com:88\"}}}}", REGION);
        service.createSecurityConfiguration("plain", "{\"EncryptionConfiguration\": {\"EnableAtRestEncryption\": false,"
                + " \"EnableInTransitEncryption\": false}}", REGION);
        service.createSecurityConfiguration("empty-trust", "{\"AuthenticationConfiguration\": "
                + "{\"KerberosConfiguration\": {\"Provider\": \"ClusterDedicatedKdc\", "
                + "\"ClusterDedicatedKdcConfiguration\": {\"CrossRealmTrustConfiguration\": {}}}}}", REGION);

        // Kerberos settings without KerberosAttributes, a cluster-dedicated KDC's or an external one's.
        for (String kerberized : List.of("dedicated", "external")) {
            EmrCluster without = cluster("without", true);
            without.setSecurityConfiguration(kerberized);
            AwsException refused = assertThrows(AwsException.class, () -> service.runJobFlow(without, REGION));
            assertEquals("ValidationException", refused.getErrorCode());
            assertEquals("A security configuration with Kerberos settings can only be used by a cluster created with "
                    + "KerberosAttributes.", refused.getMessage());
        }
        // A cross-realm trust's principal password where the security configuration has no cross-realm trust, one
        // that names no other realm, or where the cluster names no security configuration.
        List<String> untrusting = new ArrayList<>(List.of("dedicated", "empty-trust"));
        untrusting.add(null);
        for (String name : untrusting) {
            EmrCluster crossRealm = kerberized(name, true);
            AwsException refused = assertThrows(AwsException.class, () -> service.runJobFlow(crossRealm, REGION));
            assertEquals("ValidationException", refused.getErrorCode());
            assertEquals("A CrossRealmTrustPrincipalPassword can only be used with a security configuration that has "
                    + "a CrossRealmTrustConfiguration.", refused.getMessage());
        }
        assertEquals(List.of(), service.listClusters(REGION, null, null, null));

        // Each with what it needs; and KerberosAttributes with a security configuration of no Kerberos settings.
        for (EmrCluster created : List.of(kerberized("dedicated", false), kerberized("trusting", true),
                kerberized("external", false), kerberized("plain", false))) {
            EmrCluster ran = service.runJobFlow(created, REGION);
            assertEquals("EC2.INTERNAL", service.describeCluster(ran.getId()).getKerberosRealm());
        }
    }

    // A cluster with that security configuration and KerberosAttributes, with or without a cross-realm trust's
    // principal password.
    private static EmrCluster kerberized(String securityConfiguration, boolean crossRealm) {
        EmrCluster cluster = cluster("kerberized", true);
        cluster.setSecurityConfiguration(securityConfiguration);
        cluster.setKerberosRealm("EC2.INTERNAL");
        cluster.setKerberosCrossRealmTrust(crossRealm);
        return cluster;
    }

    @Test
    void aTagCallsResourceIdIsTheClusterTheTagHandlersFind() {
        EmrServiceFixture fixture = new EmrServiceFixture(0, 0, 0);
        EmrService service = fixture.service;
        EmrCluster cluster = service.runJobFlow(cluster("tagged", true), REGION);

        assertEquals(List.of(cluster.getClusterArn()), service.through("ResourceId", cluster.getId(), REGION));
        assertEquals(List.of(), service.through("ResourceId", cluster.getId(), "eu-west-1"));
        assertEquals(List.of(), service.through("ResourceId", "j-UNKNOWN", REGION));

        AccountAwareStorageBackend<EmrCluster> clusters = fixture.storage.create("emr", "emr-clusters.json",
                new TypeReference<Map<String, EmrCluster>>() {});
        EmrCluster regionless = clusters.get(cluster.getId()).orElseThrow();
        regionless.setRegion(null);
        clusters.put(cluster.getId(), regionless);
        assertEquals(List.of(cluster.getClusterArn()), service.through("ResourceId", cluster.getId(), "eu-west-1"));
    }

    /**
     * A resource-tag condition reads the tags of the cluster the ARN names, in its account and Region, or of one stored
     * with no Region, as the tag handlers find it; tagging puts a new map in place of the held one.
     */
    @Test
    void storedTagsAreTheTagsOfTheClusterTheArnNamesAndTaggingPutsANewMap() {
        EmrServiceFixture fixture = new EmrServiceFixture(0, 0, 0);
        EmrService service = fixture.service;
        EmrCluster cluster = service.runJobFlow(cluster("tagged", true), REGION);
        String arn = cluster.getClusterArn();
        String elsewhere = arn.replace(":" + REGION + ":", ":eu-west-1:");
        service.addTags(cluster.getId(), Map.of("team", "data"));
        AccountAwareStorageBackend<EmrCluster> clusters = fixture.storage.create("emr", "emr-clusters.json",
                new TypeReference<Map<String, EmrCluster>>() {});
        Map<String, String> held = clusters.get(cluster.getId()).orElseThrow().getTags();

        service.addTags(cluster.getId(), Map.of("env", "prod"));

        assertEquals(Map.of("team", "data"), held);
        assertEquals(Map.of("team", "data", "env", "prod"), service.storedTags(arn));
        assertEquals(Map.of(), service.storedTags(elsewhere));
        assertEquals(Map.of(), service.storedTags(arn + "/session/s-1"));
        assertEquals(Map.of(), service.storedTags(arn.replace("arn:aws:", "arn:aws-cn:")));

        EmrCluster regionless = clusters.get(cluster.getId()).orElseThrow();
        regionless.setRegion(null);
        clusters.put(cluster.getId(), regionless);
        assertEquals(Map.of("team", "data", "env", "prod"), service.storedTags(elsewhere));
    }

    @Test
    void aClusterIsStartingThenBootstrappingUntilItIsReady() {
        EmrServiceFixture fixture = new EmrServiceFixture(10, 0, 0);
        EmrService service = fixture.service;
        EmrCluster cluster = service.runJobFlow(cluster("slow", true), REGION);
        Instant created = cluster.getCreationDateTime();

        assertEquals("STARTING", service.describeCluster(cluster.getId()).getState());
        fixture.clock.advance(Duration.ofSeconds(5));
        assertEquals("BOOTSTRAPPING", service.describeCluster(cluster.getId()).getState());
        fixture.clock.advance(Duration.ofSeconds(5));

        EmrCluster ready = service.describeCluster(cluster.getId());
        assertEquals("WAITING", ready.getState());
        assertEquals(created.plusSeconds(10), ready.getReadyDateTime());
        assertEquals(List.of("STARTING", "WAITING"), fixture.states());
        assertTrue(fixture.published.get(1).at("/detail/message").asString().endsWith(" was created at "
                + "2026-01-01 00:00 UTC and is ready for use."));
    }

    @Test
    void aClusterNobodyReadsSendsEachEventWhenItFallsDue() {
        EmrServiceFixture fixture = new EmrServiceFixture(10, 60, 30);
        EmrCluster cluster = fixture.service.runJobFlow(cluster("unread", false, step("only")), REGION);
        Instant created = cluster.getCreationDateTime();

        assertEquals(List.of("STARTING", "PENDING only"), fixture.states());
        assertEquals(List.of(created.plusSeconds(5)), fixture.wakeupTimes());
        fixture.pass(Duration.ofSeconds(10));
        assertEquals(List.of("STARTING", "PENDING only", "RUNNING only"), fixture.states());
        assertEquals(List.of(created.plusSeconds(70)), fixture.wakeupTimes());
        fixture.pass(Duration.ofSeconds(60));
        assertEquals(List.of("STARTING", "PENDING only", "RUNNING only", "COMPLETED only"), fixture.states());
        fixture.pass(Duration.ofSeconds(30));

        assertEquals(List.of("STARTING", "PENDING only", "RUNNING only", "COMPLETED only", "TERMINATED"),
                fixture.states());
        assertEquals(List.of(), fixture.wakeupTimes());
        EmrCluster ended = fixture.service.describeCluster(cluster.getId());
        assertEquals("TERMINATED", ended.getState());
        assertEquals("ALL_STEPS_COMPLETED", ended.getStateChangeReasonCode());
        assertEquals(created.plusSeconds(100), ended.getEndDateTime());
    }

    @Test
    void stepsRunOneAtATimeInTheOrderTheyWereAdded() {
        EmrServiceFixture fixture = new EmrServiceFixture(0, 60, 0);
        EmrService service = fixture.service;
        EmrCluster cluster = service.runJobFlow(cluster("serial", true, step("a"), step("b")), REGION);
        String id = cluster.getId();
        EmrStep a = cluster.getSteps().get(0);
        EmrStep b = cluster.getSteps().get(1);

        assertEquals("RUNNING", service.describeCluster(id).getState());
        assertEquals(List.of("PENDING", "RUNNING"), stepStates(service.listSteps(id, null, null)));
        assertEquals(List.of(b.getId()), ids(service.listSteps(id, List.of("PENDING"), null)));
        fixture.clock.advance(Duration.ofSeconds(60));
        assertEquals(List.of("RUNNING", "COMPLETED"), stepStates(service.listSteps(id, null, null)));
        assertEquals(a.getStartDateTime().plusSeconds(60), a.getEndDateTime());
        assertEquals(a.getEndDateTime(), b.getStartDateTime());
        fixture.clock.advance(Duration.ofSeconds(60));

        assertEquals("WAITING", service.describeCluster(id).getState());
        assertEquals(List.of("STARTING", "PENDING a", "PENDING b", "RUNNING a", "COMPLETED a", "RUNNING b",
                "COMPLETED b", "WAITING"), fixture.states());
        assertTrue(fixture.published.get(4).at("/detail/message").asString()
                .endsWith(" and took 1 minutes to complete."));
    }

    @Test
    void aClusterRunsAsManyStepsAtOnceAsItsConcurrencyLevelAllows() {
        EmrServiceFixture fixture = new EmrServiceFixture(0, 60, 0);
        EmrService service = fixture.service;
        EmrCluster parallel = cluster("parallel", true, step("a"), step("b"), step("c"));
        parallel.setStepConcurrencyLevel(2);
        String id = service.runJobFlow(parallel, REGION).getId();

        assertEquals(List.of("PENDING", "RUNNING", "RUNNING"), stepStates(service.listSteps(id, null, null)));
        fixture.clock.advance(Duration.ofSeconds(10));
        service.modifyCluster(id, 3);
        assertEquals(List.of("RUNNING", "RUNNING", "RUNNING"), stepStates(service.listSteps(id, null, null)));
        // Lowering the level lets the steps already running complete.
        service.modifyCluster(id, 1);
        fixture.clock.advance(Duration.ofSeconds(60));

        assertEquals(List.of("COMPLETED", "COMPLETED", "COMPLETED"), stepStates(service.listSteps(id, null, null)));
        assertEquals("WAITING", service.describeCluster(id).getState());
    }

    @Test
    void aStepConcurrencyLevelBelowOneOrAbove256IsRefused() {
        EmrService service = new EmrServiceFixture(0, 60, 0).service;
        EmrCluster wide = cluster("wide", true);
        wide.setStepConcurrencyLevel(257);

        // "You can specify a minimum of 1 step and a maximum of 256 steps", in each operation's own code.
        AwsException created = assertThrows(AwsException.class, () -> service.runJobFlow(wide, REGION));
        assertEquals("ValidationException", created.getErrorCode());
        assertEquals("The StepConcurrencyLevel 257 is not valid: it must be from 1 to 256.", created.getMessage());
        String id = service.runJobFlow(cluster("narrow", true), REGION).getId();
        AwsException modified = assertThrows(AwsException.class, () -> service.modifyCluster(id, 0));
        assertEquals("InvalidRequestException", modified.getErrorCode());
        assertEquals("The StepConcurrencyLevel 0 is not valid: it must be from 1 to 256.", modified.getMessage());
        assertEquals(1, service.describeCluster(id).getStepConcurrencyLevel());
        assertEquals(256, service.modifyCluster(id, 256));
    }

    @Test
    void onlyContinueMayBeAddedToAClusterThatRunsStepsInParallel() {
        EmrService service = new EmrServiceFixture(0, 60, 0).service;
        EmrCluster parallel = cluster("parallel", true);
        parallel.setStepConcurrencyLevel(2);
        String id = service.runJobFlow(parallel, REGION).getId();
        EmrStep terminating = step("terminating");
        terminating.setActionOnFailure("TERMINATE_CLUSTER");

        // "The step is not submitted and the action fails with a message that the ActionOnFailure setting is not
        // valid."
        AwsException refused = assertThrows(AwsException.class,
                () -> service.addJobFlowSteps(id, List.of(step("fine"), terminating)));
        assertEquals("ValidationException", refused.getErrorCode());
        assertEquals("The ActionOnFailure setting TERMINATE_CLUSTER is not valid for a step added to a cluster whose"
                + " StepConcurrencyLevel is greater than 1: only CONTINUE is.", refused.getMessage());
        assertEquals(List.of(), service.listSteps(id, null, null));
        // One that names none takes TERMINATE_CLUSTER, so it is refused too.
        EmrStep unnamed = step("unnamed");
        unnamed.setActionOnFailure(null);
        assertThrows(AwsException.class, () -> service.addJobFlowSteps(id, List.of(unnamed)));
        assertEquals(List.of(), service.listSteps(id, null, null));
        // At a level of 1 both are fine.
        service.modifyCluster(id, 1);
        assertEquals(2, service.addJobFlowSteps(id, List.of(terminating, unnamed)).size());
        assertEquals("TERMINATE_CLUSTER", service.describeStep(id, unnamed.getId()).getActionOnFailure());
    }

    @Test
    void onlyTwoHundredFiftySixStepsMayBePendingOrRunningAtOnce() {
        EmrService service = new EmrServiceFixture(0, 3600, 0).service;
        List<EmrStep> many = new ArrayList<>();
        for (int n = 0; n < 257; n++) {
            many.add(step("step-" + n));
        }
        EmrCluster crowded = cluster("crowded", true);
        crowded.getSteps().addAll(many);

        AwsException created = assertThrows(AwsException.class, () -> service.runJobFlow(crowded, REGION));
        assertEquals("ValidationException", created.getErrorCode());
        assertEquals("Only 256 steps can be PENDING or RUNNING at any given time, and this would make 257.",
                created.getMessage());
        EmrCluster full = cluster("full", true);
        full.getSteps().addAll(many.subList(0, 256));
        String id = service.runJobFlow(full, REGION).getId();
        AwsException added = assertThrows(AwsException.class,
                () -> service.addJobFlowSteps(id, List.of(step("one-more"))));
        assertEquals("Only 256 steps can be PENDING or RUNNING at any given time, and this would make 257.",
                added.getMessage());
        // One ended makes room again.
        service.cancelSteps(id, List.of(service.listSteps(id, List.of("PENDING"), null).get(0).getId()));
        assertEquals(1, service.addJobFlowSteps(id, List.of(step("one-more"))).size());
    }

    @Test
    void cancelStepsTakesReleasesFrom480ButNot500AndAtMost256Steps() {
        EmrService service = new EmrServiceFixture(0, 60, 0).service;
        EmrCluster old = cluster("old", true);
        old.setReleaseLabel("emr-4.7.2");
        String oldId = service.runJobFlow(old, REGION).getId();
        EmrCluster first = cluster("first", true);
        first.setReleaseLabel("emr-5.0.0");
        String firstId = service.runJobFlow(first, REGION).getId();
        EmrCluster patched = cluster("patched", true);
        patched.setReleaseLabel("emr-5.0.3");
        String patchedId = service.runJobFlow(patched, REGION).getId();

        // "Available only in Amazon EMR versions 4.8.0 and later, excluding version 5.0.0."
        AwsException older = assertThrows(AwsException.class, () -> service.cancelSteps(oldId, List.of("s-1")));
        assertEquals("InvalidRequestException", older.getErrorCode());
        assertEquals("CancelSteps is available only in Amazon EMR versions 4.8.0 and later, excluding version 5.0.0,"
                + " and cluster " + oldId + " runs emr-4.7.2.", older.getMessage());
        assertThrows(AwsException.class, () -> service.cancelSteps(firstId, List.of("s-1")));
        assertEquals(1, service.cancelSteps(patchedId, List.of("s-1")).size());
        // "With earlier releases, the maximum is 256 steps per request."
        List<String> ids = Collections.nCopies(257, "s-1");
        AwsException tooMany = assertThrows(AwsException.class, () -> service.cancelSteps(patchedId, ids));
        assertEquals("A CancelSteps request can cancel at most 256 steps on release emr-5.0.3, and this one names 257.",
                tooMany.getMessage());
    }

    /** "With Amazon EMR releases 7.14.0 and later, the maximum number of steps you can cancel per request is 100." */
    @Test
    void cancelStepsTakesAtMost100StepsFromRelease714AndOnlyTheTwoOptions() {
        EmrService service = new EmrServiceFixture(0, 60, 0).service;
        EmrCluster current = cluster("current", true);
        current.setReleaseLabel("emr-7.14.0");
        String currentId = service.runJobFlow(current, REGION).getId();
        EmrCluster earlier = cluster("earlier", true);
        earlier.setReleaseLabel("emr-7.13.0");
        String earlierId = service.runJobFlow(earlier, REGION).getId();
        List<String> ids = Collections.nCopies(101, "s-1");

        AwsException tooMany = assertThrows(AwsException.class, () -> service.cancelSteps(currentId, ids));
        assertEquals("A CancelSteps request can cancel at most 100 steps on release emr-7.14.0, and this one names"
                + " 101.", tooMany.getMessage());
        assertEquals(101, service.cancelSteps(earlierId, ids).size());
        assertEquals(1, service.cancelSteps(currentId, List.of("s-1"), "TERMINATE_PROCESS").size());
        AwsException option = assertThrows(AwsException.class,
                () -> service.cancelSteps(currentId, List.of("s-1"), "SIGKILL"));
        assertEquals("ValidationException", option.getErrorCode());
        assertTrue(option.getMessage().contains("'stepCancellationOption'"), option.getMessage());
    }

    @Test
    void stepsAddedWhileAClusterStartsRunOnceItIsReady() {
        EmrServiceFixture fixture = new EmrServiceFixture(10, 60, 0);
        EmrService service = fixture.service;
        EmrCluster cluster = service.runJobFlow(cluster("early", true), REGION);
        EmrStep early = step("early");

        service.addJobFlowSteps(cluster.getId(), List.of(early));
        assertEquals("PENDING", early.getState());
        fixture.clock.advance(Duration.ofSeconds(10));

        assertEquals("RUNNING", service.describeStep(cluster.getId(), early.getId()).getState());
        assertEquals(cluster.getCreationDateTime().plusSeconds(10), early.getStartDateTime());
        assertEquals("RUNNING", service.describeCluster(cluster.getId()).getState());
    }

    @Test
    void aWaitingClusterIsRunningWhileItRunsAddedStepsAndWaitsAgainAfter() {
        EmrServiceFixture fixture = new EmrServiceFixture(0, 60, 0);
        EmrService service = fixture.service;
        String id = service.runJobFlow(cluster("kept", true), REGION).getId();
        assertEquals("Cluster ready to run steps.", service.describeCluster(id).getStateChangeMessage());

        service.addJobFlowSteps(id, List.of(step("late")));
        EmrCluster running = service.describeCluster(id);
        assertEquals("RUNNING", running.getState());
        assertNull(running.getStateChangeReasonCode());
        assertNull(running.getStateChangeMessage());
        fixture.clock.advance(Duration.ofSeconds(60));

        EmrCluster waiting = service.describeCluster(id);
        assertEquals("WAITING", waiting.getState());
        assertEquals("ALL_STEPS_COMPLETED", waiting.getStateChangeReasonCode());
        assertEquals(List.of("STARTING", "WAITING", "PENDING late", "RUNNING late", "COMPLETED late", "WAITING"),
                fixture.states());
    }

    @Test
    void addingNoStepsLeavesAWaitingClusterAsItIs() {
        EmrServiceFixture fixture = new EmrServiceFixture(0, 60, 0);
        EmrService service = fixture.service;
        String fresh = service.runJobFlow(cluster("fresh", true), REGION).getId();
        String done = service.runJobFlow(cluster("done", true, step("only")), REGION).getId();
        fixture.clock.advance(Duration.ofSeconds(60));
        // Set to end after its steps: a cluster that already waits ends only after the next ones it runs.
        service.setKeepJobFlowAliveWhenNoSteps(List.of(done), false);
        fixture.published.clear();

        assertEquals(List.of(), service.addJobFlowSteps(fresh, List.of()));
        assertEquals(List.of(), service.addJobFlowSteps(done, List.of()));

        assertEquals("Cluster ready to run steps.", service.describeCluster(fresh).getStateChangeMessage());
        EmrCluster waiting = service.describeCluster(done);
        assertEquals("WAITING", waiting.getState());
        assertEquals("ALL_STEPS_COMPLETED", waiting.getStateChangeReasonCode());
        assertEquals(List.of(), fixture.states());
    }

    @Test
    void cancellingAPendingStepLeavesTheRunningOneRunning() {
        EmrServiceFixture fixture = new EmrServiceFixture(0, 60, 0);
        EmrService service = fixture.service;
        EmrCluster cluster = service.runJobFlow(cluster("cancel", true, step("a"), step("b")), REGION);
        EmrStep b = cluster.getSteps().get(1);

        List<EmrService.CancelStepInfo> infos = service.cancelSteps(cluster.getId(), List.of(b.getId()));

        assertEquals(List.of(new EmrService.CancelStepInfo(b.getId(), "SUBMITTED", null)), infos);
        assertEquals(List.of("CANCELLED", "RUNNING"), stepStates(service.listSteps(cluster.getId(), null, null)));
        assertEquals("CANCELLED b", fixture.states().get(fixture.states().size() - 1));
    }

    @Test
    void cancellingARunningStepLetsTheNextOneRun() {
        EmrServiceFixture fixture = new EmrServiceFixture(0, 60, 0);
        EmrService service = fixture.service;
        EmrCluster cluster = service.runJobFlow(cluster("cancel", true, step("a"), step("b")), REGION);
        EmrStep a = cluster.getSteps().get(0);
        fixture.clock.advance(Duration.ofSeconds(10));

        List<EmrService.CancelStepInfo> infos = service.cancelSteps(cluster.getId(), List.of(a.getId()));

        assertEquals(List.of(new EmrService.CancelStepInfo(a.getId(), "SUBMITTED", null)), infos);
        assertEquals(List.of("RUNNING", "CANCELLED"), stepStates(service.listSteps(cluster.getId(), null, null)));
        assertEquals(a.getEndDateTime(), cluster.getSteps().get(1).getStartDateTime());
        assertEquals(List.of("CANCELLED a", "RUNNING b"),
                fixture.states().subList(fixture.states().size() - 2, fixture.states().size()));
    }

    @Test
    void aReleaseBefore528CancelsOnlyPendingSteps() {
        EmrServiceFixture fixture = new EmrServiceFixture(0, 60, 0);
        EmrService service = fixture.service;
        EmrCluster old = cluster("old", true, step("a"), step("b"));
        old.setReleaseLabel("emr-5.27.0");
        EmrCluster cluster = service.runJobFlow(old, REGION);
        String a = cluster.getSteps().get(0).getId();
        String b = cluster.getSteps().get(1).getId();

        List<EmrService.CancelStepInfo> infos = service.cancelSteps(cluster.getId(), List.of(a, b));

        assertEquals(List.of(
                new EmrService.CancelStepInfo(a, "FAILED", "Step is not in a cancellable state: RUNNING"),
                new EmrService.CancelStepInfo(b, "SUBMITTED", null)), infos);
        assertTrue(EmrClusterLifecycle.cancelsRunningSteps("emr-5.28.0"));
        assertTrue(EmrClusterLifecycle.cancelsRunningSteps("emr-7.5.0"));
        assertFalse(EmrClusterLifecycle.cancelsRunningSteps("emr-4.9.6"));
    }

    @Test
    void aClustersInstanceGroupsAndFleetsFollowItsStateAndRunNothingWhileTheyAreProvisioned() {
        EmrServiceFixture fixture = new EmrServiceFixture(10, 0, 30);
        EmrService service = fixture.service;
        EmrCluster requested = cluster("states", true);
        requested.getInstanceGroups().addAll(List.of(group("MASTER", 1), group("CORE", 2)));
        String id = service.runJobFlow(requested, REGION).getId();
        EmrCluster fleets = cluster("fleets", true);
        fleets.getInstanceFleets().add(fleet("CORE", 3));
        String fleetsId = service.runJobFlow(fleets, REGION).getId();

        assertEquals(List.of("PROVISIONING", "PROVISIONING"), groupStates(service, id));
        assertEquals(0, service.listInstanceGroups(id).get(1).getRunningInstanceCount());
        assertEquals("PROVISIONING", service.listInstanceFleets(fleetsId).get(0).getState());
        assertEquals(0, service.listInstanceFleets(fleetsId).get(0).getProvisionedOnDemandCapacity());
        // One added while it starts is as its others are.
        service.addInstanceGroups(id, List.of(group("TASK", 1)));
        assertEquals(List.of("PROVISIONING", "PROVISIONING", "PROVISIONING"), groupStates(service, id));

        fixture.clock.advance(Duration.ofSeconds(5));
        assertEquals("BOOTSTRAPPING", service.describeCluster(id).getState());
        assertEquals(List.of("BOOTSTRAPPING", "BOOTSTRAPPING", "BOOTSTRAPPING"), groupStates(service, id));
        assertEquals(2, service.listInstanceGroups(id).get(1).getRunningInstanceCount());
        assertEquals(3, service.listInstanceFleets(fleetsId).get(0).getProvisionedOnDemandCapacity());

        fixture.clock.advance(Duration.ofSeconds(5));
        assertEquals("WAITING", service.describeCluster(id).getState());
        assertEquals(List.of("RUNNING", "RUNNING", "RUNNING"), groupStates(service, id));
        assertEquals("RUNNING", service.listInstanceFleets(fleetsId).get(0).getState());

        service.terminateJobFlows(List.of(id));
        assertEquals(List.of("TERMINATING", "TERMINATING", "TERMINATING"), groupStates(service, id));
        fixture.clock.advance(Duration.ofSeconds(30));
        assertEquals(List.of("TERMINATED", "TERMINATED", "TERMINATED"), groupStates(service, id));
        assertEquals(0, service.listInstanceGroups(id).get(1).getRunningInstanceCount());
    }

    @Test
    void aGroupThatEndsWhileItIsProvisionedListsTheInstancesItAskedForAsEnded() {
        EmrServiceFixture fixture = new EmrServiceFixture(10, 0, 30);
        EmrService service = fixture.service;
        EmrCluster requested = cluster("ends-early", true);
        requested.getInstanceGroups().addAll(List.of(group("MASTER", 1), group("CORE", 2)));
        String id = service.runJobFlow(requested, REGION).getId();
        assertEquals(Map.of("PROVISIONING", 3L), listedByState(service.describeCluster(id), false));

        service.terminateJobFlows(List.of(id));

        // The same instances while it ends, still being provisioned, with none of them running.
        EmrCluster ending = service.describeCluster(id);
        assertEquals("TERMINATING", ending.getState());
        assertEquals(List.of(0, 0), service.listInstanceGroups(id).stream()
                .map(EmrInstanceGroup::getRunningInstanceCount).toList());
        assertEquals(Map.of("PROVISIONING", 3L), listedByState(ending, false));
        fixture.clock.advance(Duration.ofSeconds(30));

        // Listed as provisioned, then as ended, as an ended fleet's are.
        EmrCluster ended = service.describeCluster(id);
        assertEquals("TERMINATED", ended.getState());
        assertEquals(2, service.listInstanceGroups(id).get(1).getTerminatedInstanceCount());
        assertEquals(0, service.listInstanceGroups(id).get(1).getRunningInstanceCount());
        assertEquals(Map.of("TERMINATED", 3L), listedByState(ended, true));
    }

    @Test
    void aFleetThatEndsWhileItIsProvisionedKeepsItsInstancesListedUntilTheyEnd() {
        EmrServiceFixture fixture = new EmrServiceFixture(10, 0, 30);
        EmrService service = fixture.service;
        EmrCluster requested = cluster("fleet-ends-early", true);
        requested.getInstanceFleets().addAll(List.of(fleet("MASTER", 1), fleet("CORE", 2)));
        String id = service.runJobFlow(requested, REGION).getId();
        assertEquals(Map.of("PROVISIONING", 3L), listedByState(service.describeCluster(id), false));

        service.terminateJobFlows(List.of(id));

        EmrCluster ending = service.describeCluster(id);
        assertEquals("TERMINATING", ending.getState());
        assertEquals(List.of(0, 0), ending.getInstanceFleets().stream()
                .map(EmrInstanceFleet::getProvisionedOnDemandCapacity).toList());
        assertEquals(Map.of("PROVISIONING", 3L), listedByState(ending, false));
        fixture.clock.advance(Duration.ofSeconds(30));

        EmrCluster ended = service.describeCluster(id);
        assertEquals("TERMINATED", ended.getState());
        assertEquals(Map.of("TERMINATED", 3L), listedByState(ended, true));
    }

    @Test
    void aGroupThatRanIsListedRunningWhileItsClusterEnds() {
        EmrServiceFixture fixture = new EmrServiceFixture(0, 0, 30);
        EmrService service = fixture.service;
        EmrCluster requested = cluster("ends-late", true);
        requested.getInstanceGroups().addAll(List.of(group("MASTER", 1), group("CORE", 2)));
        String id = service.runJobFlow(requested, REGION).getId();
        assertEquals(Map.of("RUNNING", 3L), listedByState(service.describeCluster(id), false));

        service.terminateJobFlows(List.of(id));

        assertEquals("TERMINATING", service.describeCluster(id).getState());
        assertEquals(Map.of("RUNNING", 3L), listedByState(service.describeCluster(id), false));
    }

    /** How many instances ListInstances lists in each state, as its InstanceStates filter keeps them. */
    private static Map<String, Long> listedByState(EmrCluster cluster, boolean terminated) {
        return EmrHandler.listedInstances(cluster, terminated).stream()
                .filter(set -> set.count() > 0)
                .collect(Collectors.groupingBy(EmrHandler.ListedInstances::state,
                        Collectors.summingLong(EmrHandler.ListedInstances::count)));
    }

    private static List<String> groupStates(EmrService service, String clusterId) {
        return service.listInstanceGroups(clusterId).stream().map(EmrInstanceGroup::getState).toList();
    }

    @Test
    void terminatingCancelsTheStepsNotYetCompletedAndEndsAfterTheDelay() {
        EmrServiceFixture fixture = new EmrServiceFixture(0, 60, 30);
        EmrService service = fixture.service;
        EmrCluster kept = cluster("ending", true, step("a"), step("b"));
        kept.getInstanceGroups().add(group("CORE", 2));
        EmrCluster cluster = service.runJobFlow(kept, REGION);
        String id = cluster.getId();
        fixture.clock.advance(Duration.ofSeconds(10));
        fixture.published.clear();

        service.terminateJobFlows(List.of(id));

        EmrCluster terminating = service.describeCluster(id);
        assertEquals("TERMINATING", terminating.getState());
        assertEquals("USER_REQUEST", terminating.getStateChangeReasonCode());
        assertNull(terminating.getEndDateTime());
        assertEquals(List.of("CANCELLED", "CANCELLED"), stepStates(service.listSteps(id, null, null)));
        // Its instances run until they are gone.
        assertEquals("TERMINATING", service.listInstanceGroups(id).get(0).getState());
        assertEquals(2, service.listInstanceGroups(id).get(0).getRunningInstanceCount());
        AwsException refused = assertThrows(AwsException.class,
                () -> service.addJobFlowSteps(id, List.of(step("late"))));
        assertEquals(SHUT_DOWN, refused.getMessage());
        service.terminateJobFlows(List.of(id));
        assertEquals(List.of("CANCELLED a", "CANCELLED b"), fixture.states());
        fixture.clock.advance(Duration.ofSeconds(30));

        EmrCluster ended = service.describeCluster(id);
        assertEquals("TERMINATED", ended.getState());
        assertEquals(terminating.getTerminatingDateTime().plusSeconds(30), ended.getEndDateTime());
        assertEquals("TERMINATED", service.listInstanceGroups(id).get(0).getState());
        assertEquals(0, service.listInstanceGroups(id).get(0).getRunningInstanceCount());
        assertEquals(List.of("CANCELLED a", "CANCELLED b", "TERMINATED"), fixture.states());
    }

    @Test
    void instanceGroupsChangeOnlyWhileTheClusterRunsOrWaits() {
        EmrServiceFixture fixture = new EmrServiceFixture(10, 0, 30);
        EmrService service = fixture.service;
        EmrCluster withGroup = cluster("groups", true);
        withGroup.getInstanceGroups().add(group("CORE", 2));
        EmrCluster cluster = service.runJobFlow(withGroup, REGION);
        String groupId = cluster.getInstanceGroups().get(0).getId();
        List<EmrService.InstanceGroupModification> resize =
                List.of(new EmrService.InstanceGroupModification(groupId, 3, null));

        AwsException starting = assertThrows(AwsException.class,
                () -> service.modifyInstanceGroups(cluster.getId(), REGION, resize));
        assertEquals("An instance group may only be modified when the cluster is running or waiting.",
                starting.getMessage());
        fixture.clock.advance(Duration.ofSeconds(10));
        service.modifyInstanceGroups(null, REGION, resize);
        assertEquals(3, service.listInstanceGroups(cluster.getId()).get(0).getRequestedInstanceCount());
        service.terminateJobFlows(List.of(cluster.getId()));

        assertThrows(AwsException.class, () -> service.modifyInstanceGroups(cluster.getId(), REGION, resize));
        AwsException adding = assertThrows(AwsException.class,
                () -> service.addInstanceGroups(cluster.getId(), List.of(group("TASK", 1))));
        assertEquals("ValidationException", adding.getErrorCode());
        assertEquals(SHUT_DOWN, adding.getMessage());
        assertEquals(1, service.listInstanceGroups(cluster.getId()).size());
    }

    @Test
    void anInstanceFleetIsResizedOnlyOnceTheClusterRunsOrWaits() {
        EmrServiceFixture fixture = new EmrServiceFixture(10, 0, 0);
        EmrService service = fixture.service;
        EmrCluster withFleet = cluster("starting", true);
        EmrInstanceFleet fleet = fleet("CORE", 2);
        withFleet.getInstanceFleets().add(fleet);
        String id = service.runJobFlow(withFleet, REGION).getId();

        AwsException starting = assertThrows(AwsException.class,
                () -> service.modifyInstanceFleet(id, fleet.getId(), 3, null));
        fixture.clock.advance(Duration.ofSeconds(5));
        AwsException bootstrapping = assertThrows(AwsException.class,
                () -> service.modifyInstanceFleet(id, fleet.getId(), 3, null));
        fixture.clock.advance(Duration.ofSeconds(5));
        service.modifyInstanceFleet(id, fleet.getId(), 3, null);

        assertNotRunningOrWaiting(starting);
        assertNotRunningOrWaiting(bootstrapping);
        assertEquals(3, service.listInstanceFleets(id).get(0).getTargetOnDemandCapacity());
    }

    /**
     * In the immediate runner mode no nodes follow a resize, so it ends as it starts: the group and the fleet run their
     * new size at once, with the events of the resize started and done.
     */
    @Test
    void withNoNodesToFollowAResizeEndsAsItStartsWithBothEvents() {
        EmrServiceFixture fixture = new EmrServiceFixture();
        EmrService service = fixture.service;
        EmrCluster requested = cluster("immediate", true);
        requested.setInstanceGroups(new ArrayList<>(List.of(group("MASTER", 1), group("CORE", 2))));
        EmrCluster cluster = service.runJobFlow(requested, REGION);
        String core = cluster.getInstanceGroups().get(1).getId();
        EmrCluster withFleet = cluster("immediate-fleet", true);
        withFleet.getInstanceFleets().add(fleet("CORE", 2));
        EmrCluster fleetCluster = service.runJobFlow(withFleet, REGION);
        String coreFleet = fleetCluster.getInstanceFleets().get(0).getId();

        service.modifyInstanceGroups(cluster.getId(), REGION,
                List.of(new EmrService.InstanceGroupModification(core, 4, null)));
        service.modifyInstanceFleet(fleetCluster.getId(), coreFleet, 3, null);

        EmrInstanceGroup group = service.describeCluster(cluster.getId()).getInstanceGroups().get(1);
        assertEquals("RUNNING", group.getState());
        assertEquals(4, group.getRunningInstanceCount());
        EmrInstanceFleet resizedFleet = service.describeCluster(fleetCluster.getId()).getInstanceFleets().get(0);
        assertEquals("RUNNING", resizedFleet.getState());
        assertEquals(3, resizedFleet.getProvisionedOnDemandCapacity());
        List<JsonNode> resizes = fixture.published.stream()
                .filter(event -> event.path("detail-type").asString().startsWith("EMR Instance ")).toList();
        assertEquals(List.of("EMR Instance Group State Change RESIZING", "EMR Instance Group State Change RUNNING",
                "EMR Instance Fleet State Change RESIZING", "EMR Instance Fleet State Change RUNNING"),
                resizes.stream().map(event -> event.path("detail-type").asString() + " "
                        + event.path("detail").path("state").asString()).toList());
        assertTrue(resizes.get(1).path("detail").path("message").asString().endsWith("and took 0 minutes to complete."),
                resizes.get(1).toString());
    }

    @Test
    void anInstanceFleetIsNotAddedOrResizedWhileTheClusterShutsDown() {
        EmrServiceFixture fixture = new EmrServiceFixture(0, 0, 30);
        EmrService service = fixture.service;
        EmrCluster withFleet = cluster("fleets", true);
        EmrInstanceFleet fleet = fleet("CORE", 2);
        withFleet.getInstanceFleets().add(fleet);
        EmrCluster cluster = service.runJobFlow(withFleet, REGION);
        service.terminateJobFlows(List.of(cluster.getId()));

        AwsException resizing = assertThrows(AwsException.class,
                () -> service.modifyInstanceFleet(cluster.getId(), fleet.getId(), 3, null));
        AwsException adding = assertThrows(AwsException.class,
                () -> service.addInstanceFleet(cluster.getId(), new EmrInstanceFleet()));

        assertShutDown(resizing);
        assertShutDown(adding);
        assertEquals(1, service.listInstanceFleets(cluster.getId()).size());
    }

    @Test
    void aClusterShuttingDownKeepsItsSettingsAndPolicies() {
        EmrServiceFixture fixture = new EmrServiceFixture(0, 0, 30);
        EmrService service = fixture.service;
        EmrCluster withGroup = cluster("settings", true);
        withGroup.setAutoScalingRole(AUTO_SCALING_ROLE);
        withGroup.getInstanceGroups().add(group("CORE", 2));
        EmrCluster cluster = service.runJobFlow(withGroup, REGION);
        String id = cluster.getId();
        String groupId = cluster.getInstanceGroups().get(0).getId();
        service.putManagedScalingPolicy(id, json(MANAGED_SCALING));
        service.putAutoTerminationPolicy(id, json(AUTO_TERMINATION));
        service.putAutoScalingPolicy(id, groupId, json(AUTO_SCALING.formatted("${emr.clusterId}")));
        service.terminateJobFlows(List.of(id));
        EmrCluster before = service.describeCluster(id);
        List<Executable> changes = List.of(
                () -> service.setTerminationProtection(List.of(id), true),
                () -> service.setVisibleToAllUsers(List.of(id), !before.isVisibleToAllUsers()),
                () -> service.setKeepJobFlowAliveWhenNoSteps(List.of(id), false),
                () -> service.setUnhealthyNodeReplacement(List.of(id), true),
                () -> service.putManagedScalingPolicy(id, json(MANAGED_SCALING)),
                () -> service.removeManagedScalingPolicy(id),
                () -> service.putAutoTerminationPolicy(id, json(AUTO_TERMINATION)),
                () -> service.removeAutoTerminationPolicy(id),
                () -> service.putAutoScalingPolicy(id, groupId, json(AUTO_SCALING.formatted("${emr.clusterId}"))),
                () -> service.removeAutoScalingPolicy(id, groupId));

        AwsException modifying = assertThrows(AwsException.class, () -> service.modifyCluster(id, 4));
        List<AwsException> refusals = changes.stream()
                .map(change -> assertThrows(AwsException.class, change))
                .toList();

        assertEquals("TERMINATING", before.getState());
        assertShutDown(modifying);
        for (AwsException refused : refusals) {
            assertEquals("ValidationException", refused.getErrorCode());
            assertEquals(SHUT_DOWN, refused.getMessage());
        }
        EmrCluster after = service.describeCluster(id);
        assertEquals(before.getStepConcurrencyLevel(), after.getStepConcurrencyLevel());
        assertEquals(before.isTerminationProtected(), after.isTerminationProtected());
        assertEquals(before.isVisibleToAllUsers(), after.isVisibleToAllUsers());
        assertEquals(before.isKeepJobFlowAliveWhenNoSteps(), after.isKeepJobFlowAliveWhenNoSteps());
        assertEquals(before.isAutoTerminate(), after.isAutoTerminate());
        assertEquals(before.isUnhealthyNodeReplacement(), after.isUnhealthyNodeReplacement());
        assertEquals(json(MANAGED_SCALING).toString(), after.getManagedScalingPolicy());
        assertEquals(json(AUTO_TERMINATION).toString(), after.getAutoTerminationPolicy());
        assertEquals(json(AUTO_SCALING.formatted(id)).toString(),
                after.getInstanceGroups().get(0).getAutoScalingPolicy());
    }

    @Test
    void aClusterShuttingDownHasNoManagedScalingPolicyToRead() {
        EmrServiceFixture fixture = new EmrServiceFixture(0, 0, 30);
        EmrService service = fixture.service;
        String id = service.runJobFlow(cluster("scaled", true), REGION).getId();
        service.putManagedScalingPolicy(id, json(MANAGED_SCALING));
        service.terminateJobFlows(List.of(id));

        AwsException reading = assertThrows(AwsException.class, () -> service.getManagedScalingPolicy(id));

        assertEquals("TERMINATING", service.describeCluster(id).getState());
        assertEquals("ValidationException", reading.getErrorCode());
        assertEquals(SHUT_DOWN, reading.getMessage());
    }

    @Test
    void tagsChangeUntilTheClusterHasEnded() {
        EmrServiceFixture fixture = new EmrServiceFixture(0, 0, 30);
        EmrService service = fixture.service;
        String id = service.runJobFlow(cluster("tagged", true), REGION).getId();
        service.terminateJobFlows(List.of(id));
        service.addTags(id, Map.of("team", "data", "stage", "test"));
        service.removeTags(id, List.of("stage"));
        fixture.clock.advance(Duration.ofSeconds(30));

        AwsException adding = assertThrows(AwsException.class, () -> service.addTags(id, Map.of("owner", "me")));
        AwsException removing = assertThrows(AwsException.class, () -> service.removeTags(id, List.of("team")));

        assertEquals("TERMINATED", service.describeCluster(id).getState());
        for (AwsException refused : List.of(adding, removing)) {
            assertEquals("InvalidRequestException", refused.getErrorCode());
            assertEquals("Tags cannot be modified on terminated clusters.", refused.getMessage());
        }
        assertEquals(Map.of("team", "data"), service.describeCluster(id).getTags());
    }

    @Test
    void listingClustersByStateFindsThemAsTheyStandNow() {
        EmrServiceFixture fixture = new EmrServiceFixture(10, 0, 0);
        EmrService service = fixture.service;
        String id = service.runJobFlow(cluster("listed", true), REGION).getId();

        assertEquals(List.of(), service.listClusters(REGION, List.of("WAITING"), null, null));
        fixture.clock.advance(Duration.ofSeconds(10));

        assertEquals(List.of(id),
                service.listClusters(REGION, List.of("WAITING"), null, null).stream().map(EmrCluster::getId).toList());
    }

    @Test
    void aClusterLeftMidChangeByARestartMovesOnWhenItFallsDue() {
        EmrServiceFixture fixture = new EmrServiceFixture(10, 0, 0);
        EmrCluster cluster = fixture.service.runJobFlow(cluster("restarted", true), REGION);

        EmrServiceFixture restarted = fixture.restart();

        assertEquals(List.of(cluster.getCreationDateTime().plusSeconds(5)), restarted.wakeupTimes());
        restarted.pass(Duration.ofSeconds(10));
        assertEquals(List.of("WAITING"), restarted.states());
    }

    @Test
    void whatACallReturnsStaysAsItWasWhenTheClusterMovesOn() {
        EmrServiceFixture fixture = new EmrServiceFixture(0, 60, 30);
        EmrService service = fixture.service;
        EmrCluster read = cluster("read", true, step("only"));
        read.getInstanceGroups().add(group("CORE", 2));
        EmrCluster created = service.runJobFlow(read, REGION);
        String id = created.getId();
        String stepId = created.getSteps().get(0).getId();
        // A cluster has instance groups or fleets, never both, so the fleet is another cluster's.
        EmrCluster fleets = cluster("fleets", true, step("only"));
        fleets.getInstanceFleets().add(fleet("TASK", 2));
        String fleetsId = service.runJobFlow(fleets, REGION).getId();

        List<EmrCluster> clusters = List.of(service.describeCluster(id),
                service.listClusters(REGION, null, null, null).get(0), service.getClusterForInstances(id));
        List<EmrStep> steps = List.of(service.describeStep(id, stepId), service.listSteps(id, null, null).get(0));
        EmrInstanceGroup group = service.listInstanceGroups(id).get(0);
        EmrInstanceFleet fleet = service.listInstanceFleets(fleetsId).get(0);
        fixture.pass(Duration.ofSeconds(60));
        service.terminateJobFlows(List.of(id, fleetsId));
        fixture.pass(Duration.ofSeconds(30));

        assertEquals("TERMINATED", service.describeCluster(id).getState());
        assertEquals(List.of("RUNNING", "RUNNING", "RUNNING"), clusters.stream().map(EmrCluster::getState).toList());
        assertEquals(List.of("RUNNING", "RUNNING"), stepStates(steps));
        assertNull(steps.get(0).getEndDateTime());
        assertEquals(2, group.getRunningInstanceCount());
        assertEquals(2, fleet.getProvisionedOnDemandCapacity());
    }

    @Test
    void aSlowDeliveryDoesNotHoldUpTheTimer() throws InterruptedException {
        EmrService.Wakeups timer = EmrService.Wakeups.timer(new MutableClock());
        CountDownLatch woken = new CountDownLatch(1);
        CountDownLatch delivered = new CountDownLatch(1);
        try {
            // Like a rule's target that answers only once the next cluster has changed.
            timer.deliver(() -> {
                try {
                    if (woken.await(10, TimeUnit.SECONDS)) {
                        delivered.countDown();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            timer.at(Instant.EPOCH, woken::countDown);

            assertTrue(delivered.await(10, TimeUnit.SECONDS));
        } finally {
            timer.close();
        }
    }

    @Test
    void aNegativeDurationIsRefused() {
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> new EmrServiceFixture(0, -1, 0));

        assertEquals("floci.services.emr.step-duration-seconds must not be negative: -1", refused.getMessage());
    }

    /** ModifyInstanceFleet's answer for a job flow that is shutting down, which AddInstanceFleet shares. */
    private static void assertShutDown(AwsException refused) {
        assertEquals("InvalidRequestException", refused.getErrorCode());
        assertEquals(SHUT_DOWN, refused.getMessage());
        assertEquals(Map.of("ErrorCode", "INVALID_JOB_SHUT_DOWN"), refused.getExtendedData());
    }

    /**
     * No more core and task nodes are built than {@code yarn-max-worker-nodes}, 4 in the fixture, however many a
     * cluster asks for: core nodes first, and none past the setting, so a cluster asking for billions costs no more
     * than one asking for 4.
     */
    @Test
    void noMoreWorkerNodesAreBuiltThanTheSettingAllowsHoweverManyAClusterAsksFor() {
        EmrServiceFixture fixture = new EmrServiceFixture(0, 0, 0);
        EmrCluster requested = cluster("huge", true);
        requested.getInstanceGroups().addAll(List.of(group("MASTER", 1), group("CORE", Integer.MAX_VALUE),
                group("TASK", Integer.MAX_VALUE)));
        EmrCluster cluster = fixture.service.runJobFlow(requested, REGION);

        List<ClusterStorage.Node> nodes = fixture.service.workerNodes(cluster);

        assertEquals(4, nodes.size());
        assertTrue(nodes.stream().allMatch(ClusterStorage.Node::core), nodes.toString());
    }

    /**
     * EC2InstanceIdsToTerminate ends the instances it names: their nodes go, the group's other instances keep their ids
     * and nodes, and one the group gets later takes a new ordinal, not an ended one's.
     */
    @Test
    void terminatingANamedInstanceTakesItsNodeAndLeavesTheOthersTheirs() {
        EmrServiceFixture fixture = new EmrServiceFixture(0, 0, 0);
        EmrService service = fixture.service;
        EmrCluster requested = cluster("named", true);
        requested.getInstanceGroups().addAll(List.of(group("MASTER", 1), group("CORE", 3)));
        EmrCluster cluster = service.runJobFlow(requested, REGION);
        String core = cluster.getInstanceGroups().get(1).getId();
        // The primary node is i-...1, and the core group's instances i-...2 to i-...4, ordinals 1 to 3.
        String second = EmrService.ec2InstanceId(3);

        service.modifyInstanceGroups(cluster.getId(), REGION, List.of(
                new EmrService.InstanceGroupModification(core, null, null, null, List.of(second))));

        EmrCluster shrunk = service.describeCluster(cluster.getId());
        assertEquals(List.of("1-1", "1-3"), service.workerNodes(shrunk).stream().map(ClusterStorage.Node::id).toList());
        assertEquals(2, shrunk.getInstanceGroups().get(1).getRequestedInstanceCount());
        assertEquals(2, shrunk.getInstanceGroups().get(1).getRunningInstanceCount());
        AwsException again = assertThrows(AwsException.class, () -> service.modifyInstanceGroups(cluster.getId(),
                REGION, List.of(new EmrService.InstanceGroupModification(core, null, null, null, List.of(second)))));
        assertEquals("ValidationException", again.getErrorCode());
        AwsException master = assertThrows(AwsException.class, () -> service.modifyInstanceGroups(cluster.getId(),
                REGION, List.of(new EmrService.InstanceGroupModification(cluster.getInstanceGroups().get(0).getId(),
                        null, null, null, List.of(EmrService.ec2InstanceId(1))))));
        assertEquals("InvalidRequestException", master.getErrorCode());

        service.modifyInstanceGroups(cluster.getId(), REGION,
                List.of(new EmrService.InstanceGroupModification(core, 3, null)));
        assertEquals(List.of("1-1", "1-3", "1-4"), service.workerNodes(service.describeCluster(cluster.getId()))
                .stream().map(ClusterStorage.Node::id).toList());
    }

    @Test
    void anInstancesOrdinalSkipsThoseItsGroupEnded() {
        assertEquals(List.of(1L, 4L, 5L, 7L), LongStream.rangeClosed(1, 4)
                .map(k -> EmrService.ordinalAt(List.of(2, 3, 6), k)).boxed().toList());
        // The walk from any instance gives the same ordinals.
        for (long k = 1; k <= 4; k++) {
            PrimitiveIterator.OfLong walk = EmrService.ordinalsFrom(List.of(2, 3, 6), k);
            for (long next = k; next <= 6; next++) {
                assertEquals(EmrService.ordinalAt(List.of(2, 3, 6), next), walk.nextLong(), "from " + k);
            }
        }
    }

    /** One group named twice with the same instance ends it once. */
    @Test
    void anInstanceNamedTwiceInOneRequestIsEndedOnce() {
        EmrServiceFixture fixture = new EmrServiceFixture(0, 0, 0);
        EmrService service = fixture.service;
        EmrCluster requested = cluster("twice", true);
        requested.getInstanceGroups().addAll(List.of(group("MASTER", 1), group("CORE", 3)));
        EmrCluster cluster = service.runJobFlow(requested, REGION);
        String core = cluster.getInstanceGroups().get(1).getId();
        EmrService.InstanceGroupModification end =
                new EmrService.InstanceGroupModification(core, null, null, null, List.of(EmrService.ec2InstanceId(3)));

        service.modifyInstanceGroups(cluster.getId(), REGION, List.of(end, end));

        EmrCluster shrunk = service.describeCluster(cluster.getId());
        assertEquals(2, shrunk.getInstanceGroups().get(1).getRequestedInstanceCount());
        assertEquals(List.of("1-1", "1-3"), service.workerNodes(shrunk).stream().map(ClusterStorage.Node::id).toList());
    }

    /** ModifyInstanceFleet's answer for a cluster that is starting or bootstrapping. */
    private static void assertNotRunningOrWaiting(AwsException refused) {
        assertEquals("InvalidRequestException", refused.getErrorCode());
        assertEquals("An instance fleet may only be modified when the cluster is running or waiting.",
                refused.getMessage());
        assertEquals(Map.of("ErrorCode", "MODIFY_INSTANCE_FLEET_OF_RUNNING_JOBFLOW_ONLY"), refused.getExtendedData());
    }

    /**
     * A put policy is stored naming its cluster where it says ${emr.clusterId}, and attached where events are
     * delivered, with the cluster's AutoScalingRole; removing it takes down what it attached.
     */
    @Test
    void aPutPolicyIsStoredNamingItsClusterAndAttachedWhereEventsAreDelivered() {
        EmrServiceFixture fixture = new EmrServiceFixture(0, 0, 30);
        EmrAutomaticScaling scaling = attachingOutsideTheService(fixture);
        EmrService service = fixture.withAutomaticScaling(scaling);
        EmrCluster withGroup = cluster("scaled", true);
        withGroup.setAutoScalingRole(AUTO_SCALING_ROLE);
        withGroup.getInstanceGroups().add(group("CORE", 2));
        EmrCluster cluster = service.runJobFlow(withGroup, REGION);
        String id = cluster.getId();
        String groupId = cluster.getInstanceGroups().get(0).getId();

        service.putAutoScalingPolicy(id, groupId, json(AUTO_SCALING.formatted("${emr.clusterId}")));
        fixture.deliver();

        JsonNode resolved = json(AUTO_SCALING.formatted(id));
        assertEquals(resolved.toString(),
                service.describeCluster(id).getInstanceGroups().get(0).getAutoScalingPolicy());
        verify(scaling).align(id, groupId, resolved, AUTO_SCALING_ROLE, REGION);

        service.removeAutoScalingPolicy(id, groupId);
        fixture.deliver();

        verify(scaling).align(id, groupId, null, AUTO_SCALING_ROLE, REGION);
    }

    /** A policy given with its group, as the cluster is created or the group added, is attached as a put one is. */
    @Test
    void aPolicyGivenWithItsGroupIsAttachedAsTheClusterOrTheGroupIsCreated() {
        EmrServiceFixture fixture = new EmrServiceFixture(0, 0, 30);
        EmrAutomaticScaling scaling = attachingOutsideTheService(fixture);
        EmrService service = fixture.withAutomaticScaling(scaling);
        EmrCluster withGroup = cluster("scaled", true);
        withGroup.setAutoScalingRole(AUTO_SCALING_ROLE);
        EmrInstanceGroup core = group("CORE", 2);
        core.setAutoScalingPolicy(AUTO_SCALING.formatted("${emr.clusterId}"));
        withGroup.getInstanceGroups().addAll(List.of(group("MASTER", 1), core));

        EmrCluster cluster = service.runJobFlow(withGroup, REGION);
        String id = cluster.getId();
        EmrInstanceGroup task = group("TASK", 1);
        task.setAutoScalingPolicy(AUTO_SCALING.formatted("${emr.clusterId}"));
        String taskId = service.addInstanceGroups(id, List.of(task)).getFirst();
        fixture.deliver();

        JsonNode resolved = json(AUTO_SCALING.formatted(id));
        verify(scaling).align(id, cluster.getInstanceGroups().get(1).getId(), resolved, AUTO_SCALING_ROLE, REGION);
        verify(scaling).align(id, taskId, resolved, AUTO_SCALING_ROLE, REGION);
        verify(scaling, times(2)).align(eq(id), anyString(), any(), eq(AUTO_SCALING_ROLE), eq(REGION));
    }

    /** What a group's policy attached goes once its cluster has ended, and only then. */
    @Test
    void aClusterThatEndsTakesDownWhatItsGroupsPoliciesAttached() {
        EmrServiceFixture fixture = new EmrServiceFixture(0, 0, 30);
        EmrAutomaticScaling scaling = attachingOutsideTheService(fixture);
        EmrService service = fixture.withAutomaticScaling(scaling);
        EmrCluster cluster = service.runJobFlow(scaledCluster(), REGION);
        String id = cluster.getId();
        String groupId = cluster.getInstanceGroups().get(0).getId();
        fixture.deliver();
        service.terminateJobFlows(List.of(id));
        fixture.pass(Duration.ofSeconds(29));

        verify(scaling, never()).align(id, groupId, null, AUTO_SCALING_ROLE, REGION);

        fixture.pass(Duration.ofSeconds(1));

        assertEquals("TERMINATED", service.describeCluster(id).getState());
        verify(scaling).align(id, groupId, null, AUTO_SCALING_ROLE, REGION);
    }

    /** A cluster that ends as it is terminated, with no time to shut down, takes down what its policies attached. */
    @Test
    void aClusterThatEndsAtOnceTakesDownWhatItsGroupsPoliciesAttached() {
        EmrServiceFixture fixture = new EmrServiceFixture();
        EmrAutomaticScaling scaling = attachingOutsideTheService(fixture);
        EmrService service = fixture.withAutomaticScaling(scaling);
        EmrCluster cluster = service.runJobFlow(scaledCluster(), REGION);
        String id = cluster.getId();
        fixture.deliver();

        service.terminateJobFlows(List.of(id));
        fixture.deliver();

        verify(scaling).align(id, cluster.getInstanceGroups().get(0).getId(), null, AUTO_SCALING_ROLE, REGION);
    }

    /**
     * An alarm action's resize, which calls EMR holding Application Auto Scaling's lock of its target, attaches
     * nothing on its thread, though a policy waits to be attached: attaching takes that lock, so it waits for delivery.
     */
    @Test
    void anAlarmActionsResizeAttachesNothingOnItsThread() {
        EmrServiceFixture fixture = new EmrServiceFixture();
        EmrAutomaticScaling scaling = attachingOutsideTheService(fixture);
        EmrService service = fixture.withAutomaticScaling(scaling);
        EmrCluster cluster = withCoreGroup(service);
        String id = cluster.getId();
        String groupId = cluster.getInstanceGroups().get(0).getId();
        service.putAutoScalingPolicy(id, groupId, json(AUTO_SCALING.formatted(id)));
        Object targetLock = new Object();

        synchronized (targetLock) {
            service.describeCluster(id);
            service.modifyInstanceGroups(id, REGION,
                    List.of(new EmrService.InstanceGroupModification(groupId, 3, null, null)));
        }

        verify(scaling, never()).align(anyString(), anyString(), any(), any(), anyString());
        fixture.deliver();
        verify(scaling).align(id, groupId, json(AUTO_SCALING.formatted(id)), AUTO_SCALING_ROLE, REGION);
    }

    /**
     * A rule's CoolDown is "the amount of time that must elapse between a scaling activity started by a rule and the
     * start of the next scaling activity, regardless of the rule that triggers it", counted "after a scaling activity
     * completes": with no nodes to follow, a resize ends as it starts, so one of 0, the model's default, lets the next
     * rule through at once, and one of 60 holds every rule of the group back for 60 seconds from then.
     */
    @Test
    void aRulesCoolDownHoldsEveryRuleOfTheGroupBackFromWhenItsResizeEnded() {
        EmrServiceFixture fixture = new EmrServiceFixture();
        EmrService service = fixture.service;
        EmrCluster cluster = withCoreGroup(service);
        String id = cluster.getId();
        String groupId = cluster.getInstanceGroups().get(0).getId();

        assertTrue(service.resizeForRule(id, groupId, 3, 0, REGION));
        fixture.clock.advance(Duration.ofSeconds(10));
        assertTrue(service.resizeForRule(id, groupId, 4, 60, REGION));
        fixture.clock.advance(Duration.ofSeconds(59));
        boolean early = service.resizeForRule(id, groupId, 2, 0, REGION);
        int heldAt = service.describeCluster(id).getInstanceGroups().get(0).getRequestedInstanceCount();
        fixture.clock.advance(Duration.ofSeconds(1));
        boolean due = service.resizeForRule(id, groupId, 2, 0, REGION);

        assertFalse(early);
        assertEquals(4, heldAt);
        assertTrue(due);
        assertEquals(2, service.describeCluster(id).getInstanceGroups().get(0).getRequestedInstanceCount());
    }

    /**
     * A resize asked with ModifyInstanceGroups is no scaling activity a rule started: it does not wait for a rule's
     * CoolDown, nor start or prolong one, back at the rule's count or not.
     */
    @Test
    void aResizeAskedWithModifyInstanceGroupsNeitherWaitsForARulesCoolDownNorProlongsIt() {
        EmrServiceFixture fixture = new EmrServiceFixture();
        EmrService service = fixture.service;
        EmrCluster cluster = withCoreGroup(service);
        String id = cluster.getId();
        String groupId = cluster.getInstanceGroups().get(0).getId();
        service.modifyInstanceGroups(id, REGION, List.of(new EmrService.InstanceGroupModification(groupId, 3, null)));

        assertTrue(service.resizeForRule(id, groupId, 4, 60, REGION));
        fixture.clock.advance(Duration.ofSeconds(30));
        service.modifyInstanceGroups(id, REGION, List.of(new EmrService.InstanceGroupModification(groupId, 5, null)));
        int asked = service.describeCluster(id).getInstanceGroups().get(0).getRequestedInstanceCount();
        service.modifyInstanceGroups(id, REGION, List.of(new EmrService.InstanceGroupModification(groupId, 4, null)));
        fixture.clock.advance(Duration.ofSeconds(30));

        assertEquals(5, asked);
        assertTrue(service.resizeForRule(id, groupId, 6, 0, REGION));
    }

    /**
     * A rule asking for the size the group already asks for changes nothing, so it says so, and holds back none of its
     * rules, nor makes one a later ModifyInstanceGroups asks a rule's.
     */
    @Test
    void aRuleAskingForTheSizeTheGroupHasChangesNothingAndHoldsNothingBack() {
        EmrServiceFixture fixture = new EmrServiceFixture();
        EmrService service = fixture.service;
        EmrCluster cluster = withCoreGroup(service);
        String id = cluster.getId();
        String groupId = cluster.getInstanceGroups().get(0).getId();

        boolean unchanged = service.resizeForRule(id, groupId, 2, 60, REGION);
        service.modifyInstanceGroups(id, REGION, List.of(new EmrService.InstanceGroupModification(groupId, 3, null)));

        assertFalse(unchanged);
        assertTrue(service.resizeForRule(id, groupId, 4, 0, REGION));
    }

    /** The group keeps the CoolDown of the rule that last resized it, so it holds its rules back after a restart. */
    @Test
    void aRulesCoolDownStillHoldsTheGroupsRulesBackAfterARestart() {
        EmrServiceFixture fixture = new EmrServiceFixture();
        EmrCluster cluster = withCoreGroup(fixture.service);
        String id = cluster.getId();
        String groupId = cluster.getInstanceGroups().get(0).getId();
        assertTrue(fixture.service.resizeForRule(id, groupId, 3, 60, REGION));

        EmrServiceFixture restarted = fixture.restart();

        assertFalse(restarted.service.resizeForRule(id, groupId, 4, 0, REGION));
        restarted.clock.advance(Duration.ofSeconds(60));
        assertTrue(restarted.service.resizeForRule(id, groupId, 4, 0, REGION));
    }

    // A running cluster with one core instance group of two instances.
    private static EmrCluster withCoreGroup(EmrService service) {
        EmrCluster requested = cluster("scaled", true);
        requested.setAutoScalingRole(AUTO_SCALING_ROLE);
        requested.getInstanceGroups().add(group("CORE", 2));
        return service.runJobFlow(requested, REGION);
    }

    /**
     * A cluster that ended before Floci stopped, while what its policies attached was yet to be taken down, has it
     * taken down once Floci starts again; a cluster still up keeps what it has.
     */
    @Test
    void aClusterThatEndedBeforeARestartHasWhatItsPoliciesAttachedTakenDownOnStart() {
        EmrServiceFixture fixture = new EmrServiceFixture();
        EmrCluster ended = fixture.service.runJobFlow(scaledCluster(), REGION);
        String up = fixture.service.runJobFlow(scaledCluster(), REGION).getId();
        fixture.service.terminateJobFlows(List.of(ended.getId()));
        EmrServiceFixture restarted = fixture.restart();
        EmrAutomaticScaling scaling = attachingOutsideTheService(restarted);

        restarted.withAutomaticScaling(scaling);
        restarted.deliver();

        verify(scaling).align(ended.getId(), ended.getInstanceGroups().get(0).getId(), null, AUTO_SCALING_ROLE,
                REGION);
        verify(scaling, never()).align(eq(up), anyString(), any(), any(), anyString());
    }

    // A cluster whose one group, its core, has an automatic scaling policy.
    private static EmrCluster scaledCluster() {
        EmrCluster cluster = cluster("scaled", true);
        cluster.setAutoScalingRole(AUTO_SCALING_ROLE);
        EmrInstanceGroup core = group("CORE", 2);
        core.setAutoScalingPolicy(AUTO_SCALING.formatted("${emr.clusterId}"));
        cluster.getInstanceGroups().add(core);
        return cluster;
    }

    /**
     * A cluster created without an AutoScalingRole, or with one of only blanks, takes no automatic scaling policy, put
     * on any of its groups, given with a group it adds or given as it is created, and stores none.
     */
    @Test
    void aClusterWithoutAnAutoScalingRoleTakesNoPolicy() {
        EmrService service = new EmrServiceFixture().service;
        EmrCluster requested = cluster("no-role", true);
        requested.getInstanceGroups().addAll(List.of(group("MASTER", 1), group("CORE", 2)));
        EmrCluster cluster = service.runJobFlow(requested, REGION);
        String id = cluster.getId();
        for (EmrInstanceGroup group : cluster.getInstanceGroups()) {
            assertRefusedForItsRole(() -> service.putAutoScalingPolicy(id, group.getId(),
                    json(AUTO_SCALING.formatted(id))));
        }
        EmrInstanceGroup task = group("TASK", 1);
        task.setAutoScalingPolicy(AUTO_SCALING.formatted("${emr.clusterId}"));
        assertRefusedForItsRole(() -> service.addInstanceGroups(id, List.of(task)));
        List<EmrInstanceGroup> kept = service.describeCluster(id).getInstanceGroups();
        assertEquals(2, kept.size());
        assertTrue(kept.stream().allMatch(group -> group.getAutoScalingPolicy() == null));

        EmrCluster scaled = scaledCluster();
        scaled.setAutoScalingRole(" ");
        assertRefusedForItsRole(() -> service.runJobFlow(scaled, REGION));

        // The role is checked before the policy, on the primary group too.
        EmrCluster primary = cluster("no-role-primary", true);
        EmrInstanceGroup master = group("MASTER", 1);
        master.setAutoScalingPolicy(AUTO_SCALING.formatted("${emr.clusterId}"));
        primary.getInstanceGroups().add(master);
        assertRefusedForItsRole(() -> service.runJobFlow(primary, REGION));
        primary.setAutoScalingRole(AUTO_SCALING_ROLE);
        assertEquals("InvalidRequestException",
                assertThrows(AwsException.class, () -> service.runJobFlow(primary, REGION)).getErrorCode());
    }

    private static void assertRefusedForItsRole(Executable call) {
        AwsException e = assertThrows(AwsException.class, call);
        assertEquals("ValidationException", e.getErrorCode());
        assertEquals("Auto Scaling Role should be specified for the cluster", e.getMessage());
    }

    /**
     * A rule needs what its alarm and its scaling are made of, each enum one of its values, periods of a second or
     * more, a cooldown of none or more, and a name of its own in the policy that its alarm's name has room for.
     */
    @Test
    void aRuleWithoutWhatItsAlarmOrScalingNeedsIsRefused() {
        EmrServiceFixture fixture = new EmrServiceFixture();
        EmrService service = fixture.service;
        EmrCluster cluster = withCoreGroup(service);
        String id = cluster.getId();
        String groupId = cluster.getInstanceGroups().get(0).getId();
        String valid = AUTO_SCALING.formatted(id);
        String rule = valid.substring(valid.indexOf("{\"Name\""), valid.lastIndexOf("]}"));
        List<String> refused = List.of(
                valid.replace(rule, rule + "," + rule),
                valid.replace("{\"ScalingAdjustment\":1}", "{}"),
                valid.replace("{\"ScalingAdjustment\":1}", "{\"ScalingAdjustment\":1,\"AdjustmentType\":\"ONE_MORE\"}"),
                valid.replace("\"LESS_THAN\"", "\"LESS\""),
                valid.replace("\"Period\":300,", ""),
                valid.replace("\"Threshold\":15", "\"Threshold\":\"low\""),
                valid.replace("\"Period\":300,", "\"Period\":300,\"Statistic\":\"MEDIAN\","),
                valid.replace("\"Period\":300,", "\"Period\":300,\"Unit\":\"Percent\","),
                valid.replace("\"Period\":300,", "\"Period\":0,"),
                valid.replace("\"Period\":300,", "\"Period\":300,\"EvaluationPeriods\":0,"),
                valid.replace("{\"ScalingAdjustment\":1}", "{\"ScalingAdjustment\":1,\"CoolDown\":-1}"),
                valid.replace("{\"ScalingAdjustment\":1}", "{\"ScalingAdjustment\":1,\"CoolDown\":\"long\"}"),
                valid.replace("\"scale-out\"", "\"" + "r".repeat(EmrAutomaticScaling.MAX_RULE_NAME + 1) + "\""));

        for (String policy : refused) {
            AwsException e = assertThrows(AwsException.class,
                    () -> service.putAutoScalingPolicy(id, groupId, json(policy)), policy);
            assertEquals("InvalidRequestException", e.getErrorCode(), policy);
        }
        service.putAutoScalingPolicy(id, groupId, json(valid.replace("\"Period\":300,",
                "\"Period\":300,\"Statistic\":\"MAXIMUM\",\"Unit\":\"PERCENT\",\"EvaluationPeriods\":2,")
                .replace("{\"ScalingAdjustment\":1}", "{\"ScalingAdjustment\":1,\"CoolDown\":0}")
                .replace("\"scale-out\"", "\"" + "r".repeat(EmrAutomaticScaling.MAX_RULE_NAME) + "\"")));
    }

    // An automatic scaling that attaches nothing, and fails the test where it is asked other than where events are
    // delivered, or while the service is held.
    private static EmrAutomaticScaling attachingOutsideTheService(EmrServiceFixture fixture) {
        EmrAutomaticScaling scaling = mock(EmrAutomaticScaling.class);
        doAnswer(invocation -> {
            assertTrue(fixture.delivering(), "attached other than where events are delivered");
            assertFalse(Thread.holdsLock(fixture.service), "attached while EmrService was held");
            return null;
        }).when(scaling).align(anyString(), anyString(), any(), any(), anyString());
        return scaling;
    }

    private static JsonNode json(String text) {
        try {
            return MAPPER.readTree(text);
        } catch (JacksonException e) {
            throw new IllegalArgumentException(text, e);
        }
    }

    private static EmrInstanceFleet fleet(String type, int onDemandCapacity) {
        EmrInstanceFleet fleet = new EmrInstanceFleet();
        fleet.setInstanceFleetType(type);
        fleet.setTargetOnDemandCapacity(onDemandCapacity);
        return fleet;
    }

    /** ListSteps' states, newest step first, as it lists them. */

    @Test
    void aBlankDefaultReleaseLabelIsNoReleaseAndAnEmptyLabelIsRefused() {
        EmrService blank = new EmrServiceFixture().withDefaultReleaseLabel("");
        List<String> catalogue = EmrReleaseCatalog.RELEASES.stream().map(EmrReleaseCatalog.Release::label).toList();
        assertEquals(catalogue, blank.listReleaseLabels(null, null, null, null).items());
        AwsException maxResults = assertThrows(AwsException.class,
                () -> blank.listReleaseLabels(null, null, null, 101));
        assertEquals("InvalidRequestException", maxResults.getErrorCode());
        assertEquals("MaxResults must be between 1 and 100.", maxResults.getMessage());
        AwsException refused = assertThrows(AwsException.class, () -> blank.listSupportedInstanceTypes("", null));
        assertEquals("InvalidRequestException", refused.getErrorCode());
        assertEquals("The supplied release label is invalid: .", refused.getMessage());
        assertEquals(Map.of("ErrorCode", "INVALID_RELEASE_LABEL"), refused.getExtendedData());
    }

    @Test
    void publicAddressesStayValidPastTheDocumentationRangeAndVolumeIdsDifferBetweenClusters() {
        assertEquals("203.0.113.1", EmrService.publicIpAddress(1));
        assertEquals("203.0.113.254", EmrService.publicIpAddress(254));
        assertEquals("100.64.0.1", EmrService.publicIpAddress(255));
        assertEquals("100.64.1.1", EmrService.publicIpAddress(509));
        assertEquals("100.65.0.1", EmrService.publicIpAddress(255 + 254 * 256));
        Set<String> addresses = LongStream.rangeClosed(1, 70_000).mapToObj(EmrService::publicIpAddress)
                .collect(Collectors.toSet());
        assertEquals(70_000, addresses.size(), "no two instances share an address");
        assertTrue(addresses.stream().allMatch(address -> Arrays.stream(address.split("\\."))
                .mapToInt(Integer::parseInt).allMatch(octet -> octet >= 0 && octet <= 255)), "every octet is a byte");

        String first = EmrService.ebsVolumeId("j-AAAAAAAAAAAAA", 1, 0);
        assertTrue(first.matches("vol-[0-9a-f]{17}"), first);
        assertFalse(first.equals(EmrService.ebsVolumeId("j-BBBBBBBBBBBBB", 1, 0)), "two clusters' volumes differ");
        assertFalse(first.equals(EmrService.ebsVolumeId("j-AAAAAAAAAAAAA", 1, 1)), "an instance's volumes differ");
    }

    private static List<String> ids(List<EmrStep> steps) {
        return steps.stream().map(EmrStep::getId).toList();
    }
}
