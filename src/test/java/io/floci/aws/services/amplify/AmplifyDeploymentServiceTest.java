package io.floci.aws.services.amplify;

import com.sun.net.httpserver.HttpServer;
import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.amplify.model.Job;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.lambda.zip.ZipExtractor;
import io.floci.aws.services.s3.PreSignedUrlGenerator;
import io.floci.aws.services.s3.S3ConditionKeys;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.services.wafv2.WafV2Service;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.ZipFixtures;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.endsWith;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class AmplifyDeploymentServiceTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String MAIN = "main";
    private static final Instant START = Instant.parse("2026-12-01T00:00:00Z");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Deque<Runnable> workers = new ArrayDeque<>();
    private final S3Service s3 = mock(S3Service.class);
    private final ServiceCallAuthorizer authorizer = AmplifyTestServices.allowing();
    private final AccountAwareStorageBackend<Job> stored = AccountAwareStorageBackend.inMemory(ACCOUNT);
    private final AmplifyBuilder builder = mock(AmplifyBuilder.class);
    private final AmplifyJobStore jobs = new AmplifyJobStore(stored, s3,
            new RegionResolver(REGION, ACCOUNT), builder, mock(AmplifyCompute.class));
    private AmplifyService amplify;
    private AmplifyDeploymentService deployments;
    private String appId;

    @BeforeEach
    void setUp() {
        amplify = new AmplifyService(AccountAwareStorageBackend.inMemory(ACCOUNT),
                AccountAwareStorageBackend.inMemory(ACCOUNT), AccountAwareStorageBackend.inMemory(ACCOUNT),
                AccountAwareStorageBackend.inMemory(ACCOUNT), jobs, new AmplifyVisits(),
                mock(AmplifyDomainStore.class), new RegionResolver(REGION, ACCOUNT),
                mock(TlsCertificateManager.class), mock(WafV2Service.class),
                mock(RoleCredentials.class));
        deployments = deploymentsAt(START);
        when(s3.ownsBucket(anyString())).thenReturn(true);
        appId = amplify.createApp(json("{\"name\":\"site\"}"), REGION).getAppId();
        amplify.createBranch(appId, json("{\"branchName\":\"main\"}"), REGION);
    }

    @Test
    void refusedDeploymentStillSpendsAJobNumber() {
        create();

        assertEquals("The last job(deployment) 2 was not finished, please wait until it finish or use "
                + "StopJob operation to cancel it before creating a new deployment.",
                refused("BadRequestException", this::create));
        deployments.stopJob(appId, MAIN, "1", REGION);
        refused("BadRequestException", this::create);
        deployments.stopJob(appId, MAIN, "3", REGION);
        assertEquals(4, create().number());

        assertEquals(List.of("4 PENDING", "3 CANCELLED", "2 PENDING", "1 CANCELLED"), listed());
    }

    @Test
    void deletedJobsNumberIsNotUsedAgain() {
        create();

        deployments.deleteJob(appId, MAIN, "1", REGION);

        assertEquals("Job 1 not found.",
                refused("NotFoundException", () -> deployments.getJob(appId, MAIN, "1", REGION)));
        assertEquals(2, create().number());
    }

    @Test
    void uploadedZipIsUnpackedAndBecomesTheActiveJob() {
        create();
        uploadZip();

        Job started = start("{\"jobId\":\"1\"}");
        assertEquals(Job.PENDING, started.status());
        assertNull(started.startTime());
        workers.remove().run();

        Job job = deployments.getJob(appId, MAIN, "1", REGION);
        assertEquals(Job.SUCCEED, job.status());
        assertEquals(List.of("DEPLOY", "VERIFY"), job.steps().stream().map(Job.Step::stepName).toList());
        assertEquals("0000000001", amplify.getBranch(appId, MAIN, REGION).getActiveJobId());
        assertEquals("0", amplify.getBranch(appId, MAIN, REGION).getTotalNumberOfJobs());
        verify(s3).putObjectFromStream(anyString(), endsWith("/SITE/index.html"), any(), eq("text/html"), any());
    }

    @Test
    void deploymentWithoutItsFilesIsRefusedAndStaysPending() {
        create();
        when(s3.headObject(anyString(), anyString())).thenThrow(new AwsException("NoSuchKey", "none", 404));

        assertEquals("Deployment file has not been uploaded, please make sure you uploaded the deployment file "
                + "prior to invoke this api.", refused("BadRequestException", () -> start("{\"jobId\":\"1\"}")));

        assertEquals(List.of("1 PENDING"), listed());
        assertTrue(workers.isEmpty());
    }

    @Test
    void unreadableZipFailsTheJob() {
        create();
        when(s3.openObject(anyString(), anyString(), isNull())).thenAnswer(call -> new S3Service.ObjectRead(
                new S3Object(), new ByteArrayInputStream("no zip".getBytes(StandardCharsets.UTF_8))));

        start("{\"jobId\":\"1\"}");
        workers.remove().run();

        Job job = deployments.getJob(appId, MAIN, "1", REGION);
        assertEquals(Job.FAILED, job.status());
        assertEquals(Job.FAILED, job.steps().getFirst().status());
        assertNull(amplify.getBranch(appId, MAIN, REGION).getActiveJobId());
    }

    @Test
    void jobStoppedBeforeItsWorkerRunsStaysCancelled() {
        create();
        uploadZip();
        start("{\"jobId\":\"1\"}");

        deployments.stopJob(appId, MAIN, "1", REGION);
        workers.remove().run();

        assertEquals(List.of("1 CANCELLED"), listed());
        assertNull(amplify.getBranch(appId, MAIN, REGION).getActiveJobId());
        assertEquals("Unable to cancel job. The given job is already in a terminal state.",
                refused("BadRequestException", () -> deployments.stopJob(appId, MAIN, "1", REGION)));
    }

    @Test
    void jobOfADeletedBranchLeavesNoFiles() {
        create();
        when(s3.openObject(anyString(), anyString(), isNull())).thenAnswer(call -> {
            amplify.deleteBranch(appId, MAIN, REGION);
            return zip();
        });
        start("{\"jobId\":\"1\"}");

        workers.remove().run();

        verify(s3, times(2)).deleteObjectsWithPrefix(anyString(), contains("/" + appId + "/main/0000000001/"),
                any());
    }

    @Test
    void deploymentIsStartedOnceAndWithinEightHours() {
        create();
        uploadZip();
        start("{\"jobId\":\"1\"}");
        refused("BadRequestException", () -> start("{\"jobId\":\"1\"}"));
        workers.remove().run();

        create();
        deployments = deploymentsAt(START.plus(Duration.ofHours(8).plusSeconds(1)));
        refused("BadRequestException", () -> start("{\"jobId\":\"2\"}"));
        assertEquals(List.of("2 FAILED", "1 SUCCEED"), listed());
    }

    @Test
    void restartFailsOnlyTheJobsItInterrupted() {
        create();
        uploadZip();
        start("{\"jobId\":\"1\"}");
        String other = amplify.createBranch(appId, json("{\"branchName\":\"dev\"}"), REGION).getBranchName();
        deployments.createDeployment(appId, other, json("{}"), REGION);

        deployments = deploymentsAt(START);

        assertEquals(List.of("1 FAILED"), listed());
        assertEquals("The deployment was interrupted by a restart.",
                deployments.getJob(appId, MAIN, "1", REGION).steps().getFirst().statusReason());
        assertEquals(Job.PENDING, deployments.getJob(appId, other, "1", REGION).status());
    }

    @Test
    void restartEndsTheStepThatWasRunning() {
        create();
        when(s3.openObject(anyString(), anyString(), isNull())).thenAnswer(call -> {
            deployments = deploymentsAt(START.plusSeconds(5));
            return zip();
        });
        start("{\"jobId\":\"1\"}");

        workers.remove().run();

        Job.Step step = deployments.getJob(appId, MAIN, "1", REGION).steps().getFirst();
        assertEquals(Job.FAILED, step.status());
        assertEquals("The deployment was interrupted by a restart.", step.statusReason());
    }

    @Test
    void branchMadeAgainKeepsItsFilesFromTheOldBranchsWorker() {
        Job old = create();
        when(s3.openObject(anyString(), anyString(), isNull())).thenAnswer(call -> {
            amplify.deleteBranch(appId, MAIN, REGION);
            amplify.createBranch(appId, json("{\"branchName\":\"main\"}"), REGION);
            Job again = create();
            assertEquals(old.number(), again.number());
            return zip();
        });
        start("{\"jobId\":\"1\"}");

        workers.remove().run();

        Job again = deployments.getJob(appId, MAIN, "1", REGION);
        assertEquals(Job.PENDING, again.status());
        verify(s3, never()).deleteObjectsWithPrefix(anyString(), startsWith(again.filesId()), any());
        verify(s3, times(2)).deleteObjectsWithPrefix(anyString(), startsWith(old.filesId()), any());
    }

    @Test
    void workerOutlivingAResetLeavesNoFiles() {
        Job job = create();
        when(s3.openObject(anyString(), anyString(), isNull())).thenAnswer(call -> zip());
        doAnswer(call -> {
            // The reset gives up on a worker that is still writing.
            Thread reset = Thread.ofVirtual().start(deployments::beforeReset);
            while (reset.getState() == Thread.State.NEW || reset.getState() == Thread.State.RUNNABLE) {
                Thread.onSpinWait();
            }
            return null;
        }).when(s3).putObjectFromStream(anyString(), endsWith("/SITE/index.html"), any(), any(), any());
        start("{\"jobId\":\"1\"}");

        workers.remove().run();

        verify(s3).deleteObjectsWithPrefix(anyString(), startsWith(job.filesId()), any());
        assertNull(amplify.getBranch(appId, MAIN, REGION).getActiveJobId());
    }

    @Test
    void bucketsOfAnotherAccountAreNeitherReadNorWritten() {
        when(s3.ownsBucket("theirs")).thenReturn(false);
        for (String type : List.of("ZIP", "BUCKET_PREFIX")) {
            refused("BadRequestException", () -> start(
                    "{\"sourceUrl\":\"s3://theirs/site/\",\"sourceUrlType\":\"" + type + "\"}"));
        }
        String own = "floci-" + ACCOUNT + "-" + REGION + "-amplify";
        when(s3.ownsBucket(own)).thenReturn(false);
        when(s3.bucketExists(own)).thenReturn(true);
        refused("BadRequestException", this::create);
        assertTrue(listed().isEmpty());
        verify(s3, never()).openObject(anyString(), anyString(), any());
    }

    @Test
    void sourceWhoseBucketPolicyDoesNotLetAmplifyReadItIsRefused() {
        when(s3.ownsBucket("files")).thenReturn(true);
        when(s3.bucketPartition("files")).thenReturn("aws");
        String branch = "arn%3Aaws%3Aamplify%3A" + REGION + "%3A" + ACCOUNT + "%3Aapps%2F" + appId
                + "%2Fbranches%2Fmain";
        String prefix = "{\"sourceUrl\":\"s3://files/site/\",\"sourceUrlType\":\"BUCKET_PREFIX\"}";
        start(prefix);
        workers.remove().run();
        verify(authorizer).authorize("amplify", "s3:GetObject", "arn:aws:s3:::files/site/index.html", branch, ACCOUNT,
                Map.of());

        // The guide's policy allows the listing on the objects, though S3 lists a bucket.
        when(authorizer.authorize("amplify", "s3:ListBucket", "arn:aws:s3:::files/site/index.html", branch, ACCOUNT,
                S3ConditionKeys.listing("files", null))).thenReturn(Decision.DENY);
        start(prefix);
        workers.remove().run();
        when(authorizer.authorize("amplify", "s3:ListBucket", "arn:aws:s3:::files", branch, ACCOUNT,
                S3ConditionKeys.listing("files", null))).thenReturn(Decision.DENY);
        assertEquals("The bucket policy is either missing or has insufficient permissions for this operation",
                refused("UnauthorizedException", () -> start(prefix)));
        // A zip is not listed.
        start("{\"sourceUrl\":\"s3://files/site.zip\"}");
    }

    @Test
    void deploymentLargerThanTheLimitFails() {
        AmplifySiteFiles small = new AmplifySiteFiles(s3, authorizer, new ZipExtractor(), 10);
        deployments = deploymentsAt(START, small, workers::add);
        create();
        uploadZip();
        start("{\"jobId\":\"1\"}");

        workers.remove().run();

        assertEquals("The files of the deployment are larger than Amplify allows.",
                deployments.getJob(appId, MAIN, "1", REGION).steps().getFirst().statusReason());
    }

    @Test
    void sourceUrlIsFollowedButNotToAMetadataAddress() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/site.zip", exchange -> {
            byte[] zip = ZipFixtures.zipOf("index.html", "<html></html>");
            exchange.sendResponseHeaders(200, zip.length);
            exchange.getResponseBody().write(zip);
            exchange.close();
        });
        redirect(server, "/moved", "/site.zip");
        redirect(server, "/metadata", "http://169.254.169.254/latest/meta-data/");
        redirect(server, "/loop", "/loop");
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            assertEquals(Job.SUCCEED, deployedFrom(base + "/moved").status());
            assertEquals("The sourceUrl leads to a link-local or metadata address.",
                    deployedFrom(base + "/metadata").steps().getFirst().statusReason());
            assertEquals("The sourceUrl leads to a link-local or metadata address.",
                    deployedFrom("http://169.254.169.254/site.zip").steps().getFirst().statusReason());
            assertEquals("The sourceUrl redirects too many times.",
                    deployedFrom(base + "/loop").steps().getFirst().statusReason());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void jobNoWorkerTakesFails() {
        deployments = deploymentsAt(START, new AmplifySiteFiles(s3, authorizer, new ZipExtractor()), task -> {
            throw new RejectedExecutionException("full");
        });
        create();
        assertThrows(RejectedExecutionException.class, () -> start("{\"jobId\":\"1\"}"));

        assertEquals(List.of("1 FAILED"), listed());
    }

    @Test
    void jobsOfABranchWhoseNameContinuesAnothersAreApart() {
        amplify.createBranch(appId, json("{\"branchName\":\"main/a\"}"), REGION);
        deployments.createDeployment(appId, "main/a", json("{}"), REGION);

        assertTrue(listed().isEmpty());
        amplify.deleteBranch(appId, MAIN, REGION);
        assertEquals(1, deployments.getJob(appId, "main/a", "1", REGION).number());
    }

    private AmplifyDeploymentService deploymentsAt(Instant now) {
        return deploymentsAt(now, new AmplifySiteFiles(s3, authorizer, new ZipExtractor()), workers::add);
    }

    private AmplifyDeploymentService deploymentsAt(Instant now, AmplifySiteFiles files, Executor executor) {
        PreSignedUrlGenerator urls = mock(PreSignedUrlGenerator.class);
        return new AmplifyDeploymentService(amplify, jobs, files, builder, urls,
                new RegionResolver(REGION, ACCOUNT), Clock.fixed(now, ZoneOffset.UTC), executor,
                "http://floci.example");
    }

    private Job deployedFrom(String sourceUrl) {
        Job job = start("{\"sourceUrl\":\"" + sourceUrl + "\"}");
        workers.remove().run();
        return deployments.getJob(appId, MAIN, String.valueOf(job.number()), REGION);
    }

    private static void redirect(HttpServer server, String path, String location) {
        server.createContext(path, exchange -> {
            exchange.getResponseHeaders().add("Location", location);
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
    }

    private Job create() {
        return deployments.createDeployment(appId, MAIN, json("{}"), REGION).job();
    }

    private Job start(String body) {
        return deployments.startDeployment(appId, MAIN, json(body), REGION);
    }

    private List<String> listed() {
        return deployments.listJobs(appId, MAIN, null, null, REGION).items().stream()
                .map(job -> job.number() + " " + job.status()).toList();
    }

    private void uploadZip() {
        when(s3.openObject(anyString(), anyString(), isNull())).thenAnswer(call -> zip());
    }

    private static S3Service.ObjectRead zip() {
        return new S3Service.ObjectRead(new S3Object(),
                new ByteArrayInputStream(ZipFixtures.zipOf("index.html", "<html></html>")));
    }

    private static JsonNode json(String body) {
        return MAPPER.readTree(body);
    }

    private static String refused(String code, Runnable call) {
        AwsException refused = assertThrows(AwsException.class, call::run);
        assertEquals(code, refused.getErrorCode());
        return refused.getMessage();
    }
}
