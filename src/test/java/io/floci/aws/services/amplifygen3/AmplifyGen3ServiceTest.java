package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.amplifygen3.model.Gen3Environment;
import io.floci.aws.services.amplifygen3.model.Gen3NetworkConnector;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class AmplifyGen3ServiceTest {

    private static final String REGION = "us-east-1";
    private static final String ARN = "arn:aws:amplifygen3:us-east-1:000000000000:app/shop";
    private static final String ROLE = "arn:aws:iam::000000000000:role/site";
    private static final String SOURCE = """
            , "SourceConfig": {"GitHubSource": {"RepositoryUrl": "https://github.com/o/r",
                                                "ProductionBranch": "main"}}
            """;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private CloudWatchLogsService logs;
    private AmplifyGen3Service service;
    private Gen3ConnectStore connect;

    @BeforeEach
    void setUp() {
        logs = mock(CloudWatchLogsService.class);
        AmplifyGen3TestService services = AmplifyGen3TestService.create("000000000000", REGION, logs,
                Clock.fixed(Instant.parse("2026-12-28T00:00:00Z"), ZoneOffset.UTC), 0);
        service = services.gen3();
        connect = services.connect();
    }

    @Test
    void newAppHasAProductionAndAPreviewEnvironment() {
        create("shop", "");

        assertEquals(ARN, service.getApp("shop", REGION).arn());
        assertFalse(service.getApp("shop", REGION).settings().has("Web"));
        Gen3Environment production = service.getEnvironment("shop", "production", REGION);
        assertEquals("PRODUCTION", production.type());
        assertEquals(ARN + "/environment/production", production.arn());
        assertEquals(json("""
                {"EnvironmentRoleArn": "%s", "EnvironmentRolePermissionMode": "SCOPED",
                 "GradualRolloutConfig": {"PresetConfig": {"Preset": "ALL_AT_ONCE"}}, "NetworkConfig": {},
                 "Web": {"AccessLogConfig": {
                             "CloudWatchLogsConfig": {"Status": "ENABLED", "SamplingRate": 5, "LogGroupArn": \
                "arn:aws:logs:us-east-1:000000000000:log-group:/aws/amplifygen3/shop/production/access-logs"},
                             "S3Config": {"Status": "DISABLED", "SamplingRate": 0}},
                         "EnvironmentAliasConfig": {"RoutingMode": "AUTO_ROUTE_TO_LATEST"},
                         "SkewProtectionConfig": {"Status": "ENABLED", "CookieMaxAgeSeconds": 86400}}}
                """.formatted(ROLE)), production.settings());
        verify(logs).createLogGroup("/aws/amplifygen3/shop/production/access-logs", 7, null, REGION);
        verify(logs, never()).createLogGroup("/aws/amplifygen3/shop/preview/access-logs", 7, null, REGION);
    }

    @Test
    void repositorySetsWhatTheFirstEnvironmentsTrack() {
        create("shop", SOURCE);

        assertEquals(json("{\"GitHubSource\":{\"RepositoryUrl\":\"https://github.com/o/r\"}}"),
                service.getApp("shop", REGION).settings().get("SourceConfig"));
        assertEquals(json("{\"BranchMatchPatterns\":[\"main\"],\"DeploymentTriggerEvents\":[\"PUSH\"]}"),
                tracked("production"));
        assertEquals(json("{\"BranchMatchPatterns\":[\"*\",\"!main\"],\"DeploymentTriggerEvents\":"
                + "[\"PUSH\",\"PULL_REQUEST\",\"FORK_PULL_REQUEST\"]}"), tracked("preview"));

        service.updateEnvironment("shop", "preview",
                json("{\"SourceConfig\":{\"GitSource\":{\"BranchMatchPatterns\":[\"dev\"]}}}"), REGION);
        assertEquals(json("[\"PUSH\",\"PULL_REQUEST\",\"FORK_PULL_REQUEST\"]"),
                tracked("preview").get("DeploymentTriggerEvents"));
        service.updateEnvironment("shop", "preview", json("{\"SourceConfig\":{\"NoSource\":{}}}"), REGION);
        assertTrue(tracked("preview").isMissingNode());
    }

    @Test
    void disconnectedAppLeavesNoEnvironmentTracking() {
        create("shop", SOURCE);
        service.createEnvironment("shop", json("{\"EnvironmentName\":\"qa\",\"EnvironmentRoleArn\":\"" + ROLE
                + "\",\"SourceConfig\":{\"GitSource\":{\"BranchMatchPatterns\":[\"qa\"]}}}"), REGION);

        service.updateApp("shop", json("{\"SourceConfig\":{\"NoSource\":{}}}"), REGION);

        for (String name : List.of("production", "preview", "qa")) {
            assertTrue(tracked(name).isMissingNode(), name);
        }
    }

    @Test
    void onlyAnEmptyConnectorArnDisconnectsTheNetwork() {
        create("shop", "");
        String connector = "arn:aws:amplifygen3:us-east-1:000000000000:network-connector/vpc";
        connect.put(new Gen3NetworkConnector(REGION, "vpc", connector, List.of("subnet-1"), List.of("sg-1"), ROLE,
                List.of(), 1, null, Map.of(), null));
        String update = "{\"NetworkConfig\":{\"BuildNetworkConnectorArn\":%s}}";
        for (String kept : List.of("\"" + connector + "\"", "null")) {
            assertEquals(json("{\"BuildNetworkConnectorArn\":\"" + connector + "\"}"), service.updateEnvironment(
                    "shop", "preview", json(update.formatted(kept)), REGION).settings().get("NetworkConfig"));
        }
        assertEquals(json("{}"), service.updateEnvironment("shop", "preview", json(update.formatted("\"\"")), REGION)
                .settings().get("NetworkConfig"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"a/b", "-a", "a-", "a b", "a:b"})
    void namesThatDoNotFitAnArnAreRefused(String name) {
        assertEquals("ValidationException",
                assertThrows(AwsException.class, () -> create(name, "")).getErrorCode());
        create("shop", "");
        assertEquals("ValidationException", assertThrows(AwsException.class,
                () -> service.createEnvironment("shop", custom(name), REGION)).getErrorCode());
    }

    @Test
    void updatesChangeOnlyWhatTheyName() {
        create("shop", "");
        service.updateApp("shop", json("{\"Web\":{\"BuildConfig\":{\"InstallCommand\":\"npm ci\","
                + "\"BuildCommand\":\"make\"}}}"), REGION);
        service.updateApp("shop", json("{\"Web\":{\"BuildConfig\":{\"BuildCommand\":\"vite build\"}}}"), REGION);
        assertEquals(json("{\"BuildConfig\":{\"InstallCommand\":\"npm ci\",\"BuildCommand\":\"vite build\"}}"),
                service.getApp("shop", REGION).settings().get("Web"));

        Gen3Environment changed = service.updateEnvironment("shop", "preview", json("""
                {"EnvironmentRolePermissionMode": "FULL", "Web": {
                    "AccessLogConfig": {"CloudWatchLogsConfig": {"Status": "ENABLED", "SamplingRate": 100}},
                    "SkewProtectionConfig": {"Status": "DISABLED"}}}
                """), REGION);
        assertEquals("FULL", changed.settings().get("EnvironmentRolePermissionMode").stringValue());
        assertEquals(ROLE, changed.settings().get("EnvironmentRoleArn").stringValue());
        assertEquals(json("{\"Status\":\"DISABLED\",\"CookieMaxAgeSeconds\":86400}"),
                changed.settings().path("Web").get("SkewProtectionConfig"));
        verify(logs).createLogGroup("/aws/amplifygen3/shop/preview/access-logs", 7, null, REGION);
    }

    @Test
    void refusalsAreInTheWordsOfAws() {
        refused("ResourceNotFoundException", "App with name 'shop' not found", () -> service.getApp("shop", REGION));
        create("shop", "");

        refused("ConflictException", "App with name 'shop' already exists", () -> create("shop", ""));
        refused("ResourceNotFoundException", "Environment with name 'qa' not found in app 'shop'",
                () -> service.getEnvironment("shop", "qa", REGION));
        refused("ResourceNotFoundException", "App with name 'blog' not found",
                () -> service.createEnvironment("blog", custom("qa"), REGION));
        refused("ResourceNotFoundException", "Resource was not found", () -> service.listTags(REGION, ARN + "x"));
        refused("ResourceNotFoundException", "Resource was not found",
                () -> service.listTags(REGION, ARN.replace("000000000000", "111111111111")));
    }

    @Test
    void onlyACustomEnvironmentCanBeDeleted() {
        create("shop", "");
        service.createEnvironment("shop", custom("qa"), REGION);
        assertEquals(List.of("preview", "production", "qa"), service.listEnvironments("shop", null, null, REGION)
                .items().stream().map(Gen3Environment::name).toList());

        service.deleteEnvironment("shop", "qa", REGION);
        for (String name : List.of("production", "preview")) {
            assertEquals("ValidationException", assertThrows(AwsException.class,
                    () -> service.deleteEnvironment("shop", name, REGION)).getErrorCode());
        }
        assertEquals("ConflictException", assertThrows(AwsException.class,
                () -> service.createEnvironment("shop", custom("preview"), REGION)).getErrorCode());
    }

    @Test
    void backendSettingsNeedAnAppWithABackend() {
        create("shop", "");
        JsonNode database = json("{\"Backend\":{\"Database\":{\"MaxBackendCapacityUnits\":8}}}");
        assertEquals("ValidationException", assertThrows(AwsException.class,
                () -> service.updateEnvironment("shop", "production", database, REGION)).getErrorCode());

        service.updateApp("shop", json("{\"Backend\":{}}"), REGION);
        assertEquals(json("{\"MigrationsDirectory\":\"migrations\"}"),
                service.getApp("shop", REGION).settings().get("Backend"));
        assertEquals(database.get("Backend"),
                service.updateEnvironment("shop", "production", database, REGION).settings().get("Backend"));
    }

    @Test
    void aBackendAndPullRequestsFromForksExcludeEachOther() {
        create("shop", SOURCE);
        JsonNode backend = json("{\"Backend\":{}}");
        assertEquals("ValidationException", assertThrows(AwsException.class,
                () -> service.updateApp("shop", backend, REGION)).getErrorCode());

        String events = "{\"SourceConfig\":{\"GitSource\":{\"BranchMatchPatterns\":[\"*\"],"
                + "\"DeploymentTriggerEvents\":[\"PUSH\",\"PULL_REQUEST\"%s]}}}";
        service.updateEnvironment("shop", "preview", json(events.formatted("")), REGION);
        service.updateApp("shop", backend, REGION);
        assertEquals("ValidationException", assertThrows(AwsException.class, () -> service.updateEnvironment("shop",
                "preview", json(events.formatted(",\"FORK_PULL_REQUEST\"")), REGION)).getErrorCode());
    }

    @Test
    void variablesAreKeptByKey() {
        create("shop", "");
        put("{\"Key\":\"B\",\"Value\":\"1\",\"Type\":\"PLAINTEXT\"},{\"Key\":\"A\",\"Value\":\"2\","
                + "\"Type\":\"SENSITIVE\",\"Scope\":\"BUILD\"}");
        put("{\"Key\":\"B\",\"Value\":\"3\",\"Type\":\"PLAINTEXT\"}");

        List<Map.Entry<String, Gen3Environment.Variable>> listed =
                service.listVariables("shop", "production", null, null, REGION).items();
        assertEquals(List.of("A", "B"), listed.stream().map(Map.Entry::getKey).toList());
        assertEquals(new Gen3Environment.Variable("3", "PLAINTEXT", "ALL", null), listed.getLast().getValue());

        service.deleteVariables("shop", "production", List.of("A", "none"), REGION);
        assertEquals(1, service.listVariables("shop", "production", null, null, REGION).items().size());
        assertThrows(AwsException.class, () -> put("{\"Key\":\"C\",\"Value\":\"" + "x".repeat(4096)
                + "\",\"Type\":\"PLAINTEXT\"}"));
        assertThrows(AwsException.class, () -> put("{\"Key\":\"AWS_REGION\",\"Value\":\"x\",\"Type\":\"PLAINTEXT\"}"));
        assertEquals(1, service.listVariables("shop", "production", null, null, REGION).items().size());
    }

    @Test
    void tagsAreKeptForEachResource() {
        create("shop", ", \"Tags\": {\"team\": \"web\"}");
        service.tagResource(REGION, ARN, Map.of("stage", "blue"));
        service.tagResource(REGION, ARN, Map.of("stage", "green"));
        service.untagResource(REGION, ARN, List.of("team"));
        service.tagResource(REGION, ARN + "/environment/preview", Map.of("owner", "me"));

        assertEquals(Map.of("stage", "green"), service.listTags(REGION, ARN));
        assertEquals(Map.of("owner", "me"), service.listTags(REGION, ARN + "/environment/preview"));
        assertEquals(Map.of(), service.listTags(REGION, ARN + "/environment/production"));
        assertEquals(Map.of("owner", "me"), service.storedTags(ARN + "/environment/preview"));
        assertEquals(Map.of(), service.storedTags(ARN + "/environment/other"));
        assertEquals(Map.of(), service.storedTags(ARN.replace("arn:aws:", "arn:aws-cn:")));
    }

    @Test
    void planViolationsAreThoseOfTheNamedPlan() {
        create("shop", "");
        assertTrue(violations("BASIC").isEmpty());

        service.createEnvironment("shop", custom("qa"), REGION);
        service.updateEnvironment("shop", "qa", json("{\"GradualRolloutConfig\":{\"PresetConfig\":{\"Preset\":"
                + "\"CANARY_10_PERCENT_5_MINUTES\"}}}"), REGION);

        assertEquals(List.of("ENVIRONMENT_LIMIT", "GRADUAL_DEPLOY"), violations("BASIC").stream()
                .map(Gen3PlanViolations.Violation::code).toList());
        assertEquals(List.of(new Gen3PlanViolations.Limit(ARN, REGION, 3, 2)), violations("BASIC").getFirst().apps());
        assertTrue(violations("PRO").isEmpty());
    }

    @Test
    void deletedAppLeavesItsLogGroups() {
        create("shop", "");
        service.deleteApp("shop", REGION);

        assertTrue(service.listApps(null, null, REGION).items().isEmpty());
        verify(logs, never()).deleteLogGroup(anyString(), any());
        assertNull(service.listApps(null, null, REGION).nextToken());
    }

    private List<Gen3PlanViolations.Violation> violations(String plan) {
        return service.listPlanViolations(plan, null, null).items();
    }

    private void put(String variables) {
        service.putVariables("shop", "production", json("{\"EnvironmentVariables\":[" + variables + "]}"), REGION);
    }

    private JsonNode tracked(String environment) {
        return service.getEnvironment("shop", environment, REGION).settings().path("SourceConfig").path("GitSource");
    }

    private void create(String name, String more) {
        String environment = "{\"EnvironmentType\":\"%s\",\"EnvironmentPermissionsConfig\":{\"ExecutionRoleArn\":\""
                + ROLE + "\"}}";
        service.createApp(json("{\"AppName\":\"" + name + "\",\"DefaultEnvironmentsConfiguration\":["
                + environment.formatted("PRODUCTION") + "," + environment.formatted("PREVIEW") + "]" + more + "}"),
                REGION);
    }

    private static JsonNode custom(String name) {
        return json("{\"EnvironmentName\":\"" + name + "\",\"EnvironmentRoleArn\":\"" + ROLE + "\"}");
    }

    private static void refused(String code, String message, Executable call) {
        AwsException refusal = assertThrows(AwsException.class, call);
        assertEquals(code, refusal.getErrorCode());
        assertEquals(message, refusal.getMessage());
    }

    private static JsonNode json(String text) {
        return MAPPER.readTree(text);
    }
}
