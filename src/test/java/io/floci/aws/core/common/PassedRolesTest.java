package io.floci.aws.core.common;

import io.floci.aws.core.common.PassedRoles.PassedRole;
import io.floci.aws.testing.MockQueryRequests;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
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
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Where each operation carries the roles it passes, and the service each goes to. The enforcement
 * of the check is covered by {@code IamPassRoleEnforcementIntegrationTest}; this covers the table.
 */
class PassedRolesTest {

    private static final String ROLES = "arn:aws:iam::111122223333:role/";
    private static final String DAEMON_TASK_DEFINITION =
            "arn:aws:ecs:us-east-1:111122223333:daemon-task-definition/web:3";
    private static final String ECS = "ecs.amazonaws.com";
    private static final String ECS_TASKS = "ecs-tasks.amazonaws.com";
    private static final String CLOUDFORMATION = "cloudformation.amazonaws.com";
    private static final String DEFAULT_ADMINISTRATION = ROLES + "AWSCloudFormationStackSetAdministrationRole";
    private static final String EC2 = "ec2.amazonaws.com";
    private static final String AUTOSCALING = "autoscaling.amazonaws.com";
    private static final String RDS = "rds.amazonaws.com";
    private static final String DMS = "dms.amazonaws.com";
    private static final String PROFILE_ARN = "arn:aws:iam::111122223333:instance-profile/arn-profile";

    /**
     * A task definition {@code web:3} holding a task role by ARN and an execution role by name, two
     * StackSets, two instance profiles, and the launch templates {@code lt-web}, whose every version
     * names one profile by name, and {@code arn-template}, whose version 2 names the other by ARN. The
     * instance {@code i-arn} runs with that other profile, and the group {@code g} launches from
     * {@code lt-web} once a refresh names only a version, or from {@code arn-template} at the group's
     * version 2 once a refresh names that template alone. IAM holds the role {@code app-role} under the
     * path {@code /app/}. Service Catalog holds a launch constraint {@code cons-launch} and a notification
     * constraint {@code cons-notify}. The instance profile {@code 123456} holds the role {@code numbered-instance}.
     */
    private static final PassedRoles.Lookups LOOKUPS = new PassedRoles.Lookups() {
        @Override
        public List<String> instanceProfileRoleArns(String profileName, String profileArn) {
            if ("web-profile".equals(profileName)) {
                return List.of(ROLES + "web-instance");
            }
            if ("123456".equals(profileName)) {
                return List.of(ROLES + "numbered-instance");
            }
            return PROFILE_ARN.equals(profileArn) ? List.of(ROLES + "arn-instance") : List.of();
        }

        @Override
        public Optional<String> launchTemplateInstanceProfile(String templateId, String templateName, String version) {
            if ("lt-web".equals(templateId)) {
                return Optional.of("web-profile");
            }
            return "arn-template".equals(templateName) && "2".equals(version)
                    ? Optional.of(PROFILE_ARN) : Optional.empty();
        }

        @Override
        public Optional<String> launchConfigurationInstanceProfile(String instanceId) {
            return "i-arn".equals(instanceId) ? Optional.of(PROFILE_ARN) : Optional.empty();
        }

        @Override
        public Optional<String> instanceRefreshInstanceProfile(String groupName, String templateId,
                                                               String templateName, String version) {
            if (!"g".equals(groupName)) {
                return Optional.empty();
            }
            if (templateId == null && templateName == null && "2".equals(version)) {
                return Optional.of("web-profile");
            }
            return "arn-template".equals(templateName) && version == null ? Optional.of(PROFILE_ARN) : Optional.empty();
        }

        @Override
        public List<String> taskDefinitionRoles(String kind, String reference) {
            if ("daemon-task-definition".equals(kind)) {
                return DAEMON_TASK_DEFINITION.equals(reference) ? List.of(ROLES + "daemon-execution") : List.of();
            }
            return "web:3".equals(reference) ? List.of(ROLES + "web-task", "web-execution") : List.of();
        }

        @Override
        public String roleArn(String roleName) {
            return ROLES + roleName;
        }

        @Override
        public String accountId() {
            return "111122223333";
        }

        @Override
        public String partition() {
            return "aws";
        }

        @Override
        public Optional<String> heldRoleArn(String roleName) {
            return "app-role".equals(roleName) ? Optional.of(ROLES + "app/app-role") : Optional.empty();
        }

        @Override
        public Optional<String> runbook(String name, String version) {
            return switch (name + " " + version) {
                // A runbook assuming the role its AutomationAssumeRole parameter gives, YAML, defaulting to one.
                case "param-runbook null" -> Optional.of("""
                        schemaVersion: '0.3'
                        assumeRole: '{{ AutomationAssumeRole }}'
                        parameters:
                          AutomationAssumeRole:
                            type: AWS::IAM::Role::Arn
                            default: %sdefault-automation
                        """.formatted(ROLES));
                case "param-runbook 1" -> Optional.of("{\"assumeRole\":\"" + ROLES + "first-version\"}");
                case "constant-runbook null" -> Optional.of("{\"schemaVersion\":\"0.3\",\"assumeRole\":\"" + ROLES
                        + "constant\"}");
                case "caller-runbook null" -> Optional.of("{\"schemaVersion\":\"0.3\"}");
                // A document held under a name AWS owns a runbook under, which AWS's runbook is read in place of.
                case "AWS-StopEC2Instance null" -> Optional.of("{\"assumeRole\":\"" + ROLES + "held-stop\"}");
                // A runbook naming its role's partition and account by Automation's system variables.
                case "variable-runbook null" -> Optional.of("{\"assumeRole\":"
                        + "\"arn:{{ global:AWS_PARTITION }}:iam::{{global:ACCOUNT_ID}}:role/variables\"}");
                // YAML opening with a quoted key, which is no JSON document though its first key is a JSON string.
                case "quoted-runbook null" -> Optional.of("\"schemaVersion\": \"0.3\"\n\"assumeRole\": \"" + ROLES
                        + "quoted\"\n");
                default -> Optional.empty();
            };
        }

        @Override
        public Optional<String> held(String operation, String resource, String member) {
            return switch (member + " " + resource) {
                case "Type cons-launch" -> Optional.of("LAUNCH");
                case "Type cons-lowercase" -> Optional.of("launch");
                case "Type cons-notify" -> Optional.of("NOTIFICATION");
                case "PermissionModel own-set" -> Optional.of("SELF_MANAGED");
                case "PermissionModel org-set" -> Optional.of("SERVICE_MANAGED");
                default -> Optional.empty();
            };
        }
    };

    @Test
    void theOperationsImportingAnOpenApiDefinitionAreThoseTheTableReadsARoleOfOneFrom() {
        assertTrue(PassedRoleLookups.importsOpenApi("apigateway:ImportRestApi"));
        assertTrue(PassedRoleLookups.importsOpenApi("apigateway:ReimportApi"));
        assertFalse(PassedRoleLookups.importsOpenApi("apigateway:CreateIntegration"));
        assertFalse(PassedRoleLookups.importsOpenApi("sqs:CreateQueue"));
    }

    @Test
    void aTaskDefinitionPassesItsTaskAndExecutionRolesToEcsTasksByNameOrArn() {
        assertEquals(List.of(passed("exec", ECS_TASKS), passed("app", ECS_TASKS)),
                PassedRoles.of("ecs:RegisterTaskDefinition",
                        json("{\"taskRoleArn\":\"app\",\"executionRoleArn\":\"" + ROLES + "exec\"}"), LOOKUPS));
    }

    @Test
    void aTaskPassesItsDefinitionsRolesItsOverridesAndItsVolumesInfrastructureRole() {
        String body = """
                {"taskDefinition":"web:3","overrides":{"taskRoleArn":"%1$sover-task","executionRoleArn":"%1$sover-exec"},
                 "volumeConfigurations":[{"name":"a","managedEBSVolume":{"roleArn":"%1$sebs"}}]}"""
                .formatted(ROLES);
        List<PassedRole> expected = List.of(passed("over-exec", ECS_TASKS), passed("over-task", ECS_TASKS),
                passed("web-task", ECS_TASKS), passed("web-execution", ECS_TASKS), passed("ebs", ECS));

        assertEquals(expected, PassedRoles.of("ecs:RunTask", json(body), LOOKUPS));
        assertEquals(expected, PassedRoles.of("ecs:StartTask", json(body), LOOKUPS));
    }

    @Test
    void anAutomationPassesTheRoleItsRunbookAssumesAsItsParametersOrItsDefaultGiveIt() {
        String ssm = "ssm.amazonaws.com";
        String parameter = "{\"DocumentName\":\"param-runbook\",\"Parameters\":{\"AutomationAssumeRole\":[\"" + ROLES
                + "given\"]}}";
        assertEquals(List.of(passed("given", ssm)), PassedRoles.of("ssm:StartAutomationExecution", json(parameter),
                LOOKUPS));
        assertEquals(List.of(passed("default-automation", ssm)), PassedRoles.of("ssm:StartAutomationExecution",
                json("{\"DocumentName\":\"param-runbook\"}"), LOOKUPS));
        assertEquals(List.of(passed("first-version", ssm)), PassedRoles.of("ssm:StartAutomationExecution",
                json("{\"DocumentName\":\"param-runbook\",\"DocumentVersion\":\"1\"}"), LOOKUPS));
        assertEquals(List.of(passed("constant", ssm)), PassedRoles.of("ssm:StartAutomationExecution",
                json("{\"DocumentName\":\"constant-runbook\",\"Parameters\":{\"AutomationAssumeRole\":[\"" + ROLES
                        + "given\"]}}"), LOOKUPS));
        assertEquals(List.of(passed("quoted", ssm)), PassedRoles.of("ssm:StartAutomationExecution",
                json("{\"DocumentName\":\"quoted-runbook\"}"), LOOKUPS));
        // A runbook assuming no role runs as its caller, and one Floci does not hold passes nothing.
        for (String runbook : List.of("caller-runbook", "missing-runbook")) {
            assertEquals(List.of(), PassedRoles.of("ssm:StartAutomationExecution",
                    json("{\"DocumentName\":\"" + runbook + "\"}"), LOOKUPS), runbook);
        }
    }

    @Test
    void aChangeRequestAndARemediationPassTheRoleEachRunbookTheyRunAssumes() {
        String ssm = "ssm.amazonaws.com";
        assertEquals(List.of(passed("given", ssm), passed("constant", ssm)), PassedRoles.of(
                "ssm:StartChangeRequestExecution", json("""
                        {"DocumentName":"template","Runbooks":[
                          {"DocumentName":"param-runbook","Parameters":{"AutomationAssumeRole":["%1$sgiven"]}},
                          {"DocumentName":"constant-runbook"}]}""".formatted(ROLES)), LOOKUPS));
        // A remediation's parameter gives its static values; one taken from the resource leaves the runbook's default.
        assertEquals(List.of(passed("remediation", ssm), passed("default-automation", ssm)), PassedRoles.of(
                "config:PutRemediationConfigurations", json("""
                        {"RemediationConfigurations":[
                          {"ConfigRuleName":"a","TargetType":"SSM_DOCUMENT","TargetId":"param-runbook",
                           "Parameters":{"AutomationAssumeRole":{"StaticValue":{"Values":["%1$sremediation"]}}}},
                          {"ConfigRuleName":"b","TargetType":"SSM_DOCUMENT","TargetId":"param-runbook",
                           "Parameters":{"AutomationAssumeRole":{"ResourceValue":{"Value":"RESOURCE_ID"}}}}]}"""
                        .formatted(ROLES)), LOOKUPS));
    }

