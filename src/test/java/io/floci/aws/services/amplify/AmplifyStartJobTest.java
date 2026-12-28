package io.floci.aws.services.amplify;

import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.amplify.AmplifyBuilder.Commit;
import io.floci.aws.services.amplify.AmplifyBuilder.Request;
import io.floci.aws.services.amplify.AmplifyService.HostedBranch;
import io.floci.aws.services.amplify.model.Job;
import io.floci.aws.services.lambda.zip.ZipExtractor;
import io.floci.aws.services.s3.PreSignedUrlGenerator;
import io.floci.aws.services.s3.S3Service;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.endsWith;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AmplifyStartJobTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String MAIN = "main";
    private static final String REPOSITORY = "https://git.example.com/site.git";
    private static final Commit HEAD = new Commit("0a1b2c3d", 1_766_000_000, "Add the page");

    private final Deque<Runnable> workers = new ArrayDeque<>();
    private final S3Service s3 = mock(S3Service.class);
    private final AmplifyBuilder builder = mock(AmplifyBuilder.class);
    private AmplifyService amplify;
    private AmplifyDeploymentService deployments;
    private final AmplifyCompute compute = mock(AmplifyCompute.class);
    private String appId;

    @BeforeEach
    void setUp() throws IOException {
        RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
        AmplifyJobStore jobs = new AmplifyJobStore(AccountAwareStorageBackend.inMemory(ACCOUNT), s3, regions, builder,
                compute);
        amplify = new AmplifyService(AccountAwareStorageBackend.inMemory(ACCOUNT),
                AccountAwareStorageBackend.inMemory(ACCOUNT), AccountAwareStorageBackend.inMemory(ACCOUNT),
                AccountAwareStorageBackend.inMemory(ACCOUNT), jobs, new AmplifyVisits(),
                mock(AmplifyDomainStore.class), regions, mock(TlsCertificateManager.class));
        deployments = new AmplifyDeploymentService(amplify, jobs, new AmplifySiteFiles(s3, new ZipExtractor()), builder,
                mock(PreSignedUrlGenerator.class), regions, Clock.systemUTC(), workers::add, "http://floci.example");
        when(s3.ownsBucket(anyString())).thenReturn(true);
        appId = app("{\"name\":\"site\",\"repository\":\"" + REPOSITORY + "\",\"oauthToken\":\"t\","
                + "\"buildSpec\":\"app\",\"environmentVariables\":{\"A\":\"app\",\"B\":\"app\","
                + "\"_BUILD_TIMEOUT\":\"200\"}}");
        amplify.createBranch(appId, json("{\"branchName\":\"main\",\"environmentVariables\":{\"B\":\"branch\"}}"),
                REGION);
        builds(null);
    }

    @Test
    void deploymentReplacesTheServerOfTheOneBefore() {
        for (int number = 0; number < 2; number++) {
            deployments.startJob(appId, MAIN, json("{\"jobType\":\"RELEASE\"}"), REGION);
            workers.remove().run();
        }

        HostedBranch hosted = amplify.hostedApp("main." + appId + ".amplifyapp.com").flatMap(amplify::hostedBranch)
                .orElseThrow();
        assertEquals(List.of(false, true), List.of(amplify.isDeployed(hosted, job("1")),
                amplify.isDeployed(hosted, job("2"))));
        verify(compute).stopReplacedBy(argThat(job -> job.number() == 2));
    }

    @Test
    void builtFilesAreDeployedAndTheJobNamesItsCommit() throws IOException {
        Job started = deployments.startJob(appId, MAIN, json("{\"jobType\":\"RELEASE\"}"), REGION);
        assertEquals(Job.PENDING, started.status());
        assertEquals(new Job.Build("RELEASE", null, null, null, false), started.build());
        workers.remove().run();

        Job job = job("1");
        assertEquals(Job.SUCCEED, job.status());
        assertEquals(List.of("BUILD", "DEPLOY", "VERIFY"), job.steps().stream().map(Job.Step::stepName).toList());
        assertEquals(new Job.Build("RELEASE", HEAD.id(), HEAD.message(), HEAD.time(), false), job.build());
        assertEquals("0000000001", amplify.getBranch(appId, MAIN, REGION).getActiveJobId());
        verify(s3).putObjectFromStream(anyString(), endsWith("/SITE/index.html"), any(), eq("text/html"), any());

        Request request = request();
        assertEquals(REPOSITORY, request.repository());
        assertEquals(Optional.of("app"), request.buildSpec());
        assertEquals(Map.of("A", "app", "B", "branch", "_BUILD_TIMEOUT", "200"), request.variables());
        assertEquals(Duration.ofMinutes(120), request.timeout());
    }

    @Test
    void serverSideAppWithoutAWorkingManifestFailsToDeploy() throws IOException {
        amplify.updateApp(appId, json("{\"platform\":\"WEB_COMPUTE\"}"), REGION);
        doAnswer(call -> {
            Path site = Files.createDirectories(call.getArgument(1));
            Files.writeString(site.resolve(AmplifyDeployManifest.FILE), "{\"version\":2}");
            return null;
        }).when(builder).build(any(), any(), any(), any());
        deployments.startJob(appId, MAIN, json("{\"jobType\":\"RELEASE\"}"), REGION);
        workers.remove().run();

        Job.Step last = job("1").steps().getLast();
        assertEquals("DEPLOY FAILED The deploy-manifest.json must have the version 1.",
                last.stepName() + " " + last.status() + " " + last.statusReason());
        assertNull(amplify.getBranch(appId, MAIN, REGION).getActiveJobId());
    }

    @Test
    void failedBuildKeepsItsLogAndTheSiteAsItWas() throws IOException {
        builds(new IOException("Exit code 1"));
        deployments.startJob(appId, MAIN, json("{\"jobType\":\"RELEASE\"}"), REGION);
        workers.remove().run();

        Job job = job("1");
        assertEquals(Job.FAILED, job.status());
        assertEquals(1, job.steps().size());
        Job.Step step = job.steps().getFirst();
        assertEquals("BUILD Exit code 1", step.stepName() + " " + step.statusReason());
        assertTrue(step.hasLog());
        assertFalse(step.hasFiles());
        assertEquals(HEAD.id(), job.build().commitId());
        verify(s3).putObjectFromStream(anyString(), endsWith("/build.txt"), any(), eq("text/plain"), any());
    }

    @Test
    void retryBuildsTheCommitOfTheOldJobInANewOne() throws IOException {
        deployments.startJob(appId, MAIN, json("{\"jobType\":\"RELEASE\"}"), REGION);
        workers.remove().run();

        assertEquals("Must specify jobId for the job type RETRY.",
                refused("BadRequestException", appId, "{\"jobType\":\"RETRY\"}"));
        refused("NotFoundException", appId, "{\"jobType\":\"RETRY\",\"jobId\":\"7\"}");
        assertEquals(2, deployments.startJob(appId, MAIN, json("{\"jobType\":\"RETRY\",\"jobId\":\"1\"}"), REGION)
                .number());
        workers.remove().run();

        assertEquals(HEAD.id(), request().commitId());
        assertEquals("RETRY", job("2").build().type());

        deployments.startDeployment(appId, MAIN, json("{\"sourceUrl\":\"https://files.example.com/site.zip\"}"),
                REGION);
        deployments.stopJob(appId, MAIN, "3", REGION);
        assertEquals("The job 3 is a manual deployment, which has no build to retry.",
                refused("BadRequestException", appId, "{\"jobType\":\"RETRY\",\"jobId\":\"3\"}"));
    }

    @Test
    void commitTimeIsKeptAndRefusedWhenItIsNoTimestamp() {
        assertEquals("The commitTime must be a timestamp in seconds.", refused("BadRequestException", appId,
                "{\"jobType\":\"RELEASE\",\"commitTime\":\"2026-12-27T00:00:00Z\"}"));
        Job job = deployments.startJob(appId, MAIN, json("{\"jobType\":\"RELEASE\",\"commitTime\":1766000000.5}"),
                REGION);
        assertEquals(1, job.number());
        assertEquals(1_766_000_000.5, job.build().commitTime());
    }

    @Test
    void resetStopsABuildItsWorkerHasNotStarted() {
        Job job = deployments.startJob(appId, MAIN, json("{\"jobType\":\"RELEASE\"}"), REGION);
        deployments.beforeReset();
        deployments.afterReset();

        InOrder order = inOrder(builder);
        order.verify(builder).accept(job);
        order.verify(builder).stopAll();
    }

    @Test
    void stoppedOrDeletedJobStopsItsBuild() {
        Job first = deployments.startJob(appId, MAIN, json("{\"jobType\":\"RELEASE\"}"), REGION);
        deployments.stopJob(appId, MAIN, "1", REGION);
        verify(builder).accept(first);
        verify(builder).stop(first.filesId());
        workers.remove().run();
        verify(builder).forget(first);

        Job second = deployments.startJob(appId, MAIN, json("{\"jobType\":\"RELEASE\"}"), REGION);
        amplify.deleteApp(appId, REGION);
        verify(builder).stop(second.filesId());
    }

    @Test
    void appWithoutARepositoryIsRefusedBeforeItsBranchAndLeavesNoJob() {
        String manual = app("{\"name\":\"manual\"}");

        assertEquals("Operation not supported for app that was not connected to a repository provider. Please use "
                + "CreateDeployment and StartDeployment operations instead.",
                refused("BadRequestException", manual, "{\"jobType\":\"RELEASE\"}"));
        amplify.createBranch(manual, json("{\"branchName\":\"main\"}"), REGION);
        refused("BadRequestException", manual, "{\"jobType\":\"RELEASE\"}");
        assertTrue(deployments.listJobs(manual, MAIN, null, null, REGION).items().isEmpty());

        refused("BadRequestException", appId, "{\"jobType\":\"MANUAL\"}");
        refused("ValidationException", appId, "{\"jobType\":\"OTHER\"}");
    }

    private void builds(IOException failure) throws IOException {
        doAnswer(call -> {
            Path site = Files.createDirectories(call.<Path>getArgument(1));
            Files.writeString(call.getArgument(2), "log");
            call.<Consumer<Commit>>getArgument(3).accept(HEAD);
            if (failure != null) {
                throw failure;
            }
            Files.writeString(site.resolve("index.html"), "<html></html>");
            return null;
        }).when(builder).build(any(), any(), any(), any());
    }

    private Request request() throws IOException {
        ArgumentCaptor<Request> request = ArgumentCaptor.forClass(Request.class);
        verify(builder, atLeastOnce()).build(request.capture(), any(), any(), any());
        return request.getValue();
    }

    private String app(String body) {
        return amplify.createApp(json(body), REGION).getAppId();
    }

    private Job job(String jobId) {
        return deployments.getJob(appId, MAIN, jobId, REGION);
    }

    private String refused(String code, String app, String body) {
        AwsException refused = assertThrows(AwsException.class,
                () -> deployments.startJob(app, MAIN, json(body), REGION));
        assertEquals(code, refused.getErrorCode());
        return refused.getMessage();
    }

    private static JsonNode json(String body) {
        return new ObjectMapper().readTree(body);
    }
}
