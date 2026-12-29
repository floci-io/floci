package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ecs.EcsJsonHandler;
import io.floci.aws.services.ecs.EcsService;
import io.floci.aws.services.ecs.container.HostVolumePolicy;
import io.floci.aws.services.ecs.model.CapacityProviderStrategyItem;
import io.floci.aws.services.ecs.model.ClusterSetting;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.CreateServiceRequest;
import io.floci.aws.services.ecs.model.EcsCluster;
import io.floci.aws.services.ecs.model.EcsLoadBalancer;
import io.floci.aws.services.ecs.model.EcsServiceModel;
import io.floci.aws.services.ecs.model.EfsVolumeConfiguration;
import io.floci.aws.services.ecs.model.HealthCheck;
import io.floci.aws.services.ecs.model.LaunchType;
import io.floci.aws.services.ecs.model.MountPoint;
import io.floci.aws.services.ecs.model.NetworkConfiguration;
import io.floci.aws.services.ecs.model.NetworkMode;
import io.floci.aws.services.ecs.model.RegisterTaskDefinitionRequest;
import io.floci.aws.services.ecs.model.RuntimePlatform;
import io.floci.aws.services.ecs.model.TaskDefinition;
import io.floci.aws.services.ecs.model.UpdateServiceRequest;
import io.floci.aws.services.ecs.model.Volume;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mockito;
import org.mockito.invocation.InvocationOnMock;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * The ECS core-type provisioner in isolation: one mocked service, no Quarkus boot. The
 * integration test in {@code CloudFormationIntegrationTest} covers the same three types end to
 * end, including the exact {@code Fn::GetAtt} keys.
 */
class EcsCfnProvisionerTest {

    private static final String REGION = "us-east-1";
    private static final String CLUSTER_ARN = "arn:aws:ecs:us-east-1:000000000000:cluster/web";
    private static final String TASK_DEF_ARN = "arn:aws:ecs:us-east-1:000000000000:task-definition/web:3";
    private static final String SERVICE_ARN = "arn:aws:ecs:us-east-1:000000000000:service/web/front";
    private static final String REGISTRY_ARN = "arn:aws:servicediscovery:us-east-1:000000000000:service/srv-1";
    private static final List<Map<String, Object>> REGISTRIES =
            List.of(Map.of("registryArn", REGISTRY_ARN, "containerName", "app", "containerPort", 80));
    private static final Map<String, Object> DEPLOYMENT_CONFIGURATION = Map.of(
            "maximumPercent", 150,
            "minimumHealthyPercent", 50,
            "deploymentCircuitBreaker", Map.of("enable", true, "rollback", false, "resetOnHealthyTask", false,
                    "thresholdConfiguration", Map.of("type", "COUNT", "value", 3)),
            "alarms", Map.of("alarmNames", List.of("high-errors"), "enable", true, "rollback", false));
    private static final List<CapacityProviderStrategyItem> STRATEGY =
            List.of(new CapacityProviderStrategyItem("FARGATE", 2, 0));

    private final EcsService ecs = mock(EcsService.class);
    private final HostVolumePolicy hostVolumePolicy = mock(HostVolumePolicy.class);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final EcsCfnProvisioner provisioner = new EcsCfnProvisioner(ecs,
            new EcsJsonHandler(ecs, mapper, hostVolumePolicy));

    private ProvisionContext ctx() {
        return ctx(null);
    }

