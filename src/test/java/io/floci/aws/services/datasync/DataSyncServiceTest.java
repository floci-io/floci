package io.floci.aws.services.datasync;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.datasync.model.DataSyncAgent;
import io.floci.aws.services.datasync.model.DataSyncLocation;
import io.floci.aws.services.datasync.model.DataSyncLocationType;
import io.floci.aws.services.datasync.model.DataSyncTask;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

class DataSyncServiceTest {

    private static final String REGION = "us-east-1";
    private static final String FSX_FILESYSTEM_ARN =
            "arn:aws:fsx:us-east-1:000000000000:file-system/fs-0123456789abcdef0";
    private static final String STORAGE_VIRTUAL_MACHINE_ARN =
            "arn:aws:fsx:us-east-1:000000000000:storage-virtual-machine/fs-0123456789abcdef0/svm-0123456789abcdef0";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private DataSyncService service;

    @BeforeEach
    void setUp() {
        StorageFactory storageFactory = Mockito.mock(StorageFactory.class);
        // A fresh backend per call: agents, locations and tasks are three separate stores,
        // and sharing one would let a location ARN resolve out of the agent store.
        when(storageFactory.create(Mockito.anyString(), Mockito.anyString(), Mockito.any()))
                .thenAnswer(invocation -> AccountAwareStorageBackend.inMemory("000000000000"));
        service = new DataSyncService(storageFactory, new RegionResolver(REGION, "000000000000"), mapper);
    }

    private JsonNode json(String body) {
        try {
            return mapper.readTree(body);
        } catch (Exception e) {
            throw new IllegalArgumentException("test fixture is not valid JSON: " + body, e);
        }
    }

    private DataSyncLocation createLocation(DataSyncLocationType type, String body) {
        return service.createLocation(type, json(body), REGION);
    }

    /**
     * IAM's lookup reads the tags of the agent or the location the ARN names, as the tag calls leave them, a map a
     * reader already holds staying as it was, and nothing for another account's, another Region's or an unknown ARN.
     */
    @Test
    void storedTagsAreTheTagsOfTheResourceTheArnNamesAndTaggingPutsANewMap() {
        DataSyncAgent agent = service.createAgent(json("""
                {"ActivationKey": "AAAAA-1AAAA-BB1CC-DDDDD-EEEEE", "Tags": [{"Key": "team", "Value": "web"}]}
                """), REGION);
        String arn = agent.getAgentArn();
        service.tagResource(arn, Map.of("team", "data", "env", "dev"));
        Map<String, String> held = agent.getTags();
        service.untagResource(arn, List.of("env"));
        DataSyncLocation location = createLocation(DataSyncLocationType.S3, """
                {"S3BucketArn": "arn:aws:s3:::floci-bucket", "Tags": [{"Key": "team", "Value": "ops"}],
                 "S3Config": {"BucketAccessRoleArn": "arn:aws:iam::000000000000:role/datasync"}}
                """);

        assertEquals("datasync", service.namespace());
        assertEquals(Map.of("team", "data", "env", "dev"), held);
        assertEquals(Map.of("team", "data"), service.storedTags(arn));
        assertEquals(Map.of("team", "ops"), service.storedTags(location.getLocationArn()));
        assertTrue(service.storedTags(arn.replace("000000000000", "111122223333")).isEmpty());
        assertTrue(service.storedTags(arn.replace(REGION, "us-west-2")).isEmpty());
        assertTrue(service.storedTags(arn + "0").isEmpty());
        assertTrue(service.storedTags("arn:aws:s3:::floci-bucket").isEmpty());
    }

    /** An agent stored before storage was account-aware is read in place: the lookup migrates nothing. */
    @Test
    void storedTagsReadAPreAccountAwareAgentInPlace() {
        InMemoryStorage<String, DataSyncAgent> raw = new InMemoryStorage<>();
        DataSyncService legacyState = new DataSyncService(
                new InMemoryStorageFactory("000000000000").withStore("datasync-agents.json", raw),
                new RegionResolver(REGION, "000000000000"), mapper);
        DataSyncAgent legacy = new DataSyncAgent();
        legacy.setAgentArn("arn:aws:datasync:us-east-1:000000000000:agent/agent-0123456789abcdef0");
        legacy.setTags(Map.of("team", "data"));
        raw.put(legacy.getAgentArn(), legacy);

        assertEquals(Map.of("team", "data"), legacyState.storedTags(legacy.getAgentArn()));
        assertEquals(Set.of(legacy.getAgentArn()), raw.keys());
    }

