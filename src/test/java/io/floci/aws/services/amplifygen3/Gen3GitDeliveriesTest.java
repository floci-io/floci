package io.floci.aws.services.amplifygen3;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.LinkSigner;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.amplify.AmplifyJobStore;
import io.floci.aws.services.amplify.AmplifySiteFiles;
import io.floci.aws.services.amplify.BuildContainers;
import io.floci.aws.services.amplify.RoleCredentials;
import io.floci.aws.services.amplifygen3.Gen3GitProvider.GitProviderException;
import io.floci.aws.services.amplifygen3.model.Gen3Alias;
import io.floci.aws.services.amplifygen3.model.Gen3Alias.Preview;
import io.floci.aws.services.amplifygen3.model.Gen3Deployment;
import io.floci.aws.services.amplifygen3.model.Gen3ForkCommit;
import io.floci.aws.services.amplifygen3.model.Gen3GitConnection;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class Gen3GitDeliveriesTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String ROLE = "arn:aws:iam::000000000000:role/site";
    private static final String COMMIT = "a".repeat(40);
    private static final String NEXT = "b".repeat(40);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final MutableClock clock = new MutableClock();
    private final Queue<Runnable> workers = new ArrayDeque<>();
    private final Gen3GitProvider provider = mock(Gen3GitProvider.class);
    private final RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
    private final AccountAwareStorageBackend<Gen3GitConnection> connected =
            AccountAwareStorageBackend.inMemory(ACCOUNT);
    private final Gen3GitConnections connections = new Gen3GitConnections(connected,
            Map.of("GITHUB", provider, "GITLAB", provider), mock(EmulatorConfig.class), regions, clock);
    private final Gen3DeploymentStore store = new Gen3DeploymentStore(AccountAwareStorageBackend.inMemory(ACCOUNT),
            AccountAwareStorageBackend.inMemory(ACCOUNT), AccountAwareStorageBackend.inMemory(ACCOUNT),
            mock(Gen3BranchStore.class), mock(S3Service.class), mock(BuildContainers.class), mock(Gen3Servers.class));
    private final AmplifyGen3Service gen3 = new AmplifyGen3Service(AccountAwareStorageBackend.inMemory(ACCOUNT), store,
            mock(Gen3DomainStore.class), mock(Gen3AccessStore.class), new Gen3ConnectStore(
                    AccountAwareStorageBackend.inMemory(ACCOUNT), AccountAwareStorageBackend.inMemory(ACCOUNT),
                    AccountAwareStorageBackend.inMemory(ACCOUNT)), connections, mock(CloudWatchLogsService.class),
            regions, clock);
    private final Gen3Aliases aliases = new Gen3Aliases(gen3, store, clock);
    private final AmplifySiteFiles files = mock(AmplifySiteFiles.class);
    private final Gen3Site site = new Gen3Site(gen3, aliases, store, mock(Gen3DomainStore.class), files);
    private final Gen3Deployments deployments = new Gen3Deployments(gen3, store, aliases,
            mock(Gen3Branches.class), mock(Gen3ApiKeys.class), mock(Gen3Migrations.class), site,
            mock(TlsCertificateManager.class), mock(Gen3SourceUploads.class), mock(Gen3Builder.class),
            mock(BuildContainers.class), mock(Gen3Servers.class), mock(Gen3SessionPolicies.class),
            mock(RoleCredentials.class), mock(AmplifyJobStore.class), files, regions, clock, workers::add);
    private final Gen3GitDeliveries deliveries = new Gen3GitDeliveries(gen3, connections, store, deployments);
    private final Gen3GitWebhookController webhook = new Gen3GitWebhookController(connections, deliveries, MAPPER);

    @BeforeEach
    void connectTheApp() throws GitProviderException {
        connected.put(REGION + "/GITHUB/ann",
                new Gen3GitConnection(REGION, "GITHUB", "Ann", false, "token", "hub", "secret"));
        connected.put(REGION + "/GITLAB/ann",
                new Gen3GitConnection(REGION, "GITLAB", "ann", false, "token", "lab", "secret"));
        when(provider.commitMessage(any(), anyString(), anyString())).thenReturn("Add the page");
        createApp("shop", "{\"GitHubSource\":{\"RepositoryUrl\":\"https://github.com/ann/shop\","
                + "\"ProductionBranch\":\"main\"}}");
    }

    @Test
    void aPushIsDeployedWhereItsBranchIsTracked() {
        assertEquals(200, push("feature/New_Page", COMMIT, "Add the page"));
        Gen3Deployment deployment = only("preview");
        assertEquals(COMMIT, deployment.git().commitId());
        assertEquals("Add the page", deployment.git().commitMessage());
        assertTrue(all("production").isEmpty());

        push("main", NEXT, "Release");
        assertEquals(NEXT, only("production").git().commitId());
        assertEquals(1, all("preview").size());
    }

    @Test
    void eachBranchHasAUrlThatFollowsIt() {
        push("feature/New_Page", COMMIT, "one");
        runWorkers();
        Gen3Alias alias = preview();
        assertEquals("branch-feature-new-page", alias.name());
        assertEquals(new Preview("BRANCH", "feature/New_Page"), alias.preview());
        assertTrue(alias.host().matches("feature-new-page-[a-z0-9]{4}--shop\\.amplify\\.app"), alias.host());
        assertEquals(alias, aliases.get("shop", "preview", alias.name(), REGION));

        push("feature/New_Page", NEXT, "two");
        push("feature-new-page", COMMIT, "a branch of nearly the same name");
        runWorkers();

        Gen3Deployment second = all("preview").stream().filter(found -> NEXT.equals(found.git().commitId()))
                .findFirst().orElseThrow();
        assertEquals(second.id(), aliases.get("shop", "preview", alias.name(), REGION).deploymentId());
        assertEquals(second.id(), site.choose(site.hosted(alias.host()).orElseThrow(), true, null).orElseThrow()
                .deployment().id());
        assertEquals(3, aliases.list("shop", "preview", null, null, REGION).items().size());
        refused("ConflictException", () -> deployments.delete("shop", "preview", second.id(), REGION));

        aliases.delete("shop", "preview", alias.name(), REGION);
        assertTrue(site.hosted(alias.host()).isEmpty());
        gen3.deleteApp("shop", REGION);
        assertTrue(store.aliasesOf(REGION, "shop", "preview").isEmpty());
    }

    @Test
    void aLongBranchNameFitsIntoAHostName() {
        push("feature/" + "x".repeat(200), COMMIT, "one");
        runWorkers();

        assertTrue(preview().host().length() <= 63 + ".amplify.app".length(), preview().host());
        assertTrue(preview().name().length() <= 128, preview().name());
    }

    @Test
    void aPullRequestHasAUrlUntilItIsClosed() {
        pull("opened", "7", "dev", COMMIT, false);
        runWorkers();
        Gen3Alias alias = preview();
        assertEquals("pr-7", alias.name());
        assertEquals("7", only("preview").git().pullRequest());
        pull("synchronize", "7", "dev", NEXT, false);

        pull("closed", "7", "dev", NEXT, false);

        assertTrue(site.hosted(alias.host()).isEmpty());
        runWorkers();
        assertEquals(2, all("preview").stream().filter(found -> "SUCCEEDED".equals(found.status())).count());
        assertTrue(store.aliasesOf(REGION, "shop", "preview").stream().allMatch(found -> found.preview() == null));
    }

    @Test
    void aForkWaitsForEachCommitToBeAccepted() {
        pull("opened", "9", "main", COMMIT, true);
        assertTrue(all("preview").isEmpty());
        refused("ResourceNotFoundException", () -> accept(NEXT, null));
        refused("ResourceNotFoundException", () -> accept(COMMIT, "8"));

        assertTrue(accept(COMMIT, "9"));
        assertEquals(COMMIT, only("preview").git().commitId());
        assertFalse(accept(COMMIT, null));
        pull("opened", "9", "main", COMMIT, true);
        assertEquals(1, all("preview").size());

        pull("synchronize", "9", "main", NEXT, true);
        pull("opened", "9", "main", COMMIT, true);
        assertEquals(1, all("preview").size());
        assertEquals(1, store.forksOf(REGION, "shop", "preview").stream().filter(Gen3ForkCommit::waiting).count());
        pull("closed", "9", "main", NEXT, true);
        refused("ResourceNotFoundException", () -> accept(NEXT, null));
    }

    @Test
    void aForkIsNotAcceptedForAnEnvironmentThatTakesNone() {
        pull("opened", "9", "main", COMMIT, true);
        track("\"*\"", "\"PUSH\",\"PULL_REQUEST\"");

        refused("ValidationException", () -> accept(COMMIT, null));
        refused("ResourceNotFoundException", () -> deliveries.accept("shop", MAPPER.createObjectNode()
                .put("EnvironmentName", "other").put("CommitSha", COMMIT), REGION));
        assertTrue(all("preview").isEmpty());
    }

    @Test
    void aCommitMessageCanSkipAllButForks() throws GitProviderException {
        push("dev", COMMIT, "Fix a typo [Skip CI]");
        when(provider.commitMessage(any(), anyString(), anyString())).thenReturn("Docs [amplify skip]");
        pull("opened", "7", "dev", COMMIT, false);
        assertTrue(all("preview").isEmpty());

        pull("opened", "9", "dev", COMMIT, true);
        accept(COMMIT, null);
        assertEquals(1, all("preview").size());
    }

    @Test
    void aCommitWhoseMessageIsNotKnownIsNotDeployed() throws GitProviderException {
        when(provider.commitMessage(any(), anyString(), anyString()))
                .thenThrow(new GitProviderException(GitProviderException.Kind.LIMITED, "wait"));

        refused("ThrottlingException", () -> pull("opened", "7", "dev", COMMIT, false));
        assertTrue(all("preview").isEmpty());
    }

    @Test
    void onlyTheEventsOfTheEnvironmentStartADeployment() {
        track("\"release/*\",\"!release/old\"", "\"PULL_REQUEST\"");
        push("release/1", COMMIT, "one");
        pull("opened", "1", "release/old", COMMIT, false);
        pull("opened", "2", "dev", COMMIT, false);
        pull("labeled", "3", "release/1", COMMIT, false);
        assertTrue(all("preview").isEmpty());

        pull("opened", "4", "release/1", COMMIT, false);
        assertEquals("4", only("preview").git().pullRequest());
    }

    @Test
    void aDeliveryNeedsTheSecretOfItsConnection() {
        String body = pushBody("dev", COMMIT, "one");
        assertEquals(404, webhook.receive("other", "push", signature(body), null, null, bytes(body)).getStatus());
        assertEquals(404, webhook.receive(null, "push", signature(body), null, null, bytes(body)).getStatus());
        assertEquals(403, webhook.receive("hub", "push", null, null, "secret", bytes(body)).getStatus());
        assertEquals(403, webhook.receive("hub", "push", signature(body + " "), null, null, bytes(body)).getStatus());
        assertEquals(403, webhook.receive("lab", null, signature(body), "Push Hook", "wrong", bytes(body))
                .getStatus());
        assertEquals(400, webhook.receive("hub", "push", signature("a=b"), null, null, bytes("a=b")).getStatus());
        assertTrue(all("preview").isEmpty());
    }

    @Test
    void aRepositoryIsOnlyReadByItsOwnConnection() {
        String other = pushBody("dev", COMMIT, "one").replace("ann/shop", "ann/other");
        assertEquals(200, webhook.receive("hub", "push", signature(other), null, null, bytes(other)).getStatus());
        String lab = gitLabPush("dev", COMMIT).replace("group/shop", "ann/shop");
        assertEquals(200, webhook.receive("lab", null, null, "Push Hook", "secret", bytes(lab)).getStatus());
        assertTrue(all("preview").isEmpty());
    }

    @Test
    void gitLabDeliversToo() {
        createApp("lab", "{\"GitLabSource\":{\"RepositoryUrl\":\"https://gitlab.com/group/shop\",\"Owner\":\"ann\","
                + "\"ProductionBranch\":\"main\"}}");
        gitLab("Push Hook", gitLabPush("dev", COMMIT));
        assertEquals("Add the page", store.ofApp(REGION, "lab").getFirst().git().commitMessage());

        gitLab("Merge Request Hook", merge("update", "", 1));
        assertEquals(1, store.ofApp(REGION, "lab").size());
        gitLab("Merge Request Hook", merge("update", "\"oldrev\":\"" + NEXT + "\",", 1));
        assertEquals(2, store.ofApp(REGION, "lab").size());
        Gen3Deployment deployment = store.ofApp(REGION, "lab").stream()
                .filter(found -> found.git().pullRequest() != null).findFirst().orElseThrow();
        assertEquals("refs/merge-requests/5/head", connections.headOf(deployment.git()));

        gitLab("Merge Request Hook", merge("open", "", 2));
        assertEquals(1, store.forksOf(REGION, "lab", "preview").size());
        assertEquals(2, store.ofApp(REGION, "lab").size());
    }

    @Test
    void aDeletedBranchAndATagAreNotDeployed() {
        push("dev", "0".repeat(40), "");
        String tag = pushBody("dev", COMMIT, "one").replace("refs/heads/", "refs/tags/");
        assertEquals(200, webhook.receive("hub", "push", signature(tag), null, null, bytes(tag)).getStatus());
        assertTrue(all("preview").isEmpty());
    }

    @ParameterizedTest
    @CsvSource({"main, main, true", "main, main2, false", "release/*, release/1/a, true", "release/*, release, false",
            "a.c, abc, false", "*;!main, dev, true", "*;!main, main, false", "!main, dev, false",
            "!release/*;*, release/1, false"})
    void patternsChooseBranches(String patterns, String branch, boolean tracked) {
        assertEquals(tracked, Gen3GitEvent.tracks(List.of(patterns.split(";")), branch));
    }

    // --------------------------------------------------------------- helpers

    private void createApp(String name, String source) {
        String environment = "{\"EnvironmentType\":\"%s\",\"EnvironmentPermissionsConfig\":{\"ExecutionRoleArn\":\""
                + ROLE + "\"}}";
        gen3.createApp(MAPPER.readTree("{\"AppName\":\"" + name + "\",\"SourceConfig\":" + source
                + ",\"DefaultEnvironmentsConfiguration\":[" + environment.formatted("PRODUCTION") + ","
                + environment.formatted("PREVIEW") + "]}"), REGION);
    }

    private void track(String patterns, String events) {
        gen3.updateEnvironment("shop", "preview", MAPPER.readTree("{\"SourceConfig\":{\"GitSource\":{"
                + "\"BranchMatchPatterns\":[" + patterns + "],\"DeploymentTriggerEvents\":[" + events + "]}}}"),
                REGION);
    }

    private int push(String branch, String commit, String message) {
        return gitHub("push", pushBody(branch, commit, message));
    }

    private static String pushBody(String branch, String commit, String message) {
        return "{\"ref\":\"refs/heads/" + branch + "\",\"after\":\"" + commit
                + "\",\"repository\":{\"full_name\":\"ann/shop\"},\"head_commit\":{\"message\":\"" + message
                + "\",\"author\":{\"name\":\"Ann\"}}}";
    }

    private void pull(String action, String number, String branch, String commit, boolean fork) {
        assertEquals(200, gitHub("pull_request", "{\"action\":\"" + action
                + "\",\"repository\":{\"full_name\":\"ann/shop\"},\"pull_request\":{\"number\":" + number
                + ",\"user\":{\"login\":\"bob\"},\"head\":{\"ref\":\"" + branch + "\",\"sha\":\"" + commit
                + "\",\"repo\":{\"full_name\":\"" + (fork ? "bob" : "ann") + "/shop\"}}}}"));
    }

    private int gitHub(String event, String body) {
        clock.advance(Duration.ofSeconds(1));
        return webhook.receive("hub", event, signature(body), null, null, bytes(body)).getStatus();
    }

    private static String gitLabPush(String branch, String commit) {
        return "{\"ref\":\"refs/heads/" + branch + "\",\"after\":\"" + commit
                + "\",\"project\":{\"path_with_namespace\":\"group/shop\"},\"commits\":[{\"id\":\"" + commit
                + "\",\"message\":\"Add the page\",\"author\":{\"name\":\"Ann\"}}]}";
    }

    private static String merge(String action, String more, int source) {
        return "{\"project\":{\"path_with_namespace\":\"group/shop\"},\"object_attributes\":{\"iid\":5,\"action\":\""
                + action + "\"," + more + "\"source_branch\":\"dev\",\"source_project_id\":" + source
                + ",\"target_project_id\":1,\"last_commit\":{\"id\":\"" + COMMIT + "\",\"message\":\"one\"}}}";
    }

    private void gitLab(String event, String body) {
        clock.advance(Duration.ofSeconds(1));
        assertEquals(200, webhook.receive("lab", null, null, event, "secret", bytes(body)).getStatus());
    }

    private static String signature(String body) {
        return "sha256=" + new LinkSigner(bytes("secret")).sign(body);
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private boolean accept(String commit, String pullRequest) {
        ObjectNode request = MAPPER.createObjectNode().put("EnvironmentName", "preview").put("CommitSha", commit);
        if (pullRequest != null) {
            request.put("PullRequestNumber", pullRequest);
        }
        return deliveries.accept("shop", request, REGION);
    }

    private List<Gen3Deployment> all(String environment) {
        return store.ofEnvironment(REGION, "shop", environment);
    }

    private Gen3Deployment only(String environment) {
        assertEquals(1, all(environment).size());
        return all(environment).getFirst();
    }

    private Gen3Alias preview() {
        Optional<Gen3Alias> found = store.aliasesOf(REGION, "shop", "preview").stream()
                .filter(alias -> alias.preview() != null).findFirst();
        return found.orElseThrow();
    }

    private void runWorkers() {
        while (!workers.isEmpty()) {
            clock.advance(Duration.ofSeconds(1));
            workers.remove().run();
        }
    }

    private static void refused(String code, Executable call) {
        assertEquals(code, assertThrows(AwsException.class, call).getErrorCode());
    }
}