    @Test
    void aRunbookAwsOwnsPassesTheRoleItsRoleParameterIsGivenAndNoneWithoutOne() {
        // The Automation Runbook Reference describes AWS-RestartEC2Instance's AutomationAssumeRole as "The Amazon
        // Resource Name (ARN) of the AWS Identity and Access Management (IAM) role that allows Systems Manager
        // Automation to perform the actions on your behalf. If no role is specified, Systems Manager Automation uses
        // the permissions of the user that starts this runbook."
        String ssm = "ssm.amazonaws.com";
        assertEquals(List.of(passed("restart", ssm)), PassedRoles.of("ssm:StartAutomationExecution", json("""
                {"DocumentName":"AWS-RestartEC2Instance","DocumentVersion":"1",
                 "Parameters":{"AutomationAssumeRole":["%1$srestart"],"InstanceId":["i-0123456789abcdef0"]}}"""
                .formatted(ROLES)), LOOKUPS));
        // AWS-ExportPatchReportToS3 names its role parameter assumeRole.
        assertEquals(List.of(passed("export", ssm)), PassedRoles.of("ssm:StartAutomationExecution", json(
                "{\"DocumentName\":\"AWS-ExportPatchReportToS3\",\"Parameters\":{\"assumeRole\":[\"" + ROLES
                        + "export\"]}}"), LOOKUPS));
        // AWSEC2-SQLServerDBRestore's and AWSSupport-RunEC2RescueForWindowsTool's pages name their role parameter
        // only in their required permissions: "The AutomationAssumeRole parameter requires the following actions to
        // successfully use the runbook."
        for (String runbook : List.of("AWSEC2-SQLServerDBRestore", "AWSSupport-RunEC2RescueForWindowsTool")) {
            assertEquals(List.of(passed("restore", ssm)), PassedRoles.of("ssm:StartAutomationExecution", json(
                    "{\"DocumentName\":\"" + runbook + "\",\"Parameters\":{\"AutomationAssumeRole\":[\"" + ROLES
                            + "restore\"]}}"), LOOKUPS));
        }
        // No role given its role parameter, a role given another parameter, or a name AWS owns no runbook under passes
        // none.
        for (String body : List.of(
                "{\"DocumentName\":\"AWS-RestartEC2Instance\",\"Parameters\":{\"InstanceId\":[\"i-1\"]}}",
                "{\"DocumentName\":\"AWS-RestartEC2Instance\",\"Parameters\":{\"AutomationAssumeRole\":[\" \"]}}",
                "{\"DocumentName\":\"AWS-ExportPatchReportToS3\",\"Parameters\":{\"AutomationAssumeRole\":[\"" + ROLES
                        + "other\"]}}",
                "{\"DocumentName\":\"AWS-NoSuchRunbook\",\"Parameters\":{\"AutomationAssumeRole\":[\"" + ROLES
                        + "other\"]}}")) {
            assertEquals(List.of(), PassedRoles.of("ssm:StartAutomationExecution", json(body), LOOKUPS), body);
        }
        // A change request's runbooks and a remediation's target are read alike.
        assertEquals(List.of(passed("change", ssm)), PassedRoles.of("ssm:StartChangeRequestExecution", json("""
                {"DocumentName":"template","Runbooks":[
                  {"DocumentName":"AWS-RestartEC2Instance","Parameters":{"AutomationAssumeRole":["%1$schange"]}}]}"""
                .formatted(ROLES)), LOOKUPS));
        assertEquals(List.of(passed("notify", ssm)), PassedRoles.of("config:PutRemediationConfigurations", json("""
                {"RemediationConfigurations":[
                  {"ConfigRuleName":"a","TargetType":"SSM_DOCUMENT","TargetId":"AWS-PublishSNSNotification",
                   "Parameters":{"AutomationAssumeRole":{"StaticValue":{"Values":["%1$snotify"]}}}}]}"""
                .formatted(ROLES)), LOOKUPS));
        // A name AWS owns a runbook under is that runbook whatever its service holds under the name, as AWS reserves
        // its prefixes ("These are reserved by AWS for use as document name prefixes").
        assertEquals(List.of(passed("given", ssm)), PassedRoles.of("ssm:StartAutomationExecution", json(
                "{\"DocumentName\":\"AWS-StopEC2Instance\",\"Parameters\":{\"AutomationAssumeRole\":[\"" + ROLES
                        + "given\"]}}"), LOOKUPS));
        // An ARN of it with no account, as AWS's own documents have, names it too; one with an account names the
        // document that account holds, which its service holds none of here.
        assertEquals(List.of(passed("restart", ssm)), PassedRoles.of("ssm:StartAutomationExecution", json("""
                {"DocumentName":"arn:aws:ssm:us-east-1::document/AWS-RestartEC2Instance",
                 "Parameters":{"AutomationAssumeRole":["%1$srestart"]}}""".formatted(ROLES)), LOOKUPS));
        assertEquals(List.of(), PassedRoles.of("ssm:StartAutomationExecution", json("""
                {"DocumentName":"arn:aws:ssm:us-east-1:444455556666:document/AWS-RestartEC2Instance",
                 "Parameters":{"AutomationAssumeRole":["%1$srestart"]}}""".formatted(ROLES)), LOOKUPS));
    }

    @Test
    void aRunbookRoleNamingItsAccountAndPartitionBySystemVariablesPassesTheRequestsOwn() {
        // AWS-UpdateLinuxAmi's AutomationAssumeRole: "System variable {{global:ACCOUNT_ID}} can be used in place of the
        // AWS Account ID in the arn."
        String ssm = "ssm.amazonaws.com";
        assertEquals(List.of(passed("ami", ssm)), PassedRoles.of("ssm:StartAutomationExecution", json("""
                {"DocumentName":"AWS-UpdateLinuxAmi",
                 "Parameters":{"AutomationAssumeRole":["arn:aws:iam::{{global:ACCOUNT_ID}}:role/ami"]}}"""),
                LOOKUPS));
        // A runbook's own assumeRole, with the partition too ("global:AWS_PARTITION: The partition that the resource
        // is in").
        assertEquals(List.of(passed("variables", ssm)), PassedRoles.of("ssm:StartAutomationExecution",
                json("{\"DocumentName\":\"variable-runbook\"}"), LOOKUPS));
    }

    @Test
    void creatingAnAutomationRunbookPassesTheConstantRoleItsContentAssumesInTheFormatTheRequestNames() {
        // "Constant ARN assumeRole at creation. An authorization check is performed to verify that the calling user is
        // permitted to pass the given assumeRole", in content that is JSON, or YAML where DocumentFormat says so.
        PassedRole automation = passed("automation", "ssm.amazonaws.com");
        String json = "{\"schemaVersion\":\"0.3\",\"assumeRole\":\"" + ROLES + "automation\",\"mainSteps\":[]}";
        String yaml = """
                schemaVersion: '0.3'
                assumeRole: '%1$sautomation'
                mainSteps: []
                """.formatted(ROLES);
        assertEquals(List.of(automation), PassedRoles.of("ssm:CreateDocument",
                createDocument(json, "Automation", null), LOOKUPS));
        assertEquals(List.of(automation), PassedRoles.of("ssm:CreateDocument",
                createDocument(json, "Automation", "YAML"), LOOKUPS));
        assertEquals(List.of(automation), PassedRoles.of("ssm:CreateDocument",
                createDocument(yaml, "Automation", "YAML"), LOOKUPS));
        // A YAML role in a block, ending in a line break, and YAML opening with a quoted key are YAML all the same.
        assertEquals(List.of(automation), PassedRoles.of("ssm:CreateDocument", createDocument(
                "schemaVersion: '0.3'\nassumeRole: |\n  " + ROLES + "automation\n", "Automation", "YAML"), LOOKUPS));
        assertEquals(List.of(automation), PassedRoles.of("ssm:CreateDocument", createDocument(
                "\"schemaVersion\": \"0.3\"\n\"assumeRole\": \"" + ROLES + "automation\"\n", "Automation", "YAML"),
                LOOKUPS));
        // JSON is the default format, so YAML content naming no format is no document the operation reads.
        assertEquals(List.of(), PassedRoles.of("ssm:CreateDocument", createDocument(yaml, "Automation", null),
                LOOKUPS));
        assertEquals(List.of(), PassedRoles.of("ssm:CreateDocument", createDocument(yaml, "Automation", "JSON"),
                LOOKUPS));
        // A runbook parameter is resolved when the automation starts, and another type of document assumes no role.
        assertEquals(List.of(), PassedRoles.of("ssm:CreateDocument", createDocument(
                yaml.replace(ROLES + "automation", "{{ AutomationAssumeRole }}"), "Automation", "YAML"), LOOKUPS));
        assertEquals(List.of(), PassedRoles.of("ssm:CreateDocument", createDocument(json, "Command", null), LOOKUPS));
        assertEquals(List.of(), PassedRoles.of("ssm:CreateDocument", createDocument(json, null, null), LOOKUPS));
        // A document the table reads as JSON alone stays so: a launch constraint's parameters are JSON.
        assertEquals(List.of(), PassedRoles.of("servicecatalog:CreateConstraint",
                json(constraint("LAUNCH", "RoleArn: " + ROLES + "launch")), LOOKUPS));
    }

    /** A CreateDocument request for the content, type and format given; one naming neither for a null one. */
    private static ContainerRequestContext createDocument(String content, String type, String format) {
        ObjectNode body = JacksonConfig.jsonMapper().createObjectNode().put("Name", "runbook").put("Content", content);
        if (type != null) {
            body.put("DocumentType", type);
        }
        if (format != null) {
            body.put("DocumentFormat", format);
        }
        return json(body.toString());
    }

    @Test
    void aDaemonPassesItsDaemonTaskDefinitionsRolesNeverATaskDefinitionsOfTheSameName() {
        for (String operation : List.of("ecs:CreateDaemon", "ecs:UpdateDaemon")) {
            assertEquals(List.of(passed("daemon-execution", ECS_TASKS)), PassedRoles.of(operation,
                    json("{\"daemonTaskDefinitionArn\":\"" + DAEMON_TASK_DEFINITION + "\"}"), LOOKUPS), operation);
            assertEquals(List.of(), PassedRoles.of(operation, json("{\"daemonTaskDefinitionArn\":\"web:3\"}"), LOOKUPS),
                    operation);
        }
    }

    @Test
    void aTaskDefinitionThatDoesNotExistPassesNothing() {
        assertEquals(List.of(), PassedRoles.of("ecs:RunTask", json("{\"taskDefinition\":\"missing\"}"), LOOKUPS));
    }

    @Test
    void aServicePassesItsDefinitionsRolesAndEachInfrastructureRole() {
        String body = """
                {"taskDefinition":"web:3","role":"legacy",
                 "loadBalancers":[{"advancedConfiguration":{"roleArn":"%1$slb"}}],
                 "deploymentConfiguration":{"lifecycleHooks":[{"roleArn":"%1$shook"}]},
                 "serviceConnectConfiguration":{"services":[{"tls":{"roleArn":"%1$stls"}}]},
                 "volumeConfigurations":[{"managedEBSVolume":{"roleArn":"%1$sebs"}}],
                 "vpcLatticeConfigurations":[{"roleArn":"%1$slattice"}]}"""
                .formatted(ROLES);
        assertEquals(List.of(passed("hook", ECS), passed("lb", ECS), passed("legacy", ECS), passed("tls", ECS),
                passed("web-task", ECS_TASKS), passed("web-execution", ECS_TASKS), passed("ebs", ECS),
                passed("lattice", ECS)), PassedRoles.of("ecs:CreateService", json(body), LOOKUPS));
        // UpdateService's request has no role member.
        assertEquals(List.of(passed("hook", ECS), passed("lb", ECS), passed("tls", ECS),
                passed("web-task", ECS_TASKS), passed("web-execution", ECS_TASKS), passed("ebs", ECS),
                passed("lattice", ECS)), PassedRoles.of("ecs:UpdateService", json(body), LOOKUPS));
        // An update that keeps its task definition passes only the roles it names.
        assertEquals(List.of(passed("lattice", ECS)), PassedRoles.of("ecs:UpdateService",
                json("{\"vpcLatticeConfigurations\":[{\"roleArn\":\"" + ROLES + "lattice\"}]}"), LOOKUPS));
    }

