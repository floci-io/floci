package io.floci.aws.services.amplify;

import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.amplify.AmplifyService.HostedApp;
import io.floci.aws.services.amplify.AmplifyService.HostedBranch;
import io.floci.aws.services.amplify.RoleCredentials.Role;
import io.floci.aws.services.amplify.model.App;
import io.floci.aws.services.amplify.model.BackendEnvironment;
import io.floci.aws.services.amplify.model.Branch;
import io.floci.aws.services.amplify.model.Webhook;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.wafv2.WafV2Service;
import io.quarkus.runtime.annotations.RegisterForReflection;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AmplifyServiceTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final TlsCertificateManager certificates = mock(TlsCertificateManager.class);
    private final WafV2Service waf = mock(WafV2Service.class);
    private final AccountAwareStorageBackend<App> apps = AccountAwareStorageBackend.inMemory(ACCOUNT);
    private final AccountAwareStorageBackend<Branch> branches = AccountAwareStorageBackend.inMemory(ACCOUNT);
    private final AccountAwareStorageBackend<Webhook> webhooks = AccountAwareStorageBackend.inMemory(ACCOUNT);
    private final RoleCredentials credentials = mock(RoleCredentials.class);
    private final AmplifyCompute compute = mock(AmplifyCompute.class);
    private AmplifyService service;

    @BeforeEach
    void setUp() {
        service = new AmplifyService(apps, branches, webhooks,
                AccountAwareStorageBackend.inMemory(ACCOUNT),
                new AmplifyJobStore(AccountAwareStorageBackend.inMemory(ACCOUNT), mock(S3Service.class),
                        new RegionResolver(REGION, ACCOUNT), mock(AmplifyBuilder.class),
                        compute),
                new AmplifyVisits(),
                mock(AmplifyDomainStore.class), new RegionResolver(REGION, ACCOUNT), certificates, waf,
                credentials);
    }

    @Test
    void roleThatAmplifyCannotAssumeCannotBeAdded() {
        String role = "arn:aws:iam::000000000000:role/untrusted";
        when(credentials.refusal(argThat(given -> given != null && given.arn().equals(role))))
                .thenReturn(Optional.of("It is not trusted."));
        String appId = app("{\"name\":\"site\"}").getAppId();
        service.createBranch(appId, json("{\"branchName\":\"main\"}"), REGION);

        for (String member : List.of("iamServiceRoleArn", "computeRoleArn")) {
            String given = "\"" + member + "\":\"" + role + "\"";
            assertError("BadRequestException", 400, () -> app("{\"name\":\"other\"," + given + "}"));
            assertError("BadRequestException", 400, () -> service.updateApp(appId, json("{" + given + "}"), REGION));
        }
        String compute = "\"computeRoleArn\":\"" + role + "\"";
        assertError("BadRequestException", 400,
                () -> service.updateBranch(appId, "main", json("{" + compute + "}"), REGION));
        assertError("BadRequestException", 400,
                () -> service.createBranch(appId, json("{\"branchName\":\"dev\"," + compute + "}"), REGION));
        assertEquals(1, service.listApps(null, null, REGION).items().size());
        assertEquals(1, service.listBranches(appId, null, null, REGION).items().size());
    }

    @Test
    void roleOfAnAppIsForItsBranchesAndNotForTheAppItself() {
        String role = "\"computeRoleArn\":\"arn:aws:iam::000000000000:role/one-branch\"";
        String appId = app("{\"name\":\"site\"}").getAppId();
        when(credentials.refusal(argThat(given -> given != null && !given.sourceArn().endsWith("/branches/main"))))
                .thenReturn(Optional.of("It is not trusted."));
        assertError("BadRequestException", 400, () -> service.updateApp(appId, json("{" + role + "}"), REGION));

        service.createBranch(appId, json("{\"branchName\":\"main\"}"), REGION);
        service.createBranch(appId, json("{\"branchName\":\"dev\"}"), REGION);
        service.updateApp(appId, json("{" + role + "}"), REGION);
    }

    @Test
    void serverRunsAsTheComputeRoleOfItsBranchOrElseTheApps() {
        String arn = "arn:aws:iam::000000000000:role/";
        String appId = app("{\"name\":\"site\",\"computeRoleArn\":\"" + arn + "app\"}").getAppId();
        service.createBranch(appId, json("{\"branchName\":\"main\"}"), REGION);
        assertEquals(arn + "app", computeRole(appId).arn());
        assertEquals(branches.get(REGION + "/" + appId + "/main").orElseThrow().getBranchArn(),
                computeRole(appId).sourceArn());
        verify(compute, never()).stopOf(any(), any(), any(), any());

        service.updateBranch(appId, "main", json("{\"computeRoleArn\":\"" + arn + "branch\"}"), REGION);
        assertEquals(arn + "branch", computeRole(appId).arn());
        verify(compute).stopOf(eq(ACCOUNT), eq(REGION), eq(appId), argThat(wanted -> wanted.test("main")
                && !wanted.test("dev")));

        service.updateBranch(appId, "main", json("{\"description\":\"same role\"}"), REGION);
        verify(compute).stopOf(any(), any(), any(), any());
    }

    private Role computeRole(String appId) {
        return AmplifyService.computeRole(new HostedBranch(ACCOUNT, REGION, service.getApp(appId, REGION),
                service.getBranch(appId, "main", REGION), Optional.empty()));
    }

    @Test
    void siteOfABranchIsInTheServerCertificate() {
        String appId = app("{\"name\":\"site\"}").getAppId();
        service.createBranch(appId, json("{\"branchName\":\"main\"}"), REGION);

        verify(certificates).ensureHosts(List.of("*." + appId + ".amplifyapp.localhost.floci.io",
                "*." + appId + ".amplifyapp.localhost"));
    }

    @Test
    void deletedAppReportsItsWebAclAndGivesItUp() {
        App app = app("{\"name\":\"site\"}");
        when(waf.associatedWebAclArn(app.getAppArn())).thenReturn(Optional.of("web-acl"));

        assertEquals(Optional.of("web-acl"), service.deleteApp(app.getAppId(), REGION).webAclArn());
        verify(waf).releaseResource(app.getAppArn());
    }

    @Test
    void newAppHasTheDefaultsOfAws() {
        App app = app("{\"name\":\"site\"}");

        assertTrue(app.getAppId().matches("d[a-z0-9]{13}"));
        assertEquals("arn:aws:amplify:us-east-1:000000000000:apps/" + app.getAppId(), app.getAppArn());
        assertEquals(app.getAppId() + ".amplifyapp.com", app.getDefaultDomain());
        assertEquals("WEB", app.getPlatform());
        assertEquals("AMPLIFY_MANAGED_NO_COOKIES", app.getCacheConfig().type());
        assertEquals("STANDARD_8GB", app.getJobConfig().buildComputeType());
        assertFalse(app.isEnableBranchAutoBuild());
        assertNull(app.getAutoBranchCreationConfig());
    }

    @Test
    void autoBranchCreationWithoutAConfigGetsTheDefaultOne() {
        App app = app("{\"name\":\"site\",\"enableAutoBranchCreation\":true}");

        assertEquals("NONE", app.getAutoBranchCreationConfig().getStage());
        assertFalse(app.getAutoBranchCreationConfig().isEnableAutoBuild());
    }

    @Test
    void repositoryTokensAreNotKept() {
        App app = app("{\"name\":\"site\",\"repository\":\"https://github.com/o/r\",\"accessToken\":\"secret-value\"}");

        assertEquals("TOKEN", app.getRepositoryCloneMethod());
        assertFalse(MAPPER.writeValueAsString(app).contains("secret-value"));
    }

    @Test
    void updateKeepsWhatItDoesNotSend() {
        App app = app("""
                {"name":"site","description":"first","environmentVariables":{"A":"1"},
                 "customRules":[{"source":"/a","target":"/b","status":"301"}]}""");

        App same = service.updateApp(app.getAppId(),
                json("{\"name\":\"renamed\",\"description\":\"\",\"environmentVariables\":{}}"), REGION);
        assertEquals("renamed", same.getName());
        assertEquals("first", same.getDescription());
        assertEquals(Map.of("A", "1"), same.getEnvironmentVariables());
        assertEquals(1, same.getCustomRules().size());

        App cleared = service.updateApp(app.getAppId(),
                json("{\"environmentVariables\":{\" \":\"\"},\"customRules\":[]}"), REGION);
        assertNull(cleared.getEnvironmentVariables());
        assertTrue(cleared.getCustomRules().isEmpty());
    }

    @Test
    void updateReplacesTheEnvironmentVariables() {
        App app = app("{\"name\":\"site\",\"environmentVariables\":{\"A\":\"1\",\"B\":\"2\"}}");

        App updated = service.updateApp(app.getAppId(), json("{\"environmentVariables\":{\"C\":\"3\"}}"), REGION);

        assertEquals(Map.of("C", "3"), updated.getEnvironmentVariables());
    }

    @Test
    void branchDefaultsAndProductionBranch() {
        App app = app("{\"name\":\"site\"}");
        Branch branch = branch(app, "{\"branchName\":\"main\"}");

        assertEquals(app.getAppArn() + "/branches/main", branch.getBranchArn());
        assertEquals("NONE", branch.getStage());
        assertEquals("5", branch.getTtl());
        assertEquals("main", branch.getDisplayName());
        assertTrue(branch.isEnableAutoBuild());
        assertEquals("feature-a", branch(app, "{\"branchName\":\"feature/a\"}").getDisplayName());
        assertEquals(Optional.empty(), service.productionBranch(app));

        service.updateBranch(app.getAppId(), "main", json("{\"stage\":\"PRODUCTION\"}"), REGION);
        assertEquals("main", service.productionBranch(app).orElseThrow().name());
    }

    @Test
    void sameBranchTwiceIsRefused() {
        App app = app("{\"name\":\"site\"}");
        branch(app, "{\"branchName\":\"main\"}");

        assertEquals("Failed to create branch. The branch main already exists for the app " + app.getAppId(),
                assertError("BadRequestException", 400, () -> branch(app, "{\"branchName\":\"main\"}")));
    }

    @Test
    void branchNameOutsideTheCharactersOfAwsIsRefused() {
        App app = app("{\"name\":\"site\"}");

        assertEquals("The requested branch name is not supported. Failed to create branch. The branch name main site "
                        + "is invalid. The name can only contain letters, numbers, and the symbols /_.-",
                assertError("BadRequestException", 400, () -> branch(app, "{\"branchName\":\"main site\"}")));
        assertEquals("rel/v1_0.x-y", branch(app, "{\"branchName\":\"rel/v1_0.x-y\"}").getBranchName());
    }

    @Test
    void basicAuthCredentialsAreNotReadable() {
        String sent = Base64.getEncoder().encodeToString("user:secret-value".getBytes(StandardCharsets.UTF_8));
        App app = app("{\"name\":\"site\",\"enableBasicAuth\":true,\"basicAuthCredentials\":\"" + sent
                + "\",\"autoBranchCreationConfig\":{\"basicAuthCredentials\":\"" + sent + "\"}}");
        Branch branch = branch(app, "{\"branchName\":\"main\",\"basicAuthCredentials\":\"" + sent + "\"}");

        for (String kept : List.of(app.getBasicAuthCredentials(), branch.getBasicAuthCredentials(),
                app.getAutoBranchCreationConfig().getBasicAuthCredentials())) {
            assertNotEquals(sent, kept);
            assertFalse(new String(Base64.getDecoder().decode(kept), StandardCharsets.ISO_8859_1)
                    .contains("secret-value"));
        }
        App renamed = service.updateApp(app.getAppId(), json("{\"name\":\"renamed\"}"), REGION);
        assertEquals(app.getBasicAuthCredentials(), renamed.getBasicAuthCredentials());
    }

    @Test
    void customHeadersAreAnsweredAsJson() {
        App app = app("""
                {"name":"site","customHeaders":"customHeaders:\\n  - pattern: '**/*'\\n    headers:\\n      \
                - key: 'X-Probe'\\n        value: 'on'\\n"}""");

        assertEquals("[{\"pattern\":\"**/*\",\"headers\":[{\"key\":\"X-Probe\",\"value\":\"on\"}]}]",
                app.getCustomHeaders());
        App same = service.updateApp(app.getAppId(),
                MAPPER.createObjectNode().put("customHeaders", app.getCustomHeaders()), REGION);
        assertEquals(app.getCustomHeaders(), same.getCustomHeaders());
    }

    @Test
    void deletingAnAppDeletesItsBranches() {
        App app = app("{\"name\":\"site\"}");
        Branch branch = branch(app, "{\"branchName\":\"main\"}");

        service.updateBranch(app.getAppId(), "main", json("{\"stage\":\"PRODUCTION\"}"), REGION);
        assertEquals("main", service.deleteApp(app.getAppId(), REGION).productionBranch().orElseThrow().name());

        assertError("NotFoundException", 404, () -> service.getApp(app.getAppId(), REGION));
        assertError("NotFoundException", 404, () -> service.getBranch(app.getAppId(), "main", REGION));
        assertError("ResourceNotFoundException", 404, () -> service.listTags(REGION, branch.getBranchArn()));
    }

    @Test
    void appsArePagedAndKeptByRegion() {
        for (int i = 0; i < 3; i++) {
            app("{\"name\":\"site\"}");
        }
        PaginatedResult<App> first = service.listApps(2, null, REGION);
        assertEquals(2, first.items().size());
        assertNotNull(first.nextToken());
        PaginatedResult<App> last = service.listApps(2, first.nextToken(), REGION);
        assertEquals(1, last.items().size());
        assertNull(last.nextToken());

        assertTrue(service.listApps(null, null, "eu-west-1").items().isEmpty());
        assertTrue(service.listApps(0, null, REGION).items().isEmpty());
        assertEquals("Invalid nextToken",
                assertError("BadRequestException", 400, () -> service.listApps(null, "made-up", REGION)));
        assertError("ValidationException", 400, () -> service.listApps(101, null, REGION));
    }

    @Test
    void quotasAreEnforced() {
        App app = app("{\"name\":\"site\"}");
        for (int i = 0; i < 50; i++) {
            branch(app, "{\"branchName\":\"b" + i + "\"}");
        }
        assertError("LimitExceededException", 429, () -> branch(app, "{\"branchName\":\"one-more\"}"));

        for (int i = 1; i < 25; i++) {
            app("{\"name\":\"site\"}");
        }
        assertError("LimitExceededException", 429, () -> app("{\"name\":\"one-more\"}"));
    }

    @Test
    void requestsAreCheckedAgainstTheModel() {
        String detected = "1 validation error detected: Value ";
        assertEquals(detected + "null at 'name' failed to satisfy constraint: Member must not be null",
                assertError("ValidationException", 400, () -> app("{}")));
        assertEquals(detected + "'web' at 'platform' failed to satisfy constraint: Member must satisfy enum value set: "
                        + "[WEB_COMPUTE, WEB_DYNAMIC, WEB]",
                assertError("ValidationException", 400,
                        () -> app("{\"name\":\"site\",\"platform\":\"web\"}")));
        assertEquals(detected + "'frontend-app' at 'appId' failed to satisfy constraint: Member must satisfy regular "
                        + "expression pattern: d[a-z0-9]+",
                assertError("ValidationException", 400, () -> service.getApp("frontend-app", REGION)));
        App app = app("{\"name\":\"site\"}");
        assertEquals(detected + "'production' at 'stage' failed to satisfy constraint: Member must satisfy enum value "
                        + "set: [EXPERIMENTAL, BETA, PULL_REQUEST, PRODUCTION, DEVELOPMENT]",
                assertError("ValidationException", 400,
                        () -> branch(app, "{\"branchName\":\"main\",\"stage\":\"production\"}")));
    }

    @Test
    void tagsOfAnAppAndOfABranch() {
        App app = app("{\"name\":\"site\",\"tags\":{\"team\":\"web\"}}");
        Branch branch = branch(app, "{\"branchName\":\"feature/a\"}");

        service.tagResource(REGION, app.getAppArn(), Map.of("env", "test"));
        service.untagResource(REGION, app.getAppArn(), List.of("team"));
        service.tagResource(REGION, branch.getBranchArn(), Map.of("env", "branch"));

        assertEquals(Map.of("env", "test"), service.listTags(REGION, app.getAppArn()));
        assertEquals(Map.of("env", "branch"), service.listTags(REGION, branch.getBranchArn()));
        assertEquals(Map.of("env", "branch"), service.storedTags(branch.getBranchArn()));
        assertTrue(service.storedTags(app.getAppArn() + "x").isEmpty());
        assertError("ResourceNotFoundException", 404, () -> service.listTags(REGION, app.getAppArn() + "x"));
    }

    @Test
    void tagRequestReachesOnlyItsOwnRegionAndPartition() {
        App app = app("{\"name\":\"site\"}");
        String arn = app.getAppArn();

        assertError("ResourceNotFoundException", 404, () -> service.listTags("eu-west-1", arn));
        assertError("ResourceNotFoundException", 404,
                () -> service.tagResource("eu-west-1", arn, Map.of("env", "test")));
        assertError("ResourceNotFoundException", 404, () -> service.untagResource("eu-west-1", arn, List.of("env")));
        assertError("ResourceNotFoundException", 404,
                () -> service.listTags(REGION, arn.replace("arn:aws:", "arn:aws-cn:")));
        assertTrue(service.listTags(REGION, arn).isEmpty());
    }

    @Test
    void pinnedIdIsRefusedInAnotherRegionToo() {
        JsonNode body = json("{\"name\":\"site\",\"tags\":{\"floci:override-id\":\"dpinned2\"}}");
        service.createApp(body, REGION);

        assertError("BadRequestException", 400, () -> service.createApp(body, "eu-west-1"));
    }

    @Test
    void siteHostNamesTheOlderOfTwoBranchesWithItsLabel() {
        String appId = app("{\"name\":\"site\"}").getAppId();
        Branch older = service.createBranch(appId, json("{\"branchName\":\"feature/a\"}"), REGION);
        service.createBranch(appId, json("{\"branchName\":\"feature-a\"}"), REGION);
        service.changeBranch(REGION, appId, older, branch -> branch.setCreateTime(1));

        for (String domain : List.of("com", "localhost", "localhost.floci.io:4566")) {
            HostedApp hosted = service.hostedApp("Feature-A." + appId + ".amplifyapp." + domain).orElseThrow();
            assertEquals("feature/a", service.hostedBranch(hosted).orElseThrow().branch().getBranchName());
        }
        HostedApp unknown = service.hostedApp("other." + appId + ".amplifyapp.com").orElseThrow();
        assertTrue(service.hostedBranch(unknown).isEmpty());
        for (String host : List.of("main.dnone.amplifyapp.com", "pages.amplifyapp.com",
                "main." + appId + ".amplifyapp.com.s3.localhost.floci.io")) {
            assertTrue(service.hostedApp(host).isEmpty(), host);
        }
    }

    @Test
    void overrideIdTagPinsTheAppId() {
        String body = "{\"name\":\"site\",\"tags\":{\"floci:override-id\":\"dpinned1\",\"team\":\"web\"}}";
        App app = app(body);

        assertEquals("dpinned1", app.getAppId());
        assertEquals("dpinned1.amplifyapp.com", app.getDefaultDomain());
        assertEquals(Map.of("team", "web"), app.getTags());
        assertError("BadRequestException", 400, () -> app(body));
        assertError("ValidationException", 400, () -> app(body.replace("dpinned1", "Not-An-Id")));
        assertError("ValidationException", 400, () -> service.tagResource(REGION, app.getAppArn(),
                Map.of("floci:override-id", "dother")));
    }

    @Test
    void unsetNestedVariablesAreAccepted() {
        App app = app("{\"name\":\"site\",\"autoBranchCreationConfig\":{\"environmentVariables\":null}}");

        assertNull(app.getAutoBranchCreationConfig().getEnvironmentVariables());
    }

    @Test
    void webhookLifecycle() {
        App app = app("{\"name\":\"site\"}");
        branch(app, "{\"branchName\":\"main\"}");
        branch(app, "{\"branchName\":\"dev\"}");
        Webhook webhook = webhook(app, "{\"branchName\":\"main\"}");

        assertEquals(app.getAppArn() + "/webhooks/" + webhook.getWebhookId(), webhook.getWebhookArn());
        assertTrue(webhook.getWebhookUrl().startsWith("https://webhooks.amplify.us-east-1.amazonaws.com/"));
        assertNull(webhook.getDescription());

        Webhook updated = service.updateWebhook(webhook.getWebhookId(),
                json("{\"branchName\":\"dev\",\"description\":\"cms\"}"), REGION);
        assertEquals("dev", updated.getBranchName());
        assertEquals("cms", updated.getDescription());
        assertEquals(webhook.getWebhookUrl(), updated.getWebhookUrl());

        service.deleteWebhook(webhook.getWebhookId(), REGION);
        assertEquals("Webhook " + webhook.getWebhookId() + " not found.", assertError("NotFoundException", 404,
                () -> service.getWebhook(webhook.getWebhookId(), REGION)));
    }

    @Test
    void webhookNamesABranchThatNeedNotExist() {
        App app = app("{\"name\":\"site\"}");
        Webhook webhook = webhook(app, "{\"branchName\":\"later\"}");
        assertEquals("other", service.updateWebhook(webhook.getWebhookId(), json("{\"branchName\":\"other\"}"), REGION)
                .getBranchName());
        branch(app, "{\"branchName\":\"other\"}");

        service.deleteBranch(app.getAppId(), "other", REGION);

        assertEquals("other", service.getWebhook(webhook.getWebhookId(), REGION).getBranchName());
    }

    @Test
    void webhooksArePagedPastADeletedOne() {
        App app = app("{\"name\":\"site\"}");
        for (int i = 0; i < 3; i++) {
            webhook(app, "{\"branchName\":\"main\"}");
        }
        List<Webhook> all = service.listWebhooks(app.getAppId(), null, null, REGION).items();
        PaginatedResult<Webhook> first = service.listWebhooks(app.getAppId(), 2, null, REGION);

        service.deleteWebhook(first.items().getLast().getWebhookId(), REGION);

        PaginatedResult<Webhook> last = service.listWebhooks(app.getAppId(), 2, first.nextToken(), REGION);
        assertEquals(List.of(all.getLast().getWebhookId()),
                last.items().stream().map(Webhook::getWebhookId).toList());
        assertNull(last.nextToken());
    }

    @Test
    void backendEnvironmentsArePagedPastADeletedOne() {
        App app = app("{\"name\":\"site\"}");
        for (String name : List.of("dev", "prod", "test")) {
            environment(app, "{\"environmentName\":\"" + name + "\"}");
        }
        PaginatedResult<BackendEnvironment> first =
                service.listBackendEnvironments(app.getAppId(), null, 2, null, REGION);

        service.deleteBackendEnvironment(app.getAppId(), first.items().getLast().getEnvironmentName(), REGION);

        PaginatedResult<BackendEnvironment> last =
                service.listBackendEnvironments(app.getAppId(), null, 2, first.nextToken(), REGION);
        assertEquals(List.of("test"), last.items().stream().map(BackendEnvironment::getEnvironmentName).toList());
        assertNull(last.nextToken());
    }

    @Test
    void anAppHasAQuotaOfWebhooks() {
        App app = app("{\"name\":\"site\"}");
        for (int i = 0; i < 50; i++) {
            webhook(app, "{\"branchName\":\"main\"}");
        }
        assertError("LimitExceededException", 429, () -> webhook(app, "{\"branchName\":\"main\"}"));

        App other = app("{\"name\":\"other\"}");
        assertTrue(service.listWebhooks(other.getAppId(), null, null, REGION).items().isEmpty());
    }

    @Test
    void storedTagsAreReadFromTheAccountOfTheArnAndTagCallsAreNot() {
        String other = "111111111111";
        App app = app("{\"name\":\"site\",\"tags\":{\"team\":\"app\"}}");
        Branch branch = branch(app, "{\"branchName\":\"main\",\"tags\":{\"team\":\"branch\"}}");
        Webhook webhook = webhook(app, "{\"branchName\":\"main\"}");
        service.tagResource(REGION, webhook.getWebhookArn(), Map.of("team", "webhook"));
        move(apps, other);
        move(branches, other);
        move(webhooks, other);

        Map.of(app.getAppArn(), "app", branch.getBranchArn(), "branch", webhook.getWebhookArn(), "webhook")
                .forEach((arn, team) -> {
                    String named = arn.replace("000000000000", other);
                    assertEquals(Map.of("team", team), service.storedTags(named));
                    assertEquals(Map.of(), service.storedTags(arn));
                    assertError("ResourceNotFoundException", 404, () -> service.listTags(REGION, named));
                });
    }

    private static <T> void move(AccountAwareStorageBackend<T> store, String account) {
        for (String key : List.copyOf(store.keys())) {
            store.putForAccount(account, key, store.get(key).orElseThrow());
            store.delete(key);
        }
    }

    @Test
    void webhookTagsAreFoundByBothItsArns() {
        App app = app("{\"name\":\"site\"}");
        branch(app, "{\"branchName\":\"main\"}");
        Webhook webhook = webhook(app, "{\"branchName\":\"main\"}");
        String iamArn = "arn:aws:amplify:us-east-1:000000000000:webhooks/" + webhook.getWebhookId();

        service.tagResource(REGION, webhook.getWebhookArn(), Map.of("env", "test"));

        assertEquals(Map.of("env", "test"), service.listTags(REGION, webhook.getWebhookArn()));
        assertEquals(Map.of("env", "test"), service.storedTags(iamArn));
        assertTrue(service.storedTags(iamArn.replace("arn:aws:", "arn:aws-cn:")).isEmpty());
        assertError("ResourceNotFoundException", 404, () -> service.listTags(REGION,
                webhook.getWebhookArn().replace(app.getAppId(), "dother")));
    }

    @Test
    void backendEnvironmentLifecycle() {
        App app = app("{\"name\":\"site\"}");
        BackendEnvironment dev = environment(app, "{\"environmentName\":\"dev\"}");
        environment(app, "{\"environmentName\":\"prod\",\"stackName\":\"s\",\"deploymentArtifacts\":\"d\"}");

        assertEquals(app.getAppArn() + "/backendenvironments/dev", dev.getBackendEnvironmentArn());
        assertNotNull(dev.getStackName());
        assertNotNull(dev.getDeploymentArtifacts());
        BackendEnvironment prod = service.getBackendEnvironment(app.getAppId(), "prod", REGION);
        assertEquals("s", prod.getStackName());
        assertEquals("d", prod.getDeploymentArtifacts());
        assertEquals(2, service.listBackendEnvironments(app.getAppId(), null, null, null, REGION).items().size());
        assertEquals(1, service.listBackendEnvironments(app.getAppId(), "dev", null, null, REGION).items().size());
        assertError("BadRequestException", 400, () -> environment(app, "{\"environmentName\":\"dev\"}"));
        assertEquals("Failed to create backend environment.The environment name env-1 is invalid. Environment name "
                        + "should be between 2 and 10 characters (only lowercase alphabets).",
                assertError("BadRequestException", 400,
                        () -> environment(app, "{\"environmentName\":\"env-1\"}")));

        service.deleteBackendEnvironment(app.getAppId(), "dev", REGION);
        assertEquals("BackendEnvironment dev does not exist.", assertError("NotFoundException", 404,
                () -> service.getBackendEnvironment(app.getAppId(), "dev", REGION)));
    }

    @Test
    void deletingAnAppDeletesItsWebhooks() {
        App app = app("{\"name\":\"site\"}");
        branch(app, "{\"branchName\":\"main\"}");
        Webhook webhook = webhook(app, "{\"branchName\":\"main\"}");

        service.deleteApp(app.getAppId(), REGION);

        assertError("NotFoundException", 404, () -> service.getWebhook(webhook.getWebhookId(), REGION));
    }

    @Test
    void storedTypesAreRegisteredForReflection() {
        for (Class<?> type : List.of(App.class, Branch.class, Webhook.class, BackendEnvironment.class)) {
            assertNotNull(type.getAnnotation(RegisterForReflection.class), type.getSimpleName());
        }
    }

    private App app(String body) {
        return service.createApp(json(body), REGION);
    }

    private Branch branch(App app, String body) {
        return service.createBranch(app.getAppId(), json(body), REGION);
    }

    private Webhook webhook(App app, String body) {
        return service.createWebhook(app.getAppId(), json(body), REGION);
    }

    private BackendEnvironment environment(App app, String body) {
        return service.createBackendEnvironment(app.getAppId(), json(body), REGION);
    }

    private static JsonNode json(String body) {
        return MAPPER.readTree(body);
    }

    private static String assertError(String code, int status, Runnable call) {
        AwsException refused = assertThrows(AwsException.class, call::run);
        assertEquals(code, refused.getErrorCode());
        assertEquals(status, refused.getHttpStatus());
        return refused.getMessage();
    }
}
