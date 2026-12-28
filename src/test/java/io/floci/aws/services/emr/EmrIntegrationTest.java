package io.floci.aws.services.emr;

import io.floci.aws.services.emr.model.EmrCluster;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EmrRequests.emr;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * EMR cluster lifecycle over the AWS JSON 1.1 wire protocol: run job flow → describe →
 * add steps → instance groups → security config → terminate. Covers the
 * ActionOnFailure legacy alias and the InvalidRequestException not-found shape.
 */
@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class EmrIntegrationTest {

    private static final String SHUT_DOWN =
            "A job flow that is shutting down, terminated, or finished may not be modified.";

    private static String clusterId;
    private static String stepId;

    @Inject
    EmrService emrService;

    @Inject
    ObjectMapper objectMapper;

    @BeforeAll
    static void configure() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    @Order(1)
    void runJobFlow() {
        String roleArn = "arn:aws:iam::000000000000:role/emr-initial-step";
        Response resp = emr("RunJobFlow",
                "{\"Name\":\"floci-emr\",\"ReleaseLabel\":\"emr-7.5.0\","
                        + "\"StepExecutionRoleArn\":\"" + roleArn + "\","
                        + "\"Instances\":{\"KeepJobFlowAliveWhenNoSteps\":true,"
                        + "\"InstanceGroups\":[{\"Name\":\"master\",\"InstanceRole\":\"MASTER\","
                        + "\"InstanceType\":\"m5.xlarge\",\"InstanceCount\":1},"
                        + "{\"Name\":\"core\",\"InstanceRole\":\"CORE\","
                        + "\"InstanceType\":\"m5.xlarge\",\"InstanceCount\":2}]},"
                        + "\"Steps\":[{\"Name\":\"initial\",\"ActionOnFailure\":\"TERMINATE_JOB_FLOW\","
                        + "\"HadoopJarStep\":{\"Jar\":\"command-runner.jar\",\"Args\":[\"echo\",\"hi\"]}}]}");
        resp.then().statusCode(200)
                .body("JobFlowId", startsWith("j-"))
                .body("ClusterArn", notNullValue());
        clusterId = resp.jsonPath().getString("JobFlowId");
        String initialStepId = emr("ListSteps", "{\"ClusterId\":\"" + clusterId + "\"}")
                .then().statusCode(200).extract().jsonPath().getString("Steps[0].Id");
        emr("DescribeStep", "{\"ClusterId\":\"" + clusterId + "\",\"StepId\":\"" + initialStepId + "\"}")
                .then().statusCode(200)
                .body("Step.ExecutionRoleArn", equalTo(roleArn));
    }

    @Test
    @Order(2)
    void describeClusterIsWaiting() {
        emr("DescribeCluster", "{\"ClusterId\":\"" + clusterId + "\"}")
                .then().statusCode(200)
                .body("Cluster.Id", equalTo(clusterId))
                .body("Cluster.Status.State", equalTo("WAITING"))
                .body("Cluster.ReleaseLabel", equalTo("emr-7.5.0"))
                .body("Cluster.InstanceCollectionType", equalTo("INSTANCE_GROUP"))
                .body("Cluster.AutoTerminate", equalTo(false))
                .body("Cluster.MasterPublicDnsName", equalTo("ip-10-0-0-1.ec2.internal"));
    }

    @Test
    @Order(3)
    void listClustersFilteredByStateAndCreationTime() throws Exception {
        emr("ListClusters", "{\"ClusterStates\":[\"WAITING\"]}")
                .then().statusCode(200)
                .body("Clusters.find { it.Id == '" + clusterId + "' }.Name", equalTo("floci-emr"));

        emr("ListClusters", "{\"CreatedAfter\":4102444800}")
                .then().statusCode(200)
                .body("Clusters.find { it.Id == '" + clusterId + "' }", nullValue());
        emr("ListClusters", "{\"CreatedBefore\":946684800}")
                .then().statusCode(200)
                .body("Clusters.find { it.Id == '" + clusterId + "' }", nullValue());
        emr("ListClusters", "{\"ClusterStates\":[\"WAITING\"],\"CreatedAfter\":946684800,"
                        + "\"CreatedBefore\":4102444800}")
                .then().statusCode(200)
                .body("Clusters.find { it.Id == '" + clusterId + "' }.Name", equalTo("floci-emr"));

        Instant createdAt = emrService.describeCluster(clusterId).getCreationDateTime();
        assertEquals(0, createdAt.getNano() % 1_000_000);
        BigDecimal epochSeconds = BigDecimal.valueOf(createdAt.getEpochSecond())
                .add(BigDecimal.valueOf(createdAt.getNano(), 9));
        String shortlyBefore = epochSeconds.subtract(new BigDecimal("0.1")).toPlainString();
        String shortlyAfter = epochSeconds.add(new BigDecimal("0.1")).toPlainString();
        emr("ListClusters", "{\"CreatedAfter\":" + shortlyAfter + "}")
                .then().statusCode(200)
                .body("Clusters.find { it.Id == '" + clusterId + "' }", nullValue());
        emr("ListClusters", "{\"CreatedBefore\":" + shortlyBefore + "}")
                .then().statusCode(200)
                .body("Clusters.find { it.Id == '" + clusterId + "' }", nullValue());
        emr("ListClusters", "{\"CreatedAfter\":" + shortlyBefore + ",\"CreatedBefore\":" + shortlyAfter + "}")
                .then().statusCode(200)
                .body("Clusters.find { it.Id == '" + clusterId + "' }.Name", equalTo("floci-emr"));
        emr("ListClusters", "{\"ClusterStates\":[\"TERMINATED\"],\"CreatedAfter\":" + shortlyBefore + "}")
                .then().statusCode(200)
                .body("Clusters.find { it.Id == '" + clusterId + "' }", nullValue());

        EmrCluster cluster = storedCluster("floci-emr-pinned");
        String pinnedId = cluster.getId();
        Instant originalCreationTime = cluster.getCreationDateTime();
        cluster.setCreationDateTime(Instant.ofEpochMilli(1_761_000_000_000L));
        try {
            emr("ListClusters", "{\"CreatedBefore\":1761000000.001}")
                    .then().statusCode(200)
                    .body("Clusters.find { it.Id == '" + pinnedId + "' }.Name", equalTo("floci-emr-pinned"));
            emr("ListClusters", "{\"CreatedAfter\":1760999999.999}")
                    .then().statusCode(200)
                    .body("Clusters.find { it.Id == '" + pinnedId + "' }.Name", equalTo("floci-emr-pinned"));
            emr("ListClusters", "{\"CreatedBefore\":1761000000.000000001}")
                    .then().statusCode(200)
                    .body("Clusters.find { it.Id == '" + pinnedId + "' }", nullValue());
            emr("ListClusters", "{\"CreatedAfter\":1760999999.999999999}")
                    .then().statusCode(200)
                    .body("Clusters.find { it.Id == '" + pinnedId + "' }", nullValue());
        } finally {
            cluster.setCreationDateTime(originalCreationTime);
        }

        cluster.setCreationDateTime(Instant.ofEpochSecond(1_761_000_000L, 123_456_789));
        try {
            JsonNode clusters = objectMapper.readTree(emr("ListClusters", "{}")
                    .then().statusCode(200).extract().asString()).path("Clusters");
            JsonNode listedTime = null;
            for (JsonNode listed : clusters) {
                if (pinnedId.equals(listed.path("Id").asString())) {
                    listedTime = listed.path("Status").path("Timeline").path("CreationDateTime");
                    break;
                }
            }
            assertNotNull(listedTime);
            assertTrue(listedTime.isNumber());
            assertEquals(0, new BigDecimal("1761000000.123").compareTo(listedTime.decimalValue()));

            JsonNode describedTime = objectMapper.readTree(emr("DescribeCluster",
                    "{\"ClusterId\":\"" + pinnedId + "\"}")
                    .then().statusCode(200).extract().asString())
                    .path("Cluster").path("Status").path("Timeline").path("CreationDateTime");
            assertTrue(describedTime.isNumber());
            assertEquals(0, new BigDecimal("1761000000.123").compareTo(describedTime.decimalValue()));

            emr("ListClusters", "{\"CreatedAfter\":" + listedTime.asString() + "}")
                    .then().statusCode(200)
                    .body("Clusters.find { it.Id == '" + pinnedId + "' }", nullValue());
            emr("ListClusters", "{\"CreatedBefore\":" + listedTime.asString() + "}")
                    .then().statusCode(200)
                    .body("Clusters.find { it.Id == '" + pinnedId + "' }", nullValue());
        } finally {
            cluster.setCreationDateTime(originalCreationTime);
        }

        emr("ListClusters", "{\"CreatedAfter\":\"invalid\"}")
                .then().statusCode(400)
                .body("__type", equalTo("InvalidRequestException"));
        emr("ListClusters", "{\"CreatedBefore\":123456789012345678901234567890}")
                .then().statusCode(400)
                .body("__type", equalTo("InvalidRequestException"));
    }

    @Test
    @Order(4)
    void listInstanceGroups() {
        emr("ListInstanceGroups", "{\"ClusterId\":\"" + clusterId + "\"}")
                .then().statusCode(200)
                .body("InstanceGroups", hasSize(2))
                .body("InstanceGroups.find { it.InstanceGroupType == 'CORE' }.RunningInstanceCount", equalTo(2));
    }

    @Test
    @Order(5)
    void listInstancesSynthetic() {
        emr("ListInstances", "{\"ClusterId\":\"" + clusterId + "\"}")
                .then().statusCode(200)
                .body("Instances", hasSize(3))  // 1 master + 2 core
                .body("Instances[0].Status.State", equalTo("RUNNING"))
                .body("Instances[0].PrivateDnsName", endsWith(".ec2.internal"));
    }

    @Test
    @Order(6)
    void addStepWithLegacyActionAlias() {
        stepId = emr("AddJobFlowSteps",
                "{\"JobFlowId\":\"" + clusterId + "\",\"Steps\":[{\"Name\":\"added\","
                        + "\"ActionOnFailure\":\"TERMINATE_CLUSTER\","
                        + "\"HadoopJarStep\":{\"Jar\":\"command-runner.jar\",\"MainClass\":\"org.Main\","
                        + "\"Args\":[\"run\"]}}]}")
                .then().statusCode(200)
                .body("StepIds", hasSize(1))
                .extract().jsonPath().getString("StepIds[0]");
    }

    @Test
    @Order(7)
    void describeStepCompleted() {
        emr("DescribeStep", "{\"ClusterId\":\"" + clusterId + "\",\"StepId\":\"" + stepId + "\"}")
                .then().statusCode(200)
                .body("Step.Id", equalTo(stepId))
                .body("Step.Name", equalTo("added"))
                .body("Step.ActionOnFailure", equalTo("TERMINATE_CLUSTER"))
                .body("Step.Config.MainClass", equalTo("org.Main"))
                .body("Step.Status.State", equalTo("COMPLETED"));
    }

    /** A step's own log destination and key, its StepMonitoringConfiguration, read back as DescribeStep's members. */
    @Test
    void aStepGivesBackItsOwnLogUriAndEncryptionKey() {
        String cluster = emr("RunJobFlow", "{\"Name\":\"step-logs\",\"ReleaseLabel\":\"emr-7.11.0\","
                + "\"Instances\":{\"KeepJobFlowAliveWhenNoSteps\":true}}")
                .then().statusCode(200).extract().path("JobFlowId");
        try {
            List<String> ids = emr("AddJobFlowSteps", "{\"JobFlowId\":\"" + cluster + "\",\"Steps\":["
                    + "{\"Name\":\"logged\",\"ActionOnFailure\":\"CONTINUE\",\"HadoopJarStep\":{"
                    + "\"Jar\":\"command-runner.jar\",\"Args\":[\"true\"]},\"StepMonitoringConfiguration\":{"
                    + "\"S3MonitoringConfiguration\":{\"LogUri\":\"s3://step-logs/\","
                    + "\"EncryptionKeyArn\":\"arn:aws:kms:us-east-1:000000000000:key/k\"}}},"
                    + "{\"Name\":\"plain\",\"ActionOnFailure\":\"CONTINUE\",\"HadoopJarStep\":{"
                    + "\"Jar\":\"command-runner.jar\",\"Args\":[\"true\"]}}]}")
                    .then().statusCode(200).extract().jsonPath().getList("StepIds", String.class);

            emr("DescribeStep", "{\"ClusterId\":\"" + cluster + "\",\"StepId\":\"" + ids.get(0) + "\"}")
                    .then().statusCode(200)
                    .body("Step.LogUri", equalTo("s3://step-logs/"))
                    .body("Step.EncryptionKeyArn", equalTo("arn:aws:kms:us-east-1:000000000000:key/k"));
            emr("DescribeStep", "{\"ClusterId\":\"" + cluster + "\",\"StepId\":\"" + ids.get(1) + "\"}")
                    .then().statusCode(200)
                    .body("Step", not(hasKey("LogUri")));
            emr("ListSteps", "{\"ClusterId\":\"" + cluster + "\",\"StepIds\":[\"" + ids.get(0) + "\"]}")
                    .then().statusCode(200)
                    .body("Steps[0].LogUri", equalTo("s3://step-logs/"));
        } finally {
            emr("TerminateJobFlows", "{\"JobFlowIds\":[\"" + cluster + "\"]}").then().statusCode(200);
        }
    }

    @Test
    @Order(8)
    void listStepsNewestFirst() {
        emr("ListSteps", "{\"ClusterId\":\"" + clusterId + "\"}")
                .then().statusCode(200)
                .body("Steps", hasSize(2))
                .body("Steps[0].Name", equalTo("added"))  // newest first
                .body("Steps[1].Name", equalTo("initial"));
    }

    @Test
    @Order(9)
    void addStepsPreservesRequestLevelExecutionRole() {
        String roleArn = "arn:aws:iam::000000000000:role/emr-step";
        Response added = emr("AddJobFlowSteps",
                "{\"JobFlowId\":\"" + clusterId + "\",\"ExecutionRoleArn\":\"" + roleArn + "\","
                        + "\"Steps\":[{\"Name\":\"first-role-step\",\"HadoopJarStep\":{\"Jar\":\"command-runner.jar\"}},"
                        + "{\"Name\":\"second-role-step\",\"HadoopJarStep\":{\"Jar\":\"command-runner.jar\"}}]}");
        added.then().statusCode(200).body("StepIds", hasSize(2));
        String firstId = added.jsonPath().getString("StepIds[0]");
        String secondId = added.jsonPath().getString("StepIds[1]");

        emr("DescribeStep", "{\"ClusterId\":\"" + clusterId + "\",\"StepId\":\"" + firstId + "\"}")
                .then().statusCode(200)
                .body("Step.ExecutionRoleArn", equalTo(roleArn));
        emr("DescribeStep", "{\"ClusterId\":\"" + clusterId + "\",\"StepId\":\"" + secondId + "\"}")
                .then().statusCode(200)
                .body("Step.ExecutionRoleArn", equalTo(roleArn));
        emr("ListSteps", "{\"ClusterId\":\"" + clusterId + "\"}")
                .then().statusCode(200)
                .body("Steps.find { it.Id == '" + firstId + "' }", not(hasKey("ExecutionRoleArn")))
                .body("Steps.find { it.Id == '" + secondId + "' }", not(hasKey("ExecutionRoleArn")));
    }

    @Test
    @Order(10)
    void modifyStepConcurrency() {
        emr("ModifyCluster", "{\"ClusterId\":\"" + clusterId + "\",\"StepConcurrencyLevel\":5}")
                .then().statusCode(200)
                .body("StepConcurrencyLevel", equalTo(5));
    }

    @Test
    @Order(11)
    void securityConfigurationRoundTrip() throws Exception {
        emr("CreateSecurityConfiguration",
                "{\"Name\":\"floci-emr-sec\",\"SecurityConfiguration\":\"{\\\"EncryptionConfiguration\\\":{}}\"}")
                .then().statusCode(200)
                .body("Name", equalTo("floci-emr-sec"))
                .body("CreationDateTime", notNullValue());

        emr("DescribeSecurityConfiguration", "{\"Name\":\"floci-emr-sec\"}")
                .then().statusCode(200)
                .body("SecurityConfiguration", equalTo("{\"EncryptionConfiguration\":{}}"));

        emrService.describeSecurityConfiguration("floci-emr-sec", "us-east-1")
                .setCreationDateTime(Instant.ofEpochMilli(1_761_000_000_123L));
        try {
            JsonNode describedTime = objectMapper.readTree(emr("DescribeSecurityConfiguration",
                    "{\"Name\":\"floci-emr-sec\"}")
                    .then().statusCode(200).extract().asString()).path("CreationDateTime");
            assertTrue(describedTime.isNumber());
            assertEquals(0, new BigDecimal("1761000000.123").compareTo(describedTime.decimalValue()));

            JsonNode configurations = objectMapper.readTree(emr("ListSecurityConfigurations", "{}")
                    .then().statusCode(200).extract().asString()).path("SecurityConfigurations");
            JsonNode listedTime = null;
            for (JsonNode configuration : configurations) {
                if ("floci-emr-sec".equals(configuration.path("Name").asString())) {
                    listedTime = configuration.path("CreationDateTime");
                    break;
                }
            }
            assertNotNull(listedTime);
            assertTrue(listedTime.isNumber());
            assertEquals(0, new BigDecimal("1761000000.123").compareTo(listedTime.decimalValue()));
        } finally {
            emr("DeleteSecurityConfiguration", "{\"Name\":\"floci-emr-sec\"}")
                    .then().statusCode(200);
        }
        // A configuration that is no JSON object could not be read when a cluster names it.
        for (String notAnObject : List.of("not json", "[]")) {
            emr("CreateSecurityConfiguration", objectMapper.createObjectNode().put("Name", "floci-emr-sec-bad")
                    .put("SecurityConfiguration", notAnObject).toString())
                    .then().statusCode(400)
                    .body("__type", equalTo("InvalidRequestException"))
                    .body("message", equalTo("Invalid security configuration; Malformed Json string."))
                    .body("ErrorCode", equalTo("INVALID_SECURITY_CONFIGURATION"));
        }
        // Its instance metadata settings within the bounds the Management Guide gives them.
        for (String imds : List.of("{\"MinimumInstanceMetadataServiceVersion\": 3}",
                "{\"MinimumInstanceMetadataServiceVersion\": 2, \"HttpPutResponseHopLimit\": 65}",
                "{\"HttpPutResponseHopLimit\": 0}")) {
            emr("CreateSecurityConfiguration", objectMapper.createObjectNode().put("Name", "floci-emr-sec-imds")
                    .put("SecurityConfiguration", "{\"InstanceMetadataServiceConfiguration\": " + imds + "}")
                    .toString())
                    .then().statusCode(400)
                    .body("__type", equalTo("InvalidRequestException"))
                    .body("ErrorCode", equalTo("INVALID_SECURITY_CONFIGURATION"));
            emr("DescribeSecurityConfiguration", "{\"Name\":\"floci-emr-sec-imds\"}")
                    .then().statusCode(400)
                    .body("message", equalTo("Security configuration with name \"floci-emr-sec-imds\" does not exist."))
                    .body("ErrorCode", equalTo("ResourceNotFound"));
        }
        // A Marker no call gave.
        emr("ListSecurityConfigurations", "{\"Marker\":\"unissued\"}")
                .then().statusCode(400)
                .body("__type", equalTo("InvalidRequestException"))
                .body("message", equalTo("Marker 'unissued' is not valid."))
                .body("ErrorCode", equalTo("MalformedMarker"));
    }

    @Test
    @Order(19)
    void aClusterNamesASecurityConfigurationThatExists() {
        String instances = "\"Instances\":{\"KeepJobFlowAliveWhenNoSteps\":true}";
        emr("RunJobFlow", "{\"Name\":\"secured\",\"SecurityConfiguration\":\"floci-emr-missing\"," + instances + "}")
                .then().statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("Security configuration with name \"floci-emr-missing\" does not exist."));
        emr("ListClusters", "{}")
                .then().statusCode(200)
                .body("Clusters.findAll { it.Name == 'secured' }", hasSize(0));
        emr("DescribeCluster", "{\"ClusterId\":\"" + clusterId + "\"}")
                .then().statusCode(200)
                .body("Cluster", not(hasKey("SecurityConfiguration")));

        emr("CreateSecurityConfiguration", "{\"Name\":\"floci-emr-cluster-sec\","
                + "\"SecurityConfiguration\":\"{\\\"EncryptionConfiguration\\\":{}}\"}")
                .then().statusCode(200);
        String secured = null;
        try {
            secured = emr("RunJobFlow", "{\"Name\":\"secured\",\"SecurityConfiguration\":\"floci-emr-cluster-sec\","
                    + instances + "}").then().statusCode(200).extract().path("JobFlowId");
            emr("DescribeCluster", "{\"ClusterId\":\"" + secured + "\"}")
                    .then().statusCode(200)
                    .body("Cluster.SecurityConfiguration", equalTo("floci-emr-cluster-sec"));
        } finally {
            if (secured != null) {
                emr("TerminateJobFlows", "{\"JobFlowIds\":[\"" + secured + "\"]}").then().statusCode(200);
            }
            emr("DeleteSecurityConfiguration", "{\"Name\":\"floci-emr-cluster-sec\"}").then().statusCode(200);
        }

        // Kerberos settings need KerberosAttributes, and a cross-realm trust's principal password a security
        // configuration with a cross-realm trust.
        emr("CreateSecurityConfiguration", objectMapper.createObjectNode().put("Name", "floci-emr-kerberos")
                .put("SecurityConfiguration", "{\"AuthenticationConfiguration\": {\"KerberosConfiguration\": "
                        + "{\"Provider\": \"ClusterDedicatedKdc\", \"ClusterDedicatedKdcConfiguration\": "
                        + "{\"TicketLifetimeInHours\": 24}}}}").toString())
                .then().statusCode(200);
        try {
            emr("RunJobFlow", "{\"Name\":\"kerberized\",\"SecurityConfiguration\":\"floci-emr-kerberos\","
                    + instances + "}")
                    .then().statusCode(400)
                    .body("__type", equalTo("ValidationException"))
                    .body("message", equalTo("A security configuration with Kerberos settings can only be used by a "
                            + "cluster created with KerberosAttributes."));
            emr("RunJobFlow", "{\"Name\":\"kerberized\",\"SecurityConfiguration\":\"floci-emr-kerberos\","
                    + "\"KerberosAttributes\":{\"Realm\":\"EC2.INTERNAL\",\"KdcAdminPassword\":\"admin\","
                    + "\"CrossRealmTrustPrincipalPassword\":\"trust\"}," + instances + "}")
                    .then().statusCode(400)
                    .body("__type", equalTo("ValidationException"))
                    .body("message", equalTo("A CrossRealmTrustPrincipalPassword can only be used with a security "
                            + "configuration that has a CrossRealmTrustConfiguration."));
            emr("ListClusters", "{}")
                    .then().statusCode(200)
                    .body("Clusters.findAll { it.Name == 'kerberized' }", hasSize(0));
        } finally {
            emr("DeleteSecurityConfiguration", "{\"Name\":\"floci-emr-kerberos\"}").then().statusCode(200);
        }
    }

    @Test
    @Order(12)
    void tagsRoundTrip() {
        emr("AddTags", "{\"ResourceId\":\"" + clusterId + "\",\"Tags\":[{\"Key\":\"env\",\"Value\":\"test\"}]}")
                .then().statusCode(200);
        emr("DescribeCluster", "{\"ClusterId\":\"" + clusterId + "\"}")
                .then().statusCode(200)
                .body("Cluster.Tags.find { it.Key == 'env' }.Value", equalTo("test"));
        emr("RemoveTags", "{\"ResourceId\":\"" + clusterId + "\",\"TagKeys\":[\"env\"]}")
                .then().statusCode(200);
    }

    @Test
    @Order(13)
    void terminateCluster() {
        emr("TerminateJobFlows", "{\"JobFlowIds\":[\"" + clusterId + "\"]}").then().statusCode(200);
        emr("DescribeCluster", "{\"ClusterId\":\"" + clusterId + "\"}")
                .then().statusCode(200)
                .body("Cluster.Status.State", equalTo("TERMINATED"))
                .body("Cluster.Status.StateChangeReason.Code", equalTo("USER_REQUEST"));
    }

    @Test
    @Order(14)
    void describeUnknownClusterIsInvalidRequest() {
        emr("DescribeCluster", "{\"ClusterId\":\"j-DOESNOTEXIST0\"}")
                .then().statusCode(400)
                .body("__type", equalTo("InvalidRequestException"));
    }

    @Test
    @Order(15)
    void runJobFlowWithoutNameIsValidationException() {
        emr("RunJobFlow", "{\"ReleaseLabel\":\"emr-7.5.0\",\"Instances\":{}}")
                .then().statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo(
                        "1 validation error detected: Value null at 'name' failed to satisfy constraint: "
                                + "Member must not be null"));
    }

    @Test
    @Order(16)
    void runJobFlowWithEmptyNameIsAccepted() {
        // The Name member is REQUIRED but its model constraint is len=[0..256], so real EMR
        // accepts an explicit empty string; only a missing Name fails framework validation.
        emr("RunJobFlow", "{\"Name\":\"\",\"Instances\":{\"KeepJobFlowAliveWhenNoSteps\":true}}")
                .then().statusCode(200)
                .body("JobFlowId", startsWith("j-"));
    }

    @Test
    @Order(17)
    void addStepsToUnknownClusterIsAValidationException() {
        emr("AddJobFlowSteps",
                "{\"JobFlowId\":\"j-DOESNOTEXIST0\",\"Steps\":[{\"Name\":\"s\","
                        + "\"HadoopJarStep\":{\"Jar\":\"command-runner.jar\"}}]}")
                .then().statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("Specified job flow ID does not exist."));
    }

    @Test
    @Order(18)
    void terminationProtectionIsValidationExceptionAndUnprotectedStillTerminate() {
        String protectedId = emr("RunJobFlow",
                "{\"Name\":\"protected\",\"Instances\":{\"KeepJobFlowAliveWhenNoSteps\":true}}")
                .jsonPath().getString("JobFlowId");
        String unprotectedId = emr("RunJobFlow",
                "{\"Name\":\"unprotected\",\"Instances\":{\"KeepJobFlowAliveWhenNoSteps\":true}}")
                .jsonPath().getString("JobFlowId");
        emr("SetTerminationProtection",
                "{\"JobFlowIds\":[\"" + protectedId + "\"],\"TerminationProtected\":true}")
                .then().statusCode(200);

        // AWS terminates the unprotected clusters in the request and then fails it.
        emr("TerminateJobFlows",
                "{\"JobFlowIds\":[\"" + unprotectedId + "\",\"" + protectedId + "\"]}")
                .then().statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo(
                        "Could not shut down one or more job flows since they are termination protected."));

        emr("DescribeCluster", "{\"ClusterId\":\"" + unprotectedId + "\"}")
                .then().statusCode(200)
                .body("Cluster.Status.State", equalTo("TERMINATED"));
        emr("DescribeCluster", "{\"ClusterId\":\"" + protectedId + "\"}")
                .then().statusCode(200)
                .body("Cluster.Status.State", equalTo("WAITING"));
    }

    @Test
    void settersAndCancelStepsRefuseARequestWithoutTheMembersTheyRequire() {
        String id = emr("RunJobFlow", "{\"Name\":\"required\",\"Instances\":{\"KeepJobFlowAliveWhenNoSteps\":true}}")
                .then().statusCode(200).extract().path("JobFlowId");
        String ids = "\"JobFlowIds\":[\"" + id + "\"]";

        assertMissing("TerminateJobFlows", "{}", "jobFlowIds");
        assertMissing("SetTerminationProtection", "{\"TerminationProtected\":true}", "jobFlowIds");
        assertMissing("SetTerminationProtection", "{" + ids + "}", "terminationProtected");
        assertMissing("SetVisibleToAllUsers", "{" + ids + "}", "visibleToAllUsers");
        assertMissing("SetKeepJobFlowAliveWhenNoSteps", "{" + ids + "}", "keepJobFlowAliveWhenNoSteps");
        assertMissing("SetUnhealthyNodeReplacement", "{" + ids + "}", "unhealthyNodeReplacement");
        assertMissing("CancelSteps", "{\"ClusterId\":\"" + id + "\"}", "stepIds");
        emr("SetVisibleToAllUsers", "{}").then().statusCode(400)
                .body("message", equalTo("2 validation errors detected: "
                        + "Value null at 'jobFlowIds' failed to satisfy constraint: Member must not be null; "
                        + "Value null at 'visibleToAllUsers' failed to satisfy constraint: Member must not be null"));
        emr("TerminateJobFlows", "{\"JobFlowIds\":[]}").then().statusCode(200);

        emr("DescribeCluster", "{\"ClusterId\":\"" + id + "\"}").then().statusCode(200)
                .body("Cluster.Status.State", equalTo("WAITING"))
                .body("Cluster.TerminationProtected", equalTo(false))
                .body("Cluster.VisibleToAllUsers", equalTo(true))
                .body("Cluster.AutoTerminate", equalTo(false));
        emr("TerminateJobFlows", "{" + ids + "}").then().statusCode(200);
    }

    @Test
    void anEndedClusterRefusesModifyClusterTheSettersAndTagChanges() {
        String ended = emr("RunJobFlow", "{\"Name\":\"ended\",\"Tags\":[{\"Key\":\"team\",\"Value\":\"data\"}],"
                + "\"Instances\":{\"KeepJobFlowAliveWhenNoSteps\":true}}")
                .then().statusCode(200).extract().path("JobFlowId");
        String active = emr("RunJobFlow", "{\"Name\":\"active\",\"Instances\":{\"KeepJobFlowAliveWhenNoSteps\":true}}")
                .then().statusCode(200).extract().path("JobFlowId");
        emr("TerminateJobFlows", "{\"JobFlowIds\":[\"" + ended + "\"]}").then().statusCode(200);
        String both = "\"JobFlowIds\":[\"" + active + "\",\"" + ended + "\"]";

        emr("ModifyCluster", "{\"ClusterId\":\"" + ended + "\",\"StepConcurrencyLevel\":5}")
                .then().statusCode(400)
                .body("__type", equalTo("InvalidRequestException"))
                .body("message", equalTo(SHUT_DOWN))
                .body("ErrorCode", equalTo("INVALID_JOB_SHUT_DOWN"));
        assertShutDown("SetTerminationProtection", "{" + both + ",\"TerminationProtected\":true}");
        assertShutDown("SetVisibleToAllUsers", "{" + both + ",\"VisibleToAllUsers\":false}");
        assertShutDown("SetKeepJobFlowAliveWhenNoSteps", "{" + both + ",\"KeepJobFlowAliveWhenNoSteps\":false}");
        assertShutDown("SetUnhealthyNodeReplacement", "{" + both + ",\"UnhealthyNodeReplacement\":true}");
        assertTagsRefused("AddTags", "{\"ResourceId\":\"" + ended + "\",\"Tags\":[{\"Key\":\"env\",\"Value\":\"test\"}]}");
        assertTagsRefused("RemoveTags", "{\"ResourceId\":\"" + ended + "\",\"TagKeys\":[\"team\"]}");

        for (String id : List.of(active, ended)) {
            emr("DescribeCluster", "{\"ClusterId\":\"" + id + "\"}").then().statusCode(200)
                    .body("Cluster.StepConcurrencyLevel", equalTo(1))
                    .body("Cluster.TerminationProtected", equalTo(false))
                    .body("Cluster.VisibleToAllUsers", equalTo(true))
                    .body("Cluster.AutoTerminate", equalTo(false))
                    .body("Cluster.UnhealthyNodeReplacement", equalTo(false));
        }
        emr("DescribeCluster", "{\"ClusterId\":\"" + ended + "\"}").then().statusCode(200)
                .body("Cluster.Tags", hasSize(1))
                .body("Cluster.Tags[0].Key", equalTo("team"));
        emr("TerminateJobFlows", "{\"JobFlowIds\":[\"" + active + "\"]}").then().statusCode(200);
    }

    private static void assertShutDown(String action, String body) {
        emr(action, body).then().statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo(SHUT_DOWN));
    }

    private static void assertTagsRefused(String action, String body) {
        emr(action, body).then().statusCode(400)
                .body("__type", equalTo("InvalidRequestException"))
                .body("message", equalTo("Tags cannot be modified on terminated clusters."));
    }

    private static void assertMissing(String action, String body, String member) {
        emr(action, body).then().statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("1 validation error detected: Value null at '" + member
                        + "' failed to satisfy constraint: Member must not be null"));
    }

    // Catches: a cluster stored before the DNS fix keeps reporting its old us-east-1 master name.
    @Test
    void storedClusterReportsTheRegionalMasterDnsName() {
        EmrCluster stored = storedCluster("stale-dns");
        stored.setMasterPublicDnsName("ip-10-0-0-1.us-east-1.compute.internal");
        String id = stored.getId();

        emr("DescribeCluster", "{\"ClusterId\":\"" + id + "\"}")
                .then().statusCode(200)
                .body("Cluster.MasterPublicDnsName", equalTo("ip-10-0-0-1.ec2.internal"));

        emr("TerminateJobFlows", "{\"JobFlowIds\":[\"" + id + "\"]}")
                .then().statusCode(200);
    }

    /**
     * A kept-alive cluster as RunJobFlow stores it: the service's own object, which a test can change,
     * unlike the copy DescribeCluster answers from.
     */
    private EmrCluster storedCluster(String name) {
        EmrCluster cluster = new EmrCluster();
        cluster.setName(name);
        cluster.setKeepJobFlowAliveWhenNoSteps(true);
        return emrService.runJobFlow(cluster, "us-east-1");
    }
    @Test
    @Order(20)
    void aClustersAvailabilityZoneIsTheOneItsPlacementNamesElseItsRegionsFirst() {
        String placed = emr("RunJobFlow", "{\"Name\":\"placed\",\"Instances\":{\"KeepJobFlowAliveWhenNoSteps\":true,"
                + "\"Placement\":{\"AvailabilityZone\":\"us-east-1c\"}}}").then().statusCode(200).extract()
                .path("JobFlowId");
        String unplaced = emr("RunJobFlow",
                "{\"Name\":\"unplaced\",\"Instances\":{\"KeepJobFlowAliveWhenNoSteps\":true}}")
                .then().statusCode(200).extract().path("JobFlowId");
        try {
            emr("DescribeCluster", "{\"ClusterId\":\"" + placed + "\"}")
                    .then().statusCode(200)
                    .body("Cluster.Ec2InstanceAttributes.Ec2AvailabilityZone", equalTo("us-east-1c"));
            emr("DescribeCluster", "{\"ClusterId\":\"" + unplaced + "\"}")
                    .then().statusCode(200)
                    .body("Cluster.Ec2InstanceAttributes.Ec2AvailabilityZone", equalTo("us-east-1a"));
        } finally {
            emr("TerminateJobFlows", "{\"JobFlowIds\":[\"" + placed + "\",\"" + unplaced + "\"]}")
                    .then().statusCode(200);
        }
    }

    @Test
    @Order(21)
    void aClusterGivenAsItsInstanceTypesAndCountGetsAMasterGroupAndACoreGroupOfTheRest() {
        String uniform = emr("RunJobFlow", "{\"Name\":\"uniform\",\"Instances\":{\"KeepJobFlowAliveWhenNoSteps\":true,"
                + "\"MasterInstanceType\":\"m5.xlarge\",\"SlaveInstanceType\":\"m5.large\",\"InstanceCount\":3}}")
                .then().statusCode(200).extract().path("JobFlowId");
        // One instance serves as both the master and the core node.
        String single = emr("RunJobFlow", "{\"Name\":\"single\",\"Instances\":{\"KeepJobFlowAliveWhenNoSteps\":true,"
                + "\"MasterInstanceType\":\"m5.xlarge\",\"InstanceCount\":1}}")
                .then().statusCode(200).extract().path("JobFlowId");
        // Instance groups given are the cluster's, whatever else it names.
        String grouped = emr("RunJobFlow", "{\"Name\":\"grouped\",\"Instances\":{\"KeepJobFlowAliveWhenNoSteps\":true,"
                + "\"MasterInstanceType\":\"m5.xlarge\",\"SlaveInstanceType\":\"m5.large\",\"InstanceCount\":3,"
                + "\"InstanceGroups\":[{\"Name\":\"only\",\"InstanceRole\":\"MASTER\","
                + "\"InstanceType\":\"m5.2xlarge\",\"InstanceCount\":1}]}}")
                .then().statusCode(200).extract().path("JobFlowId");
        String master = "InstanceGroups.find { it.InstanceGroupType == 'MASTER' }.";
        String core = "InstanceGroups.find { it.InstanceGroupType == 'CORE' }.";
        // Core nodes need their instance type: "all three must be present".
        emr("RunJobFlow", "{\"Name\":\"no-core-type\",\"Instances\":{\"KeepJobFlowAliveWhenNoSteps\":true,"
                + "\"MasterInstanceType\":\"m5.xlarge\",\"InstanceCount\":3}}")
                .then().statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("SlaveInstanceType is required when InstanceCount is greater than 1."));
        emr("ListClusters", "{}")
                .then().statusCode(200)
                .body("Clusters.findAll { it.Name == 'no-core-type' }", hasSize(0));
        try {
            emr("ListInstanceGroups", "{\"ClusterId\":\"" + uniform + "\"}")
                    .then().statusCode(200)
                    .body("InstanceGroups", hasSize(2))
                    .body(master + "Name", equalTo("Master InstanceGroup"))
                    .body(master + "InstanceType", equalTo("m5.xlarge"))
                    .body(master + "Market", equalTo("ON_DEMAND"))
                    .body(master + "RequestedInstanceCount", equalTo(1))
                    .body(core + "Name", equalTo("Core InstanceGroup"))
                    .body(core + "InstanceType", equalTo("m5.large"))
                    .body(core + "Market", equalTo("ON_DEMAND"))
                    .body(core + "RequestedInstanceCount", equalTo(2));
            emr("ListInstances", "{\"ClusterId\":\"" + uniform + "\"}")
                    .then().statusCode(200)
                    .body("Instances", hasSize(3));
            emr("DescribeCluster", "{\"ClusterId\":\"" + uniform + "\"}")
                    .then().statusCode(200)
                    .body("Cluster.InstanceCollectionType", equalTo("INSTANCE_GROUP"));
            emr("ListInstanceGroups", "{\"ClusterId\":\"" + single + "\"}")
                    .then().statusCode(200)
                    .body("InstanceGroups", hasSize(1))
                    .body(master + "Name", equalTo("Master InstanceGroup"))
                    .body(master + "RequestedInstanceCount", equalTo(1));
            emr("ListInstanceGroups", "{\"ClusterId\":\"" + grouped + "\"}")
                    .then().statusCode(200)
                    .body("InstanceGroups", hasSize(1))
                    .body(master + "Name", equalTo("only"))
                    .body(master + "InstanceType", equalTo("m5.2xlarge"));
        } finally {
            emr("TerminateJobFlows", "{\"JobFlowIds\":[\"" + uniform + "\",\"" + single + "\",\"" + grouped
                    + "\"]}").then().statusCode(200);
        }
    }

    @Test
    @Order(22)
    void describeClusterGivesBackTheSubnetsZonesProfileAndSecurityGroupsRunJobFlowAskedFor() {
        List<String> launched = new ArrayList<>();
        String fleet = """
                {"InstanceFleetType": "MASTER", "TargetOnDemandCapacity": 1,
                 "InstanceTypeConfigs": [{"InstanceType": "m5.xlarge"}]}""";
        try {
            String grouped = emr("RunJobFlow", """
                    {"Name": "attributes-grouped", "JobFlowRole": "EMR_EC2_DefaultRole", "Instances": {
                      "KeepJobFlowAliveWhenNoSteps": true, "Ec2SubnetId": "subnet-0aaa",
                      "AdditionalMasterSecurityGroups": ["sg-0m1", "sg-0m2"],
                      "AdditionalSlaveSecurityGroups": ["sg-0s1"]}}
                    """).then().statusCode(200).extract().path("JobFlowId");
            launched.add(grouped);
            String inSubnets = emr("RunJobFlow", """
                    {"Name": "attributes-subnets", "Instances": {"KeepJobFlowAliveWhenNoSteps": true,
                      "Ec2SubnetIds": ["subnet-0bbb", "subnet-0ccc"], "InstanceFleets": [%s]}}
                    """.formatted(fleet)).then().statusCode(200).extract().path("JobFlowId");
            launched.add(inSubnets);
            String inZones = emr("RunJobFlow", """
                    {"Name": "attributes-zones", "Instances": {"KeepJobFlowAliveWhenNoSteps": true,
                      "Placement": {"AvailabilityZones": ["us-east-1d", "us-east-1b"]}, "InstanceFleets": [%s]}}
                    """.formatted(fleet)).then().statusCode(200).extract().path("JobFlowId");
            launched.add(inZones);

            String attributes = "Cluster.Ec2InstanceAttributes";
            emr("DescribeCluster", "{\"ClusterId\":\"" + grouped + "\"}").then().statusCode(200)
                    .body(attributes + ".Ec2SubnetId", equalTo("subnet-0aaa"))
                    .body(attributes + ".IamInstanceProfile", equalTo("EMR_EC2_DefaultRole"))
                    .body(attributes + ".AdditionalMasterSecurityGroups", equalTo(List.of("sg-0m1", "sg-0m2")))
                    .body(attributes + ".AdditionalSlaveSecurityGroups", equalTo(List.of("sg-0s1")))
                    .body(attributes + ".RequestedEc2SubnetIds", equalTo(List.of()))
                    .body(attributes + ".RequestedEc2AvailabilityZones", equalTo(List.of()));
            emr("DescribeCluster", "{\"ClusterId\":\"" + inSubnets + "\"}").then().statusCode(200)
                    .body(attributes + ".Ec2SubnetId", equalTo("subnet-0bbb"))
                    .body(attributes + ".RequestedEc2SubnetIds", equalTo(List.of("subnet-0bbb", "subnet-0ccc")))
                    .body(attributes, not(hasKey("IamInstanceProfile")))
                    .body(attributes, not(hasKey("AdditionalMasterSecurityGroups")));
            emr("DescribeCluster", "{\"ClusterId\":\"" + inZones + "\"}").then().statusCode(200)
                    .body(attributes + ".Ec2AvailabilityZone", equalTo("us-east-1d"))
                    .body(attributes + ".RequestedEc2AvailabilityZones", equalTo(List.of("us-east-1d", "us-east-1b")));

            emr("RunJobFlow", """
                    {"Name": "attributes-both", "Instances": {"KeepJobFlowAliveWhenNoSteps": true,
                      "Ec2SubnetIds": ["subnet-0bbb"], "Placement": {"AvailabilityZones": ["us-east-1d"]},
                      "InstanceFleets": [%s]}}
                    """.formatted(fleet)).then().statusCode(400)
                    .body("__type", equalTo("ValidationException"))
                    .body("message",
                            equalTo("Ec2SubnetIds and Placement.AvailabilityZones cannot be specified together."));
            emr("RunJobFlow", """
                    {"Name": "attributes-malformed", "Instances": {"KeepJobFlowAliveWhenNoSteps": true,
                      "AdditionalMasterSecurityGroups": "sg-0m1"}}
                    """).then().statusCode(400)
                    .body("__type", equalTo("SerializationException"));
        } finally {
            if (!launched.isEmpty()) {
                emr("TerminateJobFlows", "{\"JobFlowIds\":[\"" + String.join("\",\"", launched) + "\"]}")
                        .then().statusCode(200);
            }
        }
    }

    @Test
    @Order(23)
    void describeClusterGivesBackTheClustersOwnSettingsAndOnlyTheRealmOfItsKerberosAttributes() {
        String osRelease = emr("DescribeReleaseLabel", "{\"ReleaseLabel\":\"emr-7.13.0\"}").then().statusCode(200)
                .extract().path("AvailableOSReleases[0].Label");
        String masterGroups = """
                "InstanceGroups": [
                  {"InstanceRole": "MASTER", "InstanceType": "m5.xlarge", "InstanceCount": 3},
                  {"InstanceRole": "CORE", "InstanceType": "m5.xlarge", "InstanceCount": 1}]""";
        // A cross-realm trust's principal password needs a security configuration with a cross-realm trust.
        emr("CreateSecurityConfiguration", objectMapper.createObjectNode().put("Name", "floci-emr-settings-trust")
                .put("SecurityConfiguration", """
                    {"AuthenticationConfiguration": {"KerberosConfiguration": {"Provider": "ClusterDedicatedKdc",
                      "ClusterDedicatedKdcConfiguration": {"TicketLifetimeInHours": 24,
                        "CrossRealmTrustConfiguration": {"Realm": "AD.EXAMPLE.COM", "Domain": "ad.example.com",
                          "AdminServer": "ad.example.com", "KdcServer": "ad.example.com"}}}}}""").toString())
                .then().statusCode(200);
        List<String> launched = new ArrayList<>();
        try {
            String set = emr("RunJobFlow", """
                    {"Name": "settings-set", "ReleaseLabel": "emr-7.13.0", "CustomAmiId": "ami-0abc",
                     "SecurityConfiguration": "floci-emr-settings-trust",
                     "EbsRootVolumeIops": 4000, "EbsRootVolumeThroughput": 250,
                     "LogEncryptionKmsKeyId": "arn:aws:kms:us-east-1:000000000000:key/logs",
                     "KerberosAttributes": {"Realm": "EC2.INTERNAL", "KdcAdminPassword": "kdc-secret",
                       "CrossRealmTrustPrincipalPassword": "cross-secret"},
                     "PlacementGroupConfigs": [{"InstanceRole": "MASTER"}],
                     "MonitoringConfiguration": {
                       "CloudWatchLogConfiguration": {"Enabled": true, "LogGroupName": "/emr/logs",
                         "LogTypes": {"STEP_LOGS": ["STDOUT"]}},
                       "S3LoggingConfiguration": {"LogTypeUploadPolicy": {"system-logs": "emr-managed"}}},
                     "Instances": {"KeepJobFlowAliveWhenNoSteps": true, %s}}
                    """.formatted(masterGroups)).then().statusCode(200).extract().path("JobFlowId");
            launched.add(set);
            String unset = emr("RunJobFlow", """
                    {"Name": "settings-unset", "ReleaseLabel": "emr-7.13.0", "OSReleaseLabel": "2.0.20260727.0",
                     "Instances": {"KeepJobFlowAliveWhenNoSteps": true}}
                    """).then().statusCode(200).extract().path("JobFlowId");
            launched.add(unset);

            emr("DescribeCluster", "{\"ClusterId\":\"" + set + "\"}").then().statusCode(200)
                    .body("Cluster.EbsRootVolumeIops", equalTo(4000))
                    .body("Cluster.EbsRootVolumeThroughput", equalTo(250))
                    .body("Cluster.LogEncryptionKmsKeyId", equalTo("arn:aws:kms:us-east-1:000000000000:key/logs"))
                    .body("Cluster.OSReleaseLabel", equalTo(osRelease))
                    .body("Cluster.RepoUpgradeOnBoot", equalTo("SECURITY"))
                    .body("Cluster.KerberosAttributes", equalTo(Map.of("Realm", "EC2.INTERNAL")))
                    .body("Cluster.PlacementGroups",
                            equalTo(List.of(Map.of("InstanceRole", "MASTER", "PlacementStrategy", "SPREAD"))))
                    .body("Cluster.MonitoringConfiguration.CloudWatchLogConfiguration.LogGroupName",
                            equalTo("/emr/logs"))
                    .body("Cluster.MonitoringConfiguration.S3LoggingConfiguration.LogTypeUploadPolicy",
                            equalTo(Map.of("system-logs", "emr-managed")))
                    .body(not(containsString("kdc-secret")))
                    .body(not(containsString("cross-secret")));
            emr("DescribeCluster", "{\"ClusterId\":\"" + unset + "\"}").then().statusCode(200)
                    .body("Cluster.OSReleaseLabel", equalTo("2.0.20260727.0"))
                    .body("Cluster.KerberosAttributes", equalTo(Map.of()))
                    .body("Cluster", not(hasKey("RepoUpgradeOnBoot")))
                    .body("Cluster", not(hasKey("PlacementGroups")))
                    .body("Cluster", not(hasKey("EbsRootVolumeIops")));
        } finally {
            if (!launched.isEmpty()) {
                emr("TerminateJobFlows", "{\"JobFlowIds\":[\"" + String.join("\",\"", launched) + "\"]}")
                        .then().statusCode(200);
            }
            emr("DeleteSecurityConfiguration", "{\"Name\":\"floci-emr-settings-trust\"}").then().statusCode(200);
        }

        String refused = "{\"Name\": \"settings-refused\", \"Instances\": {\"KeepJobFlowAliveWhenNoSteps\": true%s}%s}";
        emr("RunJobFlow", refused.formatted("", ", \"KerberosAttributes\": {\"Realm\": \"EC2.INTERNAL\"}"))
                .then().statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", containsString("'kerberosAttributes.kdcAdminPassword'"))
                .body("message", not(containsString("EC2.INTERNAL")));
        emr("RunJobFlow", refused.formatted("", ", \"RepoUpgradeOnBoot\": \"ALL\""))
                .then().statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", containsString("'repoUpgradeOnBoot'"));
        emr("RunJobFlow", refused.formatted("", ", \"MonitoringConfiguration\": "
                        + "{\"CloudWatchLogConfiguration\": {\"LogGroupName\": \"/emr/logs\"}}"))
                .then().statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", containsString("'monitoringConfiguration.cloudWatchLogConfiguration.enabled'"));
        emr("RunJobFlow", refused.formatted(", " + masterGroups, ", \"PlacementGroupConfigs\": ["
                        + "{\"InstanceRole\": \"MASTER\", \"PlacementStrategy\": \"SPREAD\"},"
                        + "{\"InstanceRole\": \"MASTER\", \"PlacementStrategy\": \"SPREAD\"}]"))
                .then().statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("Placement group supports single placement strategy for an instance role. "
                        + "Found multiple strategy for the following instance role: MASTER"));
        emr("RunJobFlow", refused.formatted(", " + masterGroups, ", \"PlacementGroupConfigs\": ["
                        + "{\"InstanceRole\": \"CORE\", \"PlacementStrategy\": \"SPREAD\"}]"))
                .then().statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message",
                        equalTo("Placement groups are supported only for the MASTER instance role, not CORE."));
        emr("RunJobFlow", refused.formatted(", " + masterGroups, ", \"PlacementGroupConfigs\": ["
                        + "{\"InstanceRole\": \"MASTER\", \"PlacementStrategy\": \"PARTITION\"}]"))
                .then().statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("The MASTER instance role supports only the SPREAD or NONE placement "
                        + "strategy, not PARTITION."));
        String primaryPlacement = ", \"PlacementGroupConfigs\": [{\"InstanceRole\": \"MASTER\"}]";
        String singleMaster = "Placement group support for master node is available only for multi-master cluster "
                + "and not for single-master cluster.";
        emr("RunJobFlow", refused.formatted("", primaryPlacement))
                .then().statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo(singleMaster));
        emr("RunJobFlow", refused.formatted(", " + masterGroups.replace("\"InstanceCount\": 3", "\"InstanceCount\": 4"),
                        primaryPlacement))
                .then().statusCode(400)
                .body("message", equalTo(singleMaster));
        emr("RunJobFlow", refused.formatted(", \"InstanceFleets\": [{\"InstanceFleetType\": \"MASTER\", "
                        + "\"TargetOnDemandCapacity\": 1, \"TargetSpotCapacity\": 2, "
                        + "\"InstanceTypeConfigs\": [{\"InstanceType\": \"m5.xlarge\"}]}]", primaryPlacement))
                .then().statusCode(400)
                .body("message", equalTo(singleMaster));
        emr("RunJobFlow", refused.formatted("", ", \"EbsRootVolumeIops\": \"fast\""))
                .then().statusCode(400)
                .body("__type", equalTo("SerializationException"));
        emr("ListClusters", "{}").then().statusCode(200)
                .body("Clusters.findAll { it.Name == 'settings-refused' }", hasSize(0));
    }

    @Test
    void describeClusterReturnsCatalogVersionsForNamedApplications() {
        String cluster = emr("RunJobFlow", """
                {
                  "Name": "floci-emr-application-versions",
                  "ReleaseLabel": "emr-7.5.0",
                  "Instances": {
                    "KeepJobFlowAliveWhenNoSteps": true,
                    "InstanceGroups": [{
                      "InstanceRole": "MASTER",
                      "InstanceType": "m5.xlarge",
                      "InstanceCount": 1
                    }]
                  },
                  "Applications": [
                    {"Name": "Spark"},
                    {"Name": "Hadoop"},
                    {"Name": "Hive", "Version": "9.9.9"},
                    {"Name": "NotInTheCatalog"}
                  ]
                }
                """).then().statusCode(200).extract().jsonPath().getString("JobFlowId");
        try {
            emr("DescribeCluster", "{\"ClusterId\":\"" + cluster + "\"}")
                    .then().statusCode(200)
                    .body("Cluster.ReleaseLabel", equalTo("emr-7.5.0"))
                    .body("Cluster.Applications", hasSize(4))
                    .body("Cluster.Applications.find { it.Name == 'Spark' }.Version", equalTo("3.5.2"))
                    .body("Cluster.Applications.find { it.Name == 'Hadoop' }.Version", equalTo("3.4.0"))
                    .body("Cluster.Applications.find { it.Name == 'Hive' }.Version", equalTo("9.9.9"))
                    .body("Cluster.Applications.find { it.Name == 'NotInTheCatalog' }", not(hasKey("Version")));
        } finally {
            emr("TerminateJobFlows", "{\"JobFlowIds\":[\"" + cluster + "\"]}").then().statusCode(200);
        }
    }
}