    @Test
    void aTaskSetPassesItsDefinitionsRolesButNotItsLoadBalancersRole() {
        // The load balancer role trusts ecs.amazonaws.com, and the Service Reference passes CreateTaskSet's roles to
        // ecs-tasks.amazonaws.com alone.
        String body = "{\"taskDefinition\":\"web:3\",\"loadBalancers\":[{\"advancedConfiguration\":{\"roleArn\":\""
                + ROLES + "lb\"}}]}";
        assertEquals(List.of(passed("web-task", ECS_TASKS), passed("web-execution", ECS_TASKS)),
                PassedRoles.of("ecs:CreateTaskSet", json(body), LOOKUPS));
    }

    @Test
    void aManagedInstancesProviderPassesItsInfrastructureRoleToEcs() {
        String body = "{\"managedInstancesProvider\":{\"infrastructureRoleArn\":\"" + ROLES + "infra\"}}";
        assertEquals(List.of(passed("infra", ECS)), PassedRoles.of("ecs:CreateCapacityProvider", json(body), LOOKUPS));
        assertEquals(List.of(passed("infra", ECS)), PassedRoles.of("ecs:UpdateCapacityProvider", json(body), LOOKUPS));
    }

    @Test
    void stepFunctionsAndEventBridgePassTheRoleTheyName() throws IOException {
        String role = "{\"roleArn\":\"" + ROLES + "sm\"}";
        assertEquals(List.of(passed("sm", "states.amazonaws.com")),
                PassedRoles.of("states:CreateStateMachine", json(role), LOOKUPS));
        assertEquals(List.of(passed("sm", "states.amazonaws.com")),
                PassedRoles.of("states:UpdateStateMachine", cbor(role), LOOKUPS));
        assertEquals(List.of(passed("sm", "states.amazonaws.com")),
                PassedRoles.of("states:CreateStateMachine", gzippedCbor(role), LOOKUPS));
        assertEquals(List.of(passed("rule", "events.amazonaws.com")),
                PassedRoles.of("events:PutRule", json("{\"RoleArn\":\"" + ROLES + "rule\"}"), LOOKUPS));
        assertEquals(List.of(passed("one", "events.amazonaws.com"), passed("two", "events.amazonaws.com")),
                PassedRoles.of("events:PutTargets", json("{\"Targets\":[{\"RoleArn\":\"" + ROLES + "one\"},{},"
                        + "{\"RoleArn\":\"" + ROLES + "two\"}]}"), LOOKUPS));
    }

    @Test
    void schedulerPipesAndLambdaMicrovmsPassTheRoleTheyName() {
        String target = "{\"Target\":{\"RoleArn\":\"" + ROLES + "schedule\"}}";
        assertEquals(List.of(passed("schedule", "scheduler.amazonaws.com")),
                PassedRoles.of("scheduler:CreateSchedule", json(target), LOOKUPS));
        assertEquals(List.of(passed("schedule", "scheduler.amazonaws.com")),
                PassedRoles.of("scheduler:UpdateSchedule", json(target), LOOKUPS));
        // An ECS target's role overrides are the pipe's role's to pass, in the target call it makes.
        String pipe = "{\"RoleArn\":\"" + ROLES + "pipe\",\"TargetParameters\":{\"EcsTaskParameters\":"
                + "{\"Overrides\":{\"ExecutionRoleArn\":\"" + ROLES + "execution\",\"TaskRoleArn\":\"" + ROLES
                + "task\"}}}}";
        assertEquals(List.of(passed("pipe", "pipes.amazonaws.com")), PassedRoles.of("pipes:CreatePipe", json(pipe), LOOKUPS));
        assertEquals(List.of(passed("pipe", "pipes.amazonaws.com")), PassedRoles.of("pipes:UpdatePipe", json(pipe), LOOKUPS));
        String build = "{\"buildRoleArn\":\"" + ROLES + "build\"}";
        assertEquals(List.of(passed("build", "lambda.amazonaws.com")),
                PassedRoles.of("lambda:CreateMicrovmImage", json(build), LOOKUPS));
        assertEquals(List.of(passed("build", "lambda.amazonaws.com")),
                PassedRoles.of("lambda:UpdateMicrovmImage", json(build), LOOKUPS));
        assertEquals(List.of(passed("vm", "lambda.amazonaws.com")), PassedRoles.of("lambda:RunMicrovm",
                json("{\"executionRoleArn\":\"" + ROLES + "vm\"}"), LOOKUPS));
        String operator = "{\"OperatorRole\":\"" + ROLES + "operator\"}";
        assertEquals(List.of(passed("operator", "lambda.amazonaws.com")),
                PassedRoles.of("lambda:CreateNetworkConnector", json(operator), LOOKUPS));
        assertEquals(List.of(passed("operator", "lambda.amazonaws.com")),
                PassedRoles.of("lambda:UpdateNetworkConnector", json(operator), LOOKUPS));
    }

    // Catches: a value that is no role's ARN dropped before a service that refuses one sees it, or passed on to the
    // iam:PassRole check, which acts on roles alone.
    @Test
    void aValueThatIsNoRolesArnIsReadAsAValueAndPassesNoRole() {
        String eks = "eks.amazonaws.com";
        ContainerRequestContext bareName = json("{\"name\":\"c\",\"roleArn\":\"cluster\"}");
        assertEquals(List.of(new PassedRole("cluster", eks)), PassedRoles.values("eks:CreateCluster", bareName, LOOKUPS));
        assertEquals(List.of(), PassedRoles.of("eks:CreateCluster", bareName, LOOKUPS));

        ContainerRequestContext role = json("{\"name\":\"c\",\"roleArn\":\"" + ROLES + "cluster\"}");
        assertEquals(List.of(passed("cluster", eks)), PassedRoles.values("eks:CreateCluster", role, LOOKUPS));
    }

    @Test
    void eksPassesItsClusterNodePodAndAddonRolesAndANodeAccessEntrysPrincipal() {
        String eks = "eks.amazonaws.com";
        assertEquals(List.of(passed("cluster", eks)), PassedRoles.of("eks:CreateCluster",
                json("{\"name\":\"c\",\"roleArn\":\"" + ROLES + "cluster\"}"), LOOKUPS));
        // EKS Auto Mode's node role is the one its EC2 Managed Instances run as, passed to EC2.
        String autoMode = "{\"computeConfig\":{\"enabled\":true,\"nodePools\":[\"general-purpose\"],\"nodeRoleArn\":\""
                + ROLES + "auto-node\"}}";
        assertEquals(List.of(passed("auto-node", EC2), passed("cluster", eks)), PassedRoles.of("eks:CreateCluster",
                json(autoMode.replace("{\"computeConfig\"", "{\"roleArn\":\"" + ROLES + "cluster\",\"computeConfig\"")),
                LOOKUPS));
        assertEquals(List.of(passed("auto-node", EC2)), PassedRoles.of("eks:UpdateClusterConfig", json(autoMode),
                LOOKUPS));
        assertEquals(List.of(passed("node", eks)), PassedRoles.of("eks:CreateNodegroup",
                json("{\"nodeRole\":\"" + ROLES + "node\"}"), LOOKUPS));
        assertEquals(List.of(passed("fargate", eks)), PassedRoles.of("eks:CreateFargateProfile",
                json("{\"podExecutionRoleArn\":\"" + ROLES + "fargate\"}"), LOOKUPS));
        String addon = """
                {"serviceAccountRoleArn":"%1$saddon","podIdentityAssociations":[
                 {"serviceAccount":"a","roleArn":"%1$spod-a"},{"serviceAccount":"b","roleArn":"%1$spod-b"}]}"""
                .formatted(ROLES);
        for (String action : List.of("eks:CreateAddon", "eks:UpdateAddon")) {
            assertEquals(List.of(passed("pod-a", eks), passed("pod-b", eks), passed("addon", eks)),
                    PassedRoles.of(action, json(addon), LOOKUPS));
        }
        // The association's role goes to Pod Identity; its target role is assumed with it, not passed.
        String association = "{\"roleArn\":\"" + ROLES + "pod\",\"targetRoleArn\":\"" + ROLES + "target\"}";
        for (String action : List.of("eks:CreatePodIdentityAssociation", "eks:UpdatePodIdentityAssociation")) {
            assertEquals(List.of(passed("pod", "pods.eks.amazonaws.com")), PassedRoles.of(action, json(association),
                    LOOKUPS));
        }
        // Only a node access entry passes its principal, to EC2.
        for (String type : List.of("EC2_LINUX", "EC2_WINDOWS")) {
            assertEquals(List.of(passed("worker", EC2)), PassedRoles.of("eks:CreateAccessEntry",
                    json("{\"principalArn\":\"" + ROLES + "worker\",\"type\":\"" + type + "\"}"), LOOKUPS));
        }
        assertEquals(List.of(), PassedRoles.of("eks:CreateAccessEntry",
                json("{\"principalArn\":\"" + ROLES + "admin\",\"type\":\"STANDARD\"}"), LOOKUPS));
        assertEquals(List.of(), PassedRoles.of("eks:CreateAccessEntry",
                json("{\"principalArn\":\"" + ROLES + "admin\"}"), LOOKUPS));
    }

    @Test
    void outsideEcsOnlyARoleArnIsPassed() {
        assertEquals(List.of(), PassedRoles.of("states:CreateStateMachine", json("{\"roleArn\":\"sm\"}"), LOOKUPS));
    }

    @Test
    void aStackOperationPassesTheServiceRoleItNames() {
        for (String action : List.of("CreateStack", "UpdateStack", "DeleteStack", "CreateChangeSet",
                "ContinueUpdateRollback")) {
            assertEquals(List.of(passed("stack", CLOUDFORMATION)),
                    PassedRoles.of("cloudformation:" + action, form("RoleARN=" + ROLES + "stack"), LOOKUPS), action);
            assertEquals(List.of(), PassedRoles.of("cloudformation:" + action, form("StackName=s"), LOOKUPS), action);
        }
    }

    @Test
    void aStackSetPassesTheAdministrationRoleItNamesOrTheDefaultOneWhenSelfManaged() {
        PassedRole defaultRole = new PassedRole(DEFAULT_ADMINISTRATION, CLOUDFORMATION);
        assertEquals(List.of(defaultRole), PassedRoles.of("cloudformation:CreateStackSet", form("StackSetName=new"), LOOKUPS));
        assertEquals(List.of(), PassedRoles.of("cloudformation:CreateStackSet",
                form("StackSetName=new&PermissionModel=SERVICE_MANAGED"), LOOKUPS));
        assertEquals(List.of(passed("admin", CLOUDFORMATION)), PassedRoles.of("cloudformation:CreateStackSet",
                form("StackSetName=new&AdministrationRoleARN=" + ROLES + "admin"), LOOKUPS));
        // The execution role is one of the target accounts', "that trusts the administrator account".
        assertEquals(List.of(defaultRole), PassedRoles.of("cloudformation:CreateStackSet",
                form("StackSetName=new&ExecutionRoleName=exec"), LOOKUPS));

        // An update goes by the StackSet's own permission model, which a PermissionModel it names doesn't change.
        assertEquals(List.of(defaultRole), PassedRoles.of("cloudformation:UpdateStackSet", form("StackSetName=own-set"), LOOKUPS));
        assertEquals(List.of(defaultRole), PassedRoles.of("cloudformation:UpdateStackSet",
                form("StackSetName=own-set&PermissionModel=SERVICE_MANAGED"), LOOKUPS));
        assertEquals(List.of(), PassedRoles.of("cloudformation:UpdateStackSet", form("StackSetName=org-set"), LOOKUPS));
        assertEquals(List.of(), PassedRoles.of("cloudformation:UpdateStackSet",
                form("StackSetName=org-set&PermissionModel=SELF_MANAGED"), LOOKUPS));
        assertEquals(List.of(), PassedRoles.of("cloudformation:UpdateStackSet", form("StackSetName=missing"), LOOKUPS));
        assertEquals(List.of(passed("admin", CLOUDFORMATION)), PassedRoles.of("cloudformation:UpdateStackSet",
                form("StackSetName=org-set&AdministrationRoleARN=" + ROLES + "admin"), LOOKUPS));
    }