    private ProvisionContext ctx(String priorPhysicalId) {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null || node.isMissingNode() || node.isNull() ? null : JsonNodes.asText(node);
        });
        when(engine.resolveNode(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.omitNoValue(any())).thenAnswer(inv -> inv.getArgument(0));
        // resolveStringList delegates to the real engine method; for the literal arrays these
        // tests use it just walks the array and calls resolve(...) per element, stubbed above.
        when(engine.resolveStringList(any())).thenCallRealMethod();
        when(engine.resolveLiteralList(any())).thenAnswer(inv -> {
            List<String> values = new ArrayList<>();
            ((JsonNode) inv.getArgument(0)).forEach(value -> values.add(value.asString()));
            return values;
        });
        return new ProvisionContext(engine, REGION, "000000000000", "my-stack", priorPhysicalId);
    }

    private StackResource resource(String type, String logicalId) {
        StackResource r = new StackResource();
        r.setLogicalId(logicalId);
        r.setResourceType(type);
        r.setAttributes(new HashMap<>());
        return r;
    }

    private EcsCluster cluster(String name) {
        EcsCluster c = new EcsCluster();
        c.setClusterName(name);
        c.setClusterArn("arn:aws:ecs:us-east-1:000000000000:cluster/" + name);
        return c;
    }

    private EcsServiceModel service(String name) {
        EcsServiceModel s = new EcsServiceModel();
        s.setServiceName(name);
        s.setServiceArn("arn:aws:ecs:us-east-1:000000000000:service/web/" + name);
        return s;
    }

    @Test
    void declaresTheThreeCoreTypes() {
        assertEquals(Set.of("AWS::ECS::Cluster", "AWS::ECS::TaskDefinition", "AWS::ECS::Service"),
                provisioner.resourceTypes());
    }

    @Test
    void clusterUsesTheDeclaredNameAndExposesArn() {
        when(ecs.createCluster(eq("web"), eq(Map.of()), anyList(), eq(REGION))).thenReturn(cluster("web"));
        StackResource r = resource("AWS::ECS::Cluster", "Cluster");

        provisioner.provision(r, mapper.createObjectNode().put("ClusterName", "web"), ctx());

        assertEquals("web", r.getPhysicalId());
        assertEquals(CLUSTER_ARN, r.getAttributes().get("Arn"));
        assertEquals(Set.of("Arn", EcsCfnProvisioner.CLUSTER_TAG_KEYS_ATTR), r.getAttributes().keySet());
    }

    @Test
    void anUnnamedClusterGeneratesANameOnCreateAndKeepsItOnUpdate() {
        when(ecs.createCluster(anyString(), eq(Map.of()), anyList(), eq(REGION)))
                .thenAnswer(inv -> cluster(inv.getArgument(0)));
        StackResource created = resource("AWS::ECS::Cluster", "Cluster");
        provisioner.provision(created, mapper.createObjectNode(), ctx());
        String generated = created.getPhysicalId();
        assertTrue(generated.startsWith("my-stack-Cluster-"), generated);

        StackResource updated = resource("AWS::ECS::Cluster", "Cluster");
        updated.setPhysicalId(generated);
        updated = ProvisionContexts.provisionUpdate(provisioner, updated, mapper.createObjectNode(),
                ctx(generated, mapper.createObjectNode()));

        // createCluster is idempotent, so the update re-issues it under the same name instead of
        // minting a second cluster.
        assertEquals(generated, updated.getPhysicalId());
        assertFalse(provisioner.hasReplacementUpdate(updated));
        verify(ecs, times(2)).createCluster(eq(generated), eq(Map.of()), anyList(), eq(REGION));
    }

    @Test
    void taskDefinitionRegistersTheParsedContainersAndExposesTheArn() {
        TaskDefinition td = new TaskDefinition();
        td.setTaskDefinitionArn(TASK_DEF_ARN);
        when(ecs.registerTaskDefinition(any(RegisterTaskDefinitionRequest.class), eq(REGION))).thenReturn(td);

        ObjectNode props = mapper.createObjectNode()
                .put("Family", "web").put("NetworkMode", "awsvpc").put("Cpu", "256").put("Memory", "512")
                .put("TaskRoleArn", "arn:aws:iam::000000000000:role/task")
                .put("ExecutionRoleArn", "arn:aws:iam::000000000000:role/exec");
        props.putArray("RequiresCompatibilities").add("FARGATE");
        ObjectNode container = props.putArray("ContainerDefinitions").addObject()
                .put("Name", "app").put("Image", "nginx:1").put("Cpu", 128).put("Memory", 256);
        container.putArray("PortMappings").addObject().put("ContainerPort", 80).put("HostPort", 8080);
        container.putArray("Environment").addObject().put("Name", "MODE").put("Value", "prod");
        container.putArray("Secrets").addObject().put("Name", "DB").put("ValueFrom", "arn:aws:secretsmanager:x");
        container.putArray("Command").add("run").add("--fast");
        ObjectNode log = container.putObject("LogConfiguration");
        log.put("LogDriver", "awsfirelens");
        log.putObject("Options").put("Name", "s3").put("bucket", "logs");
        container.putObject("FirelensConfiguration").put("Type", "fluentbit");

        StackResource r = resource("AWS::ECS::TaskDefinition", "TaskDef");
        provisioner.provision(r, props, ctx());

        assertEquals(TASK_DEF_ARN, r.getPhysicalId());
        assertEquals(TASK_DEF_ARN, r.getAttributes().get("TaskDefinitionArn"));
        RegisterTaskDefinitionRequest request = registered();
        assertEquals("web", request.getFamily());
        assertEquals(NetworkMode.awsvpc, request.getNetworkMode());
        assertEquals("256", request.getCpu());
        assertEquals("512", request.getMemory());
        assertEquals("arn:aws:iam::000000000000:role/task", request.getTaskRoleArn());
        assertEquals("arn:aws:iam::000000000000:role/exec", request.getExecutionRoleArn());
        assertEquals(List.of("FARGATE"), request.getRequiresCompatibilities());
        assertNull(request.getRuntimePlatform());
        ContainerDefinition def = request.getContainerDefinitions().get(0);
        assertEquals("app", def.getName());
        assertEquals("nginx:1", def.getImage());
        assertEquals(128, def.getCpu());
        assertEquals(256, def.getMemory());
        assertEquals(80, def.getPortMappings().get(0).containerPort());
        assertEquals(8080, def.getPortMappings().get(0).hostPort());
        assertEquals("tcp", def.getPortMappings().get(0).protocol());
        assertEquals("prod", def.getEnvironment().get(0).value());
        assertEquals("arn:aws:secretsmanager:x", def.getSecrets().get(0).valueFrom());
        assertEquals(List.of("run", "--fast"), def.getCommand());
        assertEquals("awsfirelens", def.getLogConfiguration().logDriver());
        assertEquals("s3", def.getLogConfiguration().options().get("Name"));
        assertEquals("logs", def.getLogConfiguration().options().get("bucket"));
        assertEquals("fluentbit", def.getFirelensConfiguration().type());
    }

    @Test
    void taskDefinitionForwardsEfsHostAndEphemeralVolumes() {
        TaskDefinition td = new TaskDefinition();
        td.setTaskDefinitionArn(TASK_DEF_ARN);
        when(ecs.registerTaskDefinition(any(RegisterTaskDefinitionRequest.class), eq(REGION))).thenReturn(td);

        ObjectNode props = mapper.createObjectNode().put("Family", "web");
        ArrayNode volumes = props.putArray("Volumes");
        ObjectNode efs = volumes.addObject().put("Name", "shared").putObject("EFSVolumeConfiguration");
        efs.put("FilesystemId", "fs-1234").put("RootDirectory", "/")
                .put("TransitEncryption", "ENABLED").put("TransitEncryptionPort", "2049");
        efs.putObject("AuthorizationConfig").put("AccessPointId", "fsap-1234").put("IAM", "ENABLED");
        volumes.addObject().put("Name", "host-data").putObject("Host").put("SourcePath", "/host/data");
        volumes.addObject().put("Name", "scratch");

        provisioner.provision(resource("AWS::ECS::TaskDefinition", "TaskDef"), props, ctx());

        assertEquals(List.of(
                new Volume("shared", null,
                        new EfsVolumeConfiguration("fs-1234", "/", "ENABLED", 2049, "fsap-1234", "ENABLED")),
                new Volume("host-data", "/host/data", null,
                        Map.of("host", Map.of("sourcePath", "/host/data"))),
                new Volume("scratch", null)), registered().getVolumes());
        verify(hostVolumePolicy).validate("/host/data");
    }

    @Test
    void taskDefinitionRejectsDisallowedHostVolumeBeforeRegistering() {
        doThrow(new AwsException("InvalidParameterException", "host path denied", 400))
                .when(hostVolumePolicy).validate("/host/data");
        ObjectNode props = mapper.createObjectNode().put("Family", "web");
        props.putArray("Volumes").addObject().put("Name", "host-data")
                .putObject("Host").put("SourcePath", "/host/data");

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.provision(resource("AWS::ECS::TaskDefinition", "TaskDef"), props, ctx()));

        assertEquals("host path denied", failure.getMessage());
        verifyNoInteractions(ecs);
    }

    @Test
    void taskDefinitionRejectsEfsAccessPointWithNonDefaultRootBeforeRegistering() {
        ObjectNode props = mapper.createObjectNode().put("Family", "web");
        ObjectNode efs = props.putArray("Volumes").addObject().put("Name", "shared")
                .putObject("EFSVolumeConfiguration");
        efs.put("FilesystemId", "fs-1234").put("RootDirectory", "/data")
                .put("TransitEncryption", "ENABLED");
        efs.putObject("AuthorizationConfig").put("AccessPointId", "fsap-1234");

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.provision(resource("AWS::ECS::TaskDefinition", "TaskDef"), props, ctx()));

        assertEquals("InvalidParameterException", failure.getErrorCode());
        assertEquals("Root directory must either be omitted or set to '/' when an EFS access point "
                + "is specified in authorizationConfig.accessPointId.", failure.getMessage());
        verifyNoInteractions(ecs);
    }

    @ParameterizedTest
    @CsvSource({"ACCESS_POINT,", "ACCESS_POINT,DISABLED", "IAM,", "IAM,DISABLED"})
    void taskDefinitionRejectsUnencryptedEfsAuthorization(String authorizationKind, String transitEncryption) {
        ObjectNode props = mapper.createObjectNode().put("Family", "web");
        ObjectNode efs = props.putArray("Volumes").addObject().put("Name", "shared")
                .putObject("EFSVolumeConfiguration");
        efs.put("FilesystemId", "fs-1234");
        if (transitEncryption != null) {
            efs.put("TransitEncryption", transitEncryption);
        }
        ObjectNode authorization = efs.putObject("AuthorizationConfig");
        if ("ACCESS_POINT".equals(authorizationKind)) {
            authorization.put("AccessPointId", "fsap-1234");
        } else {
            authorization.put("IAM", "ENABLED");
        }

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.provision(resource("AWS::ECS::TaskDefinition", "TaskDef"), props, ctx()));

        assertEquals("InvalidParameterException", failure.getErrorCode());
        verifyNoInteractions(ecs);
    }

    @Test
    void taskDefinitionRequiresNameForEfsVolume() {
        ObjectNode props = mapper.createObjectNode().put("Family", "web");
        props.putArray("Volumes").addObject().putObject("EFSVolumeConfiguration")
                .put("FilesystemId", "fs-1234");

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.provision(resource("AWS::ECS::TaskDefinition", "TaskDef"), props, ctx()));

        assertEquals("InvalidParameterException", failure.getErrorCode());
        verifyNoInteractions(ecs);
    }

    @Test
    void taskDefinitionRequiresNameForS3FilesVolume() {
        ObjectNode props = mapper.createObjectNode().put("Family", "web");
        props.putArray("Volumes").addObject().putObject("S3FilesVolumeConfiguration")
                .put("FileSystemArn", "arn:aws:s3:::files");

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.provision(resource("AWS::ECS::TaskDefinition", "TaskDef"), props, ctx()));

        assertEquals("InvalidParameterException", failure.getErrorCode());
        verifyNoInteractions(ecs);
    }

    @Test
    void taskDefinitionRequiresNameForConfiguredAtLaunchVolume() {
        ObjectNode props = mapper.createObjectNode().put("Family", "web");
        props.putArray("Volumes").addObject().put("ConfiguredAtLaunch", true);

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.provision(resource("AWS::ECS::TaskDefinition", "TaskDef"), props, ctx()));

        assertEquals("InvalidParameterException", failure.getErrorCode());
        verifyNoInteractions(ecs);
    }

    @Test
    void taskDefinitionRejectsConflictingVolumeConfigurations() {
        ObjectNode props = mapper.createObjectNode().put("Family", "web");
        ObjectNode volume = props.putArray("Volumes").addObject().put("Name", "shared");
        volume.putObject("Host").put("SourcePath", "/host/data");
        volume.putObject("EFSVolumeConfiguration").put("FilesystemId", "fs-1234");

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.provision(resource("AWS::ECS::TaskDefinition", "TaskDef"), props, ctx()));

        assertEquals("InvalidParameterException", failure.getErrorCode());
        verifyNoInteractions(ecs);
    }

    @Test
    void taskDefinitionRejectsLaunchConfiguredVolumeWithDockerConfiguration() {
        ObjectNode props = mapper.createObjectNode().put("Family", "web");
        props.putArray("Volumes").addObject().put("Name", "shared").put("ConfiguredAtLaunch", true)
                .putObject("DockerVolumeConfiguration").put("Driver", "local");

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.provision(resource("AWS::ECS::TaskDefinition", "TaskDef"), props, ctx()));

        assertEquals("InvalidParameterException", failure.getErrorCode());
        verifyNoInteractions(ecs);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " "})
    void taskDefinitionRequiresNonblankEfsFilesystemId(String fileSystemId) {
        ObjectNode props = mapper.createObjectNode().put("Family", "web");
        ObjectNode efs = props.putArray("Volumes").addObject().put("Name", "shared")
                .putObject("EFSVolumeConfiguration");
        efs.put("FilesystemId", fileSystemId);

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.provision(resource("AWS::ECS::TaskDefinition", "TaskDef"), props, ctx()));

        assertEquals("InvalidParameterException", failure.getErrorCode());
        assertEquals("EFS volume configuration requires a fileSystemId.", failure.getMessage());
        verifyNoInteractions(ecs);
    }

    @Test
    void taskDefinitionWithoutEfsFilesystemIdFailsShapeValidationBeforeRegistering() {
        ObjectNode props = mapper.createObjectNode().put("Family", "web");
        props.putArray("Volumes").addObject().put("Name", "shared")
                .putObject("EFSVolumeConfiguration");

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.provision(resource("AWS::ECS::TaskDefinition", "TaskDef"), props, ctx()));

        assertEquals("InvalidRequest", failure.getErrorCode());
        assertTrue(failure.getMessage().contains("FilesystemId"));
        verifyNoInteractions(ecs);
    }

    @Test
    void taskDefinitionForwardsReadOnlyMountPoint() {
        TaskDefinition td = new TaskDefinition();
        td.setTaskDefinitionArn(TASK_DEF_ARN);
        when(ecs.registerTaskDefinition(any(RegisterTaskDefinitionRequest.class), eq(REGION))).thenReturn(td);

        ObjectNode props = mapper.createObjectNode().put("Family", "web");
        ArrayNode volumes = props.putArray("Volumes");
        volumes.addObject().put("Name", "shared");
        volumes.addObject().put("Name", "host-data");
        volumes.addObject().put("Name", "scratch");
        ArrayNode mountPoints = props.putArray("ContainerDefinitions").addObject()
                .put("Name", "app").put("Image", "nginx:1").putArray("MountPoints");
        mountPoints.addObject().put("SourceVolume", "shared")
                .put("ContainerPath", "/mnt/shared").put("ReadOnly", true);
        mountPoints.addObject().put("SourceVolume", "host-data")
                .put("ContainerPath", "/mnt/host").put("ReadOnly", "False");
        mountPoints.addObject().put("SourceVolume", "scratch").put("ContainerPath", "/scratch");

        provisioner.provision(resource("AWS::ECS::TaskDefinition", "TaskDef"), props, ctx());

        assertEquals(List.of(new MountPoint("shared", "/mnt/shared", true),
                        new MountPoint("host-data", "/mnt/host", false),
                        new MountPoint("scratch", "/scratch", null)),
                registeredContainer().getMountPoints());
    }

    @Test
    void taskDefinitionRejectsMountFromUnknownVolume() {
        ObjectNode props = mapper.createObjectNode().put("Family", "web");
        props.putArray("Volumes").addObject().put("Name", "shared");
        props.putArray("ContainerDefinitions").addObject().put("Name", "app").put("Image", "nginx:1")
                .putArray("MountPoints").addObject().put("SourceVolume", "missing")
                .put("ContainerPath", "/mnt/data");

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.provision(resource("AWS::ECS::TaskDefinition", "TaskDef"), props, ctx()));

        assertEquals("InvalidParameterException", failure.getErrorCode());
        verifyNoInteractions(ecs);
    }

    @Test
    void taskDefinitionKeepsUnsupportedVolumeKindsForDescribeRoundTrip() {
        TaskDefinition td = new TaskDefinition();
        td.setTaskDefinitionArn(TASK_DEF_ARN);
        when(ecs.registerTaskDefinition(any(RegisterTaskDefinitionRequest.class), eq(REGION))).thenReturn(td);

        ObjectNode props = mapper.createObjectNode().put("Family", "web");
        ArrayNode volumes = props.putArray("Volumes");
        ObjectNode docker = volumes.addObject().put("Name", "docker").put("ConfiguredAtLaunch", false)
                .putObject("DockerVolumeConfiguration");
        docker.put("Driver", "local").put("Autoprovision", true);
        docker.putObject("DriverOpts").put("type", "tmpfs");
        ObjectNode fsx = volumes.addObject().put("Name", "fsx")
                .putObject("FSxWindowsFileServerVolumeConfiguration");
        fsx.put("FileSystemId", "fs-5678").put("RootDirectory", "\\data");
        fsx.putObject("AuthorizationConfig").put("CredentialsParameter", "secret").put("Domain", "example.com");
        volumes.addObject().put("Name", "s3")
                .putObject("S3FilesVolumeConfiguration").put("FileSystemArn", "arn:aws:s3:::files");
        volumes.addObject().put("Name", "managed").put("ConfiguredAtLaunch", true);
        volumes.addObject().put("Name", "empty-host").putObject("Host");

        provisioner.provision(resource("AWS::ECS::TaskDefinition", "TaskDef"), props, ctx());

        List<Volume> parsed = registered().getVolumes();
        assertEquals(Map.of("configuredAtLaunch", false,
                "dockerVolumeConfiguration", Map.of("driver", "local", "autoprovision", true,
                        "driverOpts", Map.of("type", "tmpfs"))), parsed.get(0).unparsed());
        assertEquals(Map.of("fsxWindowsFileServerVolumeConfiguration", Map.of("fileSystemId", "fs-5678",
                "rootDirectory", "\\data", "authorizationConfig", Map.of("credentialsParameter", "secret",
                        "domain", "example.com"))), parsed.get(1).unparsed());
        assertEquals(Map.of("s3filesVolumeConfiguration", Map.of("fileSystemArn", "arn:aws:s3:::files")),
                parsed.get(2).unparsed());
        assertEquals(Map.of("configuredAtLaunch", true), parsed.get(3).unparsed());
        assertEquals(Map.of("host", Map.of()), parsed.get(4).unparsed());
    }

    @Test
    void taskDefinitionPassesThroughUnknownVolumeMembers() {
        TaskDefinition td = new TaskDefinition();
        td.setTaskDefinitionArn(TASK_DEF_ARN);
        when(ecs.registerTaskDefinition(any(RegisterTaskDefinitionRequest.class), eq(REGION))).thenReturn(td);

        ObjectNode props = mapper.createObjectNode().put("Family", "web");
        ObjectNode volume = props.putArray("Volumes").addObject().put("Name", "shared");
        volume.putObject("FutureVolumeOption").put("Mode", "durable");

        provisioner.provision(resource("AWS::ECS::TaskDefinition", "TaskDef"), props, ctx());

        assertEquals(Map.of("futureVolumeOption", Map.of("mode", "durable")),
                registered().getVolumes().get(0).unparsed());
    }

    @Test
    void taskDefinitionPreservesCaseSensitiveDockerVolumeMapKeys() {
        TaskDefinition td = new TaskDefinition();
        td.setTaskDefinitionArn(TASK_DEF_ARN);
        when(ecs.registerTaskDefinition(any(RegisterTaskDefinitionRequest.class), eq(REGION))).thenReturn(td);

        ObjectNode props = mapper.createObjectNode().put("Family", "web");
        ObjectNode docker = props.putArray("Volumes").addObject().put("Name", "docker")
                .putObject("DockerVolumeConfiguration");
        docker.putObject("DriverOpts").put("MiXeDKey", "value");
        docker.putObject("Labels").put("TeamName", "platform");

        provisioner.provision(resource("AWS::ECS::TaskDefinition", "TaskDef"), props, ctx());

        assertEquals(Map.of("dockerVolumeConfiguration", Map.of(
                "driverOpts", Map.of("MiXeDKey", "value"),
                "labels", Map.of("TeamName", "platform"))), registered().getVolumes().get(0).unparsed());
    }

    /**
     * Measured (eu-west-1, 2026-10-19): the ECS handler converts text to the integers and booleans
     * its model declares, and a value it cannot convert fails the resource with its model
     * validation message before anything is registered.
     */
    @Test
    void taskDefinitionValuesAreReadAsTheEcsHandlerConvertsThem() {
        TaskDefinition td = new TaskDefinition();
        td.setTaskDefinitionArn(TASK_DEF_ARN);
        when(ecs.registerTaskDefinition(any(RegisterTaskDefinitionRequest.class), eq(REGION))).thenReturn(td);
        ObjectNode props = mapper.createObjectNode().put("Family", "web");
        props.putArray("ContainerDefinitions").addObject()
                .put("Name", "app").put("Image", "nginx:1").put("Cpu", " 64").put("Memory", "+128")
                .put("Essential", "False");

        provisioner.provision(resource("AWS::ECS::TaskDefinition", "TaskDef"), props, ctx());

        RegisterTaskDefinitionRequest request = registered();
        assertEquals("web", request.getFamily());
        assertNull(request.getNetworkMode());
        assertNull(request.getCpu());
        ContainerDefinition def = request.getContainerDefinitions().get(0);
        assertEquals(64, def.getCpu());
        assertEquals(128, def.getMemory());
        assertFalse(def.isEssential());

        ((ObjectNode) props.get("ContainerDefinitions").get(0)).put("Memory", "abc");
        AwsException e = assertThrows(AwsException.class,
                () -> provisioner.provision(resource("AWS::ECS::TaskDefinition", "TaskDef"), props, ctx()));
        assertEquals("Model validation failed (#/ContainerDefinitions/0/Memory: expected type: Integer, found: String."
                + " This may occur when a numeric value exceeds 32-bit integer max (2147483647). Consider using"
                + " 'number' type or ensure value fits in integer range.\n#/ContainerDefinitions/0/Cpu: expected"
                + " type: Integer, found: String. This may occur when a numeric value exceeds 32-bit integer max"
                + " (2147483647). Consider using 'number' type or ensure value fits in integer range.\n"
                + "#/ContainerDefinitions/0/Essential: expected type: Boolean, found: String)", e.getMessage());
        verifyNoMoreInteractions(ecs);
    }

    @Test
    void containerLinuxParametersReachTheTaskDefinitionInTheApiShape() {
        TaskDefinition td = new TaskDefinition();
        td.setTaskDefinitionArn(TASK_DEF_ARN);
        when(ecs.registerTaskDefinition(any(RegisterTaskDefinitionRequest.class), eq(REGION))).thenReturn(td);

        ObjectNode props = mapper.createObjectNode().put("Family", "web");
        ObjectNode container = props.putArray("ContainerDefinitions").addObject()
                .put("Name", "app").put("Image", "nginx:1");
        ObjectNode linux = container.putObject("LinuxParameters")
                .put("InitProcessEnabled", true).put("MaxSwap", 512).put("SharedMemorySize", 256)
                .put("Swappiness", 10);
        ObjectNode capabilities = linux.putObject("Capabilities");
        capabilities.putArray("Add").add("SYS_PTRACE");
        capabilities.putArray("Drop").add("NET_RAW").add("MKNOD");
        ObjectNode device = linux.putArray("Devices").addObject()
                .put("HostPath", "/dev/fuse").put("ContainerPath", "/dev/fuse");
        device.putArray("Permissions").add("read").add("write");
        ObjectNode tmpfs = linux.putArray("Tmpfs").addObject().put("ContainerPath", "/scratch").put("Size", 64);
        tmpfs.putArray("MountOptions").add("noexec").add("nosuid");

        provisioner.provision(resource("AWS::ECS::TaskDefinition", "TaskDef"), props, ctx());

        assertEquals(Map.of("linuxParameters", Map.of(
                        "capabilities", Map.of("add", List.of("SYS_PTRACE"), "drop", List.of("NET_RAW", "MKNOD")),
                        "devices", List.of(Map.of("hostPath", "/dev/fuse", "containerPath", "/dev/fuse",
                                "permissions", List.of("read", "write"))),
                        "initProcessEnabled", true,
                        "maxSwap", 512,
                        "sharedMemorySize", 256,
                        "swappiness", 10,
                        "tmpfs", List.of(Map.of("containerPath", "/scratch", "mountOptions", List.of("noexec", "nosuid"),
                                "size", 64)))),
                registeredContainer().getUnparsed());
    }

    /** Text a parameter resolved to is converted as the ECS handler converts it (measured). */
    @Test
    void linuxParametersGivenAsTextAreReadAsTheEcsHandlerConvertsThem() {
        TaskDefinition td = new TaskDefinition();
        td.setTaskDefinitionArn(TASK_DEF_ARN);
        when(ecs.registerTaskDefinition(any(RegisterTaskDefinitionRequest.class), eq(REGION))).thenReturn(td);

        ObjectNode props = mapper.createObjectNode().put("Family", "web");
        props.putArray("ContainerDefinitions").addObject().put("Name", "app").put("Image", "nginx:1")
                .putObject("LinuxParameters").put("InitProcessEnabled", "TRUE").put("SharedMemorySize", "64");

        provisioner.provision(resource("AWS::ECS::TaskDefinition", "TaskDef"), props, ctx());

        assertEquals(Map.of("linuxParameters", Map.of("initProcessEnabled", true, "sharedMemorySize", 64,
                        "devices", List.of(), "tmpfs", List.of())),
                registeredContainer().getUnparsed());
    }

    @Test
    void aContainerWithoutLinuxParametersCarriesNone() {
        TaskDefinition td = new TaskDefinition();
        td.setTaskDefinitionArn(TASK_DEF_ARN);
        when(ecs.registerTaskDefinition(any(RegisterTaskDefinitionRequest.class), eq(REGION))).thenReturn(td);

        ObjectNode props = mapper.createObjectNode().put("Family", "web");
        props.putArray("ContainerDefinitions").addObject().put("Name", "app").put("Image", "nginx:1");
        provisioner.provision(resource("AWS::ECS::TaskDefinition", "TaskDef"), props, ctx());

        assertNull(registeredContainer().getUnparsed());
    }

    private RegisterTaskDefinitionRequest registered() {
        ArgumentCaptor<RegisterTaskDefinitionRequest> request = ArgumentCaptor.forClass(RegisterTaskDefinitionRequest.class);
        verify(ecs).registerTaskDefinition(request.capture(), eq(REGION));
        return request.getValue();
    }

    /** A CreateService request for {@code service} in {@code cluster} that declares TASK_DEF_ARN and nothing else. */
    private static CreateServiceRequest creating(String cluster, String service) {
        return argThat(request -> request != null && cluster.equals(request.getCluster())
                && service.equals(request.getServiceName()) && TASK_DEF_ARN.equals(request.getTaskDefinition())
                && request.getDesiredCount() == 1 && request.getLaunchType() == null
                && request.getNetworkConfiguration() == null);
    }

    /** An UpdateService request for {@code service} in {@code cluster} with this task definition and desired count (null: none sent). */
    private static UpdateServiceRequest updating(String cluster, String service, String taskDefinition,
                                                 Integer desiredCount) {
        return argThat(request -> request != null && cluster.equals(request.getCluster())
                && service.equals(request.getService()) && taskDefinition.equals(request.getTaskDefinition())
                && Objects.equals(desiredCount, request.getDesiredCount())
                && request.getNetworkConfiguration() == null);
    }

    private ContainerDefinition registeredContainer() {
        return registered().getContainerDefinitions().get(0);
    }

    @Test
    void taskDefinitionWithoutFamilyGeneratesOneAndIgnoresAnUnknownNetworkMode() {
        TaskDefinition td = new TaskDefinition();
        td.setTaskDefinitionArn(TASK_DEF_ARN);
        when(ecs.registerTaskDefinition(any(RegisterTaskDefinitionRequest.class), eq(REGION))).thenReturn(td);

        StackResource r = resource("AWS::ECS::TaskDefinition", "TaskDef");
        provisioner.provision(r, mapper.createObjectNode().put("NetworkMode", "not-a-mode"), ctx());

        RegisterTaskDefinitionRequest request = registered();
        assertTrue(request.getFamily().startsWith("my-stack-TaskDef-"), request.getFamily());
        assertNull(request.getNetworkMode());
    }

    @Test
    void serviceIsCreatedWithTheParsedLoadBalancersAndNetwork() {
        when(ecs.createService(any(CreateServiceRequest.class), eq(REGION))).thenReturn(service("front"));
        ObjectNode props = mapper.createObjectNode()
                .put("Cluster", "web").put("ServiceName", "front").put("TaskDefinition", TASK_DEF_ARN)
                .put("DesiredCount", "2").put("LaunchType", "FARGATE");
        props.putArray("LoadBalancers").addObject()
                .put("TargetGroupArn", "arn:aws:elasticloadbalancing:tg").put("ContainerName", "app").put("ContainerPort", 80);
        ObjectNode awsvpc = props.putObject("NetworkConfiguration").putObject("AwsvpcConfiguration");
        awsvpc.putArray("Subnets").add("subnet-1").add("subnet-2");
        awsvpc.putArray("SecurityGroups").add("sg-1");
        awsvpc.put("AssignPublicIp", "ENABLED");

        StackResource r = resource("AWS::ECS::Service", "Service");
        provisioner.provision(r, props, ctx());

        assertEquals(SERVICE_ARN, r.getPhysicalId());
        assertEquals("front", r.getAttributes().get("Name"));
        assertEquals(SERVICE_ARN, r.getAttributes().get("ServiceArn"));
        assertEquals(Set.of("Name", "ServiceArn", EcsCfnProvisioner.SERVICE_TAG_KEYS_ATTR), r.getAttributes().keySet());
        ArgumentCaptor<CreateServiceRequest> request = ArgumentCaptor.forClass(CreateServiceRequest.class);
        verify(ecs).createService(request.capture(), eq(REGION));
        assertEquals("web", request.getValue().getCluster());
        assertEquals("front", request.getValue().getServiceName());
        assertEquals(TASK_DEF_ARN, request.getValue().getTaskDefinition());
        assertEquals(2, request.getValue().getDesiredCount());
        assertEquals(LaunchType.FARGATE, request.getValue().getLaunchType());
        assertNull(request.getValue().getServiceRegistries());
        assertNull(request.getValue().getDeploymentConfiguration());
        assertNull(request.getValue().getCapacityProviderStrategy());
        List<EcsLoadBalancer> lbs = request.getValue().getLoadBalancers();
        assertEquals("app", lbs.get(0).getContainerName());
        assertEquals(80, lbs.get(0).getContainerPort());
        NetworkConfiguration net = request.getValue().getNetworkConfiguration();
        assertEquals(List.of("subnet-1", "subnet-2"), net.getAwsvpcConfiguration().getSubnets());
        assertEquals("ENABLED", net.getAwsvpcConfiguration().getAssignPublicIp());
    }

    @Test
    void anUnchangedServiceIsUpdatedInPlaceOnTheSecondPass() {
        when(ecs.updateService(updating("web", "front", TASK_DEF_ARN, 3), eq(REGION)))
                .thenReturn(service("front"));
        StackResource r = resource("AWS::ECS::Service", "Service");
        r.getAttributes().put("Name", "front");
        ObjectNode props = mapper.createObjectNode()
                .put("Cluster", "web").put("ServiceName", "front").put("TaskDefinition", TASK_DEF_ARN)
                .put("DesiredCount", "3");

        provisioner.provision(r, props, ctx(SERVICE_ARN));

        assertEquals(SERVICE_ARN, r.getPhysicalId());
        verify(ecs).updateService(updating("web", "front", TASK_DEF_ARN, 3), eq(REGION));
        verify(ecs, never()).createService(any(CreateServiceRequest.class), anyString());
    }

    @Test
    void anUnnamedServiceKeepsTheNameItGotAtCreateTime() {
        when(ecs.updateService(updating("web", "my-stack-Service-abc", TASK_DEF_ARN, null), eq(REGION)))
                .thenReturn(service("my-stack-Service-abc"));
        StackResource r = resource("AWS::ECS::Service", "Service");
        r.getAttributes().put("Name", "my-stack-Service-abc");

        provisioner.provision(r, mapper.createObjectNode().put("Cluster", "web").put("TaskDefinition", TASK_DEF_ARN),
                ctx("arn:aws:ecs:us-east-1:000000000000:service/web/my-stack-Service-abc"));

        verify(ecs).updateService(updating("web", "my-stack-Service-abc", TASK_DEF_ARN, null), eq(REGION));
    }

    @Test
    void aRenamedServiceIsCreatedAsAReplacement() {
        when(ecs.createService(creating("web", "front-v2"), eq(REGION))).thenReturn(service("front-v2"));
        StackResource r = resource("AWS::ECS::Service", "Service");
        r.getAttributes().put("Name", "front");

        provisioner.provision(r, mapper.createObjectNode()
                .put("Cluster", "web").put("ServiceName", "front-v2").put("TaskDefinition", TASK_DEF_ARN),
                ctx(SERVICE_ARN));

        assertNotEquals(SERVICE_ARN, r.getPhysicalId());
        assertEquals("front-v2", r.getAttributes().get("Name"));
        verify(ecs, never()).updateService(any(UpdateServiceRequest.class), anyString());
    }

    @Test
    void aServiceMovedToAnotherClusterIsCreatedAsAReplacementAndTheOldOneCleanedUpAfterCommit() {
        EcsServiceModel moved = service("front");
        moved.setServiceArn("arn:aws:ecs:us-east-1:000000000000:service/batch/front");
        when(ecs.createService(creating("batch", "front"), eq(REGION))).thenReturn(moved);
        StackResource r = resource("AWS::ECS::Service", "Service");
        r.setPhysicalId(SERVICE_ARN);
        r.getAttributes().put("Name", "front");

        r = ProvisionContexts.provisionUpdate(provisioner, r, mapper.createObjectNode()
                .put("Cluster", "batch").put("ServiceName", "front").put("TaskDefinition", TASK_DEF_ARN), ctx(SERVICE_ARN));

        // Cluster is create-only: same name, other cluster is a replacement, never an in-place update
        // against a service the new cluster may not have (or may have under another owner).
        verify(ecs, never()).updateService(any(UpdateServiceRequest.class), anyString());
        assertEquals(moved.getServiceArn(), r.getPhysicalId());
        assertTrue(provisioner.hasReplacementUpdate(r));
        assertEquals(SERVICE_ARN, provisioner.updateCleanupPhysicalId(r));

        UpdateCleanupResult cleanup = provisioner.completeUpdate(r);

        InOrder order = inOrder(ecs);
        order.verify(ecs).createService(creating("batch", "front"), eq(REGION));
        order.verify(ecs).deleteService("web", "front", true, REGION);
        assertEquals(new UpdateCleanupResult(true, true, SERVICE_ARN, 0, null), cleanup);
        provisioner.clearUpdate(r);
        assertFalse(provisioner.hasReplacementUpdate(r));
    }

    @Test
    void theClusterGivenAsAnArnStillCountsAsTheSameCluster() {
        when(ecs.updateService(updating(CLUSTER_ARN, "front", TASK_DEF_ARN, null), eq(REGION)))
                .thenReturn(service("front"));
        StackResource r = resource("AWS::ECS::Service", "Service");
        r.setPhysicalId(SERVICE_ARN);
        r.getAttributes().put("Name", "front");

        r = ProvisionContexts.provisionUpdate(provisioner, r, mapper.createObjectNode()
                .put("Cluster", CLUSTER_ARN).put("ServiceName", "front").put("TaskDefinition", TASK_DEF_ARN), ctx(SERVICE_ARN));

        verify(ecs).updateService(updating(CLUSTER_ARN, "front", TASK_DEF_ARN, null), eq(REGION));
        assertFalse(provisioner.hasReplacementUpdate(r), "an in-place update owes no cleanup");
    }

    @Test
    void aCreatedServiceIsAwaitedUntilStableBeforeTheResourceCompletes() {
        EcsServiceModel created = service("front");
        when(ecs.createService(creating("web", "front"), eq(REGION))).thenReturn(created);
        StackResource r = resource("AWS::ECS::Service", "Service");

        provisioner.provision(r, mapper.createObjectNode()
                .put("Cluster", "web").put("ServiceName", "front").put("TaskDefinition", TASK_DEF_ARN), ctx());

        InOrder order = inOrder(ecs);
        order.verify(ecs).createService(creating("web", "front"), eq(REGION));
        order.verify(ecs).awaitServiceStable(created);
        assertEquals(Set.of("Name", "ServiceArn", EcsCfnProvisioner.SERVICE_TAG_KEYS_ATTR), r.getAttributes().keySet(),
                "a stable service is no longer marked for the create rollback");
    }

    @Test
    void anInPlaceUpdateIsAwaitedUntilStableBeforeTheResourceCompletes() {
        EcsServiceModel updated = service("front");
        when(ecs.updateService(updating("web", "front", TASK_DEF_ARN, 3), eq(REGION)))
                .thenReturn(updated);
        StackResource r = resource("AWS::ECS::Service", "Service");
        r.getAttributes().put("Name", "front");

        provisioner.provision(r, mapper.createObjectNode()
                .put("Cluster", "web").put("ServiceName", "front").put("TaskDefinition", TASK_DEF_ARN)
                .put("DesiredCount", "3"), ctx(SERVICE_ARN));

        InOrder order = inOrder(ecs);
        order.verify(ecs).updateService(updating("web", "front", TASK_DEF_ARN, 3), eq(REGION));
        order.verify(ecs).awaitServiceStable(updated);
    }

    @Test
    void aCreatedServiceThatDoesNotStabilizeFailsAndStaysOwnedForTheCreateRollback() {
        EcsServiceModel created = service("front");
        when(ecs.createService(creating("web", "front"), eq(REGION))).thenReturn(created);
        doThrow(new AwsException("NotStabilized", "Service " + SERVICE_ARN + " did not stabilize.", 500))
                .when(ecs).awaitServiceStable(created);
        StackResource r = resource("AWS::ECS::Service", "Service");

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, mapper.createObjectNode()
                .put("Cluster", "web").put("ServiceName", "front").put("TaskDefinition", TASK_DEF_ARN), ctx()));

        assertEquals("Service " + SERVICE_ARN + " did not stabilize.", e.getMessage());
        // The stack's create rollback deletes a CREATE_FAILED resource only when it is marked owned.
        assertEquals(SERVICE_ARN, r.getPhysicalId());
        assertEquals("true", r.getAttributes().get(CfnRollback.ROLLBACK_OWNED_ATTR));
        verify(ecs, never()).deleteService(anyString(), anyString(), eq(true), anyString());
    }

    @Test
    void aReplacementThatDoesNotStabilizeIsDeletedBeforeTheUpdateFails() {
        EcsServiceModel replacement = service("front-v2");
        when(ecs.createService(creating("web", "front-v2"), eq(REGION))).thenReturn(replacement);
        doThrow(new AwsException("NotStabilized", "did not stabilize", 500))
                .when(ecs).awaitServiceStable(replacement);
        StackResource r = resource("AWS::ECS::Service", "Service");
        r.getAttributes().put("Name", "front");

        assertThrows(AwsException.class, () -> provisioner.provision(r, mapper.createObjectNode()
                .put("Cluster", "web").put("ServiceName", "front-v2").put("TaskDefinition", TASK_DEF_ARN),
                ctx(SERVICE_ARN)));

        // The engine restores the prior resource on a failed update and never learns the new ARN,
        // so the replacement is removed here; the prior service is left alone.
        verify(ecs).deleteService("web", "front-v2", true, REGION);
        verify(ecs, never()).deleteService("web", "front", true, REGION);
        assertNull(r.getAttributes().get(CfnRollback.ROLLBACK_OWNED_ATTR));
        assertNull(r.getAttributes().get(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
    }

    @Test
    void aReplacementThatCannotBeDeletedEitherReportsTheRollbackFailure() {
        EcsServiceModel replacement = service("front-v2");
        when(ecs.createService(creating("web", "front-v2"), eq(REGION))).thenReturn(replacement);
        AwsException notStable = new AwsException("NotStabilized", "did not stabilize", 500);
        doThrow(notStable).when(ecs).awaitServiceStable(replacement);
        doThrow(new AwsException("ServerException", "busy", 500))
                .when(ecs).deleteService("web", "front-v2", true, REGION);
        StackResource r = resource("AWS::ECS::Service", "Service");
        r.getAttributes().put("Name", "front");

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, mapper.createObjectNode()
                .put("Cluster", "web").put("ServiceName", "front-v2").put("TaskDefinition", TASK_DEF_ARN),
                ctx(SERVICE_ARN)));

        assertEquals(notStable, e, "the stabilization failure is what fails the update");
        assertEquals("busy", e.getSuppressed()[0].getMessage());
        assertTrue(r.getAttributes().get(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR)
                .contains(replacement.getServiceArn()));
    }

    @Test
    void anInPlaceUpdateWhoseRestoreFailsReportsTheRollbackFailure() {
        EcsServiceModel prior = service("front");
        prior.setTaskDefinition(TASK_DEF_ARN);
        prior.setDesiredCount(1);
        when(ecs.serviceByArn(SERVICE_ARN)).thenReturn(prior);
        EcsServiceModel updated = service("front");
        when(ecs.updateService(updating("web", "front", TASK_DEF_ARN, 3), eq(REGION)))
                .thenReturn(updated);
        AwsException notStable = new AwsException("NotStabilized", "did not stabilize", 500);
        doThrow(notStable).when(ecs).awaitServiceStable(updated);
        when(ecs.updateService(updating("web", "front", TASK_DEF_ARN, 1), eq(REGION)))
                .thenThrow(new AwsException("ServerException", "busy", 500));
        StackResource r = resource("AWS::ECS::Service", "Service");
        r.getAttributes().put("Name", "front");

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, mapper.createObjectNode()
                .put("Cluster", "web").put("ServiceName", "front").put("TaskDefinition", TASK_DEF_ARN)
                .put("DesiredCount", "3"), ctx(SERVICE_ARN)));

        assertEquals(notStable, e, "the stabilization failure is what fails the update");
        assertEquals("busy", e.getSuppressed()[0].getMessage());
        verify(ecs).updateService(updating("web", "front", TASK_DEF_ARN, 1), eq(REGION));
        assertTrue(r.getAttributes().get(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR).contains(SERVICE_ARN));
    }

    @Test
    void anInPlaceUpdateThatDoesNotStabilizeAwaitsTheRestoredConfiguration() {
        EcsServiceModel prior = service("front");
        prior.setTaskDefinition(TASK_DEF_ARN);
        prior.setDesiredCount(1);
        when(ecs.serviceByArn(SERVICE_ARN)).thenReturn(prior);
        EcsServiceModel updated = service("front");
        when(ecs.updateService(updating("web", "front", TASK_DEF_ARN, 3), eq(REGION))).thenReturn(updated);
        doThrow(new AwsException("NotStabilized", "did not stabilize", 500)).when(ecs).awaitServiceStable(updated);
        EcsServiceModel restored = service("front");
        when(ecs.updateService(updating("web", "front", TASK_DEF_ARN, 1), eq(REGION))).thenReturn(restored);
        StackResource r = resource("AWS::ECS::Service", "Service");
        r.getAttributes().put("Name", "front");

        assertThrows(AwsException.class, () -> provisioner.provision(r, mapper.createObjectNode()
                .put("Cluster", "web").put("ServiceName", "front").put("TaskDefinition", TASK_DEF_ARN)
                .put("DesiredCount", "3"), ctx(SERVICE_ARN)));

        InOrder order = inOrder(ecs);
        order.verify(ecs).updateService(updating("web", "front", TASK_DEF_ARN, 1), eq(REGION));
        order.verify(ecs).awaitServiceStable(restored);
        assertNull(r.getAttributes().get(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
    }

    @Test
    void anInPlaceUpdateThatDoesNotStabilizePutsBackTheTaskSettingsItDeclared() {
        EcsServiceModel prior = service("front");
        prior.setTaskDefinition(TASK_DEF_ARN);
        prior.setEnableECSManagedTags(true);
        when(ecs.serviceByArn(SERVICE_ARN)).thenReturn(prior);
        EcsServiceModel updated = service("front");
        EcsServiceModel restored = service("front");
        when(ecs.updateService(any(UpdateServiceRequest.class), eq(REGION))).thenReturn(updated, restored);
        doThrow(new AwsException("NotStabilized", "did not stabilize", 500)).when(ecs).awaitServiceStable(updated);
        StackResource r = resource("AWS::ECS::Service", "Service");
        r.getAttributes().put("Name", "front");

        assertThrows(AwsException.class, () -> provisioner.provision(r, mapper.createObjectNode()
                .put("Cluster", "web").put("ServiceName", "front").put("TaskDefinition", TASK_DEF_ARN)
                .put("EnableExecuteCommand", true).put("PropagateTags", "SERVICE")
                .put("HealthCheckGracePeriodSeconds", 30), ctx(SERVICE_ARN)));

        ArgumentCaptor<UpdateServiceRequest> requests = ArgumentCaptor.forClass(UpdateServiceRequest.class);
        verify(ecs, times(2)).updateService(requests.capture(), eq(REGION));
        UpdateServiceRequest update = requests.getAllValues().getFirst();
        assertEquals(true, update.getEnableExecuteCommand());
        assertNull(update.getEnableECSManagedTags());
        assertEquals("SERVICE", update.getPropagateTags());
        assertEquals(30, update.getHealthCheckGracePeriodSeconds());
        UpdateServiceRequest restore = requests.getAllValues().getLast();
        assertEquals(false, restore.getEnableExecuteCommand());
        assertNull(restore.getEnableECSManagedTags());
        assertEquals("NONE", restore.getPropagateTags());
        assertEquals(0, restore.getHealthCheckGracePeriodSeconds());
    }

    @ParameterizedTest
    @ValueSource(strings = {"NONE", "service", ""})
    void anUnsupportedPropagateTagsIsRefusedBeforeTheServiceIsCreated(String value) {
        ObjectNode props = mapper.createObjectNode()
                .put("Cluster", "web").put("TaskDefinition", TASK_DEF_ARN).put("PropagateTags", value);

        AwsException refused = assertThrows(AwsException.class,
                () -> provisioner.provision(resource("AWS::ECS::Service", "Service"), props, ctx()));

        assertEquals("InvalidRequest", refused.getErrorCode());
        assertEquals("Model validation failed (#/PropagateTags: " + value + " is not a valid enum value)",
                refused.getMessage());
        verify(ecs, never()).createService(any(CreateServiceRequest.class), anyString());
    }

    @Test
    void aServiceIsCreatedWithTheTemplatesTags() {
        when(ecs.createService(any(CreateServiceRequest.class), eq(REGION))).thenReturn(service("front"));

        provisioner.provision(resource("AWS::ECS::Service", "Service"), withTeamTag("core"), ctx());

        ArgumentCaptor<CreateServiceRequest> create = ArgumentCaptor.forClass(CreateServiceRequest.class);
        verify(ecs).createService(create.capture(), eq(REGION));
        assertEquals(Map.of("team", "core"), create.getValue().getTags());
    }

    @Test
    void aServiceTagTheEcsApiRefusesIsRefusedBeforeTheServiceIsCreated() {
        AwsException refused = assertThrows(AwsException.class, () -> provisioner.provision(
                resource("AWS::ECS::Service", "Service"), withTeamTag("v".repeat(257)), ctx()));

        assertEquals("InvalidParameterException", refused.getErrorCode());
        verify(ecs, never()).createService(any(CreateServiceRequest.class), anyString());
    }

    @Test
    void aServiceTagWithAReservedKeyIsRefusedBeforeTheServiceIsCreated() {
        ObjectNode props = withTeamTag("core");
        props.withArray("Tags").addObject().put("Key", "aws:ecs:serviceName").put("Value", "other");

        AwsException refused = assertThrows(AwsException.class,
                () -> provisioner.provision(resource("AWS::ECS::Service", "Service"), props, ctx()));

        assertEquals("InvalidParameterException", refused.getErrorCode());
        assertEquals("Tag keys cannot start with aws:, which is reserved for AWS use.", refused.getMessage());
        verify(ecs, never()).createService(any(CreateServiceRequest.class), anyString());
    }

    @Test
    void anUpdateDrivesTheStacksOwnServiceTagsBeforeItStartsTasks() {
        EcsServiceModel prior = service("front");
        prior.setTags(Map.of("team", "core", "env", "dev", "owner", "ops"));
        when(ecs.serviceByArn(SERVICE_ARN)).thenReturn(prior);
        when(ecs.updateService(any(UpdateServiceRequest.class), eq(REGION))).thenReturn(prior);
        StackResource r = taggedService();

        provisioner.provision(r, withTeamTag("platform"), ctx(SERVICE_ARN));

        InOrder order = inOrder(ecs);
        order.verify(ecs).untagResource(SERVICE_ARN, List.of("env"));
        order.verify(ecs).tagResource(SERVICE_ARN, Map.of("team", "platform"));
        order.verify(ecs).updateService(any(UpdateServiceRequest.class), eq(REGION));
        assertEquals("[\"team\"]", r.getAttributes().get(EcsCfnProvisioner.SERVICE_TAG_KEYS_ATTR));
    }

    @Test
    void aRefusedUpdatePutsTheServiceTagsBack() {
        EcsServiceModel prior = service("front");
        prior.setTags(Map.of("team", "core", "env", "dev", "owner", "ops"));
        when(ecs.serviceByArn(SERVICE_ARN)).thenReturn(prior);
        AwsException refused = new AwsException("InvalidParameterException", "refused", 400);
        when(ecs.updateService(any(UpdateServiceRequest.class), eq(REGION))).thenThrow(refused);

        assertSame(refused, assertThrows(AwsException.class,
                () -> provisioner.provision(taggedService(), withTeamTag("platform"), ctx(SERVICE_ARN))));

        InOrder order = inOrder(ecs);
        order.verify(ecs).tagResource(SERVICE_ARN, Map.of("team", "platform"));
        order.verify(ecs).updateService(any(UpdateServiceRequest.class), eq(REGION));
        order.verify(ecs).tagResource(SERVICE_ARN, Map.of("team", "core", "env", "dev"));
    }

    @Test
    void anUpdateThatDoesNotStabilizePutsTheServiceTagsBackBeforeItRestartsTasks() {
        EcsServiceModel prior = service("front");
        prior.setTags(Map.of("owner", "ops"));
        when(ecs.serviceByArn(SERVICE_ARN)).thenReturn(prior);
        EcsServiceModel updated = service("front");
        EcsServiceModel restored = service("front");
        when(ecs.updateService(any(UpdateServiceRequest.class), eq(REGION))).thenReturn(updated, restored);
        doThrow(new AwsException("NotStabilized", "did not stabilize", 500)).when(ecs).awaitServiceStable(updated);

        assertThrows(AwsException.class,
                () -> provisioner.provision(taggedService(), withTeamTag("platform"), ctx(SERVICE_ARN)));

        InOrder order = inOrder(ecs);
        order.verify(ecs).awaitServiceStable(updated);
        order.verify(ecs).untagResource(SERVICE_ARN, List.of("team", "env"));
        order.verify(ecs).updateService(any(UpdateServiceRequest.class), eq(REGION));
        order.verify(ecs).awaitServiceStable(restored);
    }

    /** A service whose last deployment wrote the tags {@code team} and {@code env}. */
    private StackResource taggedService() {
        StackResource r = resource("AWS::ECS::Service", "Service");
        r.getAttributes().put("Name", "front");
        r.getAttributes().put(EcsCfnProvisioner.SERVICE_TAG_KEYS_ATTR, "[\"team\",\"env\"]");
        return r;
    }

    private ObjectNode withTeamTag(String value) {
        ObjectNode props = serviceProps();
        props.putArray("Tags").addObject().put("Key", "team").put("Value", value);
        return props;
    }

    @Test
    void anInPlaceUpdateWhoseRestoreDoesNotStabilizeReportsTheRollbackFailure() {
        EcsServiceModel prior = service("front");
        prior.setTaskDefinition(TASK_DEF_ARN);
        prior.setDesiredCount(1);
        when(ecs.serviceByArn(SERVICE_ARN)).thenReturn(prior);
        EcsServiceModel updated = service("front");
        when(ecs.updateService(updating("web", "front", TASK_DEF_ARN, 3), eq(REGION))).thenReturn(updated);
        AwsException notStable = new AwsException("NotStabilized", "did not stabilize", 500);
        doThrow(notStable).when(ecs).awaitServiceStable(updated);
        EcsServiceModel restored = service("front");
        when(ecs.updateService(updating("web", "front", TASK_DEF_ARN, 1), eq(REGION))).thenReturn(restored);
        doThrow(new AwsException("NotStabilized", "restore did not stabilize", 500))
                .when(ecs).awaitServiceStable(restored);
        StackResource r = resource("AWS::ECS::Service", "Service");
        r.getAttributes().put("Name", "front");

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, mapper.createObjectNode()
                .put("Cluster", "web").put("ServiceName", "front").put("TaskDefinition", TASK_DEF_ARN)
                .put("DesiredCount", "3"), ctx(SERVICE_ARN)));

        assertEquals(notStable, e, "the stabilization failure is what fails the update");
        assertEquals("restore did not stabilize", e.getSuppressed()[0].getMessage());
        assertTrue(r.getAttributes().get(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR).contains(SERVICE_ARN));
    }

    @Test
    void aTaskDefinitionTagWithAReservedKeyIsRefusedBeforeTheRevisionIsRegistered() {
        ObjectNode props = mapper.createObjectNode().put("Family", "web");
        props.putArray("Tags").addObject().put("Key", "aws:team").put("Value", "core");

        AwsException refused = assertThrows(AwsException.class,
                () -> provisioner.provision(resource("AWS::ECS::TaskDefinition", "TaskDef"), props, ctx()));

        assertEquals("Tag keys cannot start with aws:, which is reserved for AWS use.", refused.getMessage());
        verify(ecs, never()).registerTaskDefinition(any(RegisterTaskDefinitionRequest.class), anyString());
    }

    @Test
    void aTaskDefinitionUpdateDeregistersTheDisplacedRevisionAfterCommit() {
        TaskDefinition next = new TaskDefinition();
        next.setTaskDefinitionArn(TASK_DEF_ARN.replace(":3", ":4"));
        when(ecs.registerTaskDefinition(any(RegisterTaskDefinitionRequest.class), eq(REGION))).thenReturn(next);
        StackResource r = resource("AWS::ECS::TaskDefinition", "TaskDef");

        r.setPhysicalId(TASK_DEF_ARN);
        r = ProvisionContexts.provisionUpdate(provisioner, r,
                mapper.createObjectNode().put("Family", "web"), ctx(TASK_DEF_ARN));

        assertEquals(next.getTaskDefinitionArn(), r.getPhysicalId());
        assertEquals(TASK_DEF_ARN, provisioner.updateCleanupPhysicalId(r));
        assertEquals(new UpdateCleanupResult(true, true, TASK_DEF_ARN, 0, null), provisioner.completeUpdate(r));
        verify(ecs).deregisterTaskDefinition(TASK_DEF_ARN, REGION);
    }

    @Test
    void aRetainedDisplacedEntityIsNotDeletedAndAFailingDeleteIsRetriedThreeTimes() {
        TaskDefinition next = new TaskDefinition();
        next.setTaskDefinitionArn(TASK_DEF_ARN.replace(":3", ":4"));
        when(ecs.registerTaskDefinition(any(RegisterTaskDefinitionRequest.class), eq(REGION))).thenReturn(next);

        StackResource retained = resource("AWS::ECS::TaskDefinition", "TaskDef");
        retained.setPhysicalId(TASK_DEF_ARN);
        retained = ProvisionContexts.provisionUpdate(provisioner, retained,
                mapper.createObjectNode().put("Family", "web"), ctx(TASK_DEF_ARN));
        retained.setUpdateReplacePolicy("Retain");
        assertNull(provisioner.updateCleanupPhysicalId(retained));
        assertEquals(new UpdateCleanupResult(true, true, TASK_DEF_ARN, 0, null), provisioner.completeUpdate(retained));
        verify(ecs, never()).deregisterTaskDefinition(anyString(), anyString());

        StackResource failing = resource("AWS::ECS::TaskDefinition", "TaskDef");
        failing.setPhysicalId(TASK_DEF_ARN);
        failing = ProvisionContexts.provisionUpdate(provisioner, failing,
                mapper.createObjectNode().put("Family", "web"), ctx(TASK_DEF_ARN));
        doThrow(new AwsException("ServerException", "busy", 500)).when(ecs).deregisterTaskDefinition(TASK_DEF_ARN, REGION);
        UpdateCleanupResult first = provisioner.completeUpdate(failing);
        assertFalse(first.complete());
        assertEquals(1, first.attempts());
        provisioner.completeUpdate(failing);
        UpdateCleanupResult third = provisioner.completeUpdate(failing);
        assertEquals(3, third.attempts());
        assertEquals("busy", third.failureReason());
        UpdateCleanupResult givenUp = provisioner.completeUpdate(failing);
        assertEquals(3, givenUp.attempts(), "no fourth attempt");
        verify(ecs, Mockito.times(3)).deregisterTaskDefinition(TASK_DEF_ARN, REGION);
    }

    @Test
    void aFailedStackUpdateRollsAReplacementBackToThePriorServiceAndDeletesTheReplacement() {
        EcsServiceModel moved = service("front");
        moved.setServiceArn("arn:aws:ecs:us-east-1:000000000000:service/batch/front");
        when(ecs.createService(creating("batch", "front"), eq(REGION))).thenReturn(moved);
        StackResource r = resource("AWS::ECS::Service", "Service");
        r.setPhysicalId(SERVICE_ARN);
        r.getAttributes().put("Name", "front");
        r.getAttributes().put("ServiceArn", SERVICE_ARN);
        r = ProvisionContexts.provisionUpdate(provisioner, r, mapper.createObjectNode()
                .put("Cluster", "batch").put("ServiceName", "front").put("TaskDefinition", TASK_DEF_ARN), ctx(SERVICE_ARN));
        assertEquals(moved.getServiceArn(), r.getAttributes().get("ServiceArn"));

        assertTrue(provisioner.rollbackUpdate(r));

        // The resource names the prior service again, with the attributes it had, the replacement
        // is deleted in its cluster, the prior is never touched, and the cleanup record is spent.
        assertEquals(SERVICE_ARN, r.getPhysicalId());
        assertEquals(SERVICE_ARN, r.getAttributes().get("ServiceArn"));
        assertEquals("front", r.getAttributes().get("Name"));
        verify(ecs).deleteService("batch", "front", true, REGION);
        verify(ecs, never()).deleteService("web", "front", true, REGION);
        assertFalse(provisioner.hasReplacementUpdate(r));
        assertEquals(UpdateCleanupResult.notApplicable(), provisioner.completeUpdate(r));
    }

    @Test
    void anUnchangedClusterHasNothingToRollBack() {
        when(ecs.createCluster(eq("web"), eq(Map.of()), anyList(), eq(REGION))).thenReturn(cluster("web"));
        StackResource r = resource("AWS::ECS::Cluster", "Cluster");
        r.setPhysicalId("web");
        r = ProvisionContexts.provisionUpdate(provisioner, r,
                mapper.createObjectNode().put("ClusterName", "web"), ctx("web"));

        // The idempotent create changed nothing, so the rollback is complete with nothing to do.
        assertTrue(provisioner.rollbackUpdate(r));
        assertEquals("web", r.getPhysicalId());
        verify(ecs, never()).deleteCluster(anyString(), anyString());
    }

    @Test
    void clusterSettingsAreAppliedOnCreate() {
        List<ClusterSetting> enabled = List.of(new ClusterSetting("containerInsights", "enabled"));
        when(ecs.createCluster(eq("web"), eq(Map.of()), anyList(), eq(REGION))).thenAnswer(inv -> created(inv));
        StackResource r = resource("AWS::ECS::Cluster", "Cluster");

        provisioner.provision(r, clusterWithInsights("enabled"), ctx());

        // In the create itself, so no later call can fail and leave a cluster the rollback misses.
        verify(ecs).createCluster("web", Map.of(), enabled, REGION);
        verify(ecs, never()).updateClusterSettings(anyString(), any(), anyString());
        assertEquals(Set.of("Arn", EcsCfnProvisioner.CLUSTER_TAG_KEYS_ATTR), r.getAttributes().keySet());
    }

    @Test
    void aRenamedClusterTakesItsSettingsAtCreation() {
        List<ClusterSetting> enabled = List.of(new ClusterSetting("containerInsights", "enabled"));
        when(ecs.createCluster(eq("web"), eq(Map.of()), anyList(), eq(REGION))).thenAnswer(inv -> created(inv));
        StackResource r = resource("AWS::ECS::Cluster", "Cluster");
        r.setPhysicalId("old");
        ObjectNode previous = clusterWithInsights("disabled").put("ClusterName", "old");

        r = ProvisionContexts.provisionUpdate(provisioner, r, clusterWithInsights("enabled"), ctx("old", previous));

        assertEquals("web", r.getPhysicalId());
        verify(ecs).createCluster("web", Map.of(), enabled, REGION);
        verify(ecs, never()).updateClusterSettings(anyString(), any(), anyString());
        assertFalse(r.getAttributes().containsKey(CfnRollback.ECS_CLUSTER_SETTINGS_SNAPSHOT_ATTR));
        assertTrue(provisioner.hasReplacementUpdate(r));
        assertEquals("old", provisioner.updateCleanupPhysicalId(r));
        verify(ecs, never()).deleteCluster(anyString(), anyString());

        assertTrue(provisioner.completeUpdate(r).complete());
        verify(ecs).deleteCluster("old", REGION);
        verify(ecs, never()).deleteCluster("web", REGION);
    }

    @Test
    void removingTheDeclaredClusterNameCreatesAReplacementThatCanBeRolledBack() {
        when(ecs.createCluster(anyString(), eq(Map.of()), anyList(), eq(REGION)))
                .thenAnswer(inv -> created(inv));
        StackResource r = resource("AWS::ECS::Cluster", "Cluster");
        r.setPhysicalId("web");
        r.getAttributes().put("Arn", CLUSTER_ARN);
        ObjectNode previous = mapper.createObjectNode().put("ClusterName", "web");

        r = ProvisionContexts.provisionUpdate(provisioner, r, mapper.createObjectNode(), ctx("web", previous));

        String generated = r.getPhysicalId();
        assertNotEquals("web", generated, "removing ClusterName replaces the cluster");
        assertTrue(generated.startsWith("my-stack-Cluster-"), generated);
        verify(ecs).createCluster(generated, Map.of(), List.of(), REGION);
        assertTrue(provisioner.hasReplacementUpdate(r));
        assertEquals("web", provisioner.updateCleanupPhysicalId(r));
        verify(ecs, never()).deleteCluster(anyString(), anyString());

        assertTrue(provisioner.rollbackUpdate(r));
        assertEquals("web", r.getPhysicalId());
        assertEquals(CLUSTER_ARN, r.getAttributes().get("Arn"));
        verify(ecs).deleteCluster(generated, REGION);
        verify(ecs, never()).deleteCluster("web", REGION);
        assertFalse(provisioner.hasReplacementUpdate(r));
    }

    @Test
    void aClusterThatAlreadyExistsRefusesACreateAndAReplacementAndIsLeftAlone() {
        when(ecs.describeClusters(List.of("web"), REGION)).thenReturn(List.of(cluster("web")));
        StackResource added = resource("AWS::ECS::Cluster", "Cluster");
        StackResource renamed = resource("AWS::ECS::Cluster", "Cluster");
        renamed.setPhysicalId("old");
        ObjectNode props = clusterWithInsights("enabled");
        ObjectNode previous = clusterWithInsights("enabled").put("ClusterName", "old");

        for (Executable provision : List.<Executable>of(
                () -> provisioner.provision(added, props, ctx()),
                () -> provisioner.provision(renamed, props, ctx("old", previous)))) {
            assertEquals("AlreadyExists", assertThrows(AwsException.class, provision).getErrorCode());
        }

        // Without an id, neither a create rollback nor an update that added this resource deletes it.
        assertNull(added.getPhysicalId());
        assertEquals("old", renamed.getPhysicalId());
        verify(ecs, never()).createCluster(anyString(), any(), any(), anyString());
        verify(ecs, never()).updateClusterSettings(anyString(), any(), anyString());
        verify(ecs, never()).tagResource(anyString(), any());
    }

    private EcsCluster created(InvocationOnMock inv) {
        EcsCluster c = cluster(inv.getArgument(0));
        List<ClusterSetting> settings = inv.getArgument(2);
        c.setSettings(settings.isEmpty() ? null : settings);
        return c;
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = "disabled")
    void aFailedStackUpdateRestoresThePriorClusterSettings(String priorValue) {
        List<ClusterSetting> priorSettings = priorValue == null ? null : List.of(new ClusterSetting("containerInsights", priorValue));
        EcsCluster prior = cluster("web");
        prior.setSettings(priorSettings);
        when(ecs.createCluster(eq("web"), eq(Map.of()), anyList(), eq(REGION))).thenReturn(prior);
        StackResource r = resource("AWS::ECS::Cluster", "Cluster");
        r.setPhysicalId("web");
        ObjectNode previous = priorValue == null ? mapper.createObjectNode().put("ClusterName", "web")
                : clusterWithInsights(priorValue);

        r = ProvisionContexts.provisionUpdate(provisioner, r, clusterWithInsights("enhanced"), ctx("web", previous));

        assertEquals("web", r.getPhysicalId());
        assertFalse(provisioner.hasReplacementUpdate(r));
        assertNull(provisioner.updateCleanupPhysicalId(r));
        assertTrue(r.getAttributes().containsKey(CfnRollback.ECS_CLUSTER_SETTINGS_SNAPSHOT_ATTR));
        verify(ecs).updateClusterSettings("web", List.of(new ClusterSetting("containerInsights", "enhanced")), REGION);

        assertTrue(provisioner.rollbackUpdate(r));
        verify(ecs).updateClusterSettings("web", priorSettings, REGION);
        assertFalse(r.getAttributes().containsKey(CfnRollback.ECS_CLUSTER_SETTINGS_SNAPSHOT_ATTR));
    }

    @Test
    void aSettingsUpdateThatFailsPutsThePriorSettingsBackItself() {
        List<ClusterSetting> priorSettings = List.of(new ClusterSetting("containerInsights", "disabled"));
        EcsCluster prior = cluster("web");
        prior.setSettings(priorSettings);
        when(ecs.createCluster(eq("web"), eq(Map.of()), anyList(), eq(REGION))).thenReturn(prior);
        AwsException failure = new AwsException("ServerException", "write failed", 500);
        when(ecs.updateClusterSettings("web", List.of(new ClusterSetting("containerInsights", "enhanced")), REGION))
                .thenThrow(failure);
        StackResource r = resource("AWS::ECS::Cluster", "Cluster");
        // An update hands the provisioner the resource with its prior physical id.
        r.setPhysicalId("web");

        AwsException thrown = assertThrows(AwsException.class,
                () -> provisioner.provision(r, clusterWithInsights("enhanced"), ctx("web")));

        // The engine restores the resource it held before this attempt, which never carried the
        // snapshot, so the rollback walker would not put these settings back.
        assertSame(failure, thrown);
        verify(ecs).updateClusterSettings("web", priorSettings, REGION);
        assertFalse(r.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
        assertFalse(r.getAttributes().containsKey(CfnRollback.ECS_CLUSTER_SETTINGS_SNAPSHOT_ATTR));
    }

    @Test
    void aSettingsRestoreThatAlsoFailsIsRecordedAsARollbackFailure() {
        EcsCluster prior = cluster("web");
        prior.setSettings(List.of(new ClusterSetting("containerInsights", "disabled")));
        when(ecs.createCluster(eq("web"), eq(Map.of()), anyList(), eq(REGION))).thenReturn(prior);
        AwsException failure = new AwsException("ServerException", "write failed", 500);
        AwsException restoreFailure = new AwsException("ServerException", "still failing", 500);
        when(ecs.updateClusterSettings(eq("web"), any(), eq(REGION))).thenThrow(failure, restoreFailure);
        StackResource r = resource("AWS::ECS::Cluster", "Cluster");
        // An update hands the provisioner the resource with its prior physical id.
        r.setPhysicalId("web");

        AwsException thrown = assertThrows(AwsException.class,
                () -> provisioner.provision(r, clusterWithInsights("enhanced"), ctx("web")));

        assertSame(failure, thrown);
        assertEquals(List.of(restoreFailure), List.of(thrown.getSuppressed()));
        assertEquals("Could not restore the settings of ECS cluster web: still failing",
                r.getAttributes().get(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
    }

    @Test
    void aRestoreThatFailedIsRetriedWhenTheRollbackIsContinued() {
        List<ClusterSetting> priorSettings = List.of(new ClusterSetting("containerInsights", "disabled"));
        EcsCluster prior = cluster("web");
        prior.setSettings(priorSettings);
        when(ecs.createCluster(eq("web"), eq(Map.of()), anyList(), eq(REGION))).thenReturn(prior);
        when(ecs.updateClusterSettings(eq("web"), any(), eq(REGION)))
                .thenThrow(new AwsException("ServerException", "write failed", 500))
                .thenThrow(new AwsException("ServerException", "still failing", 500))
                .thenReturn(prior);
        StackResource previous = resource("AWS::ECS::Cluster", "Cluster");
        previous.setPhysicalId("web");
        StackResource attempted = resource("AWS::ECS::Cluster", "Cluster");
        attempted.setPhysicalId("web");
        assertThrows(AwsException.class,
                () -> provisioner.provision(attempted, clusterWithInsights("enhanced"), ctx("web")));

        // The engine puts the previous resource back after the failed provision, and the first
        // rollback walk reports the recorded failure without calling rollbackUpdate.
        provisioner.mergeFailedUpdateResourceTracking(previous, attempted);
        // ContinueUpdateRollback then asks for the restore again.
        assertTrue(provisioner.rollbackUpdate(previous));

        verify(ecs, times(2)).updateClusterSettings("web", priorSettings, REGION);
        assertFalse(previous.getAttributes().containsKey(CfnRollback.ECS_CLUSTER_SETTINGS_SNAPSHOT_ATTR));
    }

    @Test
    void aFailedTaskDefinitionTagUpdatePutsBackTheTagsItRemoved() {
        doThrow(new AwsException("ServerException", "write failed", 500))
                .when(ecs).tagResource(TASK_DEF_ARN, Map.of("env", "prod"));

        StackResource attempted = replaceTeamTagWithEnvTag();

        InOrder calls = inOrder(ecs);
        calls.verify(ecs).untagResource(TASK_DEF_ARN, List.of("team"));
        calls.verify(ecs).tagResource(TASK_DEF_ARN, Map.of("team", "core"));
        assertFalse(attempted.getAttributes().containsKey(EcsCfnProvisioner.TASK_DEFINITION_TAGS_SNAPSHOT_ATTR));
    }

    @Test
    void aTaskDefinitionTagRestoreThatFailedIsRetriedWhenTheRollbackIsContinued() {
        doThrow(new AwsException("ServerException", "write failed", 500)).when(ecs).tagResource(any(), any());
        StackResource attempted = replaceTeamTagWithEnvTag();
        StackResource previous = resource("AWS::ECS::TaskDefinition", "TaskDef");
        previous.setPhysicalId(TASK_DEF_ARN);
        provisioner.mergeFailedUpdateResourceTracking(previous, attempted);
        clearInvocations(ecs);
        doNothing().when(ecs).tagResource(any(), any());

        assertTrue(provisioner.rollbackUpdate(previous));

        verify(ecs).tagResource(TASK_DEF_ARN, Map.of("team", "core"));
        assertFalse(previous.getAttributes().containsKey(EcsCfnProvisioner.TASK_DEFINITION_TAGS_SNAPSHOT_ATTR));
    }

    /** A tag-only update, expected to fail, from {@code team=core} to {@code env=prod}. */
    private StackResource replaceTeamTagWithEnvTag() {
        TaskDefinition prior = new TaskDefinition();
        prior.setTaskDefinitionArn(TASK_DEF_ARN);
        prior.setStatus(EcsService.STATUS_ACTIVE);
        prior.setTags(Map.of("team", "core"));
        when(ecs.describeTaskDefinition(TASK_DEF_ARN, REGION)).thenReturn(prior);
        StackResource attempted = resource("AWS::ECS::TaskDefinition", "TaskDef");
        assertThrows(AwsException.class, () -> provisioner.provision(attempted, taskDefinitionTagged("env", "prod"),
                ctx(TASK_DEF_ARN, taskDefinitionTagged("team", "core"))));
        return attempted;
    }

    private ObjectNode taskDefinitionTagged(String key, String value) {
        ObjectNode props = mapper.createObjectNode().put("Family", "web");
        props.putArray("Tags").addObject().put("Key", key).put("Value", value);
        return props;
    }

    @Test
    void aFailedClusterTagUpdatePutsBackTheTagsAndTheSettings() {
        List<ClusterSetting> priorSettings = List.of(new ClusterSetting("containerInsights", "disabled"));
        EcsCluster prior = cluster("web");
        prior.setSettings(priorSettings);
        prior.setTags(Map.of("team", "core"));
        when(ecs.createCluster(eq("web"), any(), anyList(), eq(REGION))).thenReturn(prior);
        doThrow(new AwsException("ServerException", "write failed", 500))
                .when(ecs).tagResource(prior.getClusterArn(), Map.of("env", "prod"));
        StackResource attempted = resource("AWS::ECS::Cluster", "Cluster");
        attempted.setPhysicalId("web");
        attempted.getAttributes().put("Arn", prior.getClusterArn());
        attempted.getAttributes().put(EcsCfnProvisioner.CLUSTER_TAG_KEYS_ATTR, "[\"team\"]");
        ObjectNode props = clusterWithInsights("enhanced");
        props.putArray("Tags").addObject().put("Key", "env").put("Value", "prod");

        assertThrows(AwsException.class, () -> provisioner.provision(attempted, props, ctx("web")));

        InOrder calls = inOrder(ecs);
        calls.verify(ecs).untagResource(prior.getClusterArn(), List.of("team"));
        calls.verify(ecs).tagResource(prior.getClusterArn(), Map.of("team", "core"));
        calls.verify(ecs).updateClusterSettings("web", priorSettings, REGION);
        assertFalse(attempted.getAttributes().containsKey(EcsCfnProvisioner.CLUSTER_TAGS_SNAPSHOT_ATTR));
    }

    @Test
    void aRestoreThatSucceededLeavesNothingToCarryOver() {
        EcsCluster prior = cluster("web");
        prior.setSettings(List.of(new ClusterSetting("containerInsights", "disabled")));
        when(ecs.createCluster(eq("web"), eq(Map.of()), anyList(), eq(REGION))).thenReturn(prior);
        when(ecs.updateClusterSettings("web", List.of(new ClusterSetting("containerInsights", "enhanced")), REGION))
                .thenThrow(new AwsException("ServerException", "write failed", 500));
        StackResource previous = resource("AWS::ECS::Cluster", "Cluster");
        StackResource attempted = resource("AWS::ECS::Cluster", "Cluster");
        assertThrows(AwsException.class,
                () -> provisioner.provision(attempted, clusterWithInsights("enhanced"), ctx("web")));

        provisioner.mergeFailedUpdateResourceTracking(previous, attempted);

        assertFalse(previous.getAttributes().containsKey(CfnRollback.ECS_CLUSTER_SETTINGS_SNAPSHOT_ATTR));
    }

    @Test
    void aCommittedSettingsUpdateDropsItsSnapshot() {
        EcsCluster prior = cluster("web");
        prior.setSettings(List.of(new ClusterSetting("containerInsights", "disabled")));
        when(ecs.createCluster(eq("web"), eq(Map.of()), anyList(), eq(REGION))).thenReturn(prior);
        StackResource r = resource("AWS::ECS::Cluster", "Cluster");
        r.setPhysicalId("web");
        r = ProvisionContexts.provisionUpdate(provisioner, r, clusterWithInsights("enabled"), ctx("web"));

        assertEquals(UpdateCleanupResult.notApplicable(), provisioner.completeUpdate(r));

        assertFalse(r.getAttributes().containsKey(CfnRollback.ECS_CLUSTER_SETTINGS_SNAPSHOT_ATTR));
    }

    @Test
    void anUnchangedSettingIsNotReappliedAndDropsAnEarlierSnapshot() {
        EcsCluster current = cluster("web");
        current.setSettings(List.of(new ClusterSetting("containerInsights", "enabled")));
        when(ecs.createCluster(eq("web"), eq(Map.of()), anyList(), eq(REGION))).thenReturn(current);
        StackResource r = resource("AWS::ECS::Cluster", "Cluster");
        r.getAttributes().put(CfnRollback.ECS_CLUSTER_SETTINGS_SNAPSHOT_ATTR,
                "{\"region\":\"us-east-1\",\"settings\":null}");

        provisioner.provision(r, clusterWithInsights("enabled"), ctx("web"));

        assertTrue(provisioner.rollbackUpdate(r));
        verify(ecs, never()).updateClusterSettings(anyString(), any(), anyString());
    }

    @Test
    void conditionalClusterSettingsAreResolvedBeforeTheyAreRead() {
        when(ecs.createCluster(eq("web"), eq(Map.of()), anyList(), eq(REGION))).thenReturn(cluster("web"));
        StackResource r = resource("AWS::ECS::Cluster", "Cluster");
        ObjectNode props = clusterWithInsights("enabled");
        JsonNode resolved = props.get("ClusterSettings");
        ObjectNode conditional = mapper.createObjectNode();
        conditional.putArray("Fn::If").add("Insights").add(resolved).addObject().put("Ref", "AWS::NoValue");
        props.set("ClusterSettings", conditional);
        ProvisionContext ctx = ctx();
        when(ctx.engine().resolveNode(conditional)).thenReturn(resolved);

        provisioner.provision(r, props, ctx);

        verify(ecs).createCluster("web", Map.of(),
                List.of(new ClusterSetting("containerInsights", "enabled")), REGION);
    }

    @Test
    void clusterSettingsThatFailToResolveCreateNoCluster() {
        ObjectNode props = clusterWithInsights("enabled");
        ProvisionContext ctx = ctx();
        when(ctx.engine().resolveNode(props.get("ClusterSettings"))).thenThrow(new IllegalStateException("unresolvable"));

        assertThrows(IllegalStateException.class,
                () -> provisioner.provision(resource("AWS::ECS::Cluster", "Cluster"), props, ctx));

        verify(ecs, never()).createCluster(anyString(), any(), any(), anyString());
    }

    @Test
    void aClusterSettingResolvedToNoValueIsDropped() {
        when(ecs.createCluster(eq("web"), eq(Map.of()), anyList(), eq(REGION))).thenReturn(cluster("web"));
        ObjectNode props = clusterWithInsights("enabled");
        ((ArrayNode) props.get("ClusterSettings")).add("");

        provisioner.provision(resource("AWS::ECS::Cluster", "Cluster"), props, ctx());

        verify(ecs).createCluster("web", Map.of(),
                List.of(new ClusterSetting("containerInsights", "enabled")), REGION);
    }

    private ObjectNode clusterWithInsights(String value) {
        ObjectNode props = mapper.createObjectNode().put("ClusterName", "web");
        props.putArray("ClusterSettings").addObject().put("Name", "containerInsights").put("Value", value);
        return props;
    }

    @Test
    void anInPlaceUpdateIsNotRolledBackHere() {
        when(ecs.updateService(updating("web", "front", TASK_DEF_ARN, 3), eq(REGION)))
                .thenReturn(service("front"));
        StackResource r = resource("AWS::ECS::Service", "Service");
        r.setPhysicalId(SERVICE_ARN);
        r.getAttributes().put("Name", "front");
        r = ProvisionContexts.provisionUpdate(provisioner, r, mapper.createObjectNode()
                .put("Cluster", "web").put("ServiceName", "front").put("TaskDefinition", TASK_DEF_ARN)
                .put("DesiredCount", "3"), ctx(SERVICE_ARN));

        assertFalse(provisioner.rollbackUpdate(r), "no replacement means nothing this helper can undo");
        assertEquals(SERVICE_ARN, r.getPhysicalId());
        verify(ecs, never()).deleteService(anyString(), anyString(), eq(true), anyString());
    }

    @Test
    void aRollbackWhoseDeleteFailsStillPointsTheResourceAtThePriorAndPropagates() {
        TaskDefinition next = new TaskDefinition();
        next.setTaskDefinitionArn(TASK_DEF_ARN.replace(":3", ":4"));
        when(ecs.registerTaskDefinition(any(RegisterTaskDefinitionRequest.class), eq(REGION))).thenReturn(next);
        doThrow(new AwsException("ServerException", "busy", 500)).when(ecs).deregisterTaskDefinition(next.getTaskDefinitionArn(), REGION);
        StackResource previous = resource("AWS::ECS::TaskDefinition", "TaskDef");
        previous.setPhysicalId(TASK_DEF_ARN);
        previous.getAttributes().put("TaskDefinitionArn", TASK_DEF_ARN);
        StackResource r = ProvisionContexts.provisionUpdate(provisioner, previous,
                mapper.createObjectNode().put("Family", "web"), ctx(TASK_DEF_ARN));

        AwsException e = assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));
        assertEquals("busy", e.getMessage());
        assertEquals(TASK_DEF_ARN, r.getPhysicalId());
        assertEquals(TASK_DEF_ARN, r.getAttributes().get("TaskDefinitionArn"));

        // The replacement the failed update created stays owed a delete; the restored prior does not.
        assertTrue(provisioner.hasReplacementUpdate(r));
        assertEquals(next.getTaskDefinitionArn(), provisioner.updateCleanupPhysicalId(r));
        Mockito.reset(ecs);
        assertEquals(new UpdateCleanupResult(true, true, next.getTaskDefinitionArn(), 0, null), provisioner.completeUpdate(r));
        verify(ecs).deregisterTaskDefinition(next.getTaskDefinitionArn(), REGION);
        verify(ecs, never()).deregisterTaskDefinition(TASK_DEF_ARN, REGION);
        assertFalse(provisioner.hasReplacementUpdate(r));
    }

    @Test
    void anOrphanFromAFailedRollbackSurvivesAnInPlaceUpdateAndIsDeletedWithTheNextReplacement() {
        String orphan = TASK_DEF_ARN.replace(":3", ":4");
        TaskDefinition next = new TaskDefinition();
        next.setTaskDefinitionArn(orphan);
        when(ecs.registerTaskDefinition(any(RegisterTaskDefinitionRequest.class), eq(REGION))).thenReturn(next);
        doThrow(new AwsException("ServerException", "busy", 500)).when(ecs).deregisterTaskDefinition(orphan, REGION);
        StackResource previous = resource("AWS::ECS::TaskDefinition", "TaskDef");
        previous.setPhysicalId(TASK_DEF_ARN);
        previous.getAttributes().put("TaskDefinitionArn", TASK_DEF_ARN);
        StackResource restored = ProvisionContexts.provisionUpdate(provisioner, previous,
                mapper.createObjectNode().put("Family", "web"), ctx(TASK_DEF_ARN));
        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(restored));
        assertEquals(TASK_DEF_ARN, restored.getPhysicalId());

        // A retried rollback (ContinueUpdateRollback) re-attempts the failed delete; failing again, the orphan stays owed.
        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(restored));
        assertTrue(provisioner.hasReplacementUpdate(restored));

        // The next update registers revision 5: revision 3 (the prior) joins the orphan on the list
        // and the committed cleanup deletes both, never the live revision.
        TaskDefinition fifth = new TaskDefinition();
        fifth.setTaskDefinitionArn(TASK_DEF_ARN.replace(":3", ":5"));
        when(ecs.registerTaskDefinition(any(RegisterTaskDefinitionRequest.class), eq(REGION))).thenReturn(fifth);
        StackResource r = ProvisionContexts.provisionUpdate(provisioner, restored,
                mapper.createObjectNode().put("Family", "web"), ctx(TASK_DEF_ARN));
        Mockito.reset(ecs);
        UpdateCleanupResult cleanup = provisioner.completeUpdate(r);
        assertTrue(cleanup.complete(), cleanup.toString());
        verify(ecs).deregisterTaskDefinition(orphan, REGION);
        verify(ecs).deregisterTaskDefinition(TASK_DEF_ARN, REGION);
        verify(ecs, never()).deregisterTaskDefinition(fifth.getTaskDefinitionArn(), REGION);
        assertFalse(provisioner.hasReplacementUpdate(r));
    }

    @Test
    void givingUpOnOneEntityDoesNotForgetAnotherThatStillHasAttemptsLeft() {
        String orphan = TASK_DEF_ARN.replace(":3", ":4");
        TaskDefinition next = new TaskDefinition();
        next.setTaskDefinitionArn(orphan);
        when(ecs.registerTaskDefinition(any(RegisterTaskDefinitionRequest.class), eq(REGION))).thenReturn(next);
        doThrow(new AwsException("ServerException", "busy", 500)).when(ecs).deregisterTaskDefinition(orphan, REGION);
        StackResource previous = resource("AWS::ECS::TaskDefinition", "TaskDef");
        previous.setPhysicalId(TASK_DEF_ARN);
        previous.getAttributes().put("TaskDefinitionArn", TASK_DEF_ARN);
        StackResource restored = ProvisionContexts.provisionUpdate(provisioner, previous,
                mapper.createObjectNode().put("Family", "web"), ctx(TASK_DEF_ARN));
        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(restored));
        // The orphan uses up its three attempts in a cleanup where it is the only entry.
        for (int i = 0; i < 3; i++) {
            provisioner.completeUpdate(restored);
        }
        assertEquals(3, provisioner.completeUpdate(restored).attempts());

        // A later replacement adds revision 3 to the list; its delete also fails at first.
        TaskDefinition fifth = new TaskDefinition();
        fifth.setTaskDefinitionArn(TASK_DEF_ARN.replace(":3", ":5"));
        when(ecs.registerTaskDefinition(any(RegisterTaskDefinitionRequest.class), eq(REGION))).thenReturn(fifth);
        StackResource r = ProvisionContexts.provisionUpdate(provisioner, restored,
                mapper.createObjectNode().put("Family", "web"), ctx(TASK_DEF_ARN));
        doThrow(new AwsException("ServerException", "busy", 500)).when(ecs).deregisterTaskDefinition(TASK_DEF_ARN, REGION);

        // The result reports the entry with attempts left, so the engine keeps retrying it rather
        // than giving up on the strength of the exhausted orphan.
        UpdateCleanupResult first = provisioner.completeUpdate(r);
        assertFalse(first.complete());
        assertEquals(1, first.attempts());
        assertEquals(TASK_DEF_ARN, first.previousPhysicalId());

        // The engine gives up once the lowest count reaches three and clears; only the exhausted
        // entries go, and an entry that succeeded meanwhile is gone already.
        Mockito.doReturn(new TaskDefinition()).when(ecs).deregisterTaskDefinition(TASK_DEF_ARN, REGION);
        UpdateCleanupResult second = provisioner.completeUpdate(r);
        assertFalse(second.complete(), "the exhausted orphan is still listed");
        assertEquals(3, second.attempts());
        assertEquals(orphan, second.previousPhysicalId());
        provisioner.clearUpdate(r);
        assertFalse(provisioner.hasReplacementUpdate(r), "nothing with attempts left remains");
        // One delete during the failed rollback, then the three cleanup attempts, never a fifth.
        verify(ecs, Mockito.times(4)).deregisterTaskDefinition(orphan, REGION);
    }

    @Test
    void clearingAfterAGiveUpKeepsAnEntryThatStillHasAttemptsLeft() {
        String orphan = TASK_DEF_ARN.replace(":3", ":4");
        TaskDefinition next = new TaskDefinition();
        next.setTaskDefinitionArn(orphan);
        when(ecs.registerTaskDefinition(any(RegisterTaskDefinitionRequest.class), eq(REGION))).thenReturn(next);
        doThrow(new AwsException("ServerException", "busy", 500)).when(ecs).deregisterTaskDefinition(orphan, REGION);
        StackResource previous = resource("AWS::ECS::TaskDefinition", "TaskDef");
        previous.setPhysicalId(TASK_DEF_ARN);
        previous.getAttributes().put("TaskDefinitionArn", TASK_DEF_ARN);
        StackResource r = ProvisionContexts.provisionUpdate(provisioner, previous,
                mapper.createObjectNode().put("Family", "web"), ctx(TASK_DEF_ARN));
        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));
        provisioner.completeUpdate(r);

        // Cleared with one attempt used: the orphan is not forgotten.
        provisioner.clearUpdate(r);
        assertTrue(provisioner.hasReplacementUpdate(r));
        assertEquals(orphan, provisioner.updateCleanupPhysicalId(r));
    }

    @Test
    void taskDefinitionForwardsTheRuntimePlatformAndEachContainersUserAndHealthCheck() {
        TaskDefinition td = new TaskDefinition();
        td.setTaskDefinitionArn(TASK_DEF_ARN);
        when(ecs.registerTaskDefinition(any(RegisterTaskDefinitionRequest.class), eq(REGION))).thenReturn(td);
        ObjectNode props = mapper.createObjectNode().put("Family", "web");
        props.putObject("RuntimePlatform").put("CpuArchitecture", "X86_64").put("OperatingSystemFamily", "LINUX");
        ObjectNode healthCheck = props.putArray("ContainerDefinitions").addObject()
                .put("Name", "app").put("Image", "nginx:1").put("User", "1000")
                .putObject("HealthCheck").put("Interval", "30").put("Timeout", 5).put("Retries", 3);
        healthCheck.putArray("Command").add("CMD-SHELL").add("true");

        provisioner.provision(resource("AWS::ECS::TaskDefinition", "TaskDef"), props, ctx());

        RegisterTaskDefinitionRequest request = registered();
        assertEquals(new RuntimePlatform("X86_64", "LINUX"), request.getRuntimePlatform());
        ContainerDefinition def = request.getContainerDefinitions().get(0);
        assertEquals("1000", def.getUser());
        assertEquals(new HealthCheck(List.of("CMD-SHELL", "true"), 30, 5, 3, null), def.getHealthCheck());
    }

    @Test
    void serviceSettingsGivenAsTextAreForwardedConvertedOnCreate() {
        when(ecs.createService(any(CreateServiceRequest.class), eq(REGION))).thenReturn(service("front"));

        provisioner.provision(resource("AWS::ECS::Service", "Service"), withServiceSettings(mapper.createObjectNode()
                .put("Cluster", "web").put("ServiceName", "front").put("TaskDefinition", TASK_DEF_ARN)), ctx());

        ArgumentCaptor<CreateServiceRequest> request = ArgumentCaptor.forClass(CreateServiceRequest.class);
        verify(ecs).createService(request.capture(), eq(REGION));
        assertEquals(REGISTRIES, request.getValue().getServiceRegistries());
        assertEquals(DEPLOYMENT_CONFIGURATION, request.getValue().getDeploymentConfiguration());
        assertEquals(STRATEGY, request.getValue().getCapacityProviderStrategy());
    }

    @Test
    void serviceSettingsAreForwardedOnAnInPlaceUpdate() {
        when(ecs.updateService(any(UpdateServiceRequest.class), eq(REGION))).thenReturn(service("front"));
        StackResource r = resource("AWS::ECS::Service", "Service");
        r.getAttributes().put("Name", "front");

        provisioner.provision(r, withServiceSettings(mapper.createObjectNode()
                .put("Cluster", "web").put("ServiceName", "front").put("TaskDefinition", TASK_DEF_ARN)), ctx(SERVICE_ARN));

        ArgumentCaptor<UpdateServiceRequest> request = ArgumentCaptor.forClass(UpdateServiceRequest.class);
        verify(ecs).updateService(request.capture(), eq(REGION));
        assertEquals(REGISTRIES, request.getValue().getServiceRegistries());
        assertEquals(DEPLOYMENT_CONFIGURATION, request.getValue().getDeploymentConfiguration());
        assertEquals(STRATEGY, request.getValue().getCapacityProviderStrategy());
        verify(ecs).replaceServiceDeploymentConfiguration(
                eq("web"), eq("front"), eq(DEPLOYMENT_CONFIGURATION), eq(REGION));
    }

    @Test
    void aStrategyEntryResolvedToNoValueIsSkipped() {
        when(ecs.createService(any(CreateServiceRequest.class), eq(REGION))).thenReturn(service("front"));
        ObjectNode props = mapper.createObjectNode()
                .put("Cluster", "web").put("ServiceName", "front").put("TaskDefinition", TASK_DEF_ARN);
        // The empty text is what Ref AWS::NoValue resolves to inside a list.
        props.putArray("CapacityProviderStrategy").add("")
                .addObject().put("CapacityProvider", "FARGATE").put("Weight", "2");

        provisioner.provision(resource("AWS::ECS::Service", "Service"), props, ctx());

        ArgumentCaptor<CreateServiceRequest> request = ArgumentCaptor.forClass(CreateServiceRequest.class);
        verify(ecs).createService(request.capture(), eq(REGION));
        assertEquals(STRATEGY, request.getValue().getCapacityProviderStrategy());
    }

    @Test
    void aStrategyWhoseEveryEntryResolvedToNoValueIsNone() {
        when(ecs.createService(any(CreateServiceRequest.class), eq(REGION))).thenReturn(service("front"));
        ObjectNode props = mapper.createObjectNode()
                .put("Cluster", "web").put("ServiceName", "front").put("TaskDefinition", TASK_DEF_ARN);
        props.putArray("CapacityProviderStrategy").add("");

        provisioner.provision(resource("AWS::ECS::Service", "Service"), props, ctx());

        ArgumentCaptor<CreateServiceRequest> request = ArgumentCaptor.forClass(CreateServiceRequest.class);
        verify(ecs).createService(request.capture(), eq(REGION));
        assertNull(request.getValue().getCapacityProviderStrategy());
    }

    @Test
    void settingsTheTemplateDoesNotDeclareAreLeftUnchangedByAnUpdateAndItsRestore() {
        EcsServiceModel prior = service("front");
        prior.setServiceRegistries(REGISTRIES);
        when(ecs.serviceByArn(SERVICE_ARN)).thenReturn(prior);
        EcsServiceModel updated = service("front");
        when(ecs.updateService(any(UpdateServiceRequest.class), eq(REGION))).thenReturn(updated);
        doThrow(new AwsException("NotStabilized", "did not stabilize", 500)).when(ecs).awaitServiceStable(updated);
        StackResource r = resource("AWS::ECS::Service", "Service");
        r.getAttributes().put("Name", "front");

        assertThrows(AwsException.class, () -> provisioner.provision(r, mapper.createObjectNode()
                .put("Cluster", "web").put("ServiceName", "front").put("TaskDefinition", TASK_DEF_ARN), ctx(SERVICE_ARN)));

        ArgumentCaptor<UpdateServiceRequest> requests = ArgumentCaptor.forClass(UpdateServiceRequest.class);
        verify(ecs, times(2)).updateService(requests.capture(), eq(REGION));
        for (UpdateServiceRequest request : requests.getAllValues()) {
            // An empty list would deregister the service's tasks and roll a deployment.
            assertNull(request.getServiceRegistries());
            assertNull(request.getDeploymentConfiguration());
            assertNull(request.getCapacityProviderStrategy());
        }
    }

    @Test
    void anInPlaceUpdateThatDoesNotStabilizePutsThePriorSettingsBack() {
        List<CapacityProviderStrategyItem> priorStrategy = List.of(new CapacityProviderStrategyItem("FARGATE_SPOT", 1, 0));
        EcsServiceModel prior = service("front");
        prior.setTaskDefinition(TASK_DEF_ARN);
        prior.setDesiredCount(1);
        prior.setCapacityProviderStrategy(priorStrategy);
        when(ecs.serviceByArn(SERVICE_ARN)).thenReturn(prior);
        EcsServiceModel updated = service("front");
        EcsServiceModel restored = service("front");
        when(ecs.updateService(any(UpdateServiceRequest.class), eq(REGION))).thenAnswer(inv -> {
            UpdateServiceRequest request = inv.getArgument(0);
            // UpdateService changes the very model the prior settings were read from.
            prior.setDeploymentConfiguration(request.getDeploymentConfiguration());
            prior.setCapacityProviderStrategy(request.getCapacityProviderStrategy());
            prior.setServiceRegistries(request.getServiceRegistries());
            return request.getDesiredCount() == 3 ? updated : restored;
        });
        doThrow(new AwsException("NotStabilized", "did not stabilize", 500)).when(ecs).awaitServiceStable(updated);
        StackResource r = resource("AWS::ECS::Service", "Service");
        r.getAttributes().put("Name", "front");

        assertThrows(AwsException.class, () -> provisioner.provision(r, withServiceSettings(mapper.createObjectNode()
                .put("Cluster", "web").put("ServiceName", "front").put("TaskDefinition", TASK_DEF_ARN)
                .put("DesiredCount", "3")), ctx(SERVICE_ARN)));

        ArgumentCaptor<UpdateServiceRequest> requests = ArgumentCaptor.forClass(UpdateServiceRequest.class);
        verify(ecs, times(2)).updateService(requests.capture(), eq(REGION));
        UpdateServiceRequest restore = requests.getAllValues().get(1);
        assertEquals(1, restore.getDesiredCount());
        assertNull(restore.getDeploymentConfiguration(), "the restore request leaves the deployment configuration to the sibling");
        // A deployment configuration the update added is removed: the sibling puts back the prior value, here none.
        verify(ecs).replaceServiceDeploymentConfiguration(eq("web"), eq("front"), isNull(), eq(REGION));
        assertEquals(priorStrategy, restore.getCapacityProviderStrategy());
        assertEquals(List.of(), restore.getServiceRegistries(), "a registry the update added is deregistered");
        verify(ecs).awaitServiceStable(restored);
        assertNull(r.getAttributes().get(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
    }

    @Test
    void aFailedDeploymentConfigurationReplacementRestoresThePriorService() {
        Map<String, Object> priorConfiguration = Map.of("maximumPercent", 100);
        EcsServiceModel stored = service("front");
        stored.setTaskDefinition(TASK_DEF_ARN);
        stored.setDesiredCount(1);
        stored.setDeploymentConfiguration(priorConfiguration);
        when(ecs.serviceByArn(SERVICE_ARN)).thenReturn(stored);
        EcsServiceModel updated = service("front");
        EcsServiceModel restored = service("front");
        when(ecs.updateService(any(UpdateServiceRequest.class), eq(REGION))).thenAnswer(inv -> {
            UpdateServiceRequest request = inv.getArgument(0);
            if (request.getDesiredCount() != null) {
                stored.setDesiredCount(request.getDesiredCount());
            }
            if (request.getDeploymentConfiguration() != null) {
                stored.setDeploymentConfiguration(request.getDeploymentConfiguration());
            }
            return Integer.valueOf(3).equals(request.getDesiredCount()) ? updated : restored;
        });
        AwsException failure = new AwsException("StorageError", "deployment configuration write failed", 500);
        when(ecs.replaceServiceDeploymentConfiguration(any(), any(), any(), any()))
                .thenThrow(failure)
                .thenAnswer(inv -> {
                    stored.setDeploymentConfiguration(inv.getArgument(2));
                    return stored;
                });
        StackResource r = existingService();

        AwsException thrown = assertThrows(AwsException.class, () -> provisioner.provision(r,
                declaring(DEPLOYMENT_CONFIGURATION_PROPERTY).put("DesiredCount", "3"),
                ctx(SERVICE_ARN, declaring(DEPLOYMENT_CONFIGURATION_PROPERTY))));

        assertSame(failure, thrown);
        assertEquals(1, stored.getDesiredCount());
        assertEquals(priorConfiguration, stored.getDeploymentConfiguration());
        verify(ecs, times(2)).updateService(any(UpdateServiceRequest.class), eq(REGION));
        verify(ecs).awaitServiceStable(restored);
        assertNull(r.getAttributes().get(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
    }

    @Test
    void aRestoreAfterAnUpdateThatSentNoDesiredCountSendsNoneEither() {
        EcsServiceModel prior = service("front");
        prior.setTaskDefinition(TASK_DEF_ARN);
        prior.setDesiredCount(2);
        when(ecs.serviceByArn(SERVICE_ARN)).thenReturn(prior);
        EcsServiceModel updated = service("front");
        EcsServiceModel restored = service("front");
        when(ecs.updateService(any(UpdateServiceRequest.class), eq(REGION))).thenReturn(updated, restored);
        doThrow(new AwsException("NotStabilized", "did not stabilize", 500)).when(ecs).awaitServiceStable(updated);
        StackResource r = resource("AWS::ECS::Service", "Service");
        r.getAttributes().put("Name", "front");

        assertThrows(AwsException.class, () -> provisioner.provision(r, mapper.createObjectNode()
                .put("Cluster", "web").put("ServiceName", "front").put("TaskDefinition", TASK_DEF_ARN), ctx(SERVICE_ARN)));

        ArgumentCaptor<UpdateServiceRequest> requests = ArgumentCaptor.forClass(UpdateServiceRequest.class);
        verify(ecs, times(2)).updateService(requests.capture(), eq(REGION));
        // A count an autoscaler or the API set during the wait must not be overwritten by the restore.
        assertNull(requests.getAllValues().get(1).getDesiredCount(), "the update sent no count, so the restore restores none");
    }

    private static final String SERVICE_REGISTRIES = "ServiceRegistries";
    private static final String CAPACITY_PROVIDER_STRATEGY = "CapacityProviderStrategy";
    private static final String DEPLOYMENT_CONFIGURATION_PROPERTY = "DeploymentConfiguration";
    private static final List<String> SETTINGS =
            List.of(SERVICE_REGISTRIES, CAPACITY_PROVIDER_STRATEGY, DEPLOYMENT_CONFIGURATION_PROPERTY);

    private ProvisionContext ctx(String priorPhysicalId, JsonNode priorProperties) {
        ProvisionContext base = ctx(priorPhysicalId);
        return new ProvisionContext(base.engine(), REGION, "000000000000", "my-stack", priorPhysicalId,
                event -> {}, priorProperties);
    }

    private ObjectNode serviceProps() {
        return mapper.createObjectNode().put("Cluster", "web").put("ServiceName", "front")
                .put("TaskDefinition", TASK_DEF_ARN);
    }

    /** The service properties plus the named ones of the three settings, with the values of {@link #withServiceSettings}. */
    private ObjectNode declaring(String... settings) {
        ObjectNode all = withServiceSettings(serviceProps());
        List<String> kept = new ArrayList<>(List.of("Cluster", "ServiceName", "TaskDefinition"));
        kept.addAll(List.of(settings));
        all.retain(kept);
        return all;
    }

    private ObjectNode declaringExcept(String dropped) {
        return declaring(SETTINGS.stream().filter(name -> !name.equals(dropped)).toArray(String[]::new));
    }

    private StackResource existingService() {
        StackResource r = resource("AWS::ECS::Service", "Service");
        r.getAttributes().put("Name", "front");
        return r;
    }

    /** Runs an in-place update of the service from {@code prior} to {@code props} and returns the one UpdateService request sent. */
    private UpdateServiceRequest updateFrom(ObjectNode prior, ObjectNode props) {
        when(ecs.updateService(any(UpdateServiceRequest.class), eq(REGION))).thenReturn(service("front"));

        provisioner.provision(existingService(), props, ctx(SERVICE_ARN, prior));

        ArgumentCaptor<UpdateServiceRequest> request = ArgumentCaptor.forClass(UpdateServiceRequest.class);
        verify(ecs).updateService(request.capture(), eq(REGION));
        return request.getValue();
    }

    private void verifyNoDeploymentConfigurationReplacement() {
        verify(ecs, never()).replaceServiceDeploymentConfiguration(any(), any(), any(), any());
    }

    @Test
    void aDroppedServiceRegistriesIsLeftOutOfTheRequestSoTheStoredOnesStay() {
        UpdateServiceRequest request = updateFrom(declaring(SERVICE_REGISTRIES), serviceProps());

        assertNull(request.getServiceRegistries(), "dropped registries are not deregistered");
        assertNull(request.getCapacityProviderStrategy());
        assertNull(request.getDeploymentConfiguration());
        verifyNoDeploymentConfigurationReplacement();
    }

    @Test
    void aDroppedCapacityProviderStrategyIsLeftOutOfTheRequestSoTheStoredOneStays() {
        UpdateServiceRequest request = updateFrom(declaring(CAPACITY_PROVIDER_STRATEGY), serviceProps());

        assertNull(request.getCapacityProviderStrategy(), "a dropped strategy is not removed");
        assertNull(request.getServiceRegistries());
        assertNull(request.getDeploymentConfiguration());
        verifyNoDeploymentConfigurationReplacement();
    }

    @Test
    void aDroppedDeploymentConfigurationIsReplacedWithNull() {
        updateFrom(declaring(DEPLOYMENT_CONFIGURATION_PROPERTY), serviceProps());

        verify(ecs).replaceServiceDeploymentConfiguration(eq("web"), eq("front"), isNull(), eq(REGION));
    }

    @Test
    void anEmptyStrategyInTheTemplateClearsTheStrategyOnUpdate() {
        ObjectNode props = serviceProps();
        props.putArray(CAPACITY_PROVIDER_STRATEGY);

        UpdateServiceRequest request = updateFrom(declaring(CAPACITY_PROVIDER_STRATEGY), props);

        assertEquals(List.of(), request.getCapacityProviderStrategy());
    }

    @Test
    void anEmptyStrategyClearsTheStrategyEvenWhenThePriorTemplateDidNotDeclareIt() {
        ObjectNode props = serviceProps();
        props.putArray(CAPACITY_PROVIDER_STRATEGY);

        UpdateServiceRequest request = updateFrom(serviceProps(), props);

        assertEquals(List.of(), request.getCapacityProviderStrategy());
    }

    @Test
    void anEmptyServiceRegistriesListInTheTemplateClearsTheRegistries() {
        ObjectNode props = serviceProps();
        props.putArray(SERVICE_REGISTRIES);

        UpdateServiceRequest request = updateFrom(declaring(SERVICE_REGISTRIES), props);

        assertEquals(List.of(), request.getServiceRegistries());
    }

    @Test
    void aStrategyAndRegistriesDroppedTogetherBothStay() {
        UpdateServiceRequest request = updateFrom(declaring(SERVICE_REGISTRIES, CAPACITY_PROVIDER_STRATEGY), serviceProps());

        assertNull(request.getServiceRegistries());
        assertNull(request.getCapacityProviderStrategy());
        verifyNoDeploymentConfigurationReplacement();
    }

    @Test
    void anEmptyStrategyAndAnEmptyRegistriesListDeclaredTogetherClearBoth() {
        ObjectNode props = serviceProps();
        props.putArray(CAPACITY_PROVIDER_STRATEGY);
        props.putArray(SERVICE_REGISTRIES);

        UpdateServiceRequest request = updateFrom(declaring(SERVICE_REGISTRIES, CAPACITY_PROVIDER_STRATEGY), props);

        assertEquals(List.of(), request.getCapacityProviderStrategy());
        assertEquals(List.of(), request.getServiceRegistries());
    }

    @Test
    void anEmptyServiceRegistriesListClearsTheRegistriesEvenWhenThePriorTemplateDidNotDeclareThem() {
        ObjectNode props = serviceProps();
        props.putArray(SERVICE_REGISTRIES);

        UpdateServiceRequest request = updateFrom(serviceProps(), props);

        assertEquals(List.of(), request.getServiceRegistries());
    }

    @Test
    void anEmptyDeploymentConfigurationObjectIsAppliedAsGiven() {
        ObjectNode props = serviceProps();
        props.putObject(DEPLOYMENT_CONFIGURATION_PROPERTY);

        UpdateServiceRequest request = updateFrom(declaring(DEPLOYMENT_CONFIGURATION_PROPERTY), props);

        assertEquals(Map.of(), request.getDeploymentConfiguration());
        verify(ecs).replaceServiceDeploymentConfiguration(eq("web"), eq("front"), eq(Map.of()), eq(REGION));
    }

    @Test
    void aDeploymentConfigurationDeclaredEmptyIsReplacedWithNullWhenItIsDropped() {
        ObjectNode prior = serviceProps();
        prior.putObject(DEPLOYMENT_CONFIGURATION_PROPERTY);

        updateFrom(prior, serviceProps());

        verify(ecs).replaceServiceDeploymentConfiguration(eq("web"), eq("front"), isNull(), eq(REGION));
    }

    @Test
    void aChangedValueOfEachSettingIsAppliedAndNothingIsCleared() {
        ObjectNode prior = serviceProps();
        prior.putArray(SERVICE_REGISTRIES).addObject().put("RegistryArn", REGISTRY_ARN + "-old");
        prior.putObject(DEPLOYMENT_CONFIGURATION_PROPERTY).put("MaximumPercent", "100");
        prior.putArray(CAPACITY_PROVIDER_STRATEGY).addObject()
                .put("CapacityProvider", "FARGATE_SPOT").put("Weight", "1");

        UpdateServiceRequest request = updateFrom(prior, declaring(SETTINGS.toArray(String[]::new)));

        assertEquals(REGISTRIES, request.getServiceRegistries());
        assertEquals(DEPLOYMENT_CONFIGURATION, request.getDeploymentConfiguration());
        assertEquals(STRATEGY, request.getCapacityProviderStrategy());
        verify(ecs).replaceServiceDeploymentConfiguration(
                eq("web"), eq("front"), eq(DEPLOYMENT_CONFIGURATION), eq(REGION));
    }

    @ParameterizedTest
    @ValueSource(strings = {SERVICE_REGISTRIES, CAPACITY_PROVIDER_STRATEGY, DEPLOYMENT_CONFIGURATION_PROPERTY})
    void droppingOneSettingLeavesTheOtherTwoAsDeclared(String dropped) {
        UpdateServiceRequest request = updateFrom(declaring(SETTINGS.toArray(String[]::new)), declaringExcept(dropped));

        if (!SERVICE_REGISTRIES.equals(dropped)) {
            assertEquals(REGISTRIES, request.getServiceRegistries(), "registries stay as declared");
        }
        if (!CAPACITY_PROVIDER_STRATEGY.equals(dropped)) {
            assertEquals(STRATEGY, request.getCapacityProviderStrategy(), "strategy stays as declared");
        }
        if (!DEPLOYMENT_CONFIGURATION_PROPERTY.equals(dropped)) {
            assertEquals(DEPLOYMENT_CONFIGURATION, request.getDeploymentConfiguration(),
                    "deployment configuration stays as declared");
            verify(ecs).replaceServiceDeploymentConfiguration(
                    eq("web"), eq("front"), eq(DEPLOYMENT_CONFIGURATION), eq(REGION));
        } else {
            verify(ecs).replaceServiceDeploymentConfiguration(eq("web"), eq("front"), isNull(), eq(REGION));
        }
    }

    @Test
    void settingsNoTemplateEverDeclaredAreNotSentByAnUpdate() {
        UpdateServiceRequest request = updateFrom(serviceProps(), serviceProps());

        assertNull(request.getServiceRegistries(), "registries set outside the stack survive");
        assertNull(request.getCapacityProviderStrategy(), "strategy set outside the stack survives");
        assertNull(request.getDeploymentConfiguration(), "deployment configuration set outside the stack survives");
        verifyNoDeploymentConfigurationReplacement();
    }

    @ParameterizedTest
    @ValueSource(strings = {SERVICE_REGISTRIES, CAPACITY_PROVIDER_STRATEGY, DEPLOYMENT_CONFIGURATION_PROPERTY})
    void aSettingTheStackNeverDeclaredSurvivesTheDropOfAnotherOne(String dropped) {
        UpdateServiceRequest request = updateFrom(declaring(dropped), serviceProps());

        if (!SERVICE_REGISTRIES.equals(dropped)) {
            assertNull(request.getServiceRegistries(), "registries set outside the stack survive");
        }
        if (!CAPACITY_PROVIDER_STRATEGY.equals(dropped)) {
            assertNull(request.getCapacityProviderStrategy(), "strategy set outside the stack survives");
        }
        if (!DEPLOYMENT_CONFIGURATION_PROPERTY.equals(dropped)) {
            assertNull(request.getDeploymentConfiguration(), "deployment configuration set outside the stack survives");
            verifyNoDeploymentConfigurationReplacement();
        }
    }

    @Test
    void aDroppedTaskDefinitionAndNetworkConfigurationLeaveTheStoredValues() {
        ObjectNode prior = serviceProps();
        prior.putObject("NetworkConfiguration").putObject("AwsvpcConfiguration").putArray("Subnets").add("subnet-1");
        ObjectNode props = mapper.createObjectNode().put("Cluster", "web").put("ServiceName", "front");

        UpdateServiceRequest request = updateFrom(prior, props);

        assertNull(request.getTaskDefinition());
        assertNull(request.getNetworkConfiguration());
        assertNull(request.getServiceRegistries());
        assertNull(request.getCapacityProviderStrategy());
        assertNull(request.getDeploymentConfiguration());
        verifyNoDeploymentConfigurationReplacement();
    }

    @Test
    void aCreateClearsNothingEvenWhenThePriorTemplateDeclaredTheSettings() {
        when(ecs.createService(any(CreateServiceRequest.class), eq(REGION))).thenReturn(service("front"));

        // A resource the previous template had under another physical id counts as a create here.
        provisioner.provision(resource("AWS::ECS::Service", "Service"), serviceProps(),
                ctx(null, declaring(SETTINGS.toArray(String[]::new))));

        ArgumentCaptor<CreateServiceRequest> request = ArgumentCaptor.forClass(CreateServiceRequest.class);
        verify(ecs).createService(request.capture(), eq(REGION));
        assertNull(request.getValue().getServiceRegistries());
        assertNull(request.getValue().getCapacityProviderStrategy());
        assertNull(request.getValue().getDeploymentConfiguration());
        verify(ecs, never()).updateService(any(UpdateServiceRequest.class), anyString());
        verifyNoDeploymentConfigurationReplacement();
    }

    /** What the three settings held after each write to the service, in order; null where the value is null. */
    private record SettingHistory(EcsServiceModel service, List<Map<String, Object>> deploymentConfigurations,
                                  List<List<CapacityProviderStrategyItem>> strategies,
                                  List<List<Map<String, Object>>> registries) {
    }

    /**
     * Updates a service that held all three settings from a template declaring them to one declaring
     * {@code props}, with the update failing to stabilize. The stored service behaves as the real one
     * does: UpdateService assigns each non-null member, the replace method assigns exactly what it is
     * given, and both change the very model the prior settings were read from.
     */
    private SettingHistory updateThatDoesNotStabilize(ObjectNode props) {
        return updateThatDoesNotStabilize(declaring(SETTINGS.toArray(String[]::new)), props, DEPLOYMENT_CONFIGURATION);
    }

    /** As above, for a stored service holding {@code storedDeploymentConfiguration} (null: none) and a prior template declaring {@code prior}. */
    private SettingHistory updateThatDoesNotStabilize(ObjectNode prior, ObjectNode props,
                                                      Map<String, Object> storedDeploymentConfiguration) {
        EcsServiceModel stored = service("front");
        stored.setTaskDefinition(TASK_DEF_ARN);
        stored.setDesiredCount(1);
        stored.setDeploymentConfiguration(storedDeploymentConfiguration);
        stored.setCapacityProviderStrategy(STRATEGY);
        stored.setServiceRegistries(REGISTRIES);
        SettingHistory history = new SettingHistory(stored, new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
        when(ecs.serviceByArn(SERVICE_ARN)).thenReturn(stored);
        EcsServiceModel updated = service("front");
        EcsServiceModel restored = service("front");
        when(ecs.updateService(any(UpdateServiceRequest.class), eq(REGION))).thenAnswer(inv -> {
            UpdateServiceRequest request = inv.getArgument(0);
            if (request.getDeploymentConfiguration() != null) {
                stored.setDeploymentConfiguration(request.getDeploymentConfiguration());
            }
            if (request.getCapacityProviderStrategy() != null) {
                stored.setCapacityProviderStrategy(request.getCapacityProviderStrategy());
            }
            if (request.getServiceRegistries() != null) {
                stored.setServiceRegistries(request.getServiceRegistries());
            }
            record(history);
            return Integer.valueOf(3).equals(request.getDesiredCount()) ? updated : restored;
        });
        when(ecs.replaceServiceDeploymentConfiguration(any(), any(), any(), any())).thenAnswer(inv -> {
            stored.setDeploymentConfiguration(inv.getArgument(2));
            record(history);
            return stored;
        });
        doThrow(new AwsException("NotStabilized", "did not stabilize", 500)).when(ecs).awaitServiceStable(updated);

        assertThrows(AwsException.class, () -> provisioner.provision(existingService(), props.put("DesiredCount", "3"),
                ctx(SERVICE_ARN, prior)));
        return history;
    }

    private static void record(SettingHistory history) {
        history.deploymentConfigurations().add(history.service().getDeploymentConfiguration());
        history.strategies().add(history.service().getCapacityProviderStrategy());
        history.registries().add(history.service().getServiceRegistries());
    }

    @Test
    void aDroppedDesiredCountIsOmittedFromTheUpdate() {
        ObjectNode prior = serviceProps().put("DesiredCount", "3");

        UpdateServiceRequest request = updateFrom(prior, serviceProps());

        assertNull(request.getDesiredCount());
        verifyNoDeploymentConfigurationReplacement();
    }

    @Test
    void aDeploymentConfigurationTheServiceNeverHadIsReadBackAsNoneAfterTheRestore() {
        ObjectNode prior = serviceProps();
        prior.putArray(SERVICE_REGISTRIES);
        ObjectNode props = declaring(DEPLOYMENT_CONFIGURATION_PROPERTY);

        SettingHistory history = updateThatDoesNotStabilize(prior, props, null);

        assertTrue(history.deploymentConfigurations().contains(DEPLOYMENT_CONFIGURATION),
                "the update applied the declared deployment configuration before the wait");
        assertNull(history.service().getDeploymentConfiguration(), "the restore leaves none, not an empty map");
        assertNull(history.deploymentConfigurations().getLast(), "none is the last write to the deployment configuration");
        assertEquals(STRATEGY, history.service().getCapacityProviderStrategy());
        assertEquals(REGISTRIES, history.service().getServiceRegistries());
    }

    @ParameterizedTest
    @ValueSource(strings = {"dropped", "changed"})
    void anUnknownPriorServiceLeavesTheDeploymentConfigurationAloneOnRestore(String change) {
        when(ecs.serviceByArn(SERVICE_ARN)).thenReturn(null);
        EcsServiceModel updated = service("front");
        EcsServiceModel restored = service("front");
        List<String> writes = new ArrayList<>();
        when(ecs.updateService(any(UpdateServiceRequest.class), eq(REGION))).thenAnswer(inv -> {
            UpdateServiceRequest request = inv.getArgument(0);
            writes.add("update");
            return Integer.valueOf(3).equals(request.getDesiredCount()) ? updated : restored;
        });
        when(ecs.replaceServiceDeploymentConfiguration(any(), any(), any(), any())).thenAnswer(inv -> {
            writes.add("replace");
            return service("front");
        });
        doThrow(new AwsException("NotStabilized", "did not stabilize", 500)).when(ecs).awaitServiceStable(updated);
        ObjectNode prior = declaring(SETTINGS.toArray(String[]::new));
        ObjectNode props = "dropped".equals(change) ? declaringExcept(DEPLOYMENT_CONFIGURATION_PROPERTY)
                : declaring(SETTINGS.toArray(String[]::new));
        if ("changed".equals(change)) {
            ((ObjectNode) prior.get(DEPLOYMENT_CONFIGURATION_PROPERTY)).put("MaximumPercent", "100");
        }

        assertThrows(AwsException.class, () -> provisioner.provision(existingService(), props.put("DesiredCount", "3"),
                ctx(SERVICE_ARN, prior)));

        ArgumentCaptor<UpdateServiceRequest> requests = ArgumentCaptor.forClass(UpdateServiceRequest.class);
        verify(ecs, times(2)).updateService(requests.capture(), eq(REGION));
        UpdateServiceRequest restore = requests.getAllValues().get(1);
        assertNull(restore.getDeploymentConfiguration(), "the restore request carries no deployment configuration");
        assertNull(restore.getTaskDefinition(), "an unknown prior service is restored by cluster and service only");
        assertNull(restore.getDesiredCount());
        int restoreAt = writes.lastIndexOf("update");
        assertEquals(List.of(), writes.subList(restoreAt + 1, writes.size()),
                "no deployment configuration is written after the restore request");
    }

    @Test
    void aDroppedDeploymentConfigurationIsPutBackWhenTheUpdateDoesNotStabilize() {
        SettingHistory history = updateThatDoesNotStabilize(declaringExcept(DEPLOYMENT_CONFIGURATION_PROPERTY));

        assertTrue(history.deploymentConfigurations().contains(null), "the drop was applied before the wait");
        assertEquals(DEPLOYMENT_CONFIGURATION, history.service().getDeploymentConfiguration());
        assertEquals(STRATEGY, history.service().getCapacityProviderStrategy());
        assertEquals(REGISTRIES, history.service().getServiceRegistries());
    }

    @Test
    void aDroppedCapacityProviderStrategyIsNeverClearedWhenTheUpdateDoesNotStabilize() {
        SettingHistory history = updateThatDoesNotStabilize(declaringExcept(CAPACITY_PROVIDER_STRATEGY));

        assertFalse(history.strategies().contains(List.of()), "the strategy was never cleared");
        assertEquals(STRATEGY, history.service().getCapacityProviderStrategy());
        assertEquals(DEPLOYMENT_CONFIGURATION, history.service().getDeploymentConfiguration());
        assertEquals(REGISTRIES, history.service().getServiceRegistries());
    }

    @Test
    void droppedServiceRegistriesAreNeverClearedWhenTheUpdateDoesNotStabilize() {
        SettingHistory history = updateThatDoesNotStabilize(declaringExcept(SERVICE_REGISTRIES));

        assertFalse(history.registries().contains(List.of()), "the registries were never cleared");
        assertEquals(REGISTRIES, history.service().getServiceRegistries());
        assertEquals(DEPLOYMENT_CONFIGURATION, history.service().getDeploymentConfiguration());
        assertEquals(STRATEGY, history.service().getCapacityProviderStrategy());
    }

    /**
     * The three service settings, every scalar the text a {@code String} parameter resolves to,
     * the booleans in each case CloudFormation's handler accepts.
     */
    private static ObjectNode withServiceSettings(ObjectNode props) {
        props.putArray("ServiceRegistries").addObject()
                .put("RegistryArn", REGISTRY_ARN).put("ContainerName", "app").put("ContainerPort", "80");
        ObjectNode deployment = props.putObject("DeploymentConfiguration")
                .put("MaximumPercent", "150").put("MinimumHealthyPercent", "50");
        ObjectNode breaker = deployment.putObject("DeploymentCircuitBreaker")
                .put("Enable", "True").put("Rollback", "false").put("ResetOnHealthyTask", "false");
        breaker.putObject("ThresholdConfiguration").put("Type", "COUNT").put("Value", "3");
        deployment.putObject("Alarms").put("Enable", "TRUE").put("Rollback", "False")
                .putArray("AlarmNames").add("high-errors");
        props.putArray("CapacityProviderStrategy").addObject().put("CapacityProvider", "FARGATE").put("Weight", "2");
        return props;
    }

    @Test
    void aNonIntegerDesiredCountIsAValidationError() {
        StackResource r = resource("AWS::ECS::Service", "Service");
        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r,
                mapper.createObjectNode().put("Cluster", "web").put("DesiredCount", "two"), ctx()));
        assertEquals("ValidationError", e.getErrorCode());
        assertNull(r.getPhysicalId());
    }

    @Test
    void deleteToleratesOnlyTheServicesOwnNotFoundCodes() {
        doThrow(new AwsException("ClusterNotFoundException", "gone", 400)).when(ecs).deleteCluster("web", REGION);
        provisioner.delete("AWS::ECS::Cluster", "web", REGION);

        doThrow(new AwsException("ClientException", "Unable to describe task definition", 400))
                .when(ecs).deregisterTaskDefinition(TASK_DEF_ARN, REGION);
        provisioner.delete("AWS::ECS::TaskDefinition", TASK_DEF_ARN, REGION);

        doThrow(new AwsException("ServiceNotFoundException", "gone", 400))
                .when(ecs).deleteService("web", "front", true, REGION);
        provisioner.delete("AWS::ECS::Service", SERVICE_ARN, REGION);

        doThrow(new AwsException("ClusterContainsTasksException", "busy", 400)).when(ecs).deleteCluster("busy", REGION);
        AwsException e = assertThrows(AwsException.class, () -> provisioner.delete("AWS::ECS::Cluster", "busy", REGION));
        assertEquals("ClusterContainsTasksException", e.getErrorCode());
    }

    @Test
    void deleteServiceParsesTheClusterOutOfTheArn() {
        provisioner.delete("AWS::ECS::Service", SERVICE_ARN, REGION);
        verify(ecs).deleteService("web", "front", true, REGION);

        provisioner.delete("AWS::ECS::Service", "bare-name", REGION);
        verify(ecs).deleteService(null, "bare-name", true, REGION);
    }

    @Test
    void deleteWithoutAPhysicalIdIsANoOp() {
        provisioner.delete("AWS::ECS::Cluster", null, REGION);
        provisioner.delete("AWS::ECS::Service", "", REGION);
        verify(ecs, never()).deleteCluster(any(), any());
        verify(ecs, never()).deleteService(any(), any(), eq(true), any());
    }

    @Test
    void rejectsAResourceTypeItDoesNotOwn() {
        StackResource r = resource("AWS::ECS::CapacityProvider", "Cp");
        assertThrows(IllegalStateException.class, () -> provisioner.provision(r, mapper.createObjectNode(), ctx()));
    }
}
