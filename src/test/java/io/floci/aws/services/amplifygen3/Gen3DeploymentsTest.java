package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.amplify.AmplifyJobStore;
import io.floci.aws.services.amplify.AmplifySiteFiles;
import io.floci.aws.services.amplifygen3.model.Gen3Deployment;
import io.floci.aws.services.amplifygen3.model.Gen3SourceUpload;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.endsWith;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class Gen3DeploymentsTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String ROLE = "arn:aws:iam::000000000000:role/site";
    private static final String BUCKET = AmplifyJobStore.bucket(ACCOUNT, REGION);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final MutableClock clock = new MutableClock();
    private final Queue<Runnable> workers = new ArrayDeque<>();
    private final S3Service s3 = mock(S3Service.class);
    private final AmplifySiteFiles siteFiles = mock(AmplifySiteFiles.class);
    private final Gen3SourceUploads uploads = mock(Gen3SourceUploads.class);
    private final AmplifyJobStore buckets = mock(AmplifyJobStore.class);
    private final AccountAwareStorageBackend<Gen3Deployment> stored = AccountAwareStorageBackend.inMemory(ACCOUNT);
    private final Gen3DeploymentStore store = new Gen3DeploymentStore(stored, s3);
    private final RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
    private final AmplifyGen3Service gen3 = new AmplifyGen3Service(AccountAwareStorageBackend.inMemory(ACCOUNT), store,
            mock(CloudWatchLogsService.class), regions, clock);
    private final Gen3Deployments deployments = deployments();

    @BeforeEach
    void createTheApp() {
        String environment = "{\"EnvironmentType\":\"%s\",\"EnvironmentPermissionsConfig\":{\"ExecutionRoleArn\":\""
                + ROLE + "\"}}";
        gen3.createApp(json("{\"AppName\":\"shop\",\"DefaultEnvironmentsConfiguration\":["
                + environment.formatted("PRODUCTION") + "," + environment.formatted("PREVIEW") + "]}"), REGION);
        when(buckets.ensureBucket(ACCOUNT, REGION)).thenReturn(BUCKET);
        when(s3.ownsBucket(BUCKET)).thenReturn(true);
        when(siteFiles.exists(eq(BUCKET), endsWith(".zip"))).thenReturn(true);
        when(uploads.require("up", REGION)).thenReturn(new Gen3SourceUpload("up", "digest", "url", 0, 0));
    }

    @Test
    void uploadedZipIsDeployedInTheBackground() throws IOException {
        gen3.putVariables("shop", "preview",
                json("{\"EnvironmentVariables\":[{\"Key\":\"A\",\"Value\":\"1\",\"Type\":\"PLAINTEXT\"}]}"), REGION);
        Gen3Deployment created = create("preview");
        assertEquals("QUEUED", created.status());
        assertTrue(created.id().matches("[a-z0-9]{10}"), created.id());
        assertEquals("arn:aws:amplifygen3:us-east-1:000000000000:app/shop/environment/preview/deployment/"
                + created.id(), created.arn());
        assertEquals("IN_PROGRESS", status(created));

        workers.remove().run();

        assertEquals("SUCCEEDED", status(created));
        assertEquals(Set.of("A"), current(created).variables().keySet());
        String zip = "gen3/deployments/shop/preview/" + created.id() + ".zip";
        verify(s3).copyObject(BUCKET, "gen3/source-uploads/up.zip", BUCKET, zip);
        verify(s3).deleteObjectsWithPrefix(eq(BUCKET), eq(zip), any());
        verify(siteFiles).deployZip(eq(BUCKET), eq(zip),
                eq("gen3/sites/shop/preview/" + created.id() + "/"), eq(10_000), eq(104_857_600L), any());
    }

    @Test
    void onlyTheNewestOfTheWaitingDeploymentsRuns() {
        Gen3Deployment first = create("preview");
        Gen3Deployment second = create("preview");
        Gen3Deployment third = create("preview");
        Gen3Deployment other = create("production");
        assertEquals(List.of("IN_PROGRESS", "CANCELLED", "QUEUED", "IN_PROGRESS"),
                List.of(status(first), status(second), status(third), status(other)));
        assertEquals("COLLAPSED", current(second).reasonCode());
        assertNull(current(second).startedAt());
        assertEquals(2, workers.size());

        workers.remove().run();

        assertEquals(List.of("SUCCEEDED", "SUCCEEDED"), List.of(status(first), status(third)));
        assertEquals(List.of(other.id(), third.id(), second.id(), first.id()), deployments.list("shop", null, null,
                REGION).items().stream().map(Gen3Deployment::id).toList());
        assertEquals(3, deployments.list("shop", "preview", null, null, REGION).items().size());
    }

    @Test
    void failuresSayWhatWentWrong() throws IOException {
        when(siteFiles.exists(eq(BUCKET), endsWith(".zip"))).thenReturn(false);
        Gen3Deployment missing = create("preview");
        workers.remove().run();
        assertEquals("FAILED", status(missing));
        assertEquals("SOURCE_DOWNLOAD_FAILED", current(missing).reasonCode());

        when(siteFiles.exists(eq(BUCKET), endsWith(".zip"))).thenReturn(true);
        doThrow(new IOException("not a zip")).when(siteFiles)
                .deployZip(anyString(), anyString(), anyString(), anyInt(), anyLong(), any());
        Gen3Deployment broken = create("preview");
        workers.remove().run();
        assertEquals("not a zip", current(broken).reason());
        verify(s3).deleteObjectsWithPrefix(eq(BUCKET), endsWith(broken.id() + "/"), any());
    }

    @Test
    void theOldestBeyondFiftyExpire() {
        Gen3Deployment oldest = create("preview");
        workers.remove().run();
        for (int count = 0; count < 50; count++) {
            assertEquals("SUCCEEDED", status(oldest));
            create("preview");
            workers.remove().run();
        }

        assertEquals("EXPIRED", status(oldest));
        verify(s3).deleteObjectsWithPrefix(eq(BUCKET), endsWith(oldest.id() + "/"), any());
    }

    @Test
    void onlyAFinishedDeploymentCanBeDeleted() {
        Gen3Deployment deployment = create("preview");
        refused("ConflictException", () -> deployments.delete("shop", "preview", deployment.id(), REGION));
        workers.remove().run();

        deployments.delete("shop", "preview", deployment.id(), REGION);

        refused("ResourceNotFoundException", () -> current(deployment));
        verify(s3).deleteObjectsWithPrefix(eq(BUCKET), endsWith(deployment.id() + "/"), any());
    }

    @Test
    void deploymentsGoWithTheirApp() {
        create("preview");
        Gen3Deployment waiting = create("preview");
        gen3.deleteApp("shop", REGION);
        workers.remove().run();

        assertTrue(stored.keys().isEmpty());
        verify(s3).deleteObjectsWithPrefix(eq(BUCKET), endsWith(waiting.id() + "/"), any());
    }

    @Test
    void environmentMadeAnewHasItsOwnWorker() {
        create("preview");
        gen3.deleteApp("shop", REGION);
        createTheApp();
        Gen3Deployment running = create("preview");
        Gen3Deployment waiting = create("preview");

        workers.remove().run();

        assertEquals(List.of("IN_PROGRESS", "QUEUED"), List.of(status(running), status(waiting)));
        workers.remove().run();
        assertEquals(List.of("SUCCEEDED", "SUCCEEDED"), List.of(status(running), status(waiting)));
    }

    @Test
    void filesThatCannotBeDeletedStopNothing() throws IOException {
        when(s3.deleteObjectsWithPrefix(anyString(), anyString(), any())).thenThrow(new IllegalStateException("disk"));
        doThrow(new IOException("not a zip")).when(siteFiles)
                .deployZip(anyString(), anyString(), anyString(), anyInt(), anyLong(), any());
        Gen3Deployment broken = create("preview");
        Gen3Deployment waiting = create("preview");
        workers.remove().run();
        assertEquals(List.of("FAILED", "FAILED"), List.of(status(broken), status(waiting)));

        gen3.deleteApp("shop", REGION);

        assertTrue(stored.keys().isEmpty());
    }

    @Test
    void tagsAreKeptForADeployment() {
        Gen3Deployment deployment = deployments.create("shop", "preview", request(",\"Tags\":{\"a\":\"1\"}"), REGION);

        gen3.tagResource(REGION, deployment.arn(), Map.of("b", "2"));
        gen3.untagResource(REGION, deployment.arn(), List.of("a"));

        assertEquals(Map.of("b", "2"), gen3.listTags(REGION, deployment.arn()));
        refused("ResourceNotFoundException", () -> gen3.listTags(REGION, deployment.arn() + "x"));
    }

    @Test
    void whatFlociCannotDeployIsRefused() {
        refused("ValidationException", () -> deployments.create("shop", "preview", json("{}"), REGION));
        refused("ValidationException", () -> deployments.create("shop", "preview",
                json("{\"SourceConfig\":{\"GitSource\":{\"GitRef\":\"main\"}}}"), REGION));
        refused("ResourceNotFoundException", () -> deployments.create("shop", "preview", request(",\"BranchArn\":\""
                + "arn:aws:amplifygen3:us-east-1:000000000000:app/shop/environment/preview/branch/b\""), REGION));
        refused("ResourceNotFoundException", () -> deployments.create("shop", "qa", request(""), REGION));
    }

    @Test
    void deploymentsARestartInterruptedFail() {
        Gen3Deployment running = create("preview");
        Gen3Deployment waiting = create("preview");

        deployments();

        assertEquals(List.of("FAILED", "FAILED"), List.of(status(running), status(waiting)));
        assertEquals("INTERNAL_SERVICE_ERROR", current(running).reasonCode());
    }

    private Gen3Deployments deployments() {
        return new Gen3Deployments(gen3, store, uploads, buckets, siteFiles, regions, clock, workers::add);
    }

    private Gen3Deployment create(String environment) {
        clock.advance(Duration.ofSeconds(1));
        return deployments.create("shop", environment, request(""), REGION);
    }

    private Gen3Deployment current(Gen3Deployment deployment) {
        return deployments.get("shop", deployment.environmentName(), deployment.id(), REGION);
    }

    private String status(Gen3Deployment deployment) {
        return current(deployment).status();
    }

    private static JsonNode request(String more) {
        return json("{\"SourceConfig\":{\"ManualUploadSource\":{\"SourceUploadId\":\"up\","
                + "\"SourceType\":\"PREBUILT_ARTIFACT\"}}" + more + "}");
    }

    private static void refused(String code, Executable call) {
        assertEquals(code, assertThrows(AwsException.class, call).getErrorCode());
    }

    private static JsonNode json(String text) {
        return MAPPER.readTree(text);
    }
}