    @Test
    void aLaunchConfigurationPassesItsInstanceProfilesRolesToEc2ByNameOrArn() {
        assertEquals(List.of(passed("web-instance", EC2)), PassedRoles.of("autoscaling:CreateLaunchConfiguration",
                form("LaunchConfigurationName=c&IamInstanceProfile=web-profile"), LOOKUPS));
        assertEquals(List.of(passed("arn-instance", EC2)), PassedRoles.of("autoscaling:CreateLaunchConfiguration",
                form("LaunchConfigurationName=c&IamInstanceProfile=" + PROFILE_ARN), LOOKUPS));
        assertEquals(List.of(), PassedRoles.of("autoscaling:CreateLaunchConfiguration",
                form("LaunchConfigurationName=c&IamInstanceProfile=missing"), LOOKUPS));
    }

    @Test
    void anEc2RequestPassesTheRolesOfTheInstanceProfileItNamesByNameOrArn() {
        // "Use an instance profile to pass an IAM role to an EC2 instance": the table reads the profile's ARN and
        // name, each looked up on its own.
        assertEquals(List.of(passed("web-instance", EC2)), PassedRoles.of("ec2:RunInstances",
                form("ImageId=ami-1&IamInstanceProfile.Name=web-profile"), LOOKUPS));
        assertEquals(List.of(passed("arn-instance", EC2)), PassedRoles.of("ec2:CreateLaunchTemplate",
                form("LaunchTemplateName=t&LaunchTemplateData.IamInstanceProfile.Arn=" + PROFILE_ARN), LOOKUPS));
        assertEquals(List.of(passed("arn-instance", EC2)), PassedRoles.of("ec2:RequestSpotInstances",
                form("LaunchSpecification.IamInstanceProfile.Arn=" + PROFILE_ARN), LOOKUPS));
        assertEquals(List.of(), PassedRoles.of("ec2:RunInstances",
                form("ImageId=ami-1&IamInstanceProfile.Name=missing"), LOOKUPS));
        // A Spot Fleet request passes its fleet role and the profile of each launch specification.
        assertEquals(List.of(passed("fleet", EC2), passed("web-instance", EC2)), PassedRoles.of("ec2:RequestSpotFleet",
                form("SpotFleetRequestConfig.IamFleetRole=" + ROLES + "fleet"
                        + "&SpotFleetRequestConfig.LaunchSpecifications.1.IamInstanceProfile.Name=web-profile"), LOOKUPS));
    }

    @Test
    void aFlowLogPassesItsDeliveryRoleButNotTheCrossAccountRoleTheDeliveryRoleAssumes() {
        assertEquals(List.of(passed("flow", "vpc-flow-logs.amazonaws.com")), PassedRoles.of("ec2:CreateFlowLogs",
                form("ResourceId.1=vpc-1&DeliverLogsPermissionArn=" + ROLES + "flow&DeliverCrossAccountRole="
                        + "arn:aws:iam::444455556666:role/AWSLogDeliveryFirehoseCrossAccountRole"), LOOKUPS));
    }

    @Test
    void aLaunchConfigurationMadeFromAnInstancePassesTheInstancesProfileUnlessItNamesOne() {
        assertEquals(List.of(passed("arn-instance", EC2)), PassedRoles.of("autoscaling:CreateLaunchConfiguration",
                form("LaunchConfigurationName=c&InstanceId=i-arn"), LOOKUPS));
        assertEquals(List.of(passed("web-instance", EC2)), PassedRoles.of("autoscaling:CreateLaunchConfiguration",
                form("LaunchConfigurationName=c&InstanceId=i-arn&IamInstanceProfile=web-profile"), LOOKUPS));
        assertEquals(List.of(), PassedRoles.of("autoscaling:CreateLaunchConfiguration",
                form("LaunchConfigurationName=c&InstanceId=i-none"), LOOKUPS));
    }

    @Test
    void aGroupPassesTheRolesOfEachLaunchTemplatesInstanceProfileToEc2AtTheVersionItNames() {
        for (String action : List.of("CreateAutoScalingGroup", "UpdateAutoScalingGroup")) {
            assertEquals(List.of(passed("web-instance", EC2)), PassedRoles.of("autoscaling:" + action,
                    form("LaunchTemplate.LaunchTemplateId=lt-web"), LOOKUPS), action);
            assertEquals(List.of(passed("arn-instance", EC2)), PassedRoles.of("autoscaling:" + action,
                    form("LaunchTemplate.LaunchTemplateName=arn-template&LaunchTemplate.Version=2"), LOOKUPS), action);
            // A version whose data names no profile passes nothing, nor does a launch configuration.
            assertEquals(List.of(), PassedRoles.of("autoscaling:" + action,
                    form("LaunchTemplate.LaunchTemplateName=arn-template&LaunchTemplate.Version=1"), LOOKUPS), action);
            assertEquals(List.of(), PassedRoles.of("autoscaling:" + action,
                    form("LaunchConfigurationName=c"), LOOKUPS), action);

            // A mixed instances policy names its template, and each override may name another.
            String mixed = "MixedInstancesPolicy.LaunchTemplate.";
            String policy = mixed + "LaunchTemplateSpecification.LaunchTemplateName=arn-template&"
                    + mixed + "LaunchTemplateSpecification.Version=2&"
                    + mixed + "Overrides.member.1.InstanceType=t3.micro&"
                    + mixed + "Overrides.member.2.LaunchTemplateSpecification.LaunchTemplateId=lt-web";
            assertEquals(List.of(passed("arn-instance", EC2), passed("web-instance", EC2)),
                    PassedRoles.of("autoscaling:" + action, form(policy), LOOKUPS), action);
        }
    }

    @Test
    void aGroupPassesAServiceLinkedRoleOtherThanTheDefaultAndItsHooksRolesToAutoScaling() {
        String serviceLinked = "aws-service-role/autoscaling.amazonaws.com/AWSServiceRoleForAutoScaling";
        assertEquals(List.of(passed(serviceLinked + "_custom", AUTOSCALING)),
                PassedRoles.of("autoscaling:UpdateAutoScalingGroup",
                        form("ServiceLinkedRoleARN=" + ROLES + serviceLinked + "_custom"), LOOKUPS));
        assertEquals(List.of(), PassedRoles.of("autoscaling:UpdateAutoScalingGroup",
                form("ServiceLinkedRoleARN=" + ROLES + serviceLinked), LOOKUPS));
        // Only the default under the service-linked path: a role of its name under another path is passed.
        assertEquals(List.of(passed("custom/AWSServiceRoleForAutoScaling", AUTOSCALING)),
                PassedRoles.of("autoscaling:UpdateAutoScalingGroup",
                        form("ServiceLinkedRoleARN=" + ROLES + "custom/AWSServiceRoleForAutoScaling"), LOOKUPS));

        // Every hook naming a role is read, one numbered past a gap too, in the table's order of the members.
        String hooks = "LifecycleHookSpecificationList.member.";
        assertEquals(List.of(passed("web-instance", EC2), passed("hook", AUTOSCALING), passed("other-hook", AUTOSCALING),
                        passed("after-a-gap", AUTOSCALING), passed(serviceLinked + "_custom", AUTOSCALING)),
                PassedRoles.of("autoscaling:CreateAutoScalingGroup", form("LaunchTemplate.LaunchTemplateId=lt-web"
                        + "&ServiceLinkedRoleARN=" + ROLES + serviceLinked + "_custom"
                        + "&" + hooks + "1.RoleARN=" + ROLES + "hook&" + hooks + "2.LifecycleHookName=no-role"
                        + "&" + hooks + "3.RoleARN=" + ROLES + "other-hook"
                        + "&" + hooks + "5.RoleARN=" + ROLES + "after-a-gap"), LOOKUPS));
    }

    @Test
    void anInstanceRefreshPassesTheRolesOfTheTemplateItsGroupLaunchesFromOnceTheDesiredConfigurationApplies() {
        // The desired configuration goes to the group's own lookup as given, a version alone or a template alone.
        assertEquals(List.of(passed("web-instance", EC2)), PassedRoles.of("autoscaling:StartInstanceRefresh",
                form("AutoScalingGroupName=g&DesiredConfiguration.LaunchTemplate.Version=2"), LOOKUPS));
        assertEquals(List.of(passed("arn-instance", EC2)), PassedRoles.of("autoscaling:StartInstanceRefresh",
                form("AutoScalingGroupName=g&DesiredConfiguration.LaunchTemplate.LaunchTemplateName=arn-template"),
                LOOKUPS));
        String desired = "DesiredConfiguration.MixedInstancesPolicy.LaunchTemplate.LaunchTemplateSpecification.";
        assertEquals(List.of(passed("arn-instance", EC2)), PassedRoles.of("autoscaling:StartInstanceRefresh",
                form("AutoScalingGroupName=g&" + desired + "LaunchTemplateName=arn-template&" + desired + "Version=2"),
                LOOKUPS));
        // Without a desired configuration the refresh uses the group's own template, checked when the group named it.
        assertEquals(List.of(), PassedRoles.of("autoscaling:StartInstanceRefresh",
                form("AutoScalingGroupName=g"), LOOKUPS));
    }

    @Test
    void aLifecycleHookAndAScalableTargetPassTheRoleTheyName() {
        assertEquals(List.of(passed("hook", AUTOSCALING)), PassedRoles.of("autoscaling:PutLifecycleHook",
                form("AutoScalingGroupName=g&LifecycleHookName=h&RoleARN=" + ROLES + "hook"), LOOKUPS));
        assertEquals(List.of(), PassedRoles.of("autoscaling:PutLifecycleHook",
                form("AutoScalingGroupName=g&LifecycleHookName=h"), LOOKUPS));
        assertEquals(List.of(passed("scaling", "application-autoscaling.amazonaws.com")),
                PassedRoles.of("application-autoscaling:RegisterScalableTarget",
                        json("{\"ServiceNamespace\":\"ecs\",\"RoleARN\":\"" + ROLES + "scaling\"}"), LOOKUPS));
        assertEquals(List.of(), PassedRoles.of("application-autoscaling:RegisterScalableTarget",
                json("{\"ServiceNamespace\":\"ecs\"}"), LOOKUPS));
    }

    @Test
    void aRoleAddedToAnInstanceProfileIsPassedToEc2AsTheArnIamHoldsItUnder() {
        assertEquals(List.of(new PassedRole(ROLES + "app/app-role", EC2)), PassedRoles.of(
                "iam:AddRoleToInstanceProfile", form("InstanceProfileName=p&RoleName=app-role"), LOOKUPS));
        // A role IAM does not hold is checked as the one its name gives.
        assertEquals(List.of(passed("gone", EC2)), PassedRoles.of("iam:AddRoleToInstanceProfile",
                form("InstanceProfileName=p&RoleName=gone"), LOOKUPS));
        assertEquals(List.of(), PassedRoles.of("iam:AddRoleToInstanceProfile", form("InstanceProfileName=p"), LOOKUPS));
    }

    @Test
    void aRedshiftClusterPassesTheRolesItAssociatesToRedshift() {
        String redshift = "redshift.amazonaws.com";
        // Every list form the Redshift handler reads; the default names a role the cluster holds and passes nothing,
        // and a system-defined role is a database role, no IAM role.
        assertEquals(List.of(passed("copy", redshift), passed("unload", redshift), passed("spectrum", redshift)),
                PassedRoles.of("redshift:CreateCluster", form("ClusterIdentifier=c&IamRoles.IamRoleArn.1=" + ROLES
                        + "copy&IamRoles.member.2=" + ROLES + "unload&IamRoles.5=" + ROLES + "spectrum"
                        + "&DefaultIamRoleArn=" + ROLES + "copy&IamRolesExtra.1=" + ROLES + "other"
                        + "&IdentityConfiguration.SystemRolesFederation.Roles.SystemRoleName.1=sys:dba"), LOOKUPS));
        assertEquals(List.of(passed("copy", redshift)), PassedRoles.of("redshift:RestoreFromClusterSnapshot",
                form("ClusterIdentifier=c&SnapshotIdentifier=s&IamRoles.IamRoleArn.1=" + ROLES + "copy"), LOOKUPS));
        // Removing a role, or setting one the cluster holds as the default, passes nothing.
        assertEquals(List.of(passed("added", redshift)), PassedRoles.of("redshift:ModifyClusterIamRoles",
                form("ClusterIdentifier=c&AddIamRoles.IamRoleArn.1=" + ROLES + "added&RemoveIamRoles.IamRoleArn.1="
                        + ROLES + "removed&DefaultIamRoleArn=" + ROLES + "kept"), LOOKUPS));
        assertEquals(List.of(), PassedRoles.of("redshift:CreateCluster", form("ClusterIdentifier=c"), LOOKUPS));
    }

