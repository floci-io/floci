package io.floci.aws.services.common.container;

import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.services.iam.model.SessionCreds;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Unit tests for {@link LaunchedContainerAwsEnv#sdkBaselineEnv}: the AWS SDK baseline
 * (region, credentials and the Floci endpoint) injected into every container Floci launches,
 * and {@link LaunchedContainerAwsEnv#fallbackCredentials}, its credentials for one without a
 * session of its own.
 * The Floci endpoint is stubbed via {@link ContainerReachableEndpoint} so the test does not
 * depend on host networking.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class LaunchedContainerAwsEnvTest {

    private LaunchedContainerAwsEnv awsEnvWithEndpoint(String baseUrl) {
        ContainerReachableEndpoint endpoint = mock(ContainerReachableEndpoint.class);
        when(endpoint.baseUrl()).thenReturn(baseUrl);
        return new LaunchedContainerAwsEnv(endpoint);
    }

    @Test
    void injectsRegionEndpointAndPlaceholderCredentialsWhenNoConfigDir() {
        LaunchedContainerAwsEnv awsEnv = awsEnvWithEndpoint("http://localhost:4566");

        List<String> env = awsEnv.sdkBaselineEnv("us-east-1", Optional.empty());

        assertTrue(env.contains("AWS_DEFAULT_REGION=us-east-1"));
        assertTrue(env.contains("AWS_REGION=us-east-1"));

        // Floci endpoint the SDK should target, reachable from inside the container.
        assertTrue(env.contains("FLOCI_HOSTNAME=localhost"));
        assertTrue(env.contains("FLOCI_ENDPOINT=http://localhost:4566"));
        assertTrue(env.contains("AWS_ENDPOINT_URL=http://localhost:4566"));

        // Placeholder credentials: the host env var when set, otherwise "test".
        String expectedAk = System.getenv("AWS_ACCESS_KEY_ID") != null ? System.getenv("AWS_ACCESS_KEY_ID") : "test";
        String expectedSk = System.getenv("AWS_SECRET_ACCESS_KEY") != null ? System.getenv("AWS_SECRET_ACCESS_KEY") : "test";
        String expectedSt = System.getenv("AWS_SESSION_TOKEN") != null ? System.getenv("AWS_SESSION_TOKEN") : "test";
        assertTrue(env.contains("AWS_ACCESS_KEY_ID=" + expectedAk));
        assertTrue(env.contains("AWS_SECRET_ACCESS_KEY=" + expectedSk));
        assertTrue(env.contains("AWS_SESSION_TOKEN=" + expectedSt));

        // No mounted-config file paths when credentials are injected directly.
        assertTrue(env.stream().noneMatch(e -> e.startsWith("AWS_SHARED_CREDENTIALS_FILE=")));
        assertTrue(env.stream().noneMatch(e -> e.startsWith("AWS_CONFIG_FILE=")));
    }

    @Test
    void pointsSdkAtMountedConfigDirAndSkipsPlaceholderCredentials() {
        LaunchedContainerAwsEnv awsEnv = awsEnvWithEndpoint("http://localhost:4566");

        List<String> env = awsEnv.sdkBaselineEnv("eu-west-1", Optional.of("/opt/aws-config"));

        assertTrue(env.contains("AWS_DEFAULT_REGION=eu-west-1"));
        assertTrue(env.contains("AWS_REGION=eu-west-1"));

        // A mounted ~/.aws directory: point the SDK at explicit file paths, discover credentials there.
        assertTrue(env.contains("AWS_SHARED_CREDENTIALS_FILE=/opt/aws-config/credentials"));
        assertTrue(env.contains("AWS_CONFIG_FILE=/opt/aws-config/config"));

        // Credentials must not be injected when the SDK discovers them from the mounted directory.
        assertTrue(env.stream().noneMatch(e -> e.startsWith("AWS_ACCESS_KEY_ID=")));
        assertTrue(env.stream().noneMatch(e -> e.startsWith("AWS_SECRET_ACCESS_KEY=")));
        assertTrue(env.stream().noneMatch(e -> e.startsWith("AWS_SESSION_TOKEN=")));

        assertTrue(env.contains("AWS_ENDPOINT_URL=http://localhost:4566"));
    }

    @Test
    void injectsWorkloadSessionCredentialsInsteadOfFallbackCredentials() {
        LaunchedContainerAwsEnv awsEnv = awsEnvWithEndpoint("http://localhost:4566");
        SessionCreds credentials = new SessionCreds("ASIAEXECUTIONROLE", "role-secret", "role-token");

        List<String> env = awsEnv.sdkBaselineEnv(
                "us-east-1", Optional.empty(), Optional.of(credentials));

        assertTrue(env.contains("AWS_ACCESS_KEY_ID=ASIAEXECUTIONROLE"));
        assertTrue(env.contains("AWS_SECRET_ACCESS_KEY=role-secret"));
        assertTrue(env.contains("AWS_SESSION_TOKEN=role-token"));
        assertEquals(1, env.stream().filter(e -> e.startsWith("AWS_ACCESS_KEY_ID=")).count());
        assertEquals(1, env.stream().filter(e -> e.startsWith("AWS_SECRET_ACCESS_KEY=")).count());
        assertEquals(1, env.stream().filter(e -> e.startsWith("AWS_SESSION_TOKEN=")).count());
    }

    @Test
    void mountedConfigTakesPrecedenceOverWorkloadSessionCredentials() {
        LaunchedContainerAwsEnv awsEnv = awsEnvWithEndpoint("http://localhost:4566");
        SessionCreds credentials = new SessionCreds("ASIAEXECUTIONROLE", "role-secret", "role-token");

        List<String> env = awsEnv.sdkBaselineEnv(
                "us-east-1", Optional.of("/opt/aws-config"), Optional.of(credentials));

        assertTrue(env.contains("AWS_SHARED_CREDENTIALS_FILE=/opt/aws-config/credentials"));
        assertTrue(env.stream().noneMatch(e -> e.startsWith("AWS_ACCESS_KEY_ID=")));
        assertTrue(env.stream().noneMatch(e -> e.startsWith("AWS_SECRET_ACCESS_KEY=")));
        assertTrue(env.stream().noneMatch(e -> e.startsWith("AWS_SESSION_TOKEN=")));
    }

    @Test
    void blankConfigDirFallsBackToPlaceholderCredentials() {
        LaunchedContainerAwsEnv awsEnv = awsEnvWithEndpoint("http://localhost:4566");

        List<String> env = awsEnv.sdkBaselineEnv("us-east-1", Optional.of("   "));

        // A blank directory is treated as "not mounted": inject placeholder credentials instead.
        assertTrue(env.stream().anyMatch(e -> e.startsWith("AWS_ACCESS_KEY_ID=")));
        assertTrue(env.stream().noneMatch(e -> e.startsWith("AWS_SHARED_CREDENTIALS_FILE=")));
    }

    @Test
    void derivesFlociHostnameFromEndpointHost() {
        LaunchedContainerAwsEnv awsEnv = awsEnvWithEndpoint("https://host.docker.internal:4566");

        List<String> env = awsEnv.sdkBaselineEnv("us-east-1", Optional.empty());

        assertEquals(1, env.stream().filter(e -> e.equals("FLOCI_HOSTNAME=host.docker.internal")).count());
        assertTrue(env.contains("AWS_ENDPOINT_URL=https://host.docker.internal:4566"));
    }

    // --- ownerAccountId: a launched Lambda container that never assumes an execution role must
    // resolve, on Floci's own side, to the function's real owning account rather than the literal
    // "test" placeholder — otherwise AccountResolver falls back to the emulator's default
    // (management) account and account-partitioned reads and writes collide or miss whenever the
    // resource actually lives in a different account's partition.

    @Test
    void ownerAccountIdWinsOverFlocisOwnAmbientAccessKeyId() {
        // The regression case. Floci itself is very often started with AWS_ACCESS_KEY_ID set —
        // the floci-lza image sets it unconditionally — and the server process's credentials say
        // nothing about which account launched this container. Every other test here leaves the
        // host env unset, so none of them would fail if this precedence were inverted.
        LaunchedContainerAwsEnv awsEnv = awsEnvWithHostEnv("http://localhost:4566",
                Map.of("AWS_ACCESS_KEY_ID", "test", "AWS_SECRET_ACCESS_KEY", "test"));

        List<String> env = awsEnv.sdkBaselineEnv("us-east-1", Optional.empty(), Optional.empty(), "041922743467");

        assertTrue(env.contains("AWS_ACCESS_KEY_ID=041922743467"));
    }

    @Test
    void ownerAccountIdForcesTestSecretEvenWithNonTestAmbientSecret() {
        // The numeric owner-account access key is only ever validated by Floci's S3/RDS/
        // ElastiCache SigV4 checks when paired with the literal "test" secret (see
        // LaunchedContainerAwsEnv's class javadoc and the matching validators). If Floci itself
        // was started with a real, non-test AWS_SECRET_ACCESS_KEY (an exported key pair,
        // aws-vault, a CI runner), that ambient secret must never be paired with the numeric
        // owner-account key — the SDK would sign with a pair nothing can verify.
        LaunchedContainerAwsEnv awsEnv = awsEnvWithHostEnv("http://localhost:4566",
                Map.of("AWS_ACCESS_KEY_ID", "test", "AWS_SECRET_ACCESS_KEY", "AKIAREALAMBIENTSECRET",
                        "AWS_SESSION_TOKEN", "real-ambient-session-token"));

        List<String> env = awsEnv.sdkBaselineEnv("us-east-1", Optional.empty(), Optional.empty(), "041922743467");

        assertTrue(env.contains("AWS_ACCESS_KEY_ID=041922743467"));
        assertTrue(env.contains("AWS_SECRET_ACCESS_KEY=test"));
        assertTrue(env.contains("AWS_SESSION_TOKEN=test"));
    }

    @Test
    void injectsOwnerAccountIdAsAccessKeyWhenHostEnvNotSet() {
        LaunchedContainerAwsEnv awsEnv = awsEnvWithHostEnv("http://localhost:4566", Map.of());

        List<String> env = awsEnv.sdkBaselineEnv("us-east-1", Optional.empty(), Optional.empty(), "041922743467");

        assertTrue(env.contains("AWS_ACCESS_KEY_ID=041922743467"));
    }

    @Test
    void fallsBackToHostEnvWhenOwnerAccountIdIsNotTwelveDigits() {
        LaunchedContainerAwsEnv awsEnv = awsEnvWithHostEnv("http://localhost:4566",
                Map.of("AWS_ACCESS_KEY_ID", "AKIAHOSTKEY"));

        List<String> env = awsEnv.sdkBaselineEnv("us-east-1", Optional.empty(), Optional.empty(), "not-an-account-id");

        assertTrue(env.contains("AWS_ACCESS_KEY_ID=AKIAHOSTKEY"));
    }

    @Test
    void nullOwnerAccountIdFallsBackToPlaceholder() {
        LaunchedContainerAwsEnv awsEnv = awsEnvWithHostEnv("http://localhost:4566", Map.of());

        List<String> env = awsEnv.sdkBaselineEnv("us-east-1", Optional.empty(), Optional.empty(), null);

        assertTrue(env.contains("AWS_ACCESS_KEY_ID=test"));
    }

    @Test
    void executionRoleCredentialsStillBeatOwnerAccountId() {
        // A function that does assume a role has real credentials for it; the owning-account
        // placeholder is only for the fall-through case.
        LaunchedContainerAwsEnv awsEnv = awsEnvWithHostEnv("http://localhost:4566", Map.of());
        SessionCreds credentials = new SessionCreds("ASIAEXECUTIONROLE", "role-secret", "role-token");

        List<String> env = awsEnv.sdkBaselineEnv(
                "us-east-1", Optional.empty(), Optional.of(credentials), "041922743467");

        assertTrue(env.contains("AWS_ACCESS_KEY_ID=ASIAEXECUTIONROLE"));
    }

    @Test
    void fallbackCredentialsAreTheOnesTheBaselineGivesAContainerWithoutASessionOfItsOwn() {
        // For a client that takes credentials in its own settings rather than from the environment.
        LaunchedContainerAwsEnv awsEnv = awsEnvWithHostEnv("http://localhost:4566",
                Map.of("AWS_ACCESS_KEY_ID", "AKIAHOSTKEY", "AWS_SECRET_ACCESS_KEY", "host-secret"));

        assertEquals(new SessionCreds("041922743467", "test", "test"), awsEnv.fallbackCredentials("041922743467"));
        assertEquals(new SessionCreds("AKIAHOSTKEY", "host-secret", "test"), awsEnv.fallbackCredentials(null));
        List<String> env = awsEnv.sdkBaselineEnv("us-east-1", Optional.empty(), Optional.empty(), null);
        assertTrue(env.containsAll(List.of("AWS_ACCESS_KEY_ID=AKIAHOSTKEY", "AWS_SECRET_ACCESS_KEY=host-secret",
                "AWS_SESSION_TOKEN=test")), env::toString);
    }

    @Test
    void mountedConfigDirIgnoresOwnerAccountId() {
        LaunchedContainerAwsEnv awsEnv = awsEnvWithHostEnv("http://localhost:4566", Map.of());

        List<String> env = awsEnv.sdkBaselineEnv(
                "us-east-1", Optional.of("/opt/aws-config"), Optional.empty(), "041922743467");

        assertTrue(env.stream().noneMatch(e -> e.startsWith("AWS_ACCESS_KEY_ID=")));
    }

    private LaunchedContainerAwsEnv awsEnvWithHostEnv(String baseUrl, Map<String, String> hostEnv) {
        ContainerReachableEndpoint endpoint = mock(ContainerReachableEndpoint.class);
        when(endpoint.baseUrl()).thenReturn(baseUrl);
        return new LaunchedContainerAwsEnv(endpoint, hostEnv::get);
    }
}
