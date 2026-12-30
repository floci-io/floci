package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.amplifygen3.Gen3Restores.Window;
import io.floci.aws.services.amplifygen3.model.Gen3Branch;
import io.floci.aws.services.amplifygen3.model.Gen3Branch.Key;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.testing.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class Gen3RestoresTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String ENVIRONMENTS = "arn:aws:amplifygen3:us-east-1:000000000000:app/shop/environment/";
    private static final String PRODUCTION = ENVIRONMENTS + "production/branch/production";

    private final MutableClock clock = new MutableClock();
    private final AmplifyGen3Service gen3 =
            AmplifyGen3TestService.create(ACCOUNT, REGION, mock(CloudWatchLogsService.class), clock);
    private final Gen3Databases databases = mock(Gen3Databases.class);
    private final Gen3BranchStore store = new Gen3BranchStore(AccountAwareStorageBackend.inMemory(ACCOUNT),
            AccountAwareStorageBackend.inMemory(ACCOUNT), databases, Runnable::run);
    private final Queue<Runnable> background = new ArrayDeque<>();
    private final Gen3Restores restores = new Gen3Restores(gen3, store, databases, clock, background::add);

    @BeforeEach
    void createTheApp() {
        AmplifyGen3TestService.createShop(gen3, REGION);
    }

    @Test
    void theWindowGoesFromTheFirstDeploymentToNow() {
        store.put(branch("production", "production", null, null));
        assertEquals(Optional.empty(), restores.window(PRODUCTION, REGION));

        long deployed = now();
        store.put(branch("production", "production", deployed - 0.5, null));
        clock.advance(Duration.ofHours(3));
        assertEquals(Optional.of(new Window(deployed, now())), restores.window(PRODUCTION, REGION));

        clock.advance(Duration.ofDays(3));
        assertEquals(Optional.of(new Window(now() - 86_400, now())), restores.window(PRODUCTION, REGION));
        store.put(branch("production", "production", (double) deployed, "{\"BackupRetentionDays\":2}"));
        assertEquals(Optional.of(new Window(now() - 2 * 86_400, now())), restores.window(PRODUCTION, REGION));
    }

    @Test
    void aRestoreCopiesProductionIntoANewBranch() throws SQLException {
        Gen3Branch source = deployed();
        long time = now() - 60;

        Gen3Branch restored = restores.restore(request(PRODUCTION, time + 0.9), REGION);
        assertEquals(PRODUCTION + "-" + time, restored.arn());
        assertEquals("CREATING", restored.status());
        assertNotEquals(source.id(), restored.id());
        assertEquals(source.database(), restored.database());
        assertEquals(source.auth(), restored.auth());
        assertEquals(List.of(), restored.keys());

        background.remove().run();
        verify(databases).copy(eq(source), eq(restored), any());
        assertEquals("READY", store.current(restored).orElseThrow().status());
        assertEquals(source, store.current(source).orElseThrow());

        assertEquals(restored.id(), restores.restore(request(PRODUCTION, time), REGION).id());
        assertTrue(background.isEmpty());
    }

    @Test
    void aRestoreThatFailedIsRefusedUntilItsBranchIsDeleted() throws SQLException {
        deployed();
        doThrow(new SQLException("full")).when(databases).copy(any(), any(), any());
        JsonNode request = request(PRODUCTION, now());
        Gen3Branch failed = restores.restore(request, REGION);
        background.remove().run();

        assertEquals("FAILED_TO_CREATE", store.current(failed).orElseThrow().status());
        assertTrue(refused("ConflictException", request).contains("'" + failed.name() + "'"));
        store.delete(failed);
        assertNotEquals(failed.id(), restores.restore(request, REGION).id());
    }

    @Test
    void aBranchDeletedWhileItIsRestoredLeavesNoDatabase() {
        deployed();
        Gen3Branch restored = restores.restore(request(PRODUCTION, now()), REGION);
        store.delete(restored);
        clearInvocations(databases);

        background.remove().run();
        verify(databases).remove(restored);
        assertEquals(Optional.empty(), store.current(restored));
    }

    @Test
    void aCopyThatAResetOvertakesIsNotWanted() throws SQLException {
        deployed();
        restores.restore(request(PRODUCTION, now()), REGION);
        store.removeAll();
        store.afterReset();

        background.remove().run();
        verify(databases).copy(any(), any(), argThat(wanted -> !wanted.getAsBoolean()));
    }

    @Test
    void onlyProductionCanBeRestoredAndOnlyToATimeInItsWindow() {
        store.put(branch("production", "production", null, null));
        refused("ValidationException", request(PRODUCTION, now()));

        deployed();
        refused("ValidationException", request(PRODUCTION, now() + 1));
        refused("ValidationException", request(PRODUCTION, now() - 3601));
        refused("ValidationException", request(PRODUCTION, "\"yesterday\""));
        assertEquals("2 validation errors detected: Value null at 'branchArn' failed to satisfy constraint: Member "
                        + "must not be null; Value null at 'restoreToTime' failed to satisfy constraint: Member must "
                        + "not be null", refused("ValidationException", json("{}")));

        // Of a preview environment not even a branch of that name.
        store.put(branch("preview", "production", (double) now(), null));
        refused("ValidationException", request(ENVIRONMENTS + "preview/branch/production", now()));
        Gen3Branch restored = restores.restore(request(PRODUCTION, now()), REGION);
        refused("ValidationException", request(restored.arn(), now()));
        refused("ResourceNotFoundException", request(PRODUCTION + "-1", now()));
        assertEquals(1, background.size());
    }

    private Gen3Branch deployed() {
        Gen3Branch source = branch("production", "production", now() - 3600.0, "{\"MaxBackendCapacityUnits\":2}");
        store.put(source);
        return source;
    }

    private static Gen3Branch branch(String environment, String name, Double deployedAt, String database) {
        return new Gen3Branch(ACCOUNT, REGION, "shop", environment, name,
                ENVIRONMENTS + environment + "/branch/" + name, environment + "-id", null, 0, "READY",
                database == null ? null : json(database),
                List.of(new Key("k", "hpk_v1.a", Key.ACTIVE, 0, 0)), "{\"appName\":\"Shop\"}", Map.of(), Map.of(),
                deployedAt);
    }

    private long now() {
        return clock.instant().getEpochSecond();
    }

    private String refused(String code, JsonNode request) {
        AwsException refusal = assertThrows(AwsException.class, () -> restores.restore(request, REGION));
        assertEquals(code, refusal.getErrorCode());
        return refusal.getMessage();
    }

    private static JsonNode request(String arn, Object time) {
        return json("{\"BranchArn\":\"" + arn + "\",\"RestoreToTime\":" + time + "}");
    }

    private static JsonNode json(String text) {
        return JacksonConfig.jsonMapper().readTree(text);
    }
}
