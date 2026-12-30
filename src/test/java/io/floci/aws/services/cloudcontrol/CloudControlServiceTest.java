package io.floci.aws.services.cloudcontrol;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.cloudformation.provisioners.CfnRollback;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.Vpc;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testutil.ShutdownOrdering;
import io.floci.core.storage.PersistentStorage;
import io.quarkus.runtime.ShutdownEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.InOrder;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CloudControlServiceTest {

    private final List<CloudControlService> services = new ArrayList<>();

    @AfterEach
    void shutDownServices() {
        services.forEach(CloudControlService::shutdown);
    }

    /** Registers a service so {@link #shutDownServices()} stops its worker and drainer threads. */
    private CloudControlService track(CloudControlService service) {
        services.add(service);
        return service;
    }

    @Test
    void accountScopesCreateStatusLookupAndDelete() throws Exception {
        CfnResourceDispatcher provisioner = mock(CfnResourceDispatcher.class);
        StackResource resource = new StackResource();
        resource.setPhysicalId("vpc-account-a");
        resource.setAttributes(Map.of("VpcId", "vpc-account-a"));
        when(provisioner.provisionStandalone(eq("AWS::EC2::VPC"),
                any(), eq("us-east-1"),
                eq("111111111111"))).thenReturn(resource);
        CloudControlService service = track(new CloudControlService(
                mock(S3Service.class), mock(Ec2Service.class), mock(IamService.class), provisioner,
                JacksonConfig.jsonMapper()));

        CloudControlService.ProgressEvent pending = service.createResource(
                "us-east-1", "111111111111", "AWS::EC2::VPC", "{\"CidrBlock\":\"10.0.0.0/16\"}");
        awaitSuccess(service, "111111111111", pending.requestToken());
        assertEquals("vpc-account-a", service.getResource("us-east-1", "111111111111",
                "AWS::EC2::VPC", "vpc-account-a").identifier());
        assertThrows(AwsException.class, () -> service.requestStatus("222222222222", pending.requestToken()));
        assertThrows(AwsException.class, () -> service.getResource("us-east-1", "222222222222",
                "AWS::EC2::VPC", "vpc-account-a"));

        CloudControlService.ProgressEvent deniedDelete = service.deleteResource(
                "us-east-1", "222222222222", "AWS::EC2::VPC", "vpc-account-a");
        assertEquals("FAILED", deniedDelete.operationStatus());
        verify(provisioner, never()).deleteStandalone(anyString(), anyString(), anyString(), anyMap());

        CloudControlService.ProgressEvent deleted = service.deleteResource(
                "us-east-1", "111111111111", "AWS::EC2::VPC", "vpc-account-a");
        assertEquals("SUCCESS", deleted.operationStatus());
        verify(provisioner).deleteStandalone("AWS::EC2::VPC", "vpc-account-a", "us-east-1",
                Map.of("VpcId", "vpc-account-a"));
    }

    @Test
    void failedCreateWithAPhysicalIdDoesNotRecordACreatedResource() {
        String type = "AWS::Logs::LogStream";
        String account = "111111111111";
        String region = "us-east-1";
        StackResource partial = new StackResource();
        partial.setPhysicalId("partial-stream");
        partial.setStatus("CREATE_FAILED");
        partial.setStatusReason("The log stream could not be configured.");
        CfnResourceDispatcher provisioner = mock(CfnResourceDispatcher.class);
        when(provisioner.provisionStandalone(eq(type), any(), eq(region), eq(account))).thenReturn(partial);
        CloudControlService service = track(new CloudControlService(
                mock(S3Service.class), mock(Ec2Service.class), mock(IamService.class), provisioner,
                JacksonConfig.jsonMapper()));

        CloudControlService.ProgressEvent pending = service.createResource(region, account, type, "{}");
        CloudControlService.ProgressEvent result = awaitCreateResult(service, account, pending.requestToken());

        assertEquals("FAILED", result.operationStatus());
        assertEquals(partial.getStatusReason(), result.statusMessage());
        assertNull(result.identifier());
        AwsException missing = assertThrows(AwsException.class,
                () -> service.getResource(region, account, type, partial.getPhysicalId()));
        assertEquals("ResourceNotFoundException", missing.getErrorCode());
    }

    @Test
    void ownedPartialCreatePreservesPriorSuccessAndDeleteStateAcrossRestart() {
        String type = "AWS::IAM::Policy";
        String id = "inline";
        String account = "111111111111";
        String region = "us-east-1";
        Map<String, String> priorTargets = Map.of("InlineRoleTargets", "first-role");
        Map<String, String> partialTargets = Map.of("InlineRoleTargets", "second-role",
                CfnRollback.ROLLBACK_OWNED_ATTR, "true");
        StackResource success = new StackResource();
        success.setPhysicalId(id);
        success.setAttributes(priorTargets);
        StackResource partial = new StackResource();
        partial.setPhysicalId(id);
        partial.setAttributes(partialTargets);
        partial.setStatus("CREATE_FAILED");
        partial.setStatusReason("The next role does not exist.");
        CfnResourceDispatcher provisioner = mock(CfnResourceDispatcher.class);
        when(provisioner.provisionStandalone(eq(type), any(), eq(region), eq(account))).thenReturn(success, partial);
        AccountAwareStorageBackend<CloudControlService.PersistedRequest> requests =
                AccountAwareStorageBackend.inMemory(account);
        AccountAwareStorageBackend<CloudControlService.PersistedCreatedResource> created =
                AccountAwareStorageBackend.inMemory(account);
        CloudControlService first = track(new CloudControlService(mock(S3Service.class), mock(Ec2Service.class),
                mock(IamService.class), provisioner, JacksonConfig.jsonMapper(), requests, created));
        String priorToken = first.createResource(region, account, type, "{\"Roles\":[\"first-role\"]}").requestToken();
        awaitSuccess(first, account, priorToken);
        String token = first.createResource(region, account, type, "{}").requestToken();
        CloudControlService.ProgressEvent failed = awaitCreateResult(first, account, token);
        assertEquals("FAILED", failed.operationStatus());
        assertEquals(id, failed.identifier());
        first.shutdown();

        CloudControlService restarted = track(new CloudControlService(mock(S3Service.class), mock(Ec2Service.class),
                mock(IamService.class), provisioner, JacksonConfig.jsonMapper(), requests, created));
        assertEquals(failed, restarted.requestStatus(account, token));
        assertEquals(restarted.requestStatus(account, priorToken).resourceModel(),
                restarted.getResource(region, account, type, id).properties());
        assertEquals("FAILED", restarted.deleteResource(region, "222222222222", type, id).operationStatus());
        assertEquals("FAILED", restarted.deleteResource("us-west-2", account, type, id).operationStatus());
        verify(provisioner, never()).deleteStandalone(anyString(), anyString(), anyString(), anyMap());

        assertEquals("SUCCESS", restarted.deleteResource(region, account, type, id).operationStatus());
        verify(provisioner).deleteStandalone(type, id, region, partialTargets);
        verify(provisioner).deleteStandalone(type, id, region, priorTargets);
        assertEquals("FAILED", restarted.deleteResource(region, account, type, id).operationStatus());
    }

    /**
     * Cloud Control names a resource by its type's primary identifier and reports the identifying
     * property in its model. One that joins two properties is named by both: an
     * AWS::ApiGatewayV2::ApiMapping by {@code <ApiMappingId>|<DomainName>} and an
     * AWS::VerifiedPermissions::Policy by {@code <PolicyId>|<PolicyStoreId>}, where CloudFormation's
     * Ref is the bare id, and an AWS::VerifiedPermissions::PolicyTemplate by its physical id,
     * {@code <PolicyStoreId>|<PolicyTemplateId>}, whose model names the template alone.
     */
    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {
        "AWS::ApiGatewayV2::ApiMapping;ApiMappingId;abc123;{\"DomainName\":\"api.example.com\",\"ApiId\":\"a1b2c3\",\"Stage\":\"$default\"};abc123|api.example.com;abc123",
        "AWS::VerifiedPermissions::Policy;PolicyId;SP1;{\"PolicyStoreId\":\"PS1\"};SP1|PS1;SP1",
        "AWS::VerifiedPermissions::PolicyTemplate;PolicyTemplateId;PS1|PT1;{\"PolicyStoreId\":\"PS1\"};PS1|PT1;PT1",
        "AWS::VerifiedPermissions::PolicyStore;PolicyStoreId;PS1;{\"ValidationSettings\":{\"Mode\":\"OFF\"}};PS1;PS1",
        "AWS::ECR::RegistryScanningConfiguration;RegistryId;111111111111;{\"Rules\":[],\"RegistryId\":\"222222222222\"};111111111111;111111111111",
        "AWS::ECR::ReplicationConfiguration;RegistryId;111111111111;{\"ReplicationConfiguration\":{\"Rules\":[]}};111111111111;111111111111",
        "AWS::ECR::PullTimeUpdateExclusion;PrincipalArn;arn:aws:iam::111111111111:role/r;{\"PrincipalArn\":\"arn:aws:iam::111111111111:role/r\"};arn:aws:iam::111111111111:role/r;arn:aws:iam::111111111111:role/r"
    })
    void aResourceIsNamedByItsPrimaryIdentifierAndReportsItInItsModel(String type, String idField, String physicalId,
                                                                       String desiredState, String identifier,
                                                                       String modelId) throws Exception {
        CfnResourceDispatcher provisioner = mock(CfnResourceDispatcher.class);
        StackResource resource = new StackResource();
        resource.setPhysicalId(physicalId);
        resource.setAttributes(Map.of(idField, physicalId));
        when(provisioner.provisionStandalone(eq(type), any(), eq("us-east-1"), eq("111111111111"))).thenReturn(resource);
        CloudControlService service = new CloudControlService(
                mock(S3Service.class), mock(Ec2Service.class), mock(IamService.class), provisioner,
                JacksonConfig.jsonMapper());

        CloudControlService.ProgressEvent pending = service.createResource("us-east-1", "111111111111", type, desiredState);
        awaitSuccess(service, "111111111111", pending.requestToken());
        assertEquals(identifier, service.requestStatus("111111111111", pending.requestToken()).identifier());
        String model = service.getResource("us-east-1", "111111111111", type, identifier).properties();
        assertEquals(modelId, JacksonConfig.jsonMapper().readTree(model).path(idField).asString());
        assertFalse(model.contains("\"Id\""), model);

        assertEquals("SUCCESS", service.deleteResource("us-east-1", "111111111111", type, identifier).operationStatus());
        verify(provisioner).deleteStandalone(type, identifier, "us-east-1", Map.of(idField, physicalId));
        assertThrows(AwsException.class, () -> service.getResource("us-east-1", "111111111111", type, identifier));
    }

    /**
     * A create that finished just before a restart is recorded while its request still reads
     * IN_PROGRESS; recovery reports it done under the whole identifier, a compound one included.
     */
    @Test
    void aRecoveredCreateKeepsItsCompoundIdentifier() {
        AccountAwareStorageBackend<CloudControlService.PersistedRequest> requests =
                AccountAwareStorageBackend.inMemory("000000000000");
        AccountAwareStorageBackend<CloudControlService.PersistedCreatedResource> created =
                AccountAwareStorageBackend.inMemory("000000000000");
        String type = "AWS::ApiGatewayV2::ApiMapping";
        String identifier = "abc123|api.example.com";
        requests.putForAccount("111111111111", "token-1", new CloudControlService.PersistedRequest(
                new CloudControlService.ProgressEvent(type, null, "token-1", "CREATE", "IN_PROGRESS",
                        null, null, "111111111111"),
                "us-east-1", "{\"DomainName\":\"api.example.com\"}", System.currentTimeMillis()));
        created.putForAccount("111111111111", "us-east-1|" + type + "|" + identifier,
                new CloudControlService.PersistedCreatedResource("token-1", "111111111111", "us-east-1", type,
                        identifier, Map.of("ApiMappingId", "abc123"), "{\"ApiMappingId\":\"abc123\"}"));

        CloudControlService restarted = new CloudControlService(
                mock(S3Service.class), mock(Ec2Service.class), mock(IamService.class),
                mock(CfnResourceDispatcher.class), JacksonConfig.jsonMapper(), requests, created);

        CloudControlService.ProgressEvent recovered = restarted.requestStatus("111111111111", "token-1");
        assertEquals("SUCCESS", recovered.operationStatus());
        assertEquals(identifier, recovered.identifier());
    }

    @Test
    void restoresAccountOwnersAndRequestStateFromMetadataStores() throws Exception {
        CfnResourceDispatcher provisioner = mock(CfnResourceDispatcher.class);
        StackResource resource = new StackResource();
        resource.setPhysicalId("igw-persisted");
        when(provisioner.provisionStandalone(eq("AWS::EC2::InternetGateway"),
                any(), eq("us-east-1"),
                eq("111111111111"))).thenReturn(resource);
        AccountAwareStorageBackend<CloudControlService.PersistedRequest> requests =
                AccountAwareStorageBackend.inMemory("000000000000");
        AccountAwareStorageBackend<CloudControlService.PersistedCreatedResource> created =
                AccountAwareStorageBackend.inMemory("000000000000");
        CloudControlService first = track(new CloudControlService(
                mock(S3Service.class), mock(Ec2Service.class), mock(IamService.class), provisioner,
                JacksonConfig.jsonMapper(), requests, created));
        CloudControlService.ProgressEvent pending = first.createResource("us-east-1", "111111111111",
                "AWS::EC2::InternetGateway", "{}");
        awaitSuccess(first, "111111111111", pending.requestToken());
        CloudControlService restarted = track(new CloudControlService(
                mock(S3Service.class), mock(Ec2Service.class), mock(IamService.class), provisioner,
                JacksonConfig.jsonMapper(), requests, created));

        assertEquals("SUCCESS", restarted.requestStatus("111111111111", pending.requestToken()).operationStatus());
        assertEquals("igw-persisted", restarted.getResource("us-east-1", "111111111111",
                "AWS::EC2::InternetGateway", "igw-persisted").identifier());
        assertThrows(AwsException.class, () -> restarted.requestStatus("222222222222", pending.requestToken()));
        assertThrows(AwsException.class, () -> restarted.getResource("us-east-1", "222222222222",
                "AWS::EC2::InternetGateway", "igw-persisted"));
    }

    @Test
    void replayAdmitsPersistedCreatesWhenTheQueueIsFull() throws Exception {
        String accountId = "111111111111";
        String region = "us-east-1";
        String typeName = "AWS::EC2::VPC";
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger completed = new AtomicInteger();
        CfnResourceDispatcher provisioner = blockingProvisioner(started, release, completed);
        AccountAwareStorageBackend<CloudControlService.PersistedRequest> requestStore =
                AccountAwareStorageBackend.inMemory("000000000000");
        List<String> tokens = List.of("replay-1", "replay-2", "replay-3");
        seedInProgressCreates(requestStore, accountId, region, typeName, tokens);

        // The single worker stays blocked on `release` for the whole of recovery, so the first replay
        // runs, the second fills the queue, and the third overflows.
        CloudControlService service = track(new CloudControlService(
                mock(S3Service.class), mock(Ec2Service.class), mock(IamService.class), provisioner,
                JacksonConfig.jsonMapper(), requestStore, AccountAwareStorageBackend.inMemory("000000000000"),
                1, 1, Clock.systemUTC()));

        assertTrue(started.await(10, TimeUnit.SECONDS), "the worker never started");
        assertEquals(0, completed.get(),
                "recovery waited for a provisioning task to free a slot before returning");
        assertEquals(1, service.replayOverflowCount(),
                "the third replayed create should have overflowed the full worker queue");

        release.countDown();
        for (String token : tokens) {
            awaitSuccess(service, accountId, token);
        }
        verify(provisioner, times(3)).provisionStandalone(eq(typeName), any(), eq(region), eq(accountId));
        assertEquals(3, requestStore.scanAllAccountEntries(k -> true).size());
    }

    @Test
    void shutdownStopsTheReplayDrainerAndKeepsEveryCreateForTheNextStart() throws Exception {
        String accountId = "111111111111";
        CountDownLatch started = new CountDownLatch(1);
        CfnResourceDispatcher provisioner = blockingProvisioner(started, new CountDownLatch(1), new AtomicInteger());
        AccountAwareStorageBackend<CloudControlService.PersistedRequest> requestStore =
                AccountAwareStorageBackend.inMemory("000000000000");
        List<String> tokens = List.of("replay-1", "replay-2", "replay-3", "replay-4");
        seedInProgressCreates(requestStore, accountId, "us-east-1", "AWS::EC2::VPC", tokens);

        // One replay runs, one fills the queue, and two are parked. Shutdown empties the queue, so a
        // drainer that kept going would refill it with replay-3 and then block on replay-4 forever.
        CloudControlService service = track(new CloudControlService(
                mock(S3Service.class), mock(Ec2Service.class), mock(IamService.class), provisioner,
                JacksonConfig.jsonMapper(), requestStore, AccountAwareStorageBackend.inMemory("000000000000"),
                1, 1, Clock.systemUTC()));
        assertTrue(started.await(10, TimeUnit.SECONDS), "the worker never started");
        Thread drainer = service.replayDrainer();
        assertNotNull(drainer, "the overflowing replays should have started the drainer");

        service.shutdown();
        drainer.join(10_000);
        assertTrue(service.awaitTermination(10, TimeUnit.SECONDS), "the worker outlived shutdown");

        assertFalse(drainer.isAlive(), "the replay drainer outlived shutdown");
        // replay-1 was mid-provisioning and saw the shutdown's interrupt, replay-2 was queued, and
        // replay-3 and replay-4 were parked. None of them failed, so all four replay on the next start.
        for (String token : tokens) {
            assertEquals("IN_PROGRESS", requestStore.getForAccount(accountId, token).orElseThrow()
                    .event().operationStatus(), token + " should stay persisted for the next start");
        }
    }

    @Test
    void restartCleansUpAnInterruptedOwnedCreateBeforeReplayingItsToken(@TempDir Path directory) throws Exception {
        String account = "111111111111";
        String region = "us-west-2";
        String type = "AWS::EC2::Instance";
        Map<String, String> attributes = Map.of("InstanceId", "i-first", CfnRollback.ROLLBACK_OWNED_ATTR, "true");
        StackResource interrupted = new StackResource();
        interrupted.setPhysicalId("i-first");
        interrupted.setAttributes(attributes);
        interrupted.setStatus("CREATE_FAILED");
        interrupted.setStatusReason("Interrupted while waiting for the instance to launch");
        CountDownLatch launched = new CountDownLatch(1);
        StackResource ready = new StackResource();
        ready.setPhysicalId("i-ready");
        CfnResourceDispatcher provisioner = mock(CfnResourceDispatcher.class);
        when(provisioner.provisionStandalone(eq(type), any(), eq(region), eq(account))).thenAnswer(call -> {
            launched.countDown();
            try {
                new CountDownLatch(1).await(10, TimeUnit.SECONDS);
                throw new AssertionError("The test never interrupted the launch");
            } catch (InterruptedException expected) {
                Thread.currentThread().interrupt();
                return interrupted;
            }
        }).thenReturn(ready);
        TypeReference<Map<String, CloudControlService.PersistedRequest>> requestType = new TypeReference<>() {};
        Path file = directory.resolve("requests.json");
        AccountAwareStorageBackend<CloudControlService.PersistedRequest> requests = new AccountAwareStorageBackend<>(
                new PersistentStorage<>(file, requestType), null, account);
        AccountAwareStorageBackend<CloudControlService.PersistedCreatedResource> created =
                AccountAwareStorageBackend.inMemory(account);
        CloudControlService first = track(new CloudControlService(mock(S3Service.class), mock(Ec2Service.class),
                mock(IamService.class), provisioner, JacksonConfig.jsonMapper(), requests, created));
        String desiredState = "{\"InstanceType\":\"t3.micro\"}";
        String token = first.createResource(region, account, type, desiredState).requestToken();
        assertTrue(launched.await(10, TimeUnit.SECONDS), "the worker never started");
        ShutdownOrdering.assertStopsBeforeStorageCloses(CloudControlService.class);
        first.onStop(new ShutdownEvent());
        PersistentStorage<String, CloudControlService.PersistedRequest> reopened = new PersistentStorage<>(file, requestType);
        reopened.load();
        AccountAwareStorageBackend<CloudControlService.PersistedRequest> restored =
                new AccountAwareStorageBackend<>(reopened, null, account);
        CloudControlService.PersistedRequest checkpoint = restored.getForAccount(account, token).orElseThrow();
        assertEquals("IN_PROGRESS", checkpoint.event().operationStatus());
        assertEquals("i-first", checkpoint.event().identifier());
        assertEquals(desiredState, checkpoint.desiredStateJson());
        assertEquals(attributes, checkpoint.deleteAttributes());

        CloudControlService restarted = track(new CloudControlService(mock(S3Service.class), mock(Ec2Service.class),
                mock(IamService.class), provisioner, JacksonConfig.jsonMapper(), restored, created));
        awaitSuccess(restarted, account, token);
        assertEquals("i-ready", restarted.requestStatus(account, token).identifier());
        InOrder order = inOrder(provisioner);
        order.verify(provisioner).provisionStandalone(eq(type), any(), eq(region), eq(account));
        order.verify(provisioner).deleteStandalone(type, "i-first", region, attributes);
        order.verify(provisioner).provisionStandalone(eq(type), any(), eq(region), eq(account));
        assertNull(restored.getForAccount(account, token).orElseThrow().deleteAttributes());
    }

    @Test
    void failedReplayCleanupLeavesTheOwnedResourceAvailableForExplicitDeletion() {
        String account = "111111111111";
        String region = "us-east-1";
        String type = "AWS::IAM::Policy";
        String id = "partial";
        String token = "interrupted-create";
        Map<String, String> attributes = Map.of("InlineRoleTargets", "role-a", CfnRollback.ROLLBACK_OWNED_ATTR, "true");
        AccountAwareStorageBackend<CloudControlService.PersistedRequest> requests =
                AccountAwareStorageBackend.inMemory(account);
        CloudControlService.ProgressEvent pending = new CloudControlService.ProgressEvent(
                type, id, token, "CREATE", "IN_PROGRESS", null, null, account);
        requests.putForAccount(account, token, new CloudControlService.PersistedRequest(
                pending, region, "{}", System.currentTimeMillis(), attributes));
        CfnResourceDispatcher provisioner = mock(CfnResourceDispatcher.class);
        doThrow(new IllegalStateException("delete temporarily unavailable")).doNothing().when(provisioner)
                .deleteStandalone(type, id, region, attributes);
        CloudControlService restarted = track(new CloudControlService(mock(S3Service.class), mock(Ec2Service.class),
                mock(IamService.class), provisioner, JacksonConfig.jsonMapper(), requests,
                AccountAwareStorageBackend.inMemory(account)));

        CloudControlService.ProgressEvent failed = awaitCreateResult(restarted, account, token);
        assertEquals("FAILED", failed.operationStatus());
        assertEquals(id, failed.identifier());
        assertTrue(failed.statusMessage().contains("delete temporarily unavailable"));
        verify(provisioner, never()).provisionStandalone(anyString(), any(), anyString(), anyString());
        assertEquals("SUCCESS", restarted.deleteResource(region, account, type, id).operationStatus());
        verify(provisioner, times(2)).deleteStandalone(type, id, region, attributes);
    }

    @Test
    void emitsOnlyAwsShapedTagsForMalformedPersistedData() throws Exception {
        Ec2Service ec2Service = mock(Ec2Service.class);
        Vpc vpc = new Vpc();
        vpc.setVpcId("vpc-test");
        vpc.setTags(List.of(
                new Tag(null, "ignored-null"),
                new Tag("", "ignored-empty"),
                new Tag("  ", "ignored-blank"),
                new Tag("Name", null)));
        when(ec2Service.describeVpcs("us-east-1", List.of(), Map.of())).thenReturn(List.of(vpc));
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        CloudControlService service = track(new CloudControlService(
                mock(S3Service.class), ec2Service, mock(IamService.class),
                mock(CfnResourceDispatcher.class), mapper));

        String properties = service.listResources("us-east-1", "AWS::EC2::VPC").getFirst().properties();
        JsonNode tags = mapper.readTree(properties).path("Tags");

        assertTrue(tags.isArray());
        assertEquals(1, tags.size());
        assertTrue(tags.get(0).path("Key").isString());
        assertEquals("Name", tags.get(0).path("Key").asString());
        assertTrue(tags.get(0).path("Value").isString());
        assertEquals("", tags.get(0).path("Value").asString());
        assertFalse(properties.contains("ignored-null"));
        assertFalse(properties.contains("ignored-empty"));
        assertFalse(properties.contains("ignored-blank"));
    }

    @Test
    void listResourcesRejectsARealButUnbackedTypeInsteadOfReturningEmpty() {
        CloudControlService service = track(new CloudControlService(
                mock(S3Service.class), mock(Ec2Service.class), mock(IamService.class),
                mock(CfnResourceDispatcher.class), JacksonConfig.jsonMapper()));

        AwsException e = assertThrows(AwsException.class,
                () -> service.listResources("us-east-1", "AWS::SQS::Queue"));

        assertEquals("UnsupportedActionException", e.getErrorCode());
        assertEquals(400, e.getHttpStatus());
    }

    @Test
    void listResourcesRejectsATypeThatDoesNotExistInAwsAtAll() {
        CloudControlService service = track(new CloudControlService(
                mock(S3Service.class), mock(Ec2Service.class), mock(IamService.class),
                mock(CfnResourceDispatcher.class), JacksonConfig.jsonMapper()));

        AwsException e = assertThrows(AwsException.class,
                () -> service.listResources("us-east-1", "AWS::NoSuch::Type"));

        assertEquals("UnsupportedActionException", e.getErrorCode());
        assertEquals(400, e.getHttpStatus());
    }

    @Test
    void listResourcesStillReturnsASupportedType() {
        S3Service s3Service = mock(S3Service.class);
        when(s3Service.listBuckets()).thenReturn(List.of());
        CloudControlService service = track(new CloudControlService(
                s3Service, mock(Ec2Service.class), mock(IamService.class),
                mock(CfnResourceDispatcher.class), JacksonConfig.jsonMapper()));

        assertTrue(service.listResources("us-east-1", "AWS::S3::Bucket").isEmpty());
    }

    @Test
    void rejectsCreateWhenTheWorkerQueueIsFull() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CfnResourceDispatcher provisioner = blockingProvisioner(started, release, new AtomicInteger());

        AccountAwareStorageBackend<CloudControlService.PersistedRequest> requests =
                AccountAwareStorageBackend.inMemory("000000000000");
        AccountAwareStorageBackend<CloudControlService.PersistedCreatedResource> created =
                AccountAwareStorageBackend.inMemory("000000000000");
        CloudControlService service = track(new CloudControlService(
                mock(S3Service.class), mock(Ec2Service.class), mock(IamService.class), provisioner,
                JacksonConfig.jsonMapper(), requests, created, 1, 1, Clock.systemUTC()));

        // The single worker takes the first task, the second queues, and the third overflows.
        service.createResource("us-east-1", "111111111111", "AWS::EC2::VPC", "{}");
        assertTrue(started.await(10, TimeUnit.SECONDS), "the worker never started");
        CloudControlService.ProgressEvent queued = service.createResource(
                "us-east-1", "111111111111", "AWS::EC2::VPC", "{}");

        AwsException e = assertThrows(AwsException.class,
                () -> service.createResource("us-east-1", "111111111111", "AWS::EC2::VPC", "{}"));
        assertEquals("ThrottlingException", e.getErrorCode());
        assertEquals(400, e.getHttpStatus());

        // The rejected token was dropped, so only the two accepted requests remain persisted.
        assertEquals(2, requests.scanAllAccountEntries(k -> true).size());

        // Once the worker drains, submission recovers.
        release.countDown();
        awaitSuccess(service, "111111111111", queued.requestToken());
        assertNotNull(service.createResource("us-east-1", "111111111111", "AWS::EC2::VPC", "{}"));
    }

    /**
     * A provisioner whose every call counts down {@code started}, then blocks on {@code release}
     * before returning a VPC numbered by {@code completed}. A release that never comes fails the
     * create, so a test cannot pass on a provisioner that was never let go.
     */
    private static CfnResourceDispatcher blockingProvisioner(CountDownLatch started, CountDownLatch release,
                                                             AtomicInteger completed) {
        CfnResourceDispatcher provisioner = mock(CfnResourceDispatcher.class);
        doAnswer(invocation -> {
            started.countDown();
            if (!release.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("the test never released the provisioner");
            }
            StackResource resource = new StackResource();
            resource.setPhysicalId("vpc-" + completed.incrementAndGet());
            return resource;
        }).when(provisioner).provisionStandalone(anyString(), any(), anyString(), anyString());
        return provisioner;
    }

    /** Persists IN_PROGRESS creates as a previous run would have left them, oldest first. */
    private static void seedInProgressCreates(
            AccountAwareStorageBackend<CloudControlService.PersistedRequest> requestStore,
            String accountId, String region, String typeName, List<String> tokens) {
        for (int i = 0; i < tokens.size(); i++) {
            String token = tokens.get(i);
            CloudControlService.ProgressEvent event = new CloudControlService.ProgressEvent(
                    typeName, null, token, "CREATE", "IN_PROGRESS", null, null, accountId);
            requestStore.putForAccount(accountId, token,
                    new CloudControlService.PersistedRequest(event, region, "{}", System.currentTimeMillis() + i));
        }
    }

    private static void awaitSuccess(CloudControlService service, String accountId, String requestToken) {
        CloudControlService.ProgressEvent status = awaitCreateResult(service, accountId, requestToken);
        assertEquals("SUCCESS", status.operationStatus(), status::statusMessage);
    }

    private static CloudControlService.ProgressEvent awaitCreateResult(CloudControlService service, String accountId,
                                                                      String requestToken) {
        return await("Cloud Control create " + requestToken).atMost(Duration.ofSeconds(2))
                .pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                .until(() -> service.requestStatus(accountId, requestToken),
                        event -> !"IN_PROGRESS".equals(event.operationStatus()));
    }
}