    @Test
    void createAgentIsOnlineAndPublicWithoutAVpcEndpoint() {
        DataSyncAgent agent = service.createAgent(
                json("{\"ActivationKey\": \"AAAAA-1AAAA-BB1CC-DDDDD-EEEEE\", \"AgentName\": \"floci\"}"), REGION);

        assertTrue(agent.getAgentArn().startsWith("arn:aws:datasync:us-east-1:000000000000:agent/agent-"));
        assertEquals(DataSyncService.AGENT_STATUS_ONLINE, agent.getStatus());
        assertEquals("PUBLIC", agent.getEndpointType());
        assertEquals("floci", agent.getName());
    }

    @Test
    void createAgentWithAVpcEndpointReportsPrivateLink() {
        DataSyncAgent agent = service.createAgent(json("""
                {"ActivationKey": "AAAAA-1AAAA-BB1CC-DDDDD-EEEEE", "VpcEndpointId": "vpce-0123456789abcdef0"}
                """), REGION);

        assertEquals("PRIVATE_LINK", agent.getEndpointType());
        assertEquals("vpce-0123456789abcdef0", agent.getVpcEndpointId());
    }

    @Test
    void createAgentWithoutAnActivationKeyIsAnInvalidRequest() {
        AwsException error = assertThrows(AwsException.class,
                () -> service.createAgent(json("{\"AgentName\": \"floci\"}"), REGION));

        assertEquals("InvalidRequestException", error.getErrorCode());
        assertTrue(error.getMessage().contains("ActivationKey"));
    }

    @Test
    void s3LocationDerivesItsUriFromTheBucketArnAndSubdirectory() {
        DataSyncLocation location = createLocation(DataSyncLocationType.S3, """
                {"S3BucketArn": "arn:aws:s3:::floci-bucket", "Subdirectory": "/backups/",
                 "S3Config": {"BucketAccessRoleArn": "arn:aws:iam::000000000000:role/datasync"}}
                """);

        assertEquals("s3://floci-bucket/backups", location.getLocationUri());
        assertEquals("STANDARD", location.getConfiguration().path("S3StorageClass").asString());
    }

    @Test
    void s3LocationWithoutASubdirectoryOmitsTheTrailingSlash() {
        DataSyncLocation location = createLocation(DataSyncLocationType.S3, """
                {"S3BucketArn": "arn:aws:s3:::floci-bucket",
                 "S3Config": {"BucketAccessRoleArn": "arn:aws:iam::000000000000:role/datasync"}}
                """);

        assertEquals("s3://floci-bucket", location.getLocationUri());
    }

    @Test
    void fsxOntapLocationDerivesTheFileSystemArnFromTheSvmArn() {
        DataSyncLocation location = createLocation(DataSyncLocationType.FSX_ONTAP, """
                {"StorageVirtualMachineArn": "%s", "SecurityGroupArns": ["sg"],
                 "Protocol": {"SMB": {"User": "floci", "Password": "sup3rs3cret"}}, "Subdirectory": "/vol1"}
                """.formatted(STORAGE_VIRTUAL_MACHINE_ARN));

        assertEquals("fsxn://us-east-1.fs-0123456789abcdef0.svm-0123456789abcdef0/vol1",
                location.getLocationUri());
        assertEquals(FSX_FILESYSTEM_ARN, location.getConfiguration().path("FsxFilesystemArn").asString());
    }

