package io.floci.aws.services.amplifygen3;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.amplify.AmplifyJobStore;
import io.floci.aws.services.amplify.AmplifySiteFiles;
import io.floci.aws.services.amplify.BuildContainers;
import io.floci.aws.services.amplify.RepositoryClone.Commit;
import io.floci.aws.services.amplify.RoleCredentials;
import io.floci.aws.services.amplifygen3.model.Gen3Alias;
import io.floci.aws.services.amplifygen3.model.Gen3Alias.Rollout;
import io.floci.aws.services.amplifygen3.model.Gen3Alias.Stage;
import io.floci.aws.services.amplifygen3.model.Gen3Branch;
import io.floci.aws.services.amplifygen3.model.Gen3Branch.Key;
import io.floci.aws.services.amplifygen3.model.Gen3Deployment;
import io.floci.aws.services.amplifygen3.model.Gen3Deployment.GitSource;
import io.floci.aws.services.amplifygen3.model.Gen3Deployment.Migration;
import io.floci.aws.services.amplifygen3.model.Gen3Deployment.Role;
import io.floci.aws.services.amplifygen3.model.Gen3Environment.Variable;
import io.floci.aws.services.amplifygen3.model.Gen3SourceUpload;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.endsWith;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class Gen3DeploymentsTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String ROLE = "arn:aws:iam::000000000000:role/site";
    private static final String PREVIEW_BRANCH =
            "arn:aws:amplifygen3:us-east-1:000000000000:app/shop/environment/preview/branch/";
    private static final String BUCKET = AmplifyJobStore.bucket(ACCOUNT, REGION);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final MutableClock clock = new MutableClock();
    private final Queue<Runnable> workers = new ArrayDeque<>();
    private final S3Service s3 = mock(S3Service.class);
    private final AmplifySiteFiles siteFiles = mock(AmplifySiteFiles.class);
    private final Gen3SourceUploads uploads = mock(Gen3SourceUploads.class);
    private final AmplifyJobStore buckets = mock(AmplifyJobStore.class);
    private final Gen3Builder builder = mock(Gen3Builder.class);
    private final BuildContainers containers = mock(BuildContainers.class);
    private final Gen3Servers servers = mock(Gen3Servers.class);
    private final Gen3SessionPolicies policies = mock(Gen3SessionPolicies.class,
            call -> new Role(ROLE, "environment", null));
    private final RoleCredentials credentials = mock(RoleCredentials.class);
    private final AccountAwareStorageBackend<Gen3Deployment> stored = AccountAwareStorageBackend.inMemory(ACCOUNT);
    private final Gen3Databases databases = mock(Gen3Databases.class);
    private final AccountAwareStorageBackend<Gen3Branch> storedBranches = AccountAwareStorageBackend.inMemory(ACCOUNT);
    private final AccountAwareStorageBackend<Gen3Branch> removing = AccountAwareStorageBackend.inMemory(ACCOUNT);
    private final Gen3BranchStore branchStore = new Gen3BranchStore(storedBranches, removing, databases, Runnable::run);
    private final Gen3DeploymentStore store = new Gen3DeploymentStore(stored,
            AccountAwareStorageBackend.inMemory(ACCOUNT), AccountAwareStorageBackend.inMemory(ACCOUNT), branchStore, s3,
            containers, servers);
    private final RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
    private final AmplifyGen3Service gen3 = new AmplifyGen3Service(AccountAwareStorageBackend.inMemory(ACCOUNT), store,
            mock(Gen3DomainStore.class), mock(Gen3AccessStore.class), new Gen3ConnectStore(
                    AccountAwareStorageBackend.inMemory(ACCOUNT), AccountAwareStorageBackend.inMemory(ACCOUNT),
                    AccountAwareStorageBackend.inMemory(ACCOUNT)), mock(Gen3GitConnections.class),
            mock(CloudWatchLogsService.class), regions, clock);
    private final EmulatorConfig config = mock(EmulatorConfig.class);
    private final Gen3BackendHost host = new Gen3BackendHost(config, mock(TlsCertificateManager.class));
    private final Gen3Aliases aliases = new Gen3Aliases(gen3, store, clock);
    private final Gen3Branches branches = new Gen3Branches(gen3, branchStore, databases, host, clock);
    private final Gen3ApiKeys keys = new Gen3ApiKeys(gen3, branchStore, aliases, host, clock);
    private final Gen3Migrations migrations = mock(Gen3Migrations.class);
    private final AtomicInteger drawn = new AtomicInteger();
    private final Gen3Site site = new Gen3Site(gen3, aliases, store, mock(Gen3DomainStore.class), siteFiles,
            drawn::get);
    private final Gen3Deployments deployments = deployments();

    @BeforeEach
    void createTheApp() {
        createApp("shop");
        when(config.effectiveBaseUrl()).thenReturn("http://floci.test:4566");
        when(config.hostname()).thenReturn(Optional.empty());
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
                eq("gen3/sites/shop/preview/" + created.id() + "/"), eq(10_000), eq(104_857_600L), any(), any());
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
                .deployZip(anyString(), anyString(), anyString(), anyInt(), anyLong(), any(), any());
        Gen3Deployment broken = create("preview");
        workers.remove().run();
        assertEquals("not a zip", current(broken).reason());
        verify(s3).deleteObjectsWithPrefix(eq(BUCKET), endsWith(broken.id() + "/"), any());
    }

    @Test
    void aSourceIsBuiltBeforeItIsDeployed() throws IOException {
        buildsRun();
        Gen3Deployment created = createFromSource();
        when(builder.build(any(), any(), any(), any(), any())).thenAnswer(call -> {
            assertEquals("IN_PROGRESS", status(created));
            clock.advance(Duration.ofSeconds(5));
            return Path.of("built");
        });
        workers.remove().run();

        Gen3Deployment done = current(created);
        assertEquals("SUCCEEDED", done.status());
        assertTrue(done.builtAt() >= done.startedAt() + 5);
        InOrder order = inOrder(builder);
        order.verify(builder).accept(any());
        order.verify(builder).build(any(), any(), any(), any(), any());
        order.verify(builder).forget(any());
    }

    @Test
    void aFailedBuildGivesItsReason() throws IOException {
        buildsRun();
        when(builder.build(any(), any(), any(), any(), any()))
                .thenThrow(new Gen3Builder.BuildException("BUILD_TIMEOUT", "Too long.", null));
        Gen3Deployment failed = createFromSource();
        workers.remove().run();

        assertEquals(List.of("FAILED", "BUILD_TIMEOUT", "Too long."),
                List.of(status(failed), current(failed).reasonCode(), current(failed).reason()));
        assertNull(current(failed).builtAt());
    }

    @Test
    void theBuildOfADeletedAppIsStopped() throws IOException {
        buildsRun();
        Gen3Deployment created = createFromSource();
        when(builder.build(any(), any(), any(), any(), any())).thenAnswer(call -> {
            gen3.deleteApp("shop", REGION);
            throw new IOException("The build was stopped.");
        });
        workers.remove().run();

        verify(containers).stop(created.arn());
        assertTrue(store.ofApp(REGION, "shop").isEmpty());
    }

    @Test
    void aBranchOfTheConnectedRepositoryIsBuilt() throws IOException {
        buildsRun();
        connect("https://git.example.com/shop.git");
        when(builder.buildRepository(any(), any(), any(), any(), any())).thenAnswer(call -> {
            Consumer<Commit> cloned = call.getArgument(3);
            cloned.accept(new Commit("c1", 5, "Ann", "Add the page"));
            return Path.of("built");
        });
        Gen3Deployment created = createFromGit("main");
        assertEquals(new GitSource("main", "https://git.example.com/shop.git", null), created.git());
        workers.remove().run();

        assertEquals("SUCCEEDED", status(created));
        assertEquals(new GitSource("main", "https://git.example.com/shop.git", null).at("c1", "Add the page", "Ann"),
                current(created).git());
        verify(s3, never()).copyObject(any(), any(), any(), any());
    }

    @Test
    void eachBranchIsASourceOfItsOwn() {
        connect("https://git.example.com/shop.git");
        Gen3Deployment main = createFromGit("main");
        Gen3Deployment dev = createFromGit("dev");
        Gen3Deployment upload = create("preview");
        Gen3Deployment older = createFromGit("main");
        Gen3Deployment newer = createFromGit("main");

        assertEquals(List.of("IN_PROGRESS", "IN_PROGRESS", "IN_PROGRESS", "CANCELLED", "QUEUED"),
                List.of(status(main), status(dev), status(upload), status(older), status(newer)));
        workers.remove().run();
        assertEquals(List.of("SUCCEEDED", "IN_PROGRESS", "IN_PROGRESS", "SUCCEEDED"),
                List.of(status(main), status(dev), status(upload), status(newer)));
    }

    @Test
    void aBranchOfAnotherRepositoryIsAnotherSource() {
        connect("https://git.example.com/shop.git");
        createFromGit("main");
        Gen3Deployment waiting = createFromGit("main");
        connect("https://git.example.com/other.git");
        Gen3Deployment other = createFromGit("main");

        assertEquals(List.of("QUEUED", "IN_PROGRESS"), List.of(status(waiting), status(other)));
    }

    @Test
    void anOlderDeploymentThatEndsLaterGetsNoTraffic() {
        succeeded("preview");
        connect("https://git.example.com/shop.git");
        Gen3Deployment slow = createFromGit("main");
        Gen3Deployment upload = create("preview");
        Runnable slowWorker = workers.remove();
        workers.remove().run();
        slowWorker.run();

        assertEquals("SUCCEEDED", status(slow));
        assertEquals(upload.id(), aliases.current(REGION, "shop", "preview").orElseThrow().deploymentId());
        Gen3Deployment next = createFromGit("main");
        workers.remove().run();
        assertEquals(next.id(), aliases.current(REGION, "shop", "preview").orElseThrow().deploymentId());
    }

    @Test
    void aGitLabRepositoryIsReadByItsConnectedAccount() {
        String url = "https://gitlab.com/group/shop";
        gen3.updateApp("shop", json("{\"SourceConfig\":{\"GitLabSource\":{\"RepositoryUrl\":\"" + url
                + "\",\"Owner\":\"ann\"}}}"), REGION);

        assertEquals(new GitSource("main", url, "ann"), createFromGit("main").git());
    }

    private void connect(String repository) {
        gen3.updateApp("shop", json("{\"SourceConfig\":{\"GitHubSource\":{\"RepositoryUrl\":\"" + repository
                + "\"}}}"), REGION);
    }

    private Gen3Deployment createFromGit(String branch) {
        return deployments.create("shop", "preview", json("{\"SourceConfig\":{\"GitSource\":{\"GitRef\":\"" + branch
                + "\"}}}"), REGION);
    }

    /** Lets the mocked files give a build its source. */
    private void buildsRun() throws IOException {
        buildsRun(Path.of("source"));
    }

    private void buildsRun(Path source) throws IOException {
        when(siteFiles.exists(eq(BUCKET), endsWith(".zip"))).thenReturn(true);
        doAnswer(call -> call.getArgument(6, AmplifySiteFiles.Preparation.class)
                .siteOf(source, Path.of("work"))).when(siteFiles)
                .deployZip(anyString(), anyString(), anyString(), anyInt(), anyLong(), any(), any());
        doAnswer(call -> call.getArgument(3, AmplifySiteFiles.Making.class).siteIn(Path.of("work"))).when(siteFiles)
                .deployMade(anyString(), anyString(), any(), any());
    }

    private Gen3Deployment createFromSource() {
        return deployments.create("shop", "preview", json("{\"SourceConfig\":{\"ManualUploadSource\":{"
                + "\"SourceUploadId\":\"up\",\"SourceType\":\"SOURCE_CODE\"}}}"), REGION);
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
        refused("ConflictException", () -> deployments.delete("shop", "preview", deployment.id(), REGION));
        succeeded("preview");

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
                .deployZip(anyString(), anyString(), anyString(), anyInt(), anyLong(), any(), any());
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
        connect("https://git.example.com/shop.git");
        refused("ValidationException", () -> deployments.create("shop", "preview",
                json("{\"SourceConfig\":{\"GitSource\":{\"GitRef\":\"main\"},\"ManualUploadSource\":{"
                        + "\"SourceUploadId\":\"up\",\"SourceType\":\"SOURCE_CODE\"}}}"), REGION));
        for (String type : List.of("", ",\"SourceType\":\"source_code\"")) {
            refused("ValidationException", () -> deployments.create("shop", "preview", json(
                    "{\"SourceConfig\":{\"ManualUploadSource\":{\"SourceUploadId\":\"up\"" + type + "}}}"), REGION));
        }
        refused("ValidationException", () -> deployments.create("shop", "preview", request(",\"BranchArn\":\""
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

    // --------------------------------------------------------------- aliases

    @Test
    void theServersOfADeploymentNothingRoutesToAreStopped() {
        Gen3Deployment first = create("preview");
        workers.remove().run();
        verify(servers, never()).stop(argThat(stopped -> stopped.id().equals(first.id())));

        create("preview");
        workers.remove().run();
        verify(servers, atLeastOnce()).stop(argThat(stopped -> stopped.id().equals(first.id())));

        deployments.beforeReset();
        verify(servers).stopAll();
    }

    @Test
    void theServersOfADeploymentAnAliasLeavesAreStopped() {
        Gen3Deployment first = succeeded("production");
        Gen3Deployment second = succeeded("production");
        clearInvocations(servers);

        route(first.id(), 100);
        verify(servers).stop(argThat(stopped -> stopped.id().equals(second.id())));
        verify(servers, never()).stop(argThat(stopped -> stopped.id().equals(first.id())));

        aliases.delete("shop", "production", "production", REGION);
        verify(servers).stop(argThat(stopped -> stopped.id().equals(first.id())));
    }

    @Test
    void theAliasFollowsTheLatestDeployment() {
        assertTrue(aliases.list("shop", "production", null, null, REGION).items().isEmpty());
        succeeded("production");
        Gen3Deployment latest = succeeded("production");
        succeeded("preview");

        Gen3Alias alias = alias();
        assertEquals("shop.amplify.app", alias.host());
        assertEquals(latest.id(), alias.deploymentId());
        assertNull(alias.rollout());
        String preview = aliases.get("shop", "preview", "preview", REGION).host();
        assertTrue(preview.matches("preview-[a-z0-9]{4}--shop\\.amplify\\.app"), preview);
    }

    @Test
    void manualRoutingWaitsForAPromotion() {
        Gen3Deployment first = succeeded("production");
        configure("\"Web\":{\"EnvironmentAliasConfig\":{\"RoutingMode\":\"MANUAL\"}}");
        Gen3Deployment second = succeeded("production");
        assertEquals(first.id(), alias().deploymentId());

        route(second.id(), 100);

        assertEquals(second.id(), alias().deploymentId());
        refused("ValidationException", () -> route(first.id(), 50));
        refused("ResourceNotFoundException", () -> route("aaaaaaaaaa", 100));
    }

    @Test
    void manualRoutingStillGetsItsFirstAlias() {
        configure("\"Web\":{\"EnvironmentAliasConfig\":{\"RoutingMode\":\"MANUAL\"}}");
        Gen3Deployment first = succeeded("production");
        succeeded("production");

        assertEquals(first.id(), alias().deploymentId());
    }

    @Test
    void aGradualRollbackStays() {
        Gen3Deployment old = succeeded("production");
        succeeded("production");
        succeeded("production");
        clock.advance(Duration.ofMinutes(1));
        aliases.route("shop", "production", "production", json("{\"RoutingConfig\":[{\"DeploymentId\":\"" + old.id()
                + "\",\"Weight\":100}]," + preset("CANARY_10_PERCENT_5_MINUTES") + "}"), REGION);
        assertEquals(old.id(), alias().rollout().targetId());

        clock.advance(Duration.ofMinutes(5));

        assertEquals(old.id(), alias().deploymentId());
        assertEquals("COMPLETED", alias().rollout().status());
    }

    @Test
    void aHostHasNoCase() {
        createApp("MyShop");
        Gen3Deployment deployment = deployments.create("MyShop", "production", request(""), REGION);
        workers.remove().run();

        assertEquals("myshop.amplify.app", aliases.get("MyShop", "production", "production", REGION).host());
        assertEquals(deployment.id(), visit("MyShop.amplify.app", true, null).deployment().id());
        assertEquals(deployment.id(), visit(deployment.id() + "--MyShop.amplify.app", true, null).deployment().id());
    }

    @Test
    void aCanaryTakesAllTrafficAfterItsWindow() {
        Gen3Deployment stable = succeeded("production");
        configure(preset("CANARY_10_PERCENT_5_MINUTES"));
        Gen3Deployment canary = succeeded("production");

        Gen3Alias rolling = alias();
        assertEquals(stable.id(), rolling.deploymentId());
        assertTrue(rolling.serves(canary.id()));
        assertEquals(List.of(10, 100), rolling.rollout().stages().stream().map(Stage::weight).toList());
        refused("ValidationException", () -> route(stable.id(), 100));

        clock.advance(Duration.ofMinutes(5));

        assertEquals(canary.id(), alias().deploymentId());
        assertEquals("COMPLETED", alias().rollout().status());
        assertEquals(alias().rollout().stages().get(1).effectiveAt(), alias().rollout().endedAt());
        refused("ValidationException", () -> aliases.cancelRollout("shop", "production", "production", REGION));
    }

    @Test
    void aLinearRolloutAddsTenPercentAtATime() {
        succeeded("production");
        configure(preset("LINEAR_10_PERCENT_EVERY_1_MINUTE"));
        succeeded("production");
        clock.advance(Duration.ofSeconds(150));

        Rollout rollout = alias().rollout();
        assertEquals(10, rollout.stages().size());
        assertEquals(30, rollout.stages().get(rollout.stageAt(aliases.now())).weight());
    }

    @Test
    void aCancelledRolloutReturnsToTheDeploymentBefore() {
        Gen3Deployment stable = succeeded("production");
        configure(preset("CANARY_10_PERCENT_5_MINUTES"));
        succeeded("production");

        aliases.cancelRollout("shop", "production", "production", REGION);

        clock.advance(Duration.ofHours(1));
        assertEquals(stable.id(), alias().deploymentId());
        assertEquals("CANCELLED", alias().rollout().status());
    }

    @Test
    void theNewestThatSucceededDuringARolloutIsRolledOutNext() {
        succeeded("production");
        configure(preset("CANARY_10_PERCENT_5_MINUTES"));
        Gen3Deployment canary = succeeded("production");
        succeeded("production");
        Gen3Deployment newest = succeeded("production");
        assertEquals(canary.id(), alias().rollout().targetId());

        clock.advance(Duration.ofMinutes(5));

        assertEquals(canary.id(), alias().deploymentId());
        assertEquals(newest.id(), alias().rollout().targetId());
        clock.advance(Duration.ofMinutes(5));
        assertEquals(newest.id(), alias().deploymentId());
    }

    @Test
    void thePreviewEnvironmentHasNoGradualRollout() {
        refused("ValidationException", () -> gen3.updateEnvironment("shop", "preview",
                json("{" + preset("CANARY_10_PERCENT_5_MINUTES") + "}"), REGION));
    }

    @Test
    void aDeletedAliasComesBackWithTheNextDeployment() {
        succeeded("production");
        aliases.delete("shop", "production", "production", REGION);
        refused("ResourceNotFoundException", this::alias);

        assertEquals(succeeded("production").id(), alias().deploymentId());
    }

    @Test
    void aDeploymentThatServesDoesNotExpire() {
        Gen3Deployment first = succeeded("production");
        configure("\"Web\":{\"EnvironmentAliasConfig\":{\"RoutingMode\":\"MANUAL\"}}");
        Gen3Deployment second = succeeded("production");
        for (int count = 0; count < 50; count++) {
            succeeded("production");
        }

        assertEquals(List.of("SUCCEEDED", "EXPIRED"), List.of(status(first), status(second)));
        refused("ValidationException", () -> route(second.id(), 100));
    }

    // ------------------------------------------------------------- the site

    @Test
    void aHostNamesAnEnvironmentOrADeployment() {
        Gen3Deployment first = succeeded("production");
        Gen3Deployment second = succeeded("production");

        assertEquals(second.id(), visit("shop.amplify.app", true, null).deployment().id());
        assertEquals(second.id(), visit("SHOP.amplify.localhost.floci.io:4566", true, null).deployment().id());
        assertEquals(first.id(), visit(first.id() + "--shop.amplify.app", true, null).deployment().id());
        assertTrue(site.hosted("other.amplify.app").isEmpty());
        assertTrue(site.hosted("shop.s3.amazonaws.com").isEmpty());
    }

    @Test
    void aRolloutDividesThePagesByItsWeight() {
        Gen3Deployment stable = succeeded("production");
        configure(preset("CANARY_10_PERCENT_5_MINUTES"));
        Gen3Deployment canary = succeeded("production");

        drawn.set(9);
        assertEquals(canary.id(), visit("shop.amplify.app", true, null).deployment().id());
        drawn.set(10);
        assertEquals(stable.id(), visit("shop.amplify.app", true, null).deployment().id());
        clock.advance(Duration.ofMinutes(5));
        assertEquals(canary.id(), visit("shop.amplify.app", true, null).deployment().id());
    }

    @Test
    void whatAPageAsksForFollowsItsCookie() {
        Gen3Deployment first = succeeded("production");
        assertEquals(86400, visit("shop.amplify.app", true, null).cookieMaxAge());
        Gen3Deployment second = succeeded("production");

        assertEquals(first.id(), visit("shop.amplify.app", false, first.id()).deployment().id());
        assertNull(visit("shop.amplify.app", false, first.id()).cookieMaxAge());
        assertEquals(second.id(), visit("shop.amplify.app", true, first.id()).deployment().id());
        assertEquals(second.id(), visit("shop.amplify.app", false, "gone").deployment().id());

        configure("\"Web\":{\"SkewProtectionConfig\":{\"Status\":\"DISABLED\"}}");
        assertEquals(second.id(), visit("shop.amplify.app", false, first.id()).deployment().id());
        assertNull(visit("shop.amplify.app", true, null).cookieMaxAge());
    }

    @Test
    void filesRoutesAndTheFallbackAnswerAPath() throws IOException {
        Gen3Deployment deployment = succeeded("production");
        has(deployment, "index.html", "docs/index.html", "a b.txt", "amplify.jsonc", "migrations/1.sql");
        config(deployment, "{\"routes\":{\"/old\":{\"status\":308,\"to\":\"/new\"},\"/user/:id\":{\"to\":\"/docs/\"}},"
                + "\"spa_fallback\":\"/index.html\"}");

        assertEquals("200 index.html", answer(deployment, "GET", "/"));
        assertEquals("200 docs/index.html", answer(deployment, "HEAD", "/docs/"));
        assertEquals("200 a b.txt", answer(deployment, "GET", "/a%20b.txt"));
        assertEquals("200 docs/index.html", answer(deployment, "GET", "/user/42"));
        assertEquals("308 /new", answer(deployment, "POST", "/old"));
        assertEquals("200 index.html", answer(deployment, "GET", "/settings"));
        assertEquals("404", answer(deployment, "GET", "/old.js"));
        assertEquals("404", answer(deployment, "GET", "/%2e%2e/x.js"));
        assertEquals("404", answer(deployment, "GET", "/amplify.jsonc"));
        assertEquals("404", answer(deployment, "GET", "/migrations/1.sql"));
        assertEquals("405", answer(deployment, "POST", "/"));
    }

    @Test
    void aRouteThatCannotBeAppliedFailsTheDeployment() throws IOException {
        when(siteFiles.exists(eq(BUCKET), endsWith("/amplify.jsonc"))).thenReturn(true);
        when(siteFiles.head(eq(BUCKET), endsWith("/amplify.jsonc"), anyInt())).thenReturn(
                "{\"routes\":{\"/gone\":{\"status\":301}}}".getBytes(StandardCharsets.UTF_8));

        Gen3Deployment deployment = succeeded("production");
        when(siteFiles.head(eq(BUCKET), endsWith("/amplify.jsonc"), anyInt()))
                .thenReturn(new byte[Gen3SiteRules.MAX_BYTES + 1]);
        assertEquals("amplify.jsonc is larger than 1 MB", current(succeeded("production")).reason());

        assertEquals("FAILED", status(deployment));
        assertEquals("routes./gone: \"to\" is required; a status-only route is not supported",
                current(deployment).reason());
    }

    @Test
    void aCacheRequestNeedsItsDeployment() {
        Gen3Deployment deployment = succeeded("production");
        String request = "{\"AppName\":\"shop\",\"EnvironmentName\":\"production\",\"CacheTags\":[\"a\"],"
                + "\"DeploymentId\":\"%s\"}";

        deployments.checkCacheRequest("ResetCache", json(request.formatted(deployment.id())), REGION);
        refused("ResourceNotFoundException", () -> deployments.checkCacheRequest("StartCacheRevalidation",
                json(request.formatted("aaaaaaaaaa")), REGION));
    }

    private Gen3Site.Chosen visit(String host, boolean page, String cookie) {
        return site.choose(site.hosted(host).orElseThrow(), page, cookie).orElseThrow();
    }

    private void has(Gen3Deployment deployment, String... names) {
        for (String name : names) {
            when(siteFiles.exists(BUCKET, Gen3DeploymentStore.siteFolder(deployment) + name)).thenReturn(true);
        }
    }

    private void config(Gen3Deployment deployment, String text) throws IOException {
        when(siteFiles.head(eq(BUCKET), eq(Gen3DeploymentStore.siteFolder(deployment) + "amplify.jsonc"), anyInt()))
                .thenReturn(text.getBytes(StandardCharsets.UTF_8));
    }

    private String answer(Gen3Deployment deployment, String method, String path) {
        Gen3Site.Answer answer = site.answer(deployment, method, path);
        String body = answer.key() == null ? answer.location()
                : answer.key().substring(Gen3DeploymentStore.siteFolder(deployment).length());
        return body == null ? "" + answer.status() : answer.status() + " " + body;
    }

    private Gen3Deployment succeeded(String environment) {
        Gen3Deployment deployment = create(environment);
        workers.remove().run();
        return deployment;
    }

    private Gen3Alias alias() {
        return aliases.get("shop", "production", "production", REGION);
    }

    private void route(String id, int weight) {
        aliases.route("shop", "production", "production", json("{\"RoutingConfig\":[{\"DeploymentId\":\"" + id
                + "\",\"Weight\":" + weight + "}]}"), REGION);
    }

    // -------------------------------------------------------------- backend

    @Test
    void eachDeploymentRunsAgainstTheBranchOfItsSource() throws SQLException {
        addBackend();
        when(databases.wake(any())).thenReturn(new EndpointInfo("localhost", 5433));
        gen3.updateEnvironment("shop", "preview", json("{\"Backend\":{\"Database\":{\"MaxBackendCapacityUnits\":8}}}"),
                REGION);

        Gen3Deployment production = finished(create("production"));
        Gen3Deployment upload = finished(create("preview"));
        gen3.updateEnvironment("shop", "preview", json("{\"Backend\":{\"Database\":{\"BackupRetentionDays\":7}}}"),
                REGION);
        finished(create("preview"));
        Gen3Deployment pushed = finished(push("Feature/New_Page"));
        Gen3Deployment similar = finished(push("feature-new-page"));
        Gen3Deployment again = finished(push("Feature/New_Page"));

        assertEquals(List.of("production", "source-upload", "feature-new-page", "feature-new-page-2",
                "feature-new-page"), List.of(production, upload, pushed, similar, again).stream()
                .map(deployment -> deployment.backend().branchName()).toList());
        assertEquals(3, branches.list("shop", "preview", null, null, REGION).items().size());
        Gen3Branches.Described described = branches.get("shop", "preview", "source-upload", REGION);
        assertEquals("READY", described.branch().status());
        assertEquals("arn:aws:amplifygen3:us-east-1:000000000000:app/shop/environment/preview/branch/source-upload",
                described.branch().arn());
        assertEquals(json("{\"MaxBackendCapacityUnits\":8,\"BackupRetentionDays\":7}"), described.branch().database());
        assertEquals(json("{\"MaxBackendCapacityUnits\":1}"),
                branches.get("shop", "production", "production", REGION).branch().database());
        assertEquals(5433, described.endpoint().port());
        assertEquals("Feature/New_Page",
                branches.get("shop", "preview", "feature-new-page", REGION).branch().gitBranch());
    }

    @Test
    void aDeploymentCanNameItsBranch() throws SQLException {
        String production = "arn:aws:amplifygen3:us-east-1:000000000000:app/shop/environment/production/branch/"
                + "production";
        refused("ValidationException", () -> createOn("production", production));
        addBackend();
        refused("ResourceNotFoundException", () -> createOn("production", production));
        finished(create("production"));
        Gen3Deployment pushed = finished(push("dev"));

        assertEquals("production", finished(createOn("production", production)).backend().branchName());
        String dev = branches.get("shop", "preview", "dev", REGION).branch().arn();
        assertEquals("dev", finished(createOn("preview", dev)).backend().branchName());
        refused("ResourceNotFoundException", () -> createOn("production", dev));
        assertEquals("dev", pushed.backend().branchName());
    }

    @Test
    void aDatabaseThatDoesNotStartFailsTheDeploymentAndIsTriedAgain() throws SQLException {
        addBackend();
        when(databases.wake(any())).thenThrow(new SQLException("no Docker"));
        Gen3Deployment failed = finished(create("preview"));
        assertEquals("FAILED", failed.status());
        assertEquals("INTERNAL_SERVICE_ERROR", failed.reasonCode());
        assertEquals("no Docker", failed.reason());
        assertEquals("FAILED_TO_CREATE", branches.get("shop", "preview", "source-upload", REGION).branch().status());

        doReturn(new EndpointInfo("localhost", 5433)).when(databases).wake(any());
        assertEquals("SUCCEEDED", finished(create("preview")).status());
        doThrow(new SQLException("no Docker")).when(databases).wake(any());
        refused("InternalServerException", () ->
                branches.get("shop", "preview", "source-upload", REGION));
        finished(create("preview"));
        assertEquals("READY", branchStore.find(REGION, "shop", "preview", "source-upload").orElseThrow().status());
    }

    @Test
    void theBranchKeepsWhenItsFirstDeploymentSucceeded() {
        addBackend();
        Gen3Deployment first = finished(create("production"));
        clock.advance(Duration.ofHours(1));
        finished(create("production"));

        assertEquals(first.endedAt(),
                branchStore.find(REGION, "shop", "production", "production").orElseThrow().deployedAt());
    }

    @Test
    void aBranchIsDeletedWithItsDatabase() {
        addBackend();
        finished(create("production"));
        finished(create("preview"));
        refused("ValidationException", () ->
                branches.delete("shop", "production", "production", REGION));

        branches.delete("shop", "preview", "source-upload", REGION);
        verify(databases).remove(argThat(branch -> branch.name().equals("source-upload")));
        refused("ResourceNotFoundException", () ->
                branches.get("shop", "preview", "source-upload", REGION));

        gen3.deleteBackend("shop", REGION);
        gen3.deleteBackend("shop", REGION);
        verify(databases).remove(argThat(branch -> branch.name().equals("production")));
        assertTrue(branches.list("shop", "production", null, null, REGION).items().isEmpty());
        assertNull(finished(create("production")).backend());
    }

    @Test
    void aBranchDeletedWhileItsDatabaseStartsLeavesNoneBehind() throws SQLException {
        addBackend();
        when(databases.wake(any())).thenAnswer(call -> {
            branches.delete("shop", "preview", "source-upload", REGION);
            clearInvocations(databases);
            return new EndpointInfo("localhost", 5433);
        });

        assertEquals("FAILED", finished(create("preview")).status());

        verify(databases).remove(any());
        assertTrue(storedBranches.scan(key -> true).isEmpty());
    }

    @Test
    void theDatabasesGoWithTheAppAResetOrTheAccount() {
        addBackend();
        finished(create("preview"));
        branchStore.purgeAccount("111111111111");
        verify(databases, never()).remove(any());
        branchStore.purgeAccount(ACCOUNT);
        deployments.beforeReset();
        deployments.clear();
        deployments.afterReset();
        verify(databases, times(2)).remove(any());

        finished(create("preview"));
        gen3.deleteApp("shop", REGION);
        verify(databases, times(3)).remove(any());
    }

    @Test
    void aDatabaseThatCouldNotBeRemovedIsTriedAgainAtTheNextStart() {
        addBackend();
        finished(create("preview"));
        doThrow(new IllegalStateException("Docker is gone")).when(databases).remove(any());
        branches.delete("shop", "preview", "source-upload", REGION);
        assertTrue(storedBranches.scan(key -> true).isEmpty());
        assertEquals(1, removing.scan(key -> true).size());

        doNothing().when(databases).remove(any());
        new Gen3BranchStore(storedBranches, removing, databases, Runnable::run);

        verify(databases, times(2)).remove(any());
        assertTrue(removing.scan(key -> true).isEmpty());
    }

    @Test
    void aStartThatFailedDoesNotHideALaterOneThatDidNot() throws SQLException {
        addBackend();
        Gen3Deployment deployment = create("preview");
        // Another deployment to the branch fails to start its database while this one's start goes on.
        when(databases.wake(any())).thenAnswer(call -> {
            branchStore.put(call.<Gen3Branch>getArgument(0).as("FAILED_TO_CREATE"));
            return new EndpointInfo("localhost", 5433);
        });

        finished(deployment);

        assertEquals("READY", branchStore.find(REGION, "shop", "preview", "source-upload").orElseThrow().status());
    }

    @Test
    void aBranchThatARestartInterruptedHasFailed() {
        addBackend();
        finished(create("preview"));
        Gen3Branch branch = branchStore.find(REGION, "shop", "preview", "source-upload").orElseThrow();
        branchStore.put(branch.as("CREATING"));

        new Gen3BranchStore(storedBranches, removing, databases, Runnable::run);

        Gen3Branch failed = branchStore.find(REGION, "shop", "preview", "source-upload").orElseThrow();
        assertEquals("FAILED_TO_CREATE", failed.status());
        // What its database has may be a part of a copy, so the next one is another.
        assertNotEquals(branch.id(), failed.id());
        verify(databases).remove(argThat(removed -> removed.id().equals(branch.id())));
        assertTrue(removing.scan(key -> true).isEmpty());
    }

    @Test
    void aBackendThatIsNotPausedIsNotResumed() {
        refused("ResourceNotFoundException", () -> gen3.resumeBackend("shop", REGION));
        addBackend();
        refused("ConflictException", () -> gen3.resumeBackend("shop", REGION));
    }

    @Test
    void theMigrationsOfABuiltAppAreAppliedAndNotServed(@TempDir Path source) throws IOException, SQLException {
        buildsRun(source);
        addBackend();
        Path folder = Files.createDirectory(source.resolve("migrations"));
        Files.writeString(source.resolve("index.html"), "page");
        when(migrations.apply(any(), eq(folder)))
                .thenReturn(new Gen3Migrations.Outcome(List.of("b"), List.of("a"), null));

        Gen3Deployment deployed = finished(create("preview"));

        assertEquals("SUCCEEDED", deployed.status());
        Migration step = deployed.backend().migration();
        assertEquals(List.of("SUCCEEDED", List.of("b"), List.of("a")),
                List.of(step.status(), step.applied(), step.skipped()));
        assertFalse(Files.exists(folder));
        assertTrue(Files.exists(source.resolve("index.html")));
        verify(builder).logMigration(any(), eq(List.of("Applied b")));
    }

    @Test
    void aMigrationThatFailsEndsTheDeployment(@TempDir Path source) throws IOException, SQLException {
        buildsRun(source);
        addBackend();
        when(migrations.apply(any(), any())).thenReturn(new Gen3Migrations.Outcome(List.of("a"), List.of(), "no"));

        Gen3Deployment failed = finished(create("preview"));

        assertEquals(List.of("FAILED", "MIGRATION_FAILED", "no"),
                List.of(failed.status(), failed.reasonCode(), failed.reason()));
        assertEquals("FAILED", failed.backend().migration().status());
        assertEquals(List.of("a"), failed.backend().migration().applied());
        verify(builder).logMigration(any(), eq(List.of("Applied a", "no")));

        doThrow(new SQLException("gone")).when(migrations).apply(any(), any());
        assertEquals("INTERNAL_SERVICE_ERROR", finished(create("preview")).reasonCode());
    }

    @Test
    void theMigrationStepEndsHoweverItFails(@TempDir Path source) throws IOException, SQLException {
        buildsRun(source);
        addBackend();
        when(migrations.apply(any(), any())).thenThrow(new IOException("no access"))
                .thenThrow(new IllegalStateException("no Docker"));

        Gen3Deployment unreadable = finished(create("preview"));
        assertEquals(List.of("MIGRATION_FAILED", "The migrations could not be read: no access"),
                List.of(unreadable.reasonCode(), unreadable.reason()));
        Gen3Deployment stopped = finished(create("preview"));
        assertEquals(List.of("INTERNAL_SERVICE_ERROR", "no Docker"), List.of(stopped.reasonCode(), stopped.reason()));
        for (Gen3Deployment failed : List.of(unreadable, stopped)) {
            assertEquals("FAILED", failed.backend().migration().status());
            assertNotNull(failed.backend().migration().endedAt());
        }
    }

    @Test
    void migrationsBesideTheSiteAreNotServedAndTheSiteStays(@TempDir Path source) throws IOException, SQLException {
        buildsRun(source);
        gen3.updateApp("shop", json("{\"Backend\":{\"MigrationsDirectory\":\".\"}}"), REGION);
        Path migration = Files.writeString(source.resolve("20260101000000_notes.sql"), "select 1");
        Files.writeString(source.resolve("index.html"), "page");
        when(migrations.apply(any(), any())).thenReturn(new Gen3Migrations.Outcome(List.of(), List.of(), null));

        assertEquals("SUCCEEDED", finished(create("preview")).status());

        assertFalse(Files.exists(migration));
        assertTrue(Files.exists(source.resolve("index.html")));
    }

    @Test
    void theBranchUsesTheSignInSettingsOfTheDeploymentThatIsLive(@TempDir Path source)
            throws IOException, SQLException {
        buildsRun(source);
        addBackend();
        when(migrations.apply(any(), any())).thenReturn(new Gen3Migrations.Outcome(List.of(), List.of(), null));
        Path config = source.resolve("amplify.jsonc");
        Files.writeString(config, "{\"backend\":{\"auth\":{\"appName\":\"Shop\"}}}");
        assertEquals("{\"appName\":\"Shop\"}",
                finished(create("preview")).backend().auth().stringValue());
        assertEquals("{\"appName\":\"Shop\"}", authOfPreview());

        Files.writeString(config, "{\"backend\":{\"auth\":{\"appname\":\"Shop\"}}}");
        Gen3Deployment failed = finished(create("preview"));
        assertEquals("CONFIG_RETRIEVAL_FAILED", failed.reasonCode());
        assertEquals("{\"appName\":\"Shop\"}", authOfPreview());

        // Without a block it keeps what it runs with, until the environment has settings of its own.
        Files.writeString(config, "{}");
        assertNull(finished(create("preview")).backend().auth());
        assertEquals("{\"appName\":\"Shop\"}", authOfPreview());
        gen3.updateEnvironment("shop", "preview", json("{\"Backend\":{\"Auth\":\"{}\"}}"), REGION);
        assertEquals("SUCCEEDED", finished(create("preview")).status());
        assertEquals("{}", authOfPreview());
    }

    @Test
    void aDeploymentThatALaterOneOvertookDoesNotChangeTheSignIn() {
        addBackend();
        finished(push("dev"));
        String dev = PREVIEW_BRANCH + "dev";
        gen3.updateEnvironment("shop", "preview", json("{\"Backend\":{\"Auth\":\"{\\\"appName\\\":\\\"Old\\\"}\"}}"),
                REGION);
        push("dev");
        Runnable older = workers.remove();
        gen3.updateEnvironment("shop", "preview", json("{\"Backend\":{\"Auth\":\"{\\\"appName\\\":\\\"New\\\"}\"}}"),
                REGION);
        assertEquals("SUCCEEDED", finished(createOn("preview", dev)).status());
        older.run();

        assertEquals("{\"appName\":\"New\"}", branchStore.byArn(REGION, dev).orElseThrow().auth());
    }

    @Test
    void theSignInSettingsOfAnEnvironmentAreText() {
        addBackend();
        refused("ValidationException", () -> gen3.updateEnvironment("shop", "preview",
                json("{\"Backend\":{\"Auth\":{\"appName\":\"Shop\"}}}"), REGION));
    }

    @Test
    void theBranchKeepsItsEmailTemplatesUntilADeploymentHasOthers(@TempDir Path source)
            throws IOException, SQLException {
        buildsRun(source);
        addBackend();
        when(migrations.apply(any(), any())).thenReturn(new Gen3Migrations.Outcome(List.of(), List.of(), null));
        Path folder = Files.createDirectories(source.resolve("email-templates"));
        Path template = folder.resolve("emailOtp.html");
        Files.writeString(template, "{{otp}}");
        finished(create("preview"));
        assertEquals(Map.of("emailOtp", "{{otp}}"), emailsOfPreview());
        assertFalse(Files.exists(folder), "the templates are not served");

        Files.createDirectories(folder);
        Files.writeString(template, "no code");
        assertEquals("CONFIG_RETRIEVAL_FAILED", finished(create("preview")).reasonCode());
        Files.delete(template);
        assertEquals("SUCCEEDED", finished(create("preview")).status());
        assertEquals(Map.of("emailOtp", "{{otp}}"), emailsOfPreview());
    }

    private Map<String, String> emailsOfPreview() {
        return branchStore.byArn(REGION, PREVIEW_BRANCH + "source-upload").orElseThrow().emailTemplates();
    }

    private String authOfPreview() {
        return branchStore.byArn(REGION, PREVIEW_BRANCH + "source-upload").orElseThrow().auth();
    }

    @Test
    void aDeploymentThatSucceededBeforeMigrationsWereRecordedKeepsItsSteps() {
        addBackend();
        // The uploaded files are not really read here, so no migration is recorded.
        Gen3Deployment earlier = finished(create("preview"));
        assertNull(earlier.backend().migration());

        ObjectNode steps = MAPPER.createObjectNode();
        AmplifyGen3Controller.addSteps(steps, earlier);

        assertEquals("SUCCEEDED", steps.at("/Deploy/Status").stringValue());
        assertFalse(steps.has("Migration"));
    }

    @Test
    void theFirstDeploymentMakesAKeyThatLaterOnesUse() {
        addBackend();
        Gen3Deployment first = finished(create("preview"));
        String branch = PREVIEW_BRANCH + "source-upload";
        Key key = keys.get(branch, first.backend().keyId(), REGION);

        assertTrue(key.value().startsWith("hpk_v1."), key.value());
        assertEquals("ACTIVE", key.status());
        assertEquals(Map.of("AMPLIFY_BACKEND_PUBLISHABLE_KEY", key.value(), "AMPLIFY_BACKEND_BRANCH_ARN", branch),
                Map.of("AMPLIFY_BACKEND_PUBLISHABLE_KEY", value(first, "AMPLIFY_BACKEND_PUBLISHABLE_KEY"),
                        "AMPLIFY_BACKEND_BRANCH_ARN", value(first, "AMPLIFY_BACKEND_BRANCH_ARN")));
        assertEquals(key.id(), finished(create("preview")).backend().keyId());

        Gen3Deployment other = finished(push("dev"));
        assertNotEquals(key.value(), value(other, "AMPLIFY_BACKEND_PUBLISHABLE_KEY"));
        refused("ResourceNotFoundException", () -> keys.get(branch, other.backend().keyId(), REGION));
    }

    @Test
    void aNewKeyIsThatOfLaterDeploymentsUntilItIsRevoked() {
        addBackend();
        String branch = PREVIEW_BRANCH + "source-upload";
        String first = finished(create("preview")).backend().keyId();
        String second = finished(createWithNewKey()).backend().keyId();
        assertNotEquals(first, second);
        assertEquals(second, finished(create("preview")).backend().keyId());
        assertEquals(List.of(first, second), ids(branch, "ACTIVE"));

        clock.advance(Duration.ofSeconds(1));
        Key revoked = keys.revoke(branch, second, REGION);
        clock.advance(Duration.ofSeconds(1));
        assertEquals(revoked, keys.revoke(branch, second, REGION));
        assertTrue(revoked.updatedAt() > revoked.createdAt());
        assertEquals(List.of(second), ids(branch, "INACTIVE"));

        String third = finished(create("preview")).backend().keyId();
        assertEquals(List.of(first, third), ids(branch, "ACTIVE"));
        assertEquals(List.of(first, second, third), ids(branch, null));
    }

    @Test
    void aBranchHasUpToFiveActiveKeys() {
        addBackend();
        String branch = PREVIEW_BRANCH + "source-upload";
        for (int made = 0; made < 5; made++) {
            assertEquals("SUCCEEDED", finished(createWithNewKey()).status());
        }
        assertEquals("PUBLISHABLE_KEY_LIMIT_EXCEEDED", finished(createWithNewKey()).reasonCode());
        assertEquals("SUCCEEDED", finished(create("preview")).status());

        keys.revoke(branch, ids(branch, "ACTIVE").getFirst(), REGION);
        assertEquals("SUCCEEDED", finished(createWithNewKey()).status());
    }

    @Test
    void aVariableCannotHaveTheNameOfOneOfTheBackend() {
        addBackend();
        String variable = "{\"EnvironmentVariables\":[{\"Key\":\"AMPLIFY_BACKEND_BRANCH_ARN\",\"Value\":\"mine\","
                + "\"Type\":\"PLAINTEXT\",\"Scope\":\"%s\"}]}";
        gen3.putVariables("shop", "preview", json(variable.formatted("RUNTIME")), REGION);
        Gen3Deployment failed = finished(create("preview"));
        assertEquals("BINDING_RESOLUTION_FAILED", failed.reasonCode());
        assertEquals("Customer env vars conflict with binding env vars: AMPLIFY_BACKEND_BRANCH_ARN.",
                failed.reason());

        gen3.putVariables("shop", "preview", json(variable.formatted("BACKEND")), REGION);
        assertEquals(PREVIEW_BRANCH + "source-upload",
                value(finished(create("preview")), "AMPLIFY_BACKEND_BRANCH_ARN"));
    }

    @Test
    void theVariablesSayWhereTheBackendAndTheSiteAre() {
        addBackend();
        Gen3Deployment preview = finished(create("preview"));
        String id = branchStore.byArn(REGION, PREVIEW_BRANCH + "source-upload").orElseThrow().id();
        assertEquals("http://" + id + ".amplify-backend.localhost.floci.io:4566",
                value(preview, "AMPLIFY_BACKEND_URL"));
        assertEquals(value(preview, "AMPLIFY_BACKEND_URL"), value(preview, "AMPLIFY_BACKEND_PUBLIC_URL"));
        assertFalse(preview.variables().containsKey("AMPLIFY_APP_URL"));

        gen3.createEnvironment("shop", json("{\"EnvironmentName\":\"qa\",\"EnvironmentRoleArn\":\"" + ROLE
                + "\"}"), REGION);
        for (String environment : List.of("production", "qa")) {
            String first = value(finished(create(environment)), "AMPLIFY_APP_URL");
            assertEquals("https://" + aliases.current(REGION, "shop", environment).orElseThrow().host(), first);
            assertEquals(first, value(finished(create(environment)), "AMPLIFY_APP_URL"));
        }
    }

    @Test
    void aSiteIsNotToldTheAddressThatAnotherIsBeingBuiltWith() {
        addBackend();
        store.put(new Gen3Deployment(ACCOUNT, "eu-west-1", "shop", "production", "other",
                "arn:aws:amplifygen3:eu-west-1:000000000000:app/shop/environment/production/deployment/other", null,
                Gen3Deployment.SOURCE_CODE, null, Map.of(),
                Map.of("AMPLIFY_APP_URL", new Variable("https://shop.amplify.app", "PLAINTEXT", "ALL", null)),
                Gen3Deployment.IN_PROGRESS, null, null, 0, null, null, null, null, null, null, null));

        String url = value(finished(create("production")), "AMPLIFY_APP_URL");
        assertTrue(url.matches("https://shop-[a-z0-9]{4}\\.amplify\\.app"), url);
    }

    @Test
    void theBuildGetsTheVariablesOfTheBackend() throws IOException {
        buildsRun();
        addBackend();
        when(builder.build(any(), any(), any(), any(), any())).thenReturn(Path.of("built"));

        finished(createFromSource());

        verify(builder).build(argThat(built -> built.variables().containsKey("AMPLIFY_BACKEND_PUBLISHABLE_KEY")),
                any(), any(), any(), any());
    }

    private List<String> ids(String branch, String status) {
        return keys.list(branch, status, null, null, REGION).items().stream().map(Key::id).toList();
    }

    private static String value(Gen3Deployment deployment, String variable) {
        return deployment.variables().get(variable).value();
    }

    private Gen3Deployment createWithNewKey() {
        clock.advance(Duration.ofSeconds(1));
        return deployments.create("shop", "preview", request(",\"PublishableKeyAction\":\"CREATE_NEW\""), REGION);
    }

    private void addBackend() {
        gen3.updateApp("shop", json("{\"Backend\":{}}"), REGION);
    }

    private Gen3Deployment push(String branch) {
        clock.advance(Duration.ofSeconds(1));
        return deployments.create("shop", "preview",
                new GitSource(branch, "https://github.com/ann/shop", null, "c", "m", "a", null, true), REGION);
    }

    private Gen3Deployment createOn(String environment, String branchArn) {
        clock.advance(Duration.ofSeconds(1));
        return deployments.create("shop", environment, request(",\"BranchArn\":\"" + branchArn + "\""), REGION);
    }

    @Test
    void roleThatAmplifyCannotAssumeRefusesTheDeploymentOrFailsIt() {
        Gen3Deployment waiting = create("preview");
        when(credentials.refusal(new RoleCredentials.Role("amplifygen3", ROLE, "environment", ACCOUNT, waiting.id(),
                null))).thenReturn(Optional.of("It is not trusted."));
        Gen3Deployment failed = finished(waiting);
        assertEquals("ROLE_NOT_ASSUMABLE", failed.reasonCode());
        assertEquals("It is not trusted.", failed.reason());

        when(credentials.refusal(any())).thenReturn(Optional.of("It is not trusted."));
        AwsException refusal = assertThrows(AwsException.class, () -> create("preview"));
        assertEquals("RoleNotAssumableException", refusal.getErrorCode());
        assertEquals(409, refusal.getHttpStatus());
    }

    private Gen3Deployment finished(Gen3Deployment deployment) {
        workers.remove().run();
        return current(deployment);
    }

    private void configure(String member) {
        gen3.updateEnvironment("shop", "production", json("{" + member + "}"), REGION);
    }

    private static String preset(String name) {
        return "\"GradualRolloutConfig\":{\"PresetConfig\":{\"Preset\":\"" + name + "\"}}";
    }

    private Gen3Deployments deployments() {
        return new Gen3Deployments(gen3, store, aliases, branches, keys, migrations, site,
                mock(TlsCertificateManager.class), uploads, builder, containers, servers, policies,
                credentials, buckets, siteFiles, regions, clock, workers::add);
    }

    private void createApp(String name) {
        String environment = "{\"EnvironmentType\":\"%s\",\"EnvironmentPermissionsConfig\":{\"ExecutionRoleArn\":\""
                + ROLE + "\"}}";
        gen3.createApp(json("{\"AppName\":\"" + name + "\",\"DefaultEnvironmentsConfiguration\":["
                + environment.formatted("PRODUCTION") + "," + environment.formatted("PREVIEW") + "]}"), REGION);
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
