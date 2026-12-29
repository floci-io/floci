package io.floci.aws.services.amplifygen3;

import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.amplify.AmplifyJobStore;
import io.floci.aws.services.amplify.AmplifySiteFiles;
import io.floci.aws.services.amplify.BuildContainers;
import io.floci.aws.services.amplify.RepositoryClone.Commit;
import io.floci.aws.services.amplifygen3.model.Gen3Alias;
import io.floci.aws.services.amplifygen3.model.Gen3Alias.Rollout;
import io.floci.aws.services.amplifygen3.model.Gen3Alias.Stage;
import io.floci.aws.services.amplifygen3.model.Gen3Deployment;
import io.floci.aws.services.amplifygen3.model.Gen3Deployment.GitSource;
import io.floci.aws.services.amplifygen3.model.Gen3SourceUpload;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.mockito.InOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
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
    private final Gen3Builder builder = mock(Gen3Builder.class);
    private final BuildContainers containers = mock(BuildContainers.class);
    private final Gen3Servers servers = mock(Gen3Servers.class);
    private final AccountAwareStorageBackend<Gen3Deployment> stored = AccountAwareStorageBackend.inMemory(ACCOUNT);
    private final Gen3DeploymentStore store = new Gen3DeploymentStore(stored,
            AccountAwareStorageBackend.inMemory(ACCOUNT), AccountAwareStorageBackend.inMemory(ACCOUNT), s3, containers,
            servers);
    private final RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
    private final AmplifyGen3Service gen3 = new AmplifyGen3Service(AccountAwareStorageBackend.inMemory(ACCOUNT), store,
            mock(Gen3DomainStore.class), mock(Gen3AccessStore.class), new Gen3ConnectStore(
                    AccountAwareStorageBackend.inMemory(ACCOUNT), AccountAwareStorageBackend.inMemory(ACCOUNT),
                    AccountAwareStorageBackend.inMemory(ACCOUNT)), mock(Gen3GitConnections.class),
            mock(CloudWatchLogsService.class), regions, clock);
    private final Gen3Aliases aliases = new Gen3Aliases(gen3, store, clock);
    private final AtomicInteger drawn = new AtomicInteger();
    private final Gen3Site site = new Gen3Site(gen3, aliases, store, mock(Gen3DomainStore.class), siteFiles,
            drawn::get);
    private final Gen3Deployments deployments = deployments();

    @BeforeEach
    void createTheApp() {
        createApp("shop");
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
        when(builder.build(any(), any(), any(), any())).thenAnswer(call -> {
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
        order.verify(builder).build(any(), any(), any(), any());
        order.verify(builder).forget(any());
    }

    @Test
    void aFailedBuildGivesItsReason() throws IOException {
        buildsRun();
        when(builder.build(any(), any(), any(), any()))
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
        when(builder.build(any(), any(), any(), any())).thenAnswer(call -> {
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
        when(builder.buildRepository(any(), any(), any(), any())).thenAnswer(call -> {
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
        when(siteFiles.exists(eq(BUCKET), endsWith(".zip"))).thenReturn(true);
        doAnswer(call -> call.getArgument(6, AmplifySiteFiles.Preparation.class)
                .siteOf(Path.of("source"), Path.of("work"))).when(siteFiles)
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

    private void configure(String member) {
        gen3.updateEnvironment("shop", "production", json("{" + member + "}"), REGION);
    }

    private static String preset(String name) {
        return "\"GradualRolloutConfig\":{\"PresetConfig\":{\"Preset\":\"" + name + "\"}}";
    }

    private Gen3Deployments deployments() {
        return new Gen3Deployments(gen3, store, aliases, site, mock(TlsCertificateManager.class), uploads,
                builder, containers, servers, buckets, siteFiles, regions, clock, workers::add);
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