    @Test
    void nestedProtocolPasswordIsStrippedBeforeTheConfigurationIsStored() {
        DataSyncLocation location = createLocation(DataSyncLocationType.FSX_ONTAP, """
                {"StorageVirtualMachineArn": "%s", "SecurityGroupArns": ["sg"],
                 "Protocol": {"SMB": {"User": "floci", "Password": "sup3rs3cret"}}}
                """.formatted(STORAGE_VIRTUAL_MACHINE_ARN));

        JsonNode smb = location.getConfiguration().path("Protocol").path("SMB");
        assertEquals("floci", smb.path("User").asString());
        assertFalse(smb.has("Password"));
    }

    @Test
    void topLevelCredentialMembersAreStrippedBeforeTheConfigurationIsStored() {
        DataSyncLocation location = createLocation(DataSyncLocationType.OBJECT_STORAGE, """
                {"ServerHostname": "objects.example.com", "BucketName": "floci-bucket",
                 "AccessKey": "AKIAFLOCI", "SecretKey": "sup3rs3cret"}
                """);

        assertEquals("AKIAFLOCI", location.getConfiguration().path("AccessKey").asString());
        assertFalse(location.getConfiguration().has("SecretKey"));
    }

    @Test
    void objectStorageDefaultsToHttpsOnPort443() {
        DataSyncLocation location = createLocation(DataSyncLocationType.OBJECT_STORAGE, """
                {"ServerHostname": "objects.example.com", "BucketName": "floci-bucket", "Subdirectory": "/incoming"}
                """);

        assertEquals("object-storage://objects.example.com/floci-bucket/incoming", location.getLocationUri());
        assertEquals("HTTPS", location.getConfiguration().path("ServerProtocol").asString());
        assertEquals(443, location.getConfiguration().path("ServerPort").asInt());
    }

    @Test
    void objectStorageOverHttpDefaultsToPort80() {
        DataSyncLocation location = createLocation(DataSyncLocationType.OBJECT_STORAGE, """
                {"ServerHostname": "objects.example.com", "BucketName": "floci-bucket", "ServerProtocol": "HTTP"}
                """);

        assertEquals(80, location.getConfiguration().path("ServerPort").asInt());
    }

    @Test
    void hdfsAppliesTheDocumentedBlockSizeReplicationAndQopDefaults() {
        DataSyncLocation location = createLocation(DataSyncLocationType.HDFS, """
                {"NameNodes": [{"Hostname": "namenode.example.com", "Port": 8020}],
                 "AuthenticationType": "SIMPLE", "AgentArns": ["agent"], "Subdirectory": "/user/hadoop"}
                """);

        assertEquals("hdfs://namenode.example.com:8020/user/hadoop", location.getLocationUri());
        JsonNode configuration = location.getConfiguration();
        assertEquals(134217728, configuration.path("BlockSize").asInt());
        assertEquals(3, configuration.path("ReplicationFactor").asInt());
        assertEquals("PRIVACY", configuration.path("QopConfiguration").path("RpcProtection").asString());
        assertEquals("PRIVACY", configuration.path("QopConfiguration").path("DataTransferProtection").asString());
    }