    @Test
    void aRedshiftServerlessNamespaceAndScheduledActionPassTheirRolesToRedshiftServerless() {
        String serverless = "redshift-serverless.amazonaws.com";
        for (String action : new String[] {"redshift-serverless:CreateNamespace",
                "redshift-serverless:UpdateNamespace"}) {
            assertEquals(List.of(passed("copy", serverless), passed("unload", serverless)), PassedRoles.of(action,
                    json("{\"namespaceName\":\"n\",\"iamRoles\":[\"" + ROLES + "copy\",\"" + ROLES + "unload\"],"
                            + "\"defaultIamRoleArn\":\"" + ROLES + "copy\"}"), LOOKUPS), action);
            // Floci keeps a default the namespace's roles do not hold, so that one is passed too, in the table's
            // member order; a default they hold is passed once, and a system-defined role is no IAM role.
            assertEquals(List.of(passed("other", serverless), passed("copy", serverless)), PassedRoles.of(action,
                    json("{\"namespaceName\":\"n\",\"iamRoles\":[\"" + ROLES + "copy\"],"
                            + "\"defaultIamRoleArn\":\"" + ROLES + "other\",\"identityConfiguration\":"
                            + "{\"systemRolesFederation\":{\"roles\":[\"sys:dba\"]}}}"), LOOKUPS), action);
            assertEquals(List.of(passed("other", serverless)), PassedRoles.of(action,
                    json("{\"namespaceName\":\"n\",\"defaultIamRoleArn\":\"" + ROLES + "other\"}"), LOOKUPS), action);
            assertEquals(List.of(), PassedRoles.of(action, json("{\"namespaceName\":\"n\"}"), LOOKUPS), action);
        }
        for (String action : new String[] {"redshift-serverless:CreateScheduledAction",
                "redshift-serverless:UpdateScheduledAction"}) {
            assertEquals(List.of(passed("snapshots", serverless)), PassedRoles.of(action,
                    json("{\"scheduledActionName\":\"a\",\"roleArn\":\"" + ROLES + "snapshots\"}"), LOOKUPS), action);
        }
    }

    @Test
    void rdsPassesEachRoleARequestNamesForAnInstanceOrClusterToRds() {
        for (String action : new String[] {"rds:AddRoleToDBCluster", "rds:AddRoleToDBInstance",
                "rds:RemoveRoleFromDBCluster", "rds:RemoveRoleFromDBInstance", "rds:CreateDBProxy", "rds:ModifyDBProxy"}) {
            assertEquals(List.of(passed("feature", RDS)), PassedRoles.of(action,
                    form("DBInstanceIdentifier=d&RoleArn=" + ROLES + "feature&FeatureName=s3Import"), LOOKUPS), action);
        }
        assertEquals(List.of(passed("export", RDS)), PassedRoles.of("rds:StartExportTask",
                form("ExportTaskIdentifier=e&IamRoleArn=" + ROLES + "export"), LOOKUPS));
        // The API reference describes IamRoleArn as "The name of the IAM role to use for writing to the Amazon S3
        // bucket", so a name is the role IAM holds under it.
        assertEquals(List.of(new PassedRole(ROLES + "app/app-role", RDS)), PassedRoles.of("rds:StartExportTask",
                form("ExportTaskIdentifier=e&IamRoleArn=app-role"), LOOKUPS));
        // The directory role is named without its path, so it is checked on the ARN IAM holds it under.
        assertEquals(List.of(new PassedRole(ROLES + "app/app-role", RDS), passed("monitoring", RDS)),
                PassedRoles.of("rds:CreateDBInstance", form("DBInstanceIdentifier=d&DomainIAMRoleName=app-role"
                        + "&MonitoringRoleArn=" + ROLES + "monitoring"), LOOKUPS));
        assertEquals(List.of(passed("gone", RDS)), PassedRoles.of("rds:ModifyDBCluster",
                form("DBClusterIdentifier=c&DomainIAMRoleName=gone"), LOOKUPS));
        // A cluster's associated roles at any index, in either list form; a restore of an instance takes no
        // monitoring role, and a modify of a cluster no associated roles. The reference also lists rds-preview, the
        // Database Preview environment's service, which a request Floci serves passes none to.
        assertEquals(List.of(passed("s3", RDS), passed("lambda", RDS), passed("monitoring", RDS)),
                PassedRoles.of("rds:RestoreDBClusterToPointInTime", form("DBClusterIdentifier=c&MonitoringRoleArn="
                        + ROLES + "monitoring&AssociatedRoles.DBClusterAssociatedRole.1.RoleArn=" + ROLES
                        + "s3&AssociatedRoles.member.3.RoleArn=" + ROLES + "lambda"), LOOKUPS));
        assertEquals(List.of(passed("gone", RDS)), PassedRoles.of("rds:RestoreDBInstanceFromDBSnapshot",
                form("DBInstanceIdentifier=d&DomainIAMRoleName=gone&MonitoringRoleArn=" + ROLES + "monitoring"), LOOKUPS));
        assertEquals(List.of(), PassedRoles.of("rds:ModifyDBCluster",
                form("DBClusterIdentifier=c&AssociatedRoles.member.1.RoleArn=" + ROLES + "s3"), LOOKUPS));
        assertEquals(List.of(), PassedRoles.of("rds:CreateDBCluster", form("DBClusterIdentifier=c"), LOOKUPS));
    }

    @Test
    void anOptionGroupPassesTheRoleEachOptionTakesInItsIamRoleSettingToRds() {
        String audit = "OptionsToInclude.OptionConfiguration.1.OptionSettings.OptionSetting.";
        String backup = "OptionsToInclude.member.2.OptionSettings.member.";
        // Each setting named IAM_ROLE_ARN passes its value, in either list form, one after a gap included; a setting of
        // another name passes nothing.
        assertEquals(List.of(passed("audit", RDS), passed("after-gap", RDS), passed("backup", RDS)),
                PassedRoles.of("rds:ModifyOptionGroup", form("OptionGroupName=g&"
                        + "OptionsToInclude.OptionConfiguration.1.OptionName=SQLSERVER_AUDIT&"
                        + audit + "1.Name=S3_BUCKET_ARN&" + audit + "1.Value=" + ROLES + "bucket&"
                        + audit + "2.Name=IAM_ROLE_ARN&" + audit + "2.Value=" + ROLES + "audit&"
                        + audit + "4.Name=IAM_ROLE_ARN&" + audit + "4.Value=" + ROLES + "after-gap&"
                        + "OptionsToInclude.member.2.OptionName=SQLSERVER_BACKUP_RESTORE&"
                        + backup + "1.Name=IAM_ROLE_ARN&" + backup + "1.Value=" + ROLES + "backup"), LOOKUPS));
        assertEquals(List.of(passed("audit", RDS)), PassedRoles.of("rds:ModifyOptionGroup", json("{\"OptionGroupName\":"
                + "\"g\",\"OptionsToInclude\":[{\"OptionName\":\"SQLSERVER_AUDIT\",\"OptionSettings\":[{\"Name\":"
                + "\"S3_BUCKET_ARN\",\"Value\":\"" + ROLES + "bucket\"},{\"Name\":\"IAM_ROLE_ARN\",\"Value\":\"" + ROLES
                + "audit\"}]}]}"), LOOKUPS));
    }

    @Test
    void dmsPassesItsEndpointsAndReplicationInstancesRolesToDms() {
        String endpoint = """
                {"EndpointIdentifier":"e","ServiceAccessRoleArn":"%1$saccess",
                 "S3Settings":{"ServiceAccessRoleArn":"%1$ss3","BucketName":"b"},
                 "PostgreSQLSettings":{"SecretsManagerAccessRoleArn":"%1$ssecrets"},
                 "OracleSettings":{"SecretsManagerOracleAsmAccessRoleArn":"%1$sasm"},
                 "Tags":[{"Key":"ServiceAccessRoleArn","Value":"%1$stag"}],
                 "FooSettings":{"ServiceAccessRoleArn":"%1$sunknown-structure"},
                 "KafkaSettings":{"ServiceAccessRoleArn":"%1$sno-role-member"},
                 "DynamoDbSettings":{"SecretsManagerAccessRoleArn":"%1$snot-its-member"}}""".formatted(ROLES);
        // Only the role members the DMS model gives each settings structure, in the table's member order.
        for (String action : new String[] {"dms:CreateEndpoint", "dms:ModifyEndpoint"}) {
            assertEquals(List.of(passed("asm", DMS), passed("secrets", DMS), passed("s3", DMS), passed("access", DMS)),
                    PassedRoles.of(action, json(endpoint), LOOKUPS), action);
        }
        for (String action : new String[] {"dms:CreateReplicationInstance", "dms:ModifyReplicationInstance"}) {
            assertEquals(List.of(passed("key-cache", DMS)), PassedRoles.of(action, json(
                    "{\"KerberosAuthenticationSettings\":{\"KeyCacheSecretIamArn\":\"" + ROLES + "key-cache\"}}"),
                    LOOKUPS), action);
        }
    }

    @Test
    void ssmPassesAnAssociationsDispatchRoleAndACommandsNotificationRoleToSsm() {
        String ssm = "ssm.amazonaws.com";
        // An Automation runbook's assume role is a parameter the runbook names, and a target location's
        // execution role is one in each target account: neither is read.
        String association = "{\"Name\":\"doc\",\"AssociationDispatchAssumeRole\":\"" + ROLES + "dispatch\","
                + "\"Parameters\":{\"AutomationAssumeRole\":[\"" + ROLES + "automation\"]},"
                + "\"TargetLocations\":[{\"ExecutionRoleName\":\"execution\"}]}";
        for (String action : new String[] {"ssm:CreateAssociation", "ssm:UpdateAssociation"}) {
            assertEquals(List.of(passed("dispatch", ssm)), PassedRoles.of(action, json(association), LOOKUPS), action);
            assertEquals(List.of(), PassedRoles.of(action, json("{\"Name\":\"doc\"}"), LOOKUPS), action);
        }
        assertEquals(List.of(passed("notifications", ssm)), PassedRoles.of("ssm:SendCommand",
                json("{\"DocumentName\":\"AWS-RunShellScript\",\"ServiceRoleArn\":\"" + ROLES + "notifications\","
                        + "\"NotificationConfig\":{\"NotificationArn\":\"arn:aws:sns:us-east-1:111122223333:t\"}}"),
                LOOKUPS));
        // A document's request names no role.
        assertEquals(List.of(), PassedRoles.of("ssm:CreateDocument",
                json("{\"Name\":\"d\",\"Content\":\"{\\\"assumeRole\\\":\\\"" + ROLES + "runbook\\\"}\"}"), LOOKUPS));
        // The Default Host Management Configuration's setting names its role by name, whether the request gives the
        // setting by its id or its ARN; another setting's value names none.
        String role = "service-role/AWSSystemsManagerDefaultEC2InstanceManagementRole";
        for (String setting : List.of("/ssm/managed-instance/default-ec2-instance-management-role",
                "arn:aws:ssm:us-east-1:111122223333:servicesetting/ssm/managed-instance/"
                        + "default-ec2-instance-management-role")) {
            assertEquals(List.of(passed(role, ssm)), PassedRoles.of("ssm:UpdateServiceSetting",
                    json("{\"SettingId\":\"" + setting + "\",\"SettingValue\":\"" + role + "\"}"), LOOKUPS), setting);
        }
        assertEquals(List.of(), PassedRoles.of("ssm:UpdateServiceSetting",
                json("{\"SettingId\":\"/ssm/managed-instance/activation-tier\",\"SettingValue\":\"advanced\"}"),
                LOOKUPS));
        assertEquals(List.of(), PassedRoles.of("ssm:UpdateServiceSetting",
                json("{\"SettingId\":\"arn:aws:ssm:us-east-1:111122223333:servicesetting/ssm/managed-instance/"
                        + "activation-tier\",\"SettingValue\":\"advanced\"}"), LOOKUPS));
    }

