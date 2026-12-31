package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.core.command.WaitContainerResultCallback;
import io.floci.aws.config.SelfSignedTlsProfile;
import io.floci.aws.testing.TestImages;
import io.floci.core.docker.ContainerDetector;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A container Floci launches, with no setup of its own, calls Floci over HTTPS and a public
 * HTTPS site. Python is the runtime because it honours {@code SSL_CERT_FILE}, the variable that
 * replaces the trust store: the image's own root directory is pointed away, so if the bundle
 * lacked the public roots the second call would fail, and if it lacked the Floci CA the first
 * would. A JVM ignores that variable, so a Java container that asks for the trust store makes
 * the same two calls on Corretto 8, the JVM of Lambda's oldest Java runtime: it reads the PKCS12
 * store through {@code JAVA_TOOL_OPTIONS}, and that store replaces the JDK's own. Skipped without
 * a Docker daemon, like the other {@code *DockerIntegrationTest} classes.
 *
 * <p>{@link SelfSignedTlsProfile} lays down what a TLS-on boot writes: the local CA, a leaf whose
 * SANs include {@code host.docker.internal}, the name the container dials, the bundle and its Java
 * trust store. {@code floci.tls.enabled} is what makes the lifecycle manager inject the bundle, and
 * the test config binds every interface, so the container reaches the test port.
 */
@QuarkusTest
@TestProfile(SelfSignedTlsProfile.class)
class ContainerCaBundleDockerIntegrationTest {

    private static final String IMAGE = TestImages.PYTHON_ALPINE;

    @Inject
    DockerClient dockerClient;

    @Inject
    ContainerBuilder containerBuilder;

    @Inject
    ContainerLifecycleManager lifecycle;

    @Inject
    ContainerDetector containerDetector;

    @ConfigProperty(name = "quarkus.http.test-ssl-port", defaultValue = "0")
    int testSslPort;

    @BeforeEach
    void requireDockerOnTheHost() {
        Assumptions.assumeTrue(isDockerAvailable(), "Docker daemon must be available");
        Assumptions.assumeFalse(containerDetector.isRunningInContainer(),
                "the container dials host.docker.internal, which only names a host-side Floci");
    }

    @Test
    void launchedContainerTrustsFlociAndPublicRootsWithoutAnySetup() throws Exception {
        String script = """
                import os, urllib.request, urllib.error
                bundle = "/etc/floci-ca-bundle.pem"
                for var in ("SSL_CERT_FILE", "CURL_CA_BUNDLE", "REQUESTS_CA_BUNDLE", "NODE_EXTRA_CA_CERTS", "AWS_CA_BUNDLE"):
                    assert os.environ.get(var) == bundle, (var, os.environ.get(var))
                assert open(bundle).read().count("BEGIN CERTIFICATE") > 1, "bundle must hold public roots and the Floci CA"
                ca = urllib.request.urlopen("https://host.docker.internal:%d/_floci/ca.pem", timeout=20).read()
                assert b"BEGIN CERTIFICATE" in ca, ca[:80]
                try:
                    urllib.request.urlopen("https://public.ecr.aws/", timeout=20).read()
                except urllib.error.HTTPError:
                    pass
                print("ok")
                """.formatted(testSslPort);

        ContainerSpec spec = containerBuilder.newContainer(IMAGE)
                .withName("floci-ca-bundle-test-" + Long.toString(System.nanoTime(), 36))
                .withHostDockerInternalOnLinux()
                // Only the bundle may supply roots: the image's /etc/ssl/certs must not rescue the public call.
                .withEnv("SSL_CERT_DIR", "/nonexistent")
                .withEntrypoint(List.of("python3", "-c", script))
                .build();

        assertExitsCleanly(spec);
    }

    @Test
    void readOnlyTaskTrustsFlociWithReadOnlyCertificates() {
        String script = """
                import os, urllib.request
                assert os.statvfs("/").f_flag & os.ST_RDONLY
                bundle = os.environ["SSL_CERT_FILE"]
                assert os.statvfs(bundle).f_flag & os.ST_RDONLY
                assert os.environ["NODE_EXTRA_CA_CERTS"] == bundle
                assert os.path.isfile(os.environ["JAVA_TOOL_OPTIONS"].split("trustStore=")[1])
                with urllib.request.urlopen("https://host.docker.internal:%d/_floci/ca.pem", timeout=20) as response:
                    assert b"BEGIN CERTIFICATE" in response.read()
                """.formatted(testSslPort);
        ContainerSpec spec = containerBuilder.newContainer(IMAGE)
                .withReadonlyRootfs()
                .withHostDockerInternalOnLinux()
                .withJavaTrustStore()
                .withEntrypoint(List.of("python3", "-c", script))
                .build();

        assertExitsCleanly(spec);
    }

