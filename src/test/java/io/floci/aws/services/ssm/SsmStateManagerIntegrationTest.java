package io.floci.aws.services.ssm;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.ResourceType;
import software.amazon.awssdk.services.ec2.model.Tag;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.AssociationDescription;
import software.amazon.awssdk.services.ssm.model.AssociationExecution;
import software.amazon.awssdk.services.ssm.model.AssociationExecutionTarget;
import software.amazon.awssdk.services.ssm.model.ComplianceItem;
import software.amazon.awssdk.services.ssm.model.ComplianceStatus;
import software.amazon.awssdk.services.ssm.model.InstanceAssociationStatusInfo;
import software.amazon.awssdk.services.ssm.model.InstanceInformation;
import software.amazon.awssdk.services.ssm.model.ResourceComplianceSummaryItem;
import software.amazon.awssdk.services.ssm.model.SsmException;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class SsmStateManagerIntegrationTest {

    private static final String ACCOUNT = "741610531001";
    private static final Region REGION = Region.US_EAST_1;
    private static final String AGENT_DOCUMENT = "AWS-UpdateSSMAgent";

    private SsmClient ssm;
    private Ec2Client ec2;
    private final List<String> createdAssociationIds = new ArrayList<>();
    private final List<String> createdEc2InstanceIds = new ArrayList<>();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void setUp() {
        ssm = AwsTestClients.create(SsmClient.builder(), ACCOUNT, REGION);
        ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, REGION);
    }

    @AfterEach
    void cleanUp() {
        for (String associationId : createdAssociationIds) {
            try {
                ssm.deleteAssociation(r -> r.associationId(associationId));
            } catch (Exception ignored) {
                // Already deleted by the test.
            }
        }
        createdAssociationIds.clear();
        if (!createdEc2InstanceIds.isEmpty()) {
            try {
                ec2.terminateInstances(r -> r.instanceIds(createdEc2InstanceIds));
            } catch (Exception ignored) {
                // Best-effort cleanup.
            }
            createdEc2InstanceIds.clear();
        }
        if (ssm != null) {
            ssm.close();
        }
        if (ec2 != null) {
            ec2.close();
        }
    }

    @Test
    void updateSsmAgentAssociationExecutesTracksComplianceAndSupportsStartOnce() {
        String instanceId = "mi-" + UUID.randomUUID().toString().replace("-", "").substring(0, 17);
        registerManagedInstance(instanceId, "3.1.0.0");

        String associationId = ssm.createAssociation(r -> r
                        .name(AGENT_DOCUMENT)
                        .associationName("update-agent-" + UUID.randomUUID().toString().substring(0, 8))
                        .targets(t -> t.key("InstanceIds").values(instanceId))
                        .complianceSeverity("MEDIUM")
                        .scheduleExpression("rate(1 day)"))
                .associationDescription().associationId();
        createdAssociationIds.add(associationId);

        AssociationDescription described = ssm.describeAssociation(r -> r.associationId(associationId))
                .associationDescription();
        assertEquals("Success", described.overview().status());
        assertEquals(1, described.overview().associationStatusAggregatedCount().get("Success"));
        assertNotNull(described.lastExecutionDate());
        assertNotNull(described.lastSuccessfulExecutionDate());

        // Agent version was upgraded and AssociationStatus is filterable via DescribeInstanceInformation.
        List<InstanceInformation> instances = ssm.describeInstanceInformation(r -> r.filters(
                f -> f.key("InstanceIds").values(instanceId),
                f -> f.key("AssociationStatus").values("Success"))).instanceInformationList();
        assertEquals(1, instances.size());
        assertEquals(SsmStateManagerService.LATEST_SSM_AGENT_VERSION, instances.get(0).agentVersion());
        assertEquals("Success", instances.get(0).associationStatus());

        // Executions and targets are observable.
        List<AssociationExecution> executions = ssm.describeAssociationExecutions(r -> r
                .associationId(associationId)).associationExecutions();
        assertEquals(1, executions.size());
        assertEquals("Success", executions.get(0).status());

        List<AssociationExecutionTarget> targets = ssm.describeAssociationExecutionTargets(r -> r
                        .associationId(associationId).executionId(executions.get(0).executionId()))
                .associationExecutionTargets();
        assertEquals(1, targets.size());
        assertEquals(instanceId, targets.get(0).resourceId());
        assertEquals("Success", targets.get(0).status());

        // Instance association status and compliance APIs report COMPLIANT.
        List<InstanceAssociationStatusInfo> statusInfos = ssm.describeInstanceAssociationsStatus(r -> r
                .instanceId(instanceId)).instanceAssociationStatusInfos();
        assertEquals(1, statusInfos.size());
        assertEquals(associationId, statusInfos.get(0).associationId());
        assertEquals("Success", statusInfos.get(0).status());

        List<ComplianceItem> complianceItems = ssm.listComplianceItems(r -> r
                .resourceIds(instanceId)).complianceItems();
        assertEquals(1, complianceItems.size());
        assertEquals("Association", complianceItems.get(0).complianceType());
        assertEquals(ComplianceStatus.COMPLIANT, complianceItems.get(0).status());
        assertEquals("MEDIUM", complianceItems.get(0).severityAsString());

        List<ResourceComplianceSummaryItem> summaries = ssm.listResourceComplianceSummaries(r -> r.filters(
                f -> f.key("Status").values("COMPLIANT"))).resourceComplianceSummaryItems();
        assertTrue(summaries.stream().anyMatch(s -> instanceId.equals(s.resourceId())
                && s.compliantSummary().compliantCount() == 1));

        // On-demand re-execution via StartAssociationsOnce creates a new execution.
        ssm.startAssociationsOnce(r -> r.associationIds(associationId));
        List<AssociationExecution> afterStartOnce = ssm.describeAssociationExecutions(r -> r
                .associationId(associationId)).associationExecutions();
        assertEquals(2, afterStartOnce.size());

        // Disallowed downgrade fails execution and marks instance NON_COMPLIANT.
        ssm.updateAssociation(r -> r
                .associationId(associationId)
                .parameters(Map.of("version", List.of("3.0.0.0"), "allowDowngrade", List.of("false")))
                .complianceSeverity("HIGH"));

        List<ComplianceItem> nonCompliant = ssm.listComplianceItems(r -> r
                .resourceIds(instanceId)
                .filters(f -> f.key("Status").values("NON_COMPLIANT"))).complianceItems();
        assertEquals(1, nonCompliant.size());
        assertEquals("HIGH", nonCompliant.get(0).severityAsString());

        List<ResourceComplianceSummaryItem> nonCompliantSummaries = ssm.listResourceComplianceSummaries(r -> r
                .filters(f -> f.key("Status").values("NON_COMPLIANT"))).resourceComplianceSummaryItems();
        assertTrue(nonCompliantSummaries.stream().anyMatch(s -> instanceId.equals(s.resourceId())
                && "HIGH".equals(s.overallSeverityAsString())
                && s.nonCompliantSummary().nonCompliantCount() == 1));

        // Allow downgrade recovers compliance and updates agent version.
        ssm.updateAssociation(r -> r
                .associationId(associationId)
                .parameters(Map.of("version", List.of("3.0.0.0"), "allowDowngrade", List.of("true"))));

        InstanceInformation downgraded = ssm.describeInstanceInformation(r -> r.filters(
                f -> f.key("InstanceIds").values(instanceId))).instanceInformationList().get(0);
        assertEquals("3.0.0.0", downgraded.agentVersion());
        assertEquals("Success", downgraded.associationStatus());

        // Deleting the association removes its compliance records and clears instance association status.
        ssm.deleteAssociation(r -> r.associationId(associationId));
        createdAssociationIds.remove(associationId);
        assertTrue(ssm.listComplianceItems(r -> r.resourceIds(instanceId)).complianceItems().isEmpty());
        InstanceInformation afterDelete = ssm.describeInstanceInformation(r -> r.filters(
                f -> f.key("InstanceIds").values(instanceId))).instanceInformationList().get(0);
        assertNull(afterDelete.associationStatus());
    }

    @Test
    void associationEvaluatesTagTargetsAndSupportsApplyOnlyAtCronInterval() {
        String ec2InstanceId = ec2.runInstances(r -> r
                        .imageId("ami-12345678")
                        .instanceType("t3.micro")
                        .minCount(1)
                        .maxCount(1)
                        .tagSpecifications(ts -> ts
                                .resourceType(ResourceType.INSTANCE)
                                .tags(Tag.builder().key("Role").value("state-manager-web").build())))
                .instances().get(0).instanceId();
        createdEc2InstanceIds.add(ec2InstanceId);
        registerManagedInstance(ec2InstanceId, "3.1.10.0");

        // Rate schedule with applyOnlyAtCronInterval=true is rejected with InvalidSchedule.
        SsmException rateWithCronOnly = assertThrows(SsmException.class, () -> ssm.createAssociation(r -> r
                .name(AGENT_DOCUMENT)
                .targets(t -> t.key("tag:Role").values("state-manager-web"))
                .scheduleExpression("rate(1 hour)")
                .applyOnlyAtCronInterval(true)));
        assertEquals("InvalidSchedule", rateWithCronOnly.awsErrorDetails().errorCode());

        String associationId = ssm.createAssociation(r -> r
                        .name(AGENT_DOCUMENT)
                        .targets(t -> t.key("tag:Role").values("state-manager-web"))
                        .scheduleExpression("cron(0 2 ? * SUN *)")
                        .applyOnlyAtCronInterval(true))
                .associationDescription().associationId();
        createdAssociationIds.add(associationId);

        AssociationDescription pending = ssm.describeAssociation(r -> r.associationId(associationId))
                .associationDescription();
        assertEquals("Pending", pending.overview().status());
        assertTrue(ssm.describeAssociationExecutions(r -> r.associationId(associationId))
                .associationExecutions().isEmpty());

        ssm.startAssociationsOnce(r -> r.associationIds(associationId));

        List<AssociationExecution> executions = ssm.describeAssociationExecutions(r -> r
                .associationId(associationId)).associationExecutions();
        assertEquals(1, executions.size());
        List<AssociationExecutionTarget> targets = ssm.describeAssociationExecutionTargets(r -> r
                        .associationId(associationId).executionId(executions.get(0).executionId()))
                .associationExecutionTargets();
        assertEquals(1, targets.size());
        assertEquals(ec2InstanceId, targets.get(0).resourceId());
        assertEquals("Success", targets.get(0).status());

        InstanceInformation updated = ssm.describeInstanceInformation(r -> r.filters(
                f -> f.key("InstanceIds").values(ec2InstanceId))).instanceInformationList().get(0);
        assertEquals(SsmStateManagerService.LATEST_SSM_AGENT_VERSION, updated.agentVersion());
    }

    /** IAM checks the node an association names in the Region of the request, so the association runs on no other. */
    @Test
    void anAssociationLeavesANodeOfAnotherRegionAlone() {
        String node = "mi-0a1b2c3d4e5f60718";
        registerManagedInstance(node, "3.1.10.0", Region.US_WEST_2);

        createdAssociationIds.add(ssm.createAssociation(r -> r.name(AGENT_DOCUMENT).instanceId(node))
                .associationDescription().associationId());

        try (SsmClient west = AwsTestClients.create(SsmClient.builder(), ACCOUNT, Region.US_WEST_2)) {
            assertEquals("3.1.10.0", west.describeInstanceInformation(r -> r.filters(
                    f -> f.key("InstanceIds").values(node))).instanceInformationList().getFirst().agentVersion());
            assertTrue(west.describeInstanceAssociationsStatus(r -> r.instanceId(node))
                    .instanceAssociationStatusInfos().isEmpty());
        }
    }

    private void registerManagedInstance(String instanceId, String agentVersion) {
        registerManagedInstance(instanceId, agentVersion, REGION);
    }

    private void registerManagedInstance(String instanceId, String agentVersion, Region region) {
        given()
                .header("X-Amz-Target", "AmazonSSM.UpdateInstanceInformation")
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=" + ACCOUNT
                        + "/20261211/" + region.id() + "/ssm/aws4_request")
                .contentType("application/x-amz-json-1.1")
                .body("{\"InstanceId\":\"" + instanceId + "\",\"AgentVersion\":\"" + agentVersion
                        + "\",\"PlatformType\":\"Linux\"}")
                .post("/")
                .then()
                .statusCode(200);
    }
}