    @Test
    void serviceCatalogPassesTheLaunchRoleAConstraintAnActionOrAProvisionedProductNames() {
        String catalog = "servicecatalog.amazonaws.com";
        assertEquals(List.of(passed("launch", catalog)), PassedRoles.of("servicecatalog:CreateConstraint",
                json(constraint("LAUNCH", "{\\\"RoleArn\\\":\\\"" + ROLES + "launch\\\"}")), LOOKUPS));
        // A local role name carries no path: the ARN IAM holds the role under, or else the one the name gives.
        assertEquals(List.of(new PassedRole(ROLES + "app/app-role", catalog)), PassedRoles.of(
                "servicecatalog:CreateConstraint",
                json(constraint("LAUNCH", "{\\\"LocalRoleName\\\":\\\"app-role\\\"}")), LOOKUPS));
        assertEquals(List.of(passed("gone", catalog)), PassedRoles.of("servicecatalog:CreateConstraint",
                json(constraint("LAUNCH", "{\\\"LocalRoleName\\\":\\\"gone\\\"}")), LOOKUPS));
        // Only a launch constraint names a launch role, and only in a JSON document.
        assertEquals(List.of(), PassedRoles.of("servicecatalog:CreateConstraint",
                json(constraint("NOTIFICATION", "{\\\"RoleArn\\\":\\\"" + ROLES + "launch\\\"}")), LOOKUPS));
        assertEquals(List.of(), PassedRoles.of("servicecatalog:CreateConstraint",
                json(constraint("LAUNCH", "RoleArn=" + ROLES + "launch")), LOOKUPS));
        // Floci keeps a constraint's type as given, so a launch constraint is one in any case.
        assertEquals(List.of(passed("launch", catalog)), PassedRoles.of("servicecatalog:CreateConstraint",
                json(constraint("launch", "{\\\"RoleArn\\\":\\\"" + ROLES + "launch\\\"}")), LOOKUPS));

        // An update names no type, so it goes by the constraint's own: both keys, by ARN and by name.
        String parameters = "\"Parameters\":\"{\\\"RoleArn\\\":\\\"" + ROLES + "launch\\\"}\"";
        assertEquals(List.of(passed("launch", catalog)), PassedRoles.of("servicecatalog:UpdateConstraint",
                json("{\"Id\":\"cons-launch\"," + parameters + "}"), LOOKUPS));
        assertEquals(List.of(new PassedRole(ROLES + "app/app-role", catalog), passed("launch", catalog)),
                PassedRoles.of("servicecatalog:UpdateConstraint", json("{\"Id\":\"cons-launch\",\"Parameters\":\"{"
                        + "\\\"RoleArn\\\":\\\"" + ROLES + "launch\\\",\\\"LocalRoleName\\\":\\\"app-role\\\"}\"}"),
                        LOOKUPS));
        assertEquals(List.of(passed("launch", catalog)), PassedRoles.of("servicecatalog:UpdateConstraint",
                json("{\"Id\":\"cons-lowercase\"," + parameters + "}"), LOOKUPS));
        assertEquals(List.of(), PassedRoles.of("servicecatalog:UpdateConstraint",
                json("{\"Id\":\"cons-notify\"," + parameters + "}"), LOOKUPS));
        assertEquals(List.of(), PassedRoles.of("servicecatalog:UpdateConstraint",
                json("{\"Id\":\"cons-missing\"," + parameters + "}"), LOOKUPS));

        for (String action : new String[] {"servicecatalog:CreateServiceAction", "servicecatalog:UpdateServiceAction"}) {
            assertEquals(List.of(passed("action", catalog)), PassedRoles.of(action,
                    json("{\"Definition\":{\"Name\":\"AWS-RestartEC2Instance\",\"AssumeRole\":\"" + ROLES
                            + "action\"}}"), LOOKUPS), action);
            // LAUNCH_ROLE reuses the provisioned product's launch role, which passes nothing new.
            assertEquals(List.of(), PassedRoles.of(action,
                    json("{\"Definition\":{\"AssumeRole\":\"LAUNCH_ROLE\"}}"), LOOKUPS), action);
        }
        assertEquals(List.of(passed("launch", catalog)), PassedRoles.of(
                "servicecatalog:UpdateProvisionedProductProperties",
                json("{\"ProvisionedProductProperties\":{\"LAUNCH_ROLE\":\"" + ROLES + "launch\","
                        + "\"OWNER\":\"" + ROLES + "owner\"}}"), LOOKUPS));
    }

    @Test
    void secretsManagerBudgetsAndSwfPassTheRolesTheirRequestsName() {
        assertEquals(List.of(passed("rotation", "secretsmanager.amazonaws.com")), PassedRoles.of(
                "secretsmanager:RotateSecret", json("{\"SecretId\":\"s\",\"ExternalSecretRotationRoleArn\":\""
                        + ROLES + "rotation\",\"RotationLambdaARN\":\"arn:aws:lambda:us-east-1:111122223333:"
                        + "function:rotate\"}"), LOOKUPS));
        // The roles an IAM budget action attaches its policy to are what it acts on, not roles it passes.
        String budgetAction = "{\"ExecutionRoleArn\":\"" + ROLES + "execution\",\"Definition\":{\"IamActionDefinition\":"
                + "{\"PolicyArn\":\"arn:aws:iam::111122223333:policy/deny\",\"Roles\":[\"" + ROLES + "target\"]}}}";
        for (String action : new String[] {"budgets:CreateBudgetAction", "budgets:UpdateBudgetAction"}) {
            assertEquals(List.of(passed("execution", "budgets.amazonaws.com")),
                    PassedRoles.of(action, json(budgetAction), LOOKUPS), action);
        }

        String swf = "swf.amazonaws.com";
        assertEquals(List.of(passed("default", swf)), PassedRoles.of("swf:RegisterWorkflowType",
                json("{\"name\":\"w\",\"defaultLambdaRole\":\"" + ROLES + "default\"}"), LOOKUPS));
        assertEquals(List.of(passed("execution", swf)), PassedRoles.of("swf:StartWorkflowExecution",
                json("{\"workflowId\":\"w\",\"lambdaRole\":\"" + ROLES + "execution\"}"), LOOKUPS));
        // Each decision's attributes are read wherever the request gives them, even beside a decision of another type.
        assertEquals(List.of(passed("next", swf), passed("beside", swf), passed("child", swf)), PassedRoles.of(
                "swf:RespondDecisionTaskCompleted", json("{\"taskToken\":\"t\",\"decisions\":["
                        + "{\"decisionType\":\"ContinueAsNewWorkflowExecution\","
                        + "\"continueAsNewWorkflowExecutionDecisionAttributes\":{\"lambdaRole\":\"" + ROLES + "next\"}},"
                        + "{\"decisionType\":\"ScheduleLambdaFunction\","
                        + "\"scheduleLambdaFunctionDecisionAttributes\":{\"id\":\"f\",\"name\":\"f\"}},"
                        + "{\"decisionType\":\"StartChildWorkflowExecution\","
                        + "\"startChildWorkflowExecutionDecisionAttributes\":{\"lambdaRole\":\"" + ROLES + "child\"},"
                        + "\"continueAsNewWorkflowExecutionDecisionAttributes\":{\"lambdaRole\":\"" + ROLES + "beside\"}}]}"),
                LOOKUPS));
    }

    @Test
    void snsPassesTheRolesItsAttributesNameToSns() {
        String sns = "sns.amazonaws.com";
        // Every entry whose key is a role attribute is read, wherever it sits and however often its key comes, in the
        // table's order of the attributes.
        assertEquals(List.of(passed("after-gap", sns), passed("first", sns), passed("lambda-success", sns),
                passed("sqs-failure", sns)), PassedRoles.of("sns:CreateTopic",
                form("Name=t&Attributes.entry.1.key=LambdaSuccessFeedbackRoleArn&Attributes.entry.1.value=" + ROLES
                        + "first&Attributes.entry.2.key=DisplayName&Attributes.entry.2.value=" + ROLES + "display"
                        + "&Attributes.entry.3.key=SQSFailureFeedbackRoleArn&Attributes.entry.3.value=" + ROLES
                        + "sqs-failure&Attributes.entry.4.key=LambdaSuccessFeedbackRoleArn&Attributes.entry.4.value="
                        + ROLES + "lambda-success&Attributes.entry.6.key=HTTPSuccessFeedbackRoleArn"
                        + "&Attributes.entry.6.value=" + ROLES + "after-gap"), LOOKUPS));
        assertEquals(List.of(passed("firehose", sns)), PassedRoles.of("sns:CreateTopic",
                json("{\"Name\":\"t\",\"Attributes\":{\"FirehoseFailureFeedbackRoleArn\":\"" + ROLES
                        + "firehose\",\"Policy\":\"{}\"}}"), LOOKUPS));
        assertEquals(List.of(passed("http", sns)), PassedRoles.of("sns:SetTopicAttributes",
                form("TopicArn=t&AttributeName=HTTPSuccessFeedbackRoleArn&AttributeValue=" + ROLES + "http"), LOOKUPS));
        assertEquals(List.of(), PassedRoles.of("sns:SetTopicAttributes",
                form("TopicArn=t&AttributeName=DisplayName&AttributeValue=" + ROLES + "http"), LOOKUPS));
        // A role attribute with no value names no role; SNS answers the request.
        assertEquals(List.of(), PassedRoles.of("sns:SetTopicAttributes",
                form("TopicArn=t&AttributeName=HTTPSuccessFeedbackRoleArn"), LOOKUPS));
        assertEquals(List.of(), PassedRoles.of("sns:SetTopicAttributes",
                json("{\"TopicArn\":\"t\",\"AttributeName\":\"HTTPSuccessFeedbackRoleArn\"}"), LOOKUPS));
        assertEquals(List.of(), PassedRoles.of("sns:SetSubscriptionAttributes",
                form("SubscriptionArn=s&AttributeName=SubscriptionRoleArn"), LOOKUPS));
        assertEquals(List.of(), PassedRoles.of("sns:SetSubscriptionAttributes",
                json("{\"SubscriptionArn\":\"s\",\"AttributeName\":\"SubscriptionRoleArn\",\"AttributeValue\":null}"),
                LOOKUPS));
        // A subscription's role is its own attribute, not a topic's.
        assertEquals(List.of(passed("subscription", sns)), PassedRoles.of("sns:Subscribe",
                form("TopicArn=t&Protocol=firehose&Attributes.entry.1.key=SubscriptionRoleArn&Attributes.entry.1.value="
                        + ROLES + "subscription"), LOOKUPS));
        assertEquals(List.of(), PassedRoles.of("sns:Subscribe",
                form("TopicArn=t&Attributes.entry.1.key=LambdaSuccessFeedbackRoleArn&Attributes.entry.1.value="
                        + ROLES + "topic"), LOOKUPS));
        assertEquals(List.of(passed("subscription", sns)), PassedRoles.of("sns:SetSubscriptionAttributes",
                json("{\"SubscriptionArn\":\"s\",\"AttributeName\":\"SubscriptionRoleArn\",\"AttributeValue\":\""
                        + ROLES + "subscription\"}"), LOOKUPS));
        for (String action : new String[] {"sns:CreatePlatformApplication", "sns:SetPlatformApplicationAttributes"}) {
            assertEquals(List.of(passed("platform", sns)), PassedRoles.of(action,
                    form("Name=a&Attributes.entry.1.key=FailureFeedbackRoleArn&Attributes.entry.1.value=" + ROLES
                            + "platform"), LOOKUPS), action);
        }
        assertEquals(List.of(passed("sms", sns)), PassedRoles.of("sns:SetSMSAttributes",
                form("attributes.entry.1.key=DeliveryStatusIAMRole&attributes.entry.1.value=" + ROLES + "sms"), LOOKUPS));
    }