    @Test
    void javaContainerAskingForTheTrustStoreTrustsFlociAndPublicRootsKeepingItsOwnOptions() {
        String probe = """
                import java.net.HttpURLConnection;
                import java.net.URL;

                public class Probe {
                    public static void main(String[] args) throws Exception {
                        check(200, status("https://host.docker.internal:%d/_floci/ca.pem"));
                        // Any status will do: a handshake the store cannot verify throws instead.
                        status("https://public.ecr.aws/");
                        check("/etc/floci-ca-bundle.p12", System.getProperty("javax.net.ssl.trustStore"));
                        check("kept", System.getProperty("floci.probe"));
                        System.out.println("ok");
                    }

                    static int status(String url) throws Exception {
                        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
                        connection.setConnectTimeout(20000);
                        connection.setReadTimeout(20000);
                        return connection.getResponseCode();
                    }

                    static void check(Object expected, Object actual) {
                        if (!expected.equals(actual)) {
                            throw new AssertionError("expected " + expected + ", got " + actual);
                        }
                    }
                }
                """.formatted(testSslPort);

        ContainerSpec spec = containerBuilder.newContainer(TestImages.CORRETTO_8)
                .withName("floci-java-trust-store-test-" + Long.toString(System.nanoTime(), 36))
                .withHostDockerInternalOnLinux()
                // The task's own option, which Floci's has to join rather than replace.
                .withEnv("JAVA_TOOL_OPTIONS", "-Dfloci.probe=kept")
                .withEnv("PROBE_SOURCE", probe)
                .withJavaTrustStore()
                .withEntrypoint(List.of("sh", "-c", "printf '%s' \"$PROBE_SOURCE\" > /tmp/Probe.java"
                        + " && javac -d /tmp /tmp/Probe.java && java -cp /tmp Probe"))
                .build();

        assertExitsCleanly(spec);
    }

    private void assertExitsCleanly(ContainerSpec spec) {
        ContainerLifecycleManager.ContainerInfo info = lifecycle.createAndStartEphemeral(spec);
        List<String> trustVolumes = List.of();
        try {
            if (spec.readonlyRootfs()) {
                assertTrue(dockerClient.inspectContainerCmd(info.containerId()).exec().getHostConfig().getMounts()
                        .stream().filter(mount -> Boolean.TRUE.equals(mount.getReadOnly()))
                        .allMatch(mount -> mount.getSource() != null && !mount.getSource().isBlank()),
                        "Docker 28 refuses a read-only volume mount without a source name");
                trustVolumes = dockerClient.inspectContainerCmd(info.containerId()).exec().getMounts().stream()
                        .filter(mount -> mount.getName() != null && Boolean.FALSE.equals(mount.getRW()))
                        .map(mount -> mount.getName()).toList();
                assertEquals(1, trustVolumes.size());
            }
            Integer status = dockerClient.waitContainerCmd(info.containerId())
                    .exec(new WaitContainerResultCallback())
                    .awaitStatusCode(120, TimeUnit.SECONDS);
            assertEquals(0, status, () -> logs(info.containerId()));
        } finally {
            dockerClient.removeContainerCmd(info.containerId()).withForce(true).withRemoveVolumes(true).exec();
        }
        lifecycle.retryTrustSeedCleanup();
        for (String volume : trustVolumes) {
            assertThrows(NotFoundException.class, () -> dockerClient.inspectVolumeCmd(volume).exec());
        }
    }

    private String logs(String containerId) {
        StringBuilder out = new StringBuilder();
        try {
            dockerClient.logContainerCmd(containerId).withStdOut(true).withStdErr(true)
                    .exec(new ResultCallback.Adapter<Frame>() {
                        @Override
                        public void onNext(Frame frame) {
                            out.append(new String(frame.getPayload(), StandardCharsets.UTF_8));
                        }
                    }).awaitCompletion(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            out.append("(could not read logs: ").append(e.getMessage()).append(')');
        }
        return out.toString();
    }

    private boolean isDockerAvailable() {
        try {
            dockerClient.pingCmd().exec();
            return true;
        } catch (Exception e) {
            return false;
        }
    }
}