    @Test
    void createLocationWithoutARequiredMemberIsAnInvalidRequest() {
        AwsException error = assertThrows(AwsException.class,
                () -> createLocation(DataSyncLocationType.S3,
                        "{\"S3Config\": {\"BucketAccessRoleArn\": \"arn:aws:iam::000000000000:role/datasync\"}}"));

        assertEquals("InvalidRequestException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
        assertTrue(error.getMessage().contains("S3BucketArn"));
    }

    @Test
    void createLocationFsxWindowsDoesNotRequireAPassword() {
        DataSyncLocation location = createLocation(DataSyncLocationType.FSX_WINDOWS, """
                {"FsxFilesystemArn": "%s", "SecurityGroupArns": ["sg"], "User": "floci", "Subdirectory": "/share"}
                """.formatted(FSX_FILESYSTEM_ARN));

        assertEquals("fsxw://us-east-1.fs-0123456789abcdef0/share", location.getLocationUri());
    }

    @Test
    void updateLocationMergesTheRequestAndRebuildsTheUri() {
        DataSyncLocation location = createLocation(DataSyncLocationType.S3, """
                {"S3BucketArn": "arn:aws:s3:::floci-bucket", "Subdirectory": "/backups",
                 "S3Config": {"BucketAccessRoleArn": "arn:aws:iam::000000000000:role/datasync"}}
                """);

        DataSyncLocation updated = service.updateLocation(DataSyncLocationType.S3, json("""
                {"LocationArn": "%s", "Subdirectory": "/archive", "S3StorageClass": "GLACIER"}
                """.formatted(location.getLocationArn())));

        assertEquals("s3://floci-bucket/archive", updated.getLocationUri());
        assertEquals("GLACIER", updated.getConfiguration().path("S3StorageClass").asString());
        assertEquals("arn:aws:iam::000000000000:role/datasync",
                updated.getConfiguration().path("S3Config").path("BucketAccessRoleArn").asString());
    }

    @Test
    void describingALocationAsTheWrongTypeIsAnInvalidRequest() {
        DataSyncLocation location = createLocation(DataSyncLocationType.NFS, """
                {"Subdirectory": "/export", "ServerHostname": "nfs.example.com",
                 "OnPremConfig": {"AgentArns": ["agent"]}}
                """);

        AwsException error = assertThrows(AwsException.class,
                () -> service.getLocation(location.getLocationArn(), DataSyncLocationType.S3));

        assertEquals("InvalidRequestException", error.getErrorCode());
    }

    @Test
    void createTaskIsAvailableAndMergesTheRequestedOptionsOverTheDefaults() {
        DataSyncLocation source = createLocation(DataSyncLocationType.NFS, """
                {"Subdirectory": "/export", "ServerHostname": "nfs.example.com",
                 "OnPremConfig": {"AgentArns": ["agent"]}}
                """);
        DataSyncLocation destination = createLocation(DataSyncLocationType.S3, """
                {"S3BucketArn": "arn:aws:s3:::floci-bucket",
                 "S3Config": {"BucketAccessRoleArn": "arn:aws:iam::000000000000:role/datasync"}}
                """);

        DataSyncTask task = service.createTask(json("""
                {"SourceLocationArn": "%s", "DestinationLocationArn": "%s", "Name": "nightly",
                 "Options": {"LogLevel": "TRANSFER", "VerifyMode": "NONE"}}
                """.formatted(source.getLocationArn(), destination.getLocationArn())), REGION);

        assertEquals(DataSyncService.TASK_STATUS_AVAILABLE, task.getStatus());
        assertEquals(DataSyncService.DEFAULT_TASK_MODE, task.getTaskMode());
        assertEquals("TRANSFER", task.getOptions().path("LogLevel").asString());
        assertEquals("NONE", task.getOptions().path("VerifyMode").asString());
        assertEquals("ALWAYS", task.getOptions().path("OverwriteMode").asString());
        assertEquals(-1L, task.getOptions().path("BytesPerSecond").asLong());
    }

    @Test
    void createTaskAgainstAnUnknownLocationIsAnInvalidRequest() {
        AwsException error = assertThrows(AwsException.class, () -> service.createTask(json("""
                {"SourceLocationArn": "arn:aws:datasync:us-east-1:000000000000:location/loc-00000000000000000",
                 "DestinationLocationArn": "arn:aws:datasync:us-east-1:000000000000:location/loc-00000000000000001"}
                """), REGION));

        assertEquals("InvalidRequestException", error.getErrorCode());
    }

    private JsonNode taskRequest(String extraMembers) {
        DataSyncLocation source = createLocation(DataSyncLocationType.NFS, """
                {"Subdirectory": "/export", "ServerHostname": "nfs.example.com",
                 "OnPremConfig": {"AgentArns": ["agent"]}}
                """);
        DataSyncLocation destination = createLocation(DataSyncLocationType.S3, """
                {"S3BucketArn": "arn:aws:s3:::floci-bucket",
                 "S3Config": {"BucketAccessRoleArn": "arn:aws:iam::000000000000:role/datasync"}}
                """);
        return json("""
                {"SourceLocationArn": "%s", "DestinationLocationArn": "%s", "Name": "nightly"%s}
                """.formatted(source.getLocationArn(), destination.getLocationArn(), extraMembers));
    }

    @Test
    void createTaskWithoutATaskModeIsBasicAndVerifiesPointInTime() {
        DataSyncTask task = service.createTask(taskRequest(""), REGION);

        assertEquals(DataSyncService.DEFAULT_TASK_MODE, task.getTaskMode());
        assertEquals(DataSyncService.VERIFY_MODE_POINT_IN_TIME_CONSISTENT,
                task.getOptions().path("VerifyMode").asString());
    }

    @Test
    void createBasicTaskDefaultsToPointInTimeConsistentVerification() {
        DataSyncTask task = service.createTask(taskRequest(", \"TaskMode\": \"BASIC\""), REGION);

        assertEquals("BASIC", task.getTaskMode());
        assertEquals(DataSyncService.VERIFY_MODE_POINT_IN_TIME_CONSISTENT,
                task.getOptions().path("VerifyMode").asString());
    }

    @Test
    void createEnhancedTaskDefaultsToOnlyFilesTransferredVerification() {
        DataSyncTask task = service.createTask(taskRequest(", \"TaskMode\": \"ENHANCED\""), REGION);

        assertEquals(DataSyncService.TASK_MODE_ENHANCED, task.getTaskMode());
        assertEquals(DataSyncService.VERIFY_MODE_ONLY_FILES_TRANSFERRED,
                task.getOptions().path("VerifyMode").asString());
    }

    @Test
    void createBasicTaskKeepsAnExplicitVerifyMode() {
        DataSyncTask task = service.createTask(
                taskRequest(", \"Options\": {\"VerifyMode\": \"ONLY_FILES_TRANSFERRED\"}"), REGION);

        assertEquals(DataSyncService.VERIFY_MODE_ONLY_FILES_TRANSFERRED,
                task.getOptions().path("VerifyMode").asString());
    }

    @Test
    void createEnhancedTaskKeepsAnExplicitVerifyModeItSupports() {
        DataSyncTask task = service.createTask(taskRequest(
                ", \"TaskMode\": \"ENHANCED\", \"Options\": {\"VerifyMode\": \"NONE\"}"), REGION);

        assertEquals("NONE", task.getOptions().path("VerifyMode").asString());
    }

    @Test
    void createEnhancedTaskRejectsPointInTimeConsistentVerification() {
        JsonNode request = taskRequest(
                ", \"TaskMode\": \"ENHANCED\", \"Options\": {\"VerifyMode\": \"POINT_IN_TIME_CONSISTENT\"}");

        AwsException error = assertThrows(AwsException.class, () -> service.createTask(request, REGION));

        assertEquals("InvalidRequestException", error.getErrorCode());
        assertTrue(error.getMessage().contains("POINT_IN_TIME_CONSISTENT"), error.getMessage());
    }

    @Test
    void createTaskRejectsAnUnknownTaskMode() {
        JsonNode request = taskRequest(", \"TaskMode\": \"TURBO\"");

        AwsException error = assertThrows(AwsException.class, () -> service.createTask(request, REGION));

        assertEquals("InvalidRequestException", error.getErrorCode());
    }

    @Test
    void updateTaskKeepsTheVerifyModeDefaultOfTheModeTheTaskWasCreatedWith() {
        DataSyncTask task = service.createTask(taskRequest(", \"TaskMode\": \"ENHANCED\""), REGION);

        DataSyncTask updated = service.updateTask(json("""
                {"TaskArn": "%s", "Options": {"LogLevel": "TRANSFER"}}
                """.formatted(task.getTaskArn())));

        assertEquals(DataSyncService.TASK_MODE_ENHANCED, updated.getTaskMode());
        assertEquals(DataSyncService.VERIFY_MODE_ONLY_FILES_TRANSFERRED,
                updated.getOptions().path("VerifyMode").asString());
    }

    @Test
    void updateTaskRejectsAVerifyModeTheStoredTaskModeDoesNotSupport() {
        DataSyncTask task = service.createTask(taskRequest(", \"TaskMode\": \"ENHANCED\""), REGION);
        JsonNode request = json("""
                {"TaskArn": "%s", "Options": {"VerifyMode": "POINT_IN_TIME_CONSISTENT"}}
                """.formatted(task.getTaskArn()));

        AwsException error = assertThrows(AwsException.class, () -> service.updateTask(request));

        assertEquals("InvalidRequestException", error.getErrorCode());
    }

    @Test
    void listLocationsFiltersByLocationType() {
        DataSyncLocation nfs = createLocation(DataSyncLocationType.NFS, """
                {"Subdirectory": "/export", "ServerHostname": "nfs.example.com",
                 "OnPremConfig": {"AgentArns": ["agent"]}}
                """);
        createLocation(DataSyncLocationType.S3, """
                {"S3BucketArn": "arn:aws:s3:::floci-bucket",
                 "S3Config": {"BucketAccessRoleArn": "arn:aws:iam::000000000000:role/datasync"}}
                """);

        DataSyncService.Page<DataSyncLocation> page = service.listLocations(
                json("[{\"Name\": \"LocationType\", \"Values\": [\"Nfs\"], \"Operator\": \"Equals\"}]"), null, 0);

        assertEquals(List.of(nfs.getLocationArn()),
                page.items().stream().map(DataSyncLocation::getLocationArn).toList());
        assertNull(page.nextToken());
    }

    @Test
    void listLocationsRejectsAnUnknownFilterName() {
        createLocation(DataSyncLocationType.S3, """
                {"S3BucketArn": "arn:aws:s3:::floci-bucket",
                 "S3Config": {"BucketAccessRoleArn": "arn:aws:iam::000000000000:role/datasync"}}
                """);

        AwsException error = assertThrows(AwsException.class, () -> service.listLocations(
                json("[{\"Name\": \"Nope\", \"Values\": [\"x\"]}]"), null, 0));

        assertEquals("InvalidRequestException", error.getErrorCode());
    }

    @Test
    void listAgentsPagesOnMaxResultsAndResumesFromTheNextToken() {
        for (int i = 0; i < 3; i++) {
            service.createAgent(json("{\"ActivationKey\": \"AAAAA-1AAAA-BB1CC-DDDDD-EEEEE\"}"), REGION);
        }

        DataSyncService.Page<DataSyncAgent> first = service.listAgents(null, 2);
        assertEquals(2, first.items().size());
        assertEquals(first.items().get(1).getAgentArn(), first.nextToken());

        DataSyncService.Page<DataSyncAgent> second = service.listAgents(first.nextToken(), 2);
        assertEquals(1, second.items().size());
        assertNull(second.nextToken());
    }

    @Test
    void tagsSurviveTheirCreateAndRoundTripThroughTagAndUntag() {
        DataSyncAgent agent = service.createAgent(json("""
                {"ActivationKey": "AAAAA-1AAAA-BB1CC-DDDDD-EEEEE",
                 "Tags": [{"Key": "env", "Value": "test"}]}
                """), REGION);

        assertEquals(Map.of("env", "test"), service.listTagsForResource(agent.getAgentArn()));

        service.tagResource(agent.getAgentArn(), Map.of("owner", "platform"));
        assertEquals("platform", service.listTagsForResource(agent.getAgentArn()).get("owner"));

        service.untagResource(agent.getAgentArn(), List.of("env"));
        assertEquals(Map.of("owner", "platform"), service.listTagsForResource(agent.getAgentArn()));
    }

    @Test
    void taggingAnUnknownResourceIsAnInvalidRequest() {
        AwsException error = assertThrows(AwsException.class, () -> service.listTagsForResource(
                "arn:aws:datasync:us-east-1:000000000000:task/task-00000000000000000"));

        assertEquals("InvalidRequestException", error.getErrorCode());
    }

    @Test
    void deleteAgentRemovesItFromTheStore() {
        DataSyncAgent agent = service.createAgent(
                json("{\"ActivationKey\": \"AAAAA-1AAAA-BB1CC-DDDDD-EEEEE\"}"), REGION);

        service.deleteAgent(agent.getAgentArn());

        assertThrows(AwsException.class, () -> service.getAgent(agent.getAgentArn()));
    }
}