    @Test
    void aLogsSubscriptionFilterPolicyPassesTheRoleItsDocumentNamesToLogs() {
        String document = "\"{\\\"DestinationArn\\\":\\\"arn:aws:kinesis:us-east-1:111122223333:stream/s\\\","
                + "\\\"RoleArn\\\":\\\"" + ROLES + "delivery\\\"}\"";
        assertEquals(List.of(passed("delivery", "logs.amazonaws.com")), PassedRoles.of("logs:PutAccountPolicy",
                json("{\"policyName\":\"p\",\"policyType\":\"SUBSCRIPTION_FILTER_POLICY\",\"policyDocument\":"
                        + document + "}"), LOOKUPS));
        // Another type of policy names no role, and a document that is not JSON names none either.
        assertEquals(List.of(), PassedRoles.of("logs:PutAccountPolicy",
                json("{\"policyName\":\"p\",\"policyType\":\"FIELD_INDEX_POLICY\",\"policyDocument\":"
                        + document + "}"), LOOKUPS));
        assertEquals(List.of(), PassedRoles.of("logs:PutAccountPolicy",
                json("{\"policyName\":\"p\",\"policyType\":\"SUBSCRIPTION_FILTER_POLICY\",\"policyDocument\":"
                        + "\"RoleArn=" + ROLES + "delivery\"}"), LOOKUPS));
    }

    @Test
    void aMarketplaceChangeAddingDeliveryOptionsPassesEachAmiSourceRoleItsDetailsName() {
        // A single-AMI product's new version names the role AWS Marketplace reads each AMI with, whether the change
        // gives its details as a JSON value or as a string, and a template's AMI sources do too.
        String details = "{\"DeliveryOptions\":[{\"Details\":{\"AmiDeliveryOptionDetails\":{\"AmiSource\":{"
                + "\"AmiId\":\"ami-1234567890abcdef\",\"AccessRoleArn\":\"" + ROLES + "ingestion\"}}}},"
                + "{\"Details\":{\"DeploymentTemplateDeliveryOptionDetails\":{\"TemplateSources\":[{"
                + "\"ParameterName\":\"MyAmiParam\",\"AmiSource\":{\"AccessRoleArn\":\"" + ROLES
                + "template\"}}]}}}]}";
        List<PassedRole> passed = List.of(passed("ingestion", "assets.marketplace.amazonaws.com"),
                passed("template", "assets.marketplace.amazonaws.com"));
        assertEquals(passed, PassedRoles.of("aws-marketplace:StartChangeSet", json("{\"Catalog\":\"AWSMarketplace\","
                + "\"ChangeSet\":[{\"ChangeType\":\"AddDeliveryOptions\",\"DetailsDocument\":" + details + "}]}"),
                LOOKUPS));
        assertEquals(passed, PassedRoles.of("aws-marketplace:StartChangeSet", json("{\"Catalog\":\"AWSMarketplace\","
                + "\"ChangeSet\":[{\"ChangeType\":\"AddDeliveryOptions\",\"Details\":"
                + "\"" + details.replace("\"", "\\\"") + "\"}]}"), LOOKUPS));
        // Another change type adds no AMI, so its details name no role.
        assertEquals(List.of(), PassedRoles.of("aws-marketplace:StartChangeSet", json("{\"Catalog\":\"AWSMarketplace\","
                + "\"ChangeSet\":[{\"ChangeType\":\"UpdateDeliveryOptions\",\"DetailsDocument\":" + details
                + "}]}"), LOOKUPS));
    }

    @Test
    void theTableReadsARoleInAQueryListAByNameMemberAMapAndOneWithNoNamedService() {
        // SES's receipt rule actions in either list form the Query protocol sends.
        assertEquals(List.of(passed("connect", "ses.amazonaws.com"), passed("s3", "ses.amazonaws.com")),
                PassedRoles.of("ses:CreateReceiptRule", form("RuleSetName=r&Rule.Name=n"
                        + "&Rule.Actions.member.1.S3Action.IamRoleArn=" + ROLES + "s3"
                        + "&Rule.Actions.2.ConnectAction.IAMRoleARN=" + ROLES + "connect"), LOOKUPS));
        // Glue takes a job's role by name, which is the role IAM holds under it, path included.
        assertEquals(List.of(new PassedRole(ROLES + "app/app-role", "glue.amazonaws.com")),
                PassedRoles.of("glue:CreateJob", json("{\"Name\":\"j\",\"Role\":\"app-role\"}"), LOOKUPS));
        assertEquals(List.of(passed("gone", "glue.amazonaws.com")),
                PassedRoles.of("glue:CreateJob", json("{\"Name\":\"j\",\"Role\":\"gone\"}"), LOOKUPS));
        // An identity pool's roles are the values of a map, each passed to Cognito Identity.
        assertEquals(List.of(passed("authenticated", "cognito-identity.amazonaws.com")), PassedRoles.of(
                "cognito-identity:SetIdentityPoolRoles", json("{\"IdentityPoolId\":\"p\",\"Roles\":{\"authenticated\":\""
                        + ROLES + "authenticated\"}}"), LOOKUPS));
        // A member taking only an ARN passes nothing for a name.
        assertEquals(List.of(), PassedRoles.of("codebuild:CreateProject",
                json("{\"name\":\"p\",\"serviceRole\":\"app-role\"}"), LOOKUPS));
        // An AppConfig extension's actions are a map of lists: the role of each action under each action point.
        assertEquals(List.of(passed("first", "appconfig.amazonaws.com"), passed("second", "appconfig.amazonaws.com"),
                passed("third", "appconfig.amazonaws.com")), PassedRoles.of("appconfig:CreateExtension", json("""
                {"Name":"e","Actions":{"ON_DEPLOYMENT_START":[{"RoleArn":"%1$sfirst"},{"RoleArn":"%1$ssecond"}],
                 "ON_DEPLOYMENT_COMPLETE":[{"RoleArn":"%1$sthird"}],"ON_DEPLOYMENT_BAKING":[]}}""".formatted(ROLES)),
                LOOKUPS));
    }

    @Test
    void anEmrClusterPassesItsInstanceProfilesRolesToEc2AndItsRolesByNameToTheirServices() throws Exception {
        // JobFlowRole names an instance profile, whose roles go to EC2; the service role, given by its name, to EMR, and
        // the automatic scaling role to Application Auto Scaling. The steps' runtime role is not passed.
        String request = """
                {"Name":"c","ServiceRole":"app-role","JobFlowRole":"web-profile","AutoScalingRole":"%1$sscaling",
                 "StepExecutionRoleArn":"%1$sruntime"}""".formatted(ROLES);
        assertEquals(List.of(passed("scaling", "application-autoscaling.amazonaws.com"), passed("web-instance", EC2),
                new PassedRole(ROLES + "app/app-role", "elasticmapreduce.amazonaws.com")),
                PassedRoles.of("elasticmapreduce:RunJobFlow", json(request), LOOKUPS));
        // A profile named by its ARN passes its roles too, and one that does not exist passes none.
        assertEquals(List.of(passed("arn-instance", EC2)), PassedRoles.of("elasticmapreduce:RunJobFlow",
                json("{\"JobFlowRole\":\"" + PROFILE_ARN + "\"}"), LOOKUPS));
        assertEquals(List.of(), PassedRoles.of("elasticmapreduce:RunJobFlow",
                json("{\"JobFlowRole\":\"no-such-profile\"}"), LOOKUPS));
        // A number is read as the name EMR reads it as, a profile's or a role's.
        assertEquals(List.of(passed("numbered-instance", EC2), passed("123456", "elasticmapreduce.amazonaws.com")),
                PassedRoles.of("elasticmapreduce:RunJobFlow", json("{\"JobFlowRole\":123456,\"ServiceRole\":123456}"),
                        LOOKUPS));
        // A call that is no request of its own, a state machine's task, passes the same roles.
        assertEquals(PassedRoles.of("elasticmapreduce:RunJobFlow", json(request), LOOKUPS),
                PassedRoles.ofBody("elasticmapreduce:RunJobFlow", JacksonConfig.jsonMapper().readTree(request), LOOKUPS));
    }

    @Test
    void apiGatewayPassesTheRolesItsCredentialsPatchOperationsAndOpenApiExtensionsName() {
        String apiGateway = "apigateway.amazonaws.com";
        // An integration's and an authorizer's credentials, REST API and HTTP API alike.
        assertEquals(List.of(passed("integration", apiGateway)), PassedRoles.of("apigateway:PutIntegration",
                json("{\"type\":\"AWS\",\"credentials\":\"" + ROLES + "integration\"}"), LOOKUPS));
        assertEquals(List.of(passed("http", apiGateway)), PassedRoles.of("apigateway:CreateIntegration",
                json("{\"integrationType\":\"AWS_PROXY\",\"credentialsArn\":\"" + ROLES + "http\"}"), LOOKUPS));
        // Floci serves HTTP APIs over JSON 1.1 too, whose bodies name the members as botocore does.
        assertEquals(List.of(passed("json", apiGateway)), PassedRoles.of("apigateway:CreateIntegration",
                json("{\"IntegrationType\":\"AWS_PROXY\",\"CredentialsArn\":\"" + ROLES + "json\"}"), LOOKUPS));
        // An update names the property it changes by its patch operation's path, exactly.
        assertEquals(List.of(passed("patched", apiGateway)), PassedRoles.of("apigateway:UpdateIntegration",
                json("{\"patchOperations\":[{\"op\":\"replace\",\"path\":\"/timeoutInMillis\",\"value\":\"1000\"},"
                        + "{\"op\":\"replace\",\"path\":\"/credentials\",\"value\":\"" + ROLES + "patched\"},"
                        + "{\"op\":\"replace\",\"path\":\"/Credentials\",\"value\":\"" + ROLES + "other\"}]}"), LOOKUPS));
        assertEquals(List.of(passed("cloudwatch", apiGateway)), PassedRoles.of("apigateway:UpdateAccount",
                json("{\"patchOperations\":[{\"op\":\"replace\",\"path\":\"/cloudwatchRoleArn\",\"value\":\""
                        + ROLES + "cloudwatch\"}]}"), LOOKUPS));
        // An import's OpenAPI definition, YAML here, names roles in its operations' integrations, the ANY method's
        // included, and its security schemes' authorizers; an extension anywhere else is not read.
        String definition = """
                openapi: 3.0.1
                x-amazon-apigateway-integration:
                  credentials: %1$sunread
                paths:
                  /things:
                    x-unread:
                      x-amazon-apigateway-integration:
                        credentials: %1$snot-an-operation
                    get:
                      x-amazon-apigateway-integration:
                        credentials: %1$sget
                    x-amazon-apigateway-any-method:
                      x-amazon-apigateway-integration:
                        credentials: %1$sany
                components:
                  securitySchemes:
                    custom:
                      x-amazon-apigateway-authorizer:
                        authorizerCredentials: %1$sauthorizer
                """.formatted(ROLES);
        assertEquals(List.of(passed("get", apiGateway), passed("any", apiGateway), passed("authorizer", apiGateway)),
                PassedRoles.of("apigateway:ImportRestApi", request("application/x-yaml",
                        definition.getBytes(StandardCharsets.UTF_8)), LOOKUPS));
        // An HTTP API import holds its definition as a string, here JSON with OpenAPI 2's security definitions.
        String swagger = "{\"swagger\":\"2.0\",\"securityDefinitions\":{\"auth\":{\"x-amazon-apigateway-authorizer\":"
                + "{\"authorizerCredentials\":\"" + ROLES + "swagger\"}}}}";
        assertEquals(List.of(passed("swagger", apiGateway)), PassedRoles.of("apigateway:ImportApi",
                json(JacksonConfig.jsonMapper().createObjectNode().put("body", swagger).toString()), LOOKUPS));
    }

