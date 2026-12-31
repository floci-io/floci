package io.floci.aws.services.amplifybackend;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.amplify.AmplifyService;
import io.floci.aws.services.amplify.model.App;
import io.floci.aws.services.amplify.model.BackendEnvironment;
import io.floci.aws.services.amplifybackend.model.BackendProject;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static io.floci.aws.testing.ThreadStates.awaitBlockedOrDone;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AmplifyBackendServiceTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String APP = "d1a2b3c4d5e6f7";
    private static final String INVALID_APP = "Invalid appId passed.";

    private final MutableClock clock = new MutableClock();
    private final AccountAwareStorageBackend<BackendProject> projects = AccountAwareStorageBackend.inMemory(ACCOUNT);
    private final AmplifyService hosting = mock(AmplifyService.class);
    private final Map<String, App> apps = new TreeMap<>();
    private final Map<String, BackendEnvironment> environments = new TreeMap<>();
    private final Object lock = new Object();
    private final AmplifyBackendService service =
            new AmplifyBackendService(hosting, mock(S3Service.class), projects, clock);

    @BeforeEach
    void hostAnApp() {
        app(APP, 1);
        when(hosting.lock(REGION)).thenReturn(lock);
        when(hosting.getApp(anyString(), eq(REGION))).thenAnswer(call -> {
            App app = apps.get(call.<String>getArgument(0));
            if (app == null) {
                throw new AwsException("NotFoundException", "App not found.", 404);
            }
            return app;
        });
        when(hosting.createBackendEnvironment(anyString(), any(), eq(REGION))).thenAnswer(call -> {
            BackendEnvironment environment = new BackendEnvironment();
            environment.setEnvironmentName(
                    call.<JsonNode>getArgument(1).path("environmentName").stringValue());
            environments.put(environment.getEnvironmentName(), environment);
            return environment;
        });
        when(hosting.deleteBackendEnvironment(anyString(), anyString(), eq(REGION)))
                .thenAnswer(call -> environments.remove(call.<String>getArgument(1)));
        when(hosting.backendEnvironmentNames(anyString(), eq(REGION)))
                .thenAnswer(call -> List.copyOf(environments.keySet()));
        when(hosting.deleteApp(anyString(), eq(REGION))).thenAnswer(call -> {
            apps.remove(call.<String>getArgument(0));
            return null;
        });
    }

    @Test
    void createBackendAnswersAFinishedJobWithoutItsOperation() {
        JsonNode started = create("dev");

        assertEquals("dev", started.path("backendEnvironmentName").stringValue());
        assertEquals("COMPLETED", started.path("status").stringValue());
        assertFalse(started.has("operation"));
        JsonNode job = service.getJob(APP, "dev", started.path("jobId").stringValue(), REGION);
        assertEquals("CREATE_BACKEND", job.path("operation").stringValue());
        assertEquals("COMPLETED", job.path("status").stringValue());
        assertEquals(job, service.listJobs(APP, "dev", json("{}"), REGION).at("/jobs/0"));
        assertEquals(json("""
                {"appId":"d1a2b3c4d5e6f7","appName":"shop","backendEnvironmentList":["dev"]}"""),
                service.getBackend(APP, json("{}"), REGION));
    }

    /** Amplify Hosting deletes an app holding the lock, and a call that waits for it must not write for that app. */
    @Test
    void appDeletedWhileACallWaitsGetsNoToken() throws Exception {
        AtomicReference<Thread> caller = new AtomicReference<>();
        CompletableFuture<JsonNode> token;
        synchronized (lock) {
            token = CompletableFuture.supplyAsync(() -> {
                caller.set(Thread.currentThread());
                return service.createToken(APP, REGION);
            });
            awaitBlockedOrDone(caller, token);
            apps.remove(APP);
        }

        ExecutionException refused = assertThrows(ExecutionException.class, () -> token.get(10, TimeUnit.SECONDS));
        assertEquals(INVALID_APP, refused.getCause().getMessage());
        assertTrue(projects.keys().isEmpty());
    }

    @Test
    void failureToReadAnAppIsNotAMissingApp() {
        doThrow(new AwsException("InternalFailureException", "Broken.", 500)).when(hosting).getApp(APP, REGION);

        assertEquals("Broken.", assertThrows(AwsException.class,
                () -> service.getBackend(APP, json("{}"), REGION)).getMessage());
    }

    @Test
    void createBackendIsRefusedForAnUnknownAppAndThenForABadName() {
        refused(404, "NotFoundException", "App dgone not found.", () -> service.createBackend(json("""
                {"appId":"dgone","appName":"shop","backendEnvironmentName":"NOT-VALID"}"""), REGION));
        for (String name : List.of("a", "dev1", "Dev", "abcdefghijk")) {
            refused(400, "ValidationException",
                    "Environment name must be between 2 and 10 characters, and lowercase only.", () -> create(name));
        }
        assertTrue(environments.isEmpty());
        assertTrue(projects.keys().isEmpty());
    }

    @Test
    void unknownAppIsInvalidEverywhereElse() {
        List.<Executable>of(
                () -> service.getBackend("dgone", json("{}"), REGION),
                () -> service.deleteBackend("dgone", "dev", REGION),
                () -> service.removeAllBackends("dgone", json("{}"), REGION),
                () -> service.createConfig("dgone", json("{}"), REGION),
                () -> service.updateConfig("dgone", json("{}"), REGION),
                () -> service.removeConfig("dgone", REGION),
                () -> service.createToken("dgone", REGION),
                () -> service.getToken("dgone", "s", REGION),
                () -> service.deleteToken("dgone", "s", REGION),
                () -> service.getJob("dgone", "dev", "j", REGION),
                () -> service.updateJob("dgone", "dev", "j", json("{}"), REGION),
                () -> service.listJobs("dgone", "dev", json("{}"), REGION),
                () -> service.getResource("GetBackendAuth", "dgone", "dev", json("{\"resourceName\":\"a\"}"), REGION))
                .forEach(call -> refused(400, "ValidationException", INVALID_APP, call));
    }

    @Test
    void jobsOfAnEnvironmentAreFilteredAndPaged() {
        create("dev");
        clock.advance(Duration.ofSeconds(1));
        String deleted = service.deleteBackend(APP, "dev", REGION).path("jobId").stringValue();
        create("prod");

        JsonNode first = service.listJobs(APP, "dev", json("{\"maxResults\":1}"), REGION);
        assertEquals("CREATE_BACKEND", first.at("/jobs/0/operation").stringValue());
        JsonNode second = service.listJobs(APP, "dev", json("{\"maxResults\":1,\"nextToken\":\""
                + first.path("nextToken").stringValue() + "\"}"), REGION);
        assertEquals(deleted, second.at("/jobs/0/jobId").stringValue());
        assertFalse(second.has("nextToken"));
        assertEquals(1, service.listJobs(APP, "dev", json("{\"operation\":\"DELETE_BACKEND\"}"), REGION)
                .path("jobs").size());
        assertEquals(0, service.listJobs(APP, "dev", json("{\"status\":\"FAILED\"}"), REGION).path("jobs").size());
        refused(400, "ValidationException", "Invalid nextToken",
                () -> service.listJobs(APP, "dev", json("{\"nextToken\":\"x\"}"), REGION));
        assertThrows(AwsException.class,
                () -> service.listJobs(APP, "dev", json("{\"maxResults\":26}"), REGION));
        refused(404, "ResourceNotFoundException", "Unable to find matching job with provided parameters.",
                () -> service.getJob(APP, "prod", deleted, REGION));
    }

    @Test
    void updateJobWritesWhatItIsSent() {
        String id = create("dev").path("jobId").stringValue();
        clock.advance(Duration.ofSeconds(1));

        JsonNode updated = service.updateJob(APP, "dev", id, json("{\"status\":\"FAILED\"}"), REGION);

        assertEquals("FAILED", updated.path("status").stringValue());
        assertEquals("CREATE_BACKEND", updated.path("operation").stringValue());
        assertNotEquals(updated.path("createTime"), updated.path("updateTime"));
        assertEquals(updated, service.getJob(APP, "dev", id, REGION));
    }

    @Test
    void removeAllBackendsCanTakeTheAppToo() {
        create("dev");
        create("prod");

        JsonNode removed = service.removeAllBackends(APP, json("{}"), REGION);

        assertEquals(APP, removed.path("appId").stringValue());
        assertTrue(environments.isEmpty());
        service.getJob(APP, "dev", removed.path("jobId").stringValue(), REGION);
        service.removeAllBackends(APP, json("{\"cleanAmplifyApp\":true}"), REGION);
        assertTrue(apps.isEmpty());
        assertTrue(projects.keys().isEmpty());
    }

    @Test
    void configIsKeptUntilItIsRemoved() {
        JsonNode created = service.createConfig(APP, json("{\"backendManagerAppId\":\"dmanager\"}"), REGION);
        assertEquals("staging", created.path("backendEnvironmentName").stringValue());
        assertEquals("COMPLETED", service.getJob(APP, "staging", created.path("jobId").stringValue(), REGION)
                .path("status").stringValue());

        String login = """
                {"loginAuthConfig":{"aws_cognito_identity_pool_id":"i","aws_cognito_region":"us-east-1",
                 "aws_user_pools_id":"p","aws_user_pools_web_client_id":"c"}}""";
        JsonNode updated = service.updateConfig(APP, json(login), REGION);
        assertEquals("dmanager", updated.path("backendManagerAppId").stringValue());
        assertEquals(json(login).path("loginAuthConfig"), updated.path("loginAuthConfig"));
        assertEquals(updated, service.updateConfig(APP, json("{}"), REGION));

        assertEquals(json("{}"), service.removeConfig(APP, REGION));
        assertEquals(json("{\"appId\":\"" + APP + "\"}"), service.updateConfig(APP, json("{}"), REGION));
    }

    /** AWS looks at the config before it looks at the app. */
    @Test
    void incompleteLoginAuthConfigIsRefused() {
        refused(400, "ValidationException", "invalid loginAuthConfig.", () -> service.updateConfig("dgone",
                json("{\"loginAuthConfig\":{\"aws_cognito_region\":\"eu-west-1\"}}"), REGION));
    }

    @Test
    void loginCodeIsReadUntilItIsDeletedOrExpires() {
        JsonNode created = service.createToken(APP, REGION);
        String session = created.path("sessionId").stringValue();
        assertTrue(Long.parseLong(created.path("ttl").stringValue()) > clock.instant().getEpochSecond());

        JsonNode read = service.getToken(APP, session, REGION);
        assertEquals(created.path("challengeCode"), read.path("challengeCode"));
        assertEquals("", read.path("ttl").stringValue());
        app("dother", 1);
        noCode(() -> service.getToken("dother", session, REGION));
        assertTrue(service.deleteToken("dother", session, REGION).path("isSuccess").booleanValue());
        service.getToken(APP, session, REGION);

        assertTrue(service.deleteToken(APP, session, REGION).path("isSuccess").booleanValue());
        noCode(() -> service.getToken(APP, session, REGION));
        String expiring = service.createToken(APP, REGION).path("sessionId").stringValue();
        clock.advance(Duration.ofHours(1));
        noCode(() -> service.getToken(APP, expiring, REGION));
    }

    @Test
    void nothingIsLeftOfADeletedApp() {
        String session = service.createToken(APP, REGION).path("sessionId").stringValue();
        app(APP, 2);
        noCode(() -> service.getToken(APP, session, REGION));

        apps.clear();
        app("dother", 3);
        service.createToken("dother", REGION);
        assertEquals(List.of("us-east-1/dother"), List.copyOf(projects.keys()));
    }

    @Test
    void readsFindNoAuthStorageOrApi() {
        Map.of("GetBackendAuth", "Amplify auth parameters file not found.",
                "GetBackendStorage", "Given Storage resource not found in amplify-meta.json",
                "GetBackendAPI", "Given API resource not found in amplify-meta.json",
                "GetBackendAPIModels", "Given API resource not found in amplify-meta.json")
                .forEach((operation, message) -> refused(404, "ResourceNotFoundException", message,
                        () -> service.getResource(operation, APP, "dev", json("{\"resourceName\":\"a\"}"), REGION)));
    }

    private void noCode(Executable call) {
        refused(404, "ResourceNotFoundException", "Login code not found", call);
    }

    private void app(String id, double createTime) {
        App app = new App();
        app.setAppId(id);
        app.setName("shop");
        app.setCreateTime(createTime);
        apps.put(id, app);
    }

    private JsonNode create(String name) {
        return service.createBackend(json("{\"appId\":\"" + APP + "\",\"appName\":\"shop\","
                + "\"backendEnvironmentName\":\"" + name + "\"}"), REGION);
    }

    private static void refused(int status, String code, String message, Executable call) {
        AwsException refusal = assertThrows(AwsException.class, call);
        assertEquals(message, refusal.getMessage());
        assertEquals(code, refusal.getErrorCode());
        assertEquals(status, refusal.getHttpStatus());
    }

    private static JsonNode json(String text) {
        return MAPPER.readTree(text);
    }
}