    @Test
    void anImportedDefinitionHoldsAKeyOfItsOwnWithAValueJsonOrYaml() {
        PassedRoles.Lookups taken = mock(PassedRoles.Lookups.class);
        when(taken.openApiDefinitions(eq("apigateway:ImportRestApi"), anyString()))
                .thenAnswer(call -> List.of(call.getArgument(1, String.class)));
        String key = "x-amazon-apigateway-policy";
        assertTrue(PassedRoles.importedDefinitionHolds("apigateway:ImportRestApi", key, json(
                "{\"openapi\":\"3.0.1\",\"x-amazon-apigateway-policy\":{\"Version\":\"2012-10-17\"}}"), taken));
        assertTrue(PassedRoles.importedDefinitionHolds("apigateway:ImportRestApi", key, request("application/x-yaml",
                "openapi: 3.0.1\nx-amazon-apigateway-policy:\n  Version: '2012-10-17'\n"
                        .getBytes(StandardCharsets.UTF_8)), taken));
        // A null, a key under a path or another operation's, and a definition that does not parse hold none.
        for (String definition : List.of("{\"x-amazon-apigateway-policy\":null}",
                "{\"paths\":{\"/a\":{\"x-amazon-apigateway-policy\":{}}}}", "{not a definition")) {
            assertFalse(PassedRoles.importedDefinitionHolds("apigateway:ImportRestApi", key, json(definition), taken),
                    definition);
        }
        assertFalse(PassedRoles.importedDefinitionHolds("apigateway:PutRestApi", key,
                json("{\"x-amazon-apigateway-policy\":{}}"), taken));
    }

    @Test
    void aTelemetryPipelinePassesTheRolesItsConfigurationNamesToItsSourcesService() {
        String logs = "logs.amazonaws.com";
        String pipelines = "telemetry-pipelines.observabilityadmin.amazonaws.com";
        // A CloudWatch Logs source's role goes to CloudWatch Logs, which assumes it.
        assertEquals(List.of(passed("intercept", logs)), PassedRoles.of("observabilityadmin:CreateTelemetryPipeline",
                pipeline("""
                        pipeline:
                          source:
                            cloudwatch_logs:
                              log_event_metadata:
                                data_source_name: "my_data_source"
                                data_source_type: "default"
                              aws:
                                sts_role_arn: "%sintercept"
                          processor:
                            - lookup:
                                lookup_table: "arn:aws:logs:us-east-1:111122223333:lookup-table:assets"
                          sink:
                            - cloudwatch_logs:
                                log_group: "@original"
                        """), LOOKUPS));
        // An S3 source's goes to CloudWatch pipelines, and with a conditional route to CloudWatch Logs as well.
        String s3 = """
                pipeline:
                  source:
                    s3:
                      aws:
                        region: "us-east-1"
                        sts_role_arn: "%ss3"
                      notification_type: "sqs"
                  sink:
                    - cloudwatch_logs:
                        log_group: "/app/errors"
                        when: 'level == "ERROR"'
                    - cloudwatch_logs:
                        log_group: "/app/all"
                        is_default: true
                """;
        assertEquals(List.of(passed("s3", pipelines), passed("s3", logs)),
                PassedRoles.of("observabilityadmin:UpdateTelemetryPipeline", pipeline(s3), LOOKUPS));
        assertEquals(List.of(passed("s3", pipelines)), PassedRoles.of("observabilityadmin:CreateTelemetryPipeline",
                pipeline(s3.replace("        when: 'level == \"ERROR\"'\n", "")), LOOKUPS));
        // A third-party source of a type the table does not name passes its Secrets Manager extension's role to
        // CloudWatch pipelines, and with a lookup processor to CloudWatch Logs as well; a sink given as one object
        // sets no route.
        assertEquals(List.of(passed("secrets", pipelines), passed("secrets", logs)),
                PassedRoles.of("observabilityadmin:CreateTelemetryPipeline", pipeline("""
                        extension:
                          aws:
                            secrets:
                              jumpcloud_credentials:
                                secret_id: "arn:aws:secretsmanager:us-east-1:111122223333:secret:jc"
                                region: "us-east-1"
                                sts_role_arn: "%ssecrets"
                        pipeline:
                          source:
                            jumpcloud:
                              hostname: "api.jumpcloud.com"
                          processor:
                            - lookup:
                                lookup_table: "arn:aws:logs:us-east-1:111122223333:lookup-table:assets"
                          sink:
                            cloudwatch_logs:
                              log_group: "/jumpcloud"
                        """), LOOKUPS));
        // A metrics source has no source role, a role anywhere else is not read, and a configuration that does not
        // parse names none.
        assertEquals(List.of(), PassedRoles.of("observabilityadmin:CreateTelemetryPipeline", pipeline("""
                pipeline:
                  source:
                    cloudwatch_metrics:
                      aws:
                        sts_role_arn: "%smetrics"
                  sink:
                    - cloudwatch_metrics:
                        sts_role_arn: "%ssink"
                """), LOOKUPS));
        assertEquals(List.of(), PassedRoles.of("observabilityadmin:CreateTelemetryPipeline",
                pipeline("pipeline: [%s"), LOOKUPS));
    }

    /** A pipeline's request carrying the configuration, each {@code %s} in it the account's role path. */
    private static ContainerRequestContext pipeline(String configuration) {
        ObjectNode body = JacksonConfig.jsonMapper().createObjectNode();
        body.putObject("Configuration").put("Body", configuration.replace("%s", ROLES));
        return request("application/json", body.toString().getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void anXmlBodyPassesTheRolesItsModeledMembersName() {
        // S3's PutBucketReplication, authorized as s3:PutReplicationConfiguration, passes its configuration's Role.
        assertEquals(List.of(passed("replication", "s3.amazonaws.com")), PassedRoles.of("s3:PutBucketReplication",
                xml("<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                        + "<ReplicationConfiguration xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\"><Role>" + ROLES
                        + "replication</Role><Rule><Status>Enabled</Status><Destination><Bucket>arn:aws:s3:::dest"
                        + "</Bucket></Destination></Rule></ReplicationConfiguration>"), LOOKUPS));
        // S3 Access Grants' location role, which the Service Reference passes to no named service.
        assertEquals(List.of(new PassedRole(ROLES + "grants", null)), PassedRoles.of("s3:CreateAccessGrantsLocation",
                xml("<CreateAccessGrantsLocationRequest xmlns=\"http://awss3control.amazonaws.com/doc/2018-08-20/\">"
                        + "<LocationScope>s3://</LocationScope><IAMRoleArn>" + ROLES + "grants</IAMRoleArn>"
                        + "</CreateAccessGrantsLocationRequest>"), LOOKUPS));
        // A form type on a request another protocol's route takes, which is no Query request, leaves its XML read.
        ContainerRequestContext asForm = request("application/x-www-form-urlencoded", ("<ReplicationConfiguration>"
                + "<Role>" + ROLES + "replication</Role></ReplicationConfiguration>").getBytes(StandardCharsets.UTF_8));
        when(asForm.getMethod()).thenReturn("PUT");
        assertEquals(List.of(passed("replication", "s3.amazonaws.com")),
                PassedRoles.of("s3:PutBucketReplication", asForm, LOOKUPS));
        // A role set off by whitespace is the role, as S3 takes it.
        assertEquals(List.of(passed("replication", "s3.amazonaws.com")), PassedRoles.of("s3:PutBucketReplication",
                xml("<ReplicationConfiguration>\n  <Role>\n    " + ROLES + "replication\n  </Role>\n"
                        + "</ReplicationConfiguration>"), LOOKUPS));
        // A Role inside a rule is no member of the configuration, and a body that does not parse names none.
        assertEquals(List.of(), PassedRoles.of("s3:PutBucketReplication", xml("<ReplicationConfiguration><Rule><Role>"
                + ROLES + "nested</Role></Rule></ReplicationConfiguration>"), LOOKUPS));
        assertEquals(List.of(), PassedRoles.of("s3:PutBucketReplication",
                xml("<ReplicationConfiguration><Role>" + ROLES + "replication"), LOOKUPS));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = " \t")
    void absentOrBlankContentTypePreservesTheCallbackBody(String contentType) throws IOException {
        String body = "{\"Status\":\"SUCCESS\",\"PhysicalResourceId\":\"test-resource\"}";
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        when(request.getHeaderString(HttpHeaders.CONTENT_TYPE)).thenReturn(contentType);
        if (contentType != null) {
            when(request.getMediaType()).thenAnswer(invocation -> MediaType.valueOf(contentType));
        }
        when(request.getEntityStream()).thenReturn(new ByteArrayInputStream(bytes));

        assertEquals(JacksonConfig.jsonMapper().readTree(body), PassedRoles.jsonBody(request));
        ArgumentCaptor<InputStream> replay = ArgumentCaptor.forClass(InputStream.class);
        verify(request).setEntityStream(replay.capture());
        assertArrayEquals(bytes, replay.getValue().readAllBytes());
    }

    /**
     * A request of a service served over REST-XML alone is never read for a JSON body, even one sent as JSON (an S3
     * upload of a JSON file): its body stays unread, so the upload streams to storage rather than being buffered whole.
     */
    @Test
    void aRequestSendingNoJsonBodyLeavesItsBodyUnread() {
        ContainerRequestContext request = request("application/json",
                "{\"Bucket\":\"elsewhere\"}".getBytes(StandardCharsets.UTF_8));
        Map<String, Object> properties = new HashMap<>();
        when(request.getProperty(anyString()))
                .thenAnswer(invocation -> properties.get(invocation.<String>getArgument(0)));
        doAnswer(invocation -> properties.put(invocation.getArgument(0), invocation.getArgument(1)))
                .when(request).setProperty(anyString(), any());

        IamConditionContextResolver.readNoJsonBody(request);

        assertNull(PassedRoles.jsonBody(request));
        assertNull(PassedRoles.sentJsonBody(request));
        verify(request, never()).getEntityStream();
    }

    private static String constraint(String type, String parameters) {
        return "{\"PortfolioId\":\"port\",\"ProductId\":\"prod\",\"Type\":\"" + type + "\",\"Parameters\":\""
                + parameters + "\"}";
    }

    private static PassedRole passed(String roleName, String service) {
        return new PassedRole(ROLES + roleName, service);
    }

    private static ContainerRequestContext json(String body) {
        return request("application/x-amz-json-1.1", body.getBytes(StandardCharsets.UTF_8));
    }

    private static ContainerRequestContext xml(String body) {
        return request("application/xml", body.getBytes(StandardCharsets.UTF_8));
    }

    private static ContainerRequestContext cbor(String body) throws IOException {
        return request("application/cbor",
                JacksonConfig.cborMapper().writeValueAsBytes(JacksonConfig.jsonMapper().readTree(body)));
    }

    private static ContainerRequestContext gzippedCbor(String body) throws IOException {
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        try (GZIPOutputStream out = new GZIPOutputStream(compressed)) {
            out.write(JacksonConfig.cborMapper().writeValueAsBytes(JacksonConfig.jsonMapper().readTree(body)));
        }
        ContainerRequestContext request = request("application/cbor", compressed.toByteArray());
        when(request.getHeaderString("Content-Encoding")).thenReturn("gzip");
        return request;
    }

    private static ContainerRequestContext form(String body) {
        return MockQueryRequests.postedToRoot(request("application/x-www-form-urlencoded",
                body.getBytes(StandardCharsets.UTF_8)));
    }

    private static ContainerRequestContext request(String mediaType, byte[] body) {
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        when(request.getMediaType()).thenReturn(MediaType.valueOf(mediaType));
        when(request.getEntityStream()).thenAnswer(invocation -> new ByteArrayInputStream(body));
        return request;
    }
}
