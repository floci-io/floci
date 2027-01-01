package io.floci.aws.services.eks;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.CopyArchiveToContainerCmd;
import com.github.dockerjava.api.command.ExecCreateCmd;
import com.github.dockerjava.api.command.ExecCreateCmdResponse;
import com.github.dockerjava.api.command.ExecStartCmd;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.InspectExecCmd;
import com.github.dockerjava.api.command.InspectExecResponse;
import com.github.dockerjava.api.command.InspectVolumeCmd;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerConfig;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Info;
import com.github.dockerjava.api.model.NetworkSettings;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.FlociCertificateAuthority;
import io.floci.aws.config.TlsProxyServer;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.dns.ClientVpcs;
import io.floci.aws.core.common.dns.DnsAnswer;
import io.floci.aws.core.common.dns.DnsClientVpcSource.ClientVpc;
import io.floci.aws.core.common.dns.DnsForwardingRule;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExecStubs;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLiveness;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.PortAllocator;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.AmiImageResolver;
import io.floci.aws.services.ec2.Ec2ContainerManager;
import io.floci.aws.services.ec2.Ec2ImageCatalog;
import io.floci.aws.services.ec2.Ec2InstanceTypeCatalog;
import io.floci.aws.services.ec2.Ec2MetadataServer;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.GroupIdentifier;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceNetworkInterface;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.floci.aws.services.ec2.model.Placement;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.services.eks.model.AccessConfig;
import io.floci.aws.services.eks.model.BlockStorage;
import io.floci.aws.services.eks.model.CertificateAuthority;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.ClusterIdentity;
import io.floci.aws.services.eks.model.ClusterOidcKey;
import io.floci.aws.services.eks.model.ClusterStatus;
import io.floci.aws.services.eks.model.ComputeConfig;
import io.floci.aws.services.eks.model.ElasticLoadBalancing;
import io.floci.aws.services.eks.model.KubernetesNetworkConfig;
import io.floci.aws.services.eks.model.LogSetup;
import io.floci.aws.services.eks.model.Logging;
import io.floci.aws.services.eks.model.Nodegroup;
import io.floci.aws.services.eks.model.OidcIdentity;
import io.floci.aws.services.eks.model.ResourcesVpcConfig;
import io.floci.aws.services.eks.model.StorageConfig;
import io.floci.aws.testing.HelperShellFixture;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.ThreadStates;
import io.floci.aws.testutil.LogCapture;
import io.floci.core.dns.DnsRecord;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.ContainerExec;
import io.floci.core.docker.DockerHostResolver;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import jakarta.ws.rs.core.Response;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mockito;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.IntPredicate;
import java.util.logging.Level;
import java.util.logging.LogRecord;

import static io.floci.aws.testing.InlineMocks.inlineMock;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EksClusterManagerTest {

    @Test
    void workerWebhookBindsAccountRegionAndClusterIncarnation() {
        Cluster cluster = new Cluster();
        cluster.setName("demo");
        cluster.setAccountId("123456789012");
        cluster.setArn("arn:aws:eks:us-west-2:123456789012:cluster/demo");
        cluster.setCreatedAt(Instant.parse("2026-09-17T00:00:00Z"));
        assertEquals("/_floci/eks/clusters/demo/token-webhook/scope/123456789012"
                + "/us-west-2/2026-09-17T00:00:00Z", EksClusterManager.webhookPath(cluster, "cn-north-1"));
    }

    @Test
    void webhookPathHandlesMissingArnOrCreatedAtGracefully() {
        // Without an ARN the region is the deployment default the caller passes, not us-east-1.
        Cluster cluster = new Cluster();
        cluster.setName("demo");
        cluster.setAccountId("123456789012");
        assertEquals("/_floci/eks/clusters/demo/token-webhook/scope/123456789012"
                + "/cn-north-1/1970-01-01T00:00:00Z", EksClusterManager.webhookPath(cluster, "cn-north-1"));
    }

    // Catches: a new container's token webhook left on the route whose callers keep the compatibility identity, or the
    // authorization webhook scoped otherwise than the token webhook, so it decides on another cluster's entries.
    @Test
    void accessEntryWebhooksShareTheTokenWebhooksScope() {
        Cluster cluster = new Cluster();
        cluster.setName("demo");
        cluster.setAccountId("123456789012");
        cluster.setArn("arn:aws:eks:us-west-2:123456789012:cluster/demo");
        cluster.setCreatedAt(Instant.parse("2026-09-17T00:00:00Z"));
        String scope = "/scope/123456789012/us-west-2/2026-09-17T00:00:00Z";
        assertEquals("/_floci/eks/clusters/demo/token-webhook" + scope + "/access-entries",
                EksClusterManager.accessEntriesWebhookPath(cluster, "cn-north-1"));
        assertEquals("/_floci/eks/clusters/demo/authorization-webhook" + scope,
                EksClusterManager.authorizationWebhookPath(cluster, "cn-north-1"));
    }

    @Test
    void webhookPathBindsAuthenticationToOneCluster() {
        assertEquals("/_floci/eks/clusters/demo/token-webhook", EksClusterManager.webhookPath("demo"));
    }

    @Test
    void webhookKubeconfigEmbedsServerUrl() {
        String url = "http://host.docker.internal:4566/_floci/eks/clusters/demo/token-webhook";
        String yaml = EksClusterManager.buildWebhookKubeconfig(url);

        assertTrue(yaml.contains("kind: Config"), "should be a kubeconfig");
        assertTrue(yaml.contains("server: " + url), "should point the webhook at Floci");
        assertTrue(yaml.contains("current-context: floci-token-webhook"),
                "should select the webhook context");
    }

    @Test
    void webhookKubeconfigUsesContainerNetworkAddress() {
        String url = "http://172.18.0.5:4566/_floci/eks/clusters/demo/token-webhook";
        String yaml = EksClusterManager.buildWebhookKubeconfig(url);
        assertTrue(yaml.contains("server: " + url));
    }

    @Test
    void hostModeAlwaysReturnsHostReachableEndpoint() {
        assertEquals("https://localhost:6500",
                EksClusterManager.resolvePublicEndpoint(true, "host", "floci-eks-demo", "localhost", 6500));
        assertEquals("https://localhost:6500",
                EksClusterManager.resolvePublicEndpoint(false, "host", "floci-eks-demo", "localhost", 6500));
    }

    @Test
    void hostModeAdvertisesAnIpv4EndpointHostAsIs() {
        assertEquals("https://192.168.8.24:6500",
                EksClusterManager.resolvePublicEndpoint(false, "host", "floci-eks-demo", "192.168.8.24", 6500));
    }

    @Test
    void hostModeBracketsAnIpv6EndpointHost() {
        assertEquals("https://[fd00::24]:6500",
                EksClusterManager.resolvePublicEndpoint(false, "host", "floci-eks-demo", "fd00::24", 6500));
    }

    @Test
    void endpointHostAcceptsHostnamesAndIpAddresses() {
        assertEquals("localhost", EksClusterManager.endpointHostFrom(Optional.empty()));
        assertEquals("localhost", EksClusterManager.endpointHostFrom(Optional.of("  ")));
        assertEquals("aws.example.test", EksClusterManager.endpointHostFrom(Optional.of(" aws.example.test ")));
        assertEquals("192.168.8.24", EksClusterManager.endpointHostFrom(Optional.of("192.168.8.24")));
        assertEquals("fd00::24", EksClusterManager.endpointHostFrom(Optional.of("fd00::24")));
        assertEquals("fd00::24", EksClusterManager.endpointHostFrom(Optional.of("[fd00::24]")));
        assertEquals("localhost", EksClusterManager.endpointHostFrom(Optional.of("LOCALHOST")));
        assertEquals("a".repeat(63) + ".test", EksClusterManager.endpointHostFrom(Optional.of("a".repeat(63) + ".test")));
        assertEquals("aws-1.example.test", EksClusterManager.endpointHostFrom(Optional.of("AWS-1.Example.Test")));
    }

    @Test
    void endpointHostRejectsAUrlOrAPort() {
        for (String value : List.of("https://aws.example.test", "aws.example.test:443", "aws.example.test/eks",
                "aws example.test", "[fd00::24]:6443", "a.example.test,b.example.test", "[fd00::24", "fd00::24%eth0",
                "user@aws.example.test", "aws.example.test?x", "aws.example.test#x", "-aws.example.test", "[[::1]]",
                "999.1.1.1", "1.2.3", "my_host", "a".repeat(64) + ".example.test",
                ("a".repeat(60) + ".").repeat(5) + "test")) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> EksClusterManager.endpointHostFrom(Optional.of(value)), value);
            assertTrue(e.getMessage().contains("floci.services.eks.endpoint-host"), e.getMessage());
        }
    }

    @Test
    void hostModeAdvertisesTheConfiguredEndpointHost() {
        assertEquals("https://aws.example.test:6500",
                EksClusterManager.resolvePublicEndpoint(false, "host", "floci-eks-demo", "aws.example.test", 6500));
    }

    @Test
    void networkModeReturnsContainerDnsOnlyInContainer() {
        assertEquals("https://floci-eks-demo:6443",
                EksClusterManager.resolvePublicEndpoint(true, "network", "floci-eks-demo", "localhost", 6500));
        // Native mode has no usable container DNS name — falls back to the host endpoint.
        assertEquals("https://localhost:6500",
                EksClusterManager.resolvePublicEndpoint(false, "network", "floci-eks-demo", "localhost", 6500));
    }

    @Test
    void endpointModeIsCaseInsensitiveAndDefaultsToHost() {
        assertEquals("https://floci-eks-demo:6443",
                EksClusterManager.resolvePublicEndpoint(true, "NETWORK", "floci-eks-demo", "localhost", 6500));
        // Unknown / unset modes behave as host.
        assertEquals("https://localhost:6500",
                EksClusterManager.resolvePublicEndpoint(true, "bogus", "floci-eks-demo", "localhost", 6500));
    }

    @Test
    void registriesYamlMirrorsEveryRegionHostnameAndThePathStyleForm() {
        String yaml = EksClusterManager.buildRegistriesYaml(
                "000000000000", AwsRegions.advertised("aws"), 4566, "http://floci:4566");

        assertTrue(yaml.startsWith("mirrors:\n"));
        for (String region : AwsRegions.advertised("aws")) {
            assertTrue(yaml.contains("\"000000000000.dkr.ecr." + region + ".localhost:4566\":"),
                    "should mirror the " + region + " hostname");
            assertTrue(yaml.contains("\"000000000000.dkr.ecr." + region + ".amazonaws.com\":"),
                    "should mirror the account's " + region + " registry host as AWS names it");
        }
        assertTrue(yaml.contains("\"localhost:4566\":"), "should mirror the path-style form");
        assertFalse(yaml.contains("\"*\""), "must not catch-all public registries");
        long endpoints = yaml.lines().filter(l -> l.contains("- \"http://floci:4566\"")).count();
        assertEquals(2L * AwsRegions.advertised("aws").size() + 1, endpoints,
                "every mirror should point at Floci's in-network data plane");
    }

    @Test
    void registriesYamlUsesTheActualRegistryPortAndEndpoint() {
        String yaml = EksClusterManager.buildRegistriesYaml(
                "111122223333", List.of("eu-central-1"), 4566, "http://floci:4566");

        assertTrue(yaml.contains("\"111122223333.dkr.ecr.eu-central-1.localhost:4566\":"));
        assertTrue(yaml.contains("\"localhost:4566\":"));
        assertTrue(yaml.contains("- \"http://floci:4566\""));
    }

    @Test
    void registriesYamlTlsAliasesPreserveLoopbackMirrorsAndInternalHttpEndpoint() {
        String endpoint = "http://host.docker.internal:4577";
        String yaml = EksClusterManager.buildRegistriesYaml(
                "111122223333", AwsRegions.advertised("aws"), 4577, endpoint, true);

        for (String region : AwsRegions.advertised("aws")) {
            assertTrue(yaml.contains("\"111122223333.dkr.ecr." + region + ".localhost:4577\":"));
            assertTrue(yaml.contains("\"111122223333.dkr.ecr." + region + ".localhost.floci.io:4577\":"));
            assertTrue(yaml.contains("\"111122223333.dkr.ecr." + region + ".amazonaws.com\":"));
        }
        assertTrue(yaml.contains("\"localhost:4577\":"));
        assertTrue(yaml.contains("\"localhost.floci.io:4577\":"));
        assertFalse(yaml.contains("*"), "mirrors must not intercept unrelated registries");
        assertFalse(yaml.contains("amazonaws.com:"), "the AWS registry host carries no port");
        assertFalse(yaml.contains("docker.io"));
        assertFalse(yaml.contains("ghcr.io"));
        assertFalse(yaml.contains("https://"), "internal pulls still use the HTTP data plane");
        long endpoints = yaml.lines().filter(line -> line.contains("- \"" + endpoint + "\"")).count();
        assertEquals(3L * AwsRegions.advertised("aws").size() + 2, endpoints);
    }

    @Test
    void registriesYamlForACommercialClusterInTheDefaultAccountIsUnchanged() {
        String yaml = EksClusterManager.buildRegistriesYaml(
                EksClusterManager.mirrorAccounts("000000000000", "000000000000"),
                EksClusterManager.mirrorRegions("us-east-1"), 4566, "http://floci:4566", false);

        assertEquals(EksClusterManager.buildRegistriesYaml(
                "000000000000", AwsRegions.advertised("aws"), 4566, "http://floci:4566"), yaml);
    }

    @Test
    void registriesYamlForAChinaClusterMirrorsTheChinaRegions() {
        String yaml = EksClusterManager.buildRegistriesYaml(
                EksClusterManager.mirrorAccounts("000000000000", "000000000000"),
                EksClusterManager.mirrorRegions("cn-north-1"), 4566, "http://floci:4566", false);

        for (String region : AwsRegions.advertised("aws-cn")) {
            assertTrue(yaml.contains("\"000000000000.dkr.ecr." + region + ".localhost:4566\":"), region);
            assertTrue(yaml.contains("\"000000000000.dkr.ecr." + region + ".amazonaws.com.cn\":"), region);
        }
        assertTrue(yaml.contains("\"000000000000.dkr.ecr.cn-north-1.localhost:4566\":"));
        assertFalse(yaml.contains(".us-east-1."));
        assertFalse(yaml.contains(".amazonaws.com\""), "the China regions' registry hosts are under amazonaws.com.cn");
        assertEquals(2L * AwsRegions.advertised("aws-cn").size() + 1,
                yaml.lines().filter(line -> line.contains("- \"http://floci:4566\"")).count());
    }

    @Test
    void registriesYamlForANonDefaultAccountMirrorsBothAccounts() {
        String yaml = EksClusterManager.buildRegistriesYaml(
                EksClusterManager.mirrorAccounts("111122223333", "000000000000"),
                List.of("eu-central-1"), 4566, "http://floci:4566", false);

        // Only these two accounts: another account's registry, such as the ones EKS add-on images come from, stays AWS's.
        assertEquals("""
                mirrors:
                  "111122223333.dkr.ecr.eu-central-1.localhost:4566":
                    endpoint:
                      - "http://floci:4566"
                  "111122223333.dkr.ecr.eu-central-1.amazonaws.com":
                    endpoint:
                      - "http://floci:4566"
                  "000000000000.dkr.ecr.eu-central-1.localhost:4566":
                    endpoint:
                      - "http://floci:4566"
                  "000000000000.dkr.ecr.eu-central-1.amazonaws.com":
                    endpoint:
                      - "http://floci:4566"
                  "localhost:4566":
                    endpoint:
                      - "http://floci:4566"
                """, yaml);
    }

    @Test
    void registriesYamlHasNoTlsAliasesWhenTlsUrisAreDisabled() {
        String yaml = EksClusterManager.buildRegistriesYaml(
                "111122223333", List.of("eu-central-1"), 4566, "http://floci:4566", false);

        assertEquals("""
                mirrors:
                  "111122223333.dkr.ecr.eu-central-1.localhost:4566":
                    endpoint:
                      - "http://floci:4566"
                  "111122223333.dkr.ecr.eu-central-1.amazonaws.com":
                    endpoint:
                      - "http://floci:4566"
                  "localhost:4566":
                    endpoint:
                      - "http://floci:4566"
                """, yaml);
    }

    @Test
    void serverArgsOmitCniFlagsByDefault() {
        List<String> args = EksClusterManager.buildServerArgs(false);

        assertTrue(args.contains("--disable=traefik"));
        assertTrue(args.contains("--disable=local-storage"));
        assertFalse(args.contains("--flannel-backend=none"));
        assertFalse(args.contains("--disable-network-policy"));
        assertFalse(args.contains("--disable-kube-proxy"));
    }

    /**
     * The API server dials kubelets directly, as EKS's does: k3s's agent tunnel only reaches k3s agents, and a node
     * whose own kubelet registers it opens none.
     */
    @Test
    void serverArgsDialKubeletsDirectly() {
        assertTrue(EksClusterManager.buildServerArgs(false).contains("--egress-selector-mode=disabled"));
        assertTrue(EksClusterManager.buildServerArgs(true).contains("--egress-selector-mode=disabled"));
    }

    @Test
    void serverArgsDisableFlannelAndKubeProxyWhenRequested() {
        List<String> args = EksClusterManager.buildServerArgs(true);

        assertTrue(args.contains("--flannel-backend=none"));
        assertTrue(args.contains("--disable-network-policy"));
        assertTrue(args.contains("--disable-kube-proxy"));
        // Base args must still be present: disableCni only adds flags, never replaces them.
        assertTrue(args.contains("--disable=traefik"));
        assertTrue(args.contains("--disable=local-storage"));
        assertTrue(args.contains("--tls-san=localhost"));
    }

    @Test
    void serverArgsRetainLocalStorageWhenDefaultStorageClassEnabled() {
        List<String> args = EksClusterManager.buildServerArgs(false, true, null, null);

        assertTrue(args.contains("--disable=traefik"));
        assertFalse(args.contains("--disable=local-storage"));
        assertTrue(args.contains("--tls-san=localhost"));
    }

    @Test
    void serverArgsDisableLocalStorageWhenDefaultStorageClassDisabled() {
        List<String> args = EksClusterManager.buildServerArgs(false, false, null, null);

        assertTrue(args.contains("--disable=traefik"));
        assertTrue(args.contains("--disable=local-storage"));
        assertTrue(args.contains("--tls-san=localhost"));
    }

    @Test
    void rshareEntrypointIsPosixShCompatible() {
        String script = EksClusterManager.RSHARE_ENTRYPOINT.get(2);

        assertEquals(List.of("sh", "-c"), EksClusterManager.RSHARE_ENTRYPOINT.subList(0, 2));
        assertTrue(script.contains("mount --make-rshared /"));
        assertTrue(script.contains("exec /bin/k3s"));
        assertFalse(script.contains("bash"), "the k3s image has no bash, only busybox sh");
    }

    @Test
    void nodeEntrypointInAUserNamespaceLeavesTheRootCgroupAndSetsTheKubeletGate(@TempDir Path dir) throws Exception {
        int exit = runNodeEntrypoint(dir, "         0       1001          1\n         1     165536      65536\n");

        assertEquals(0, exit, HelperShellFixture.output(dir));
        assertEquals(List.of("server", "--disable=traefik",
                        "--kubelet-arg=feature-gates=KubeletInUserNamespace=true"),
                Files.readAllLines(dir.resolve("k3s-args")), HelperShellFixture.output(dir));
        // The kubelet cannot create kubepods beside processes in the root cgroup, and k3s does not
        // move them itself in a user namespace.
        assertEquals(List.of("1", "7"), Files.readAllLines(dir.resolve("cgroup/init/cgroup.procs")));
        assertEquals("+cpuset +cpu +io +memory +pids\n",
                Files.readString(dir.resolve("cgroup/cgroup.subtree_control")));
    }

    @Test
    void nodeEntrypointOutsideAUserNamespaceOnlyStartsK3s(@TempDir Path dir) throws Exception {
        int exit = runNodeEntrypoint(dir, "         0          0 4294967295\n");

        assertEquals(0, exit, HelperShellFixture.output(dir));
        assertEquals(List.of("server", "--disable=traefik"), Files.readAllLines(dir.resolve("k3s-args")),
                HelperShellFixture.output(dir));
        // On a rootful daemon k3s moves itself out of the root cgroup.
        assertFalse(Files.exists(dir.resolve("cgroup/init")));
        assertFalse(Files.exists(dir.resolve("cgroup/cgroup.subtree_control")));
    }

    /**
     * Runs the node entrypoint as Floci starts it, with {@code uidMap} as the process's uid map, a cgroup v2
     * root holding two processes, a mount that succeeds and a k3s that records its arguments.
     */
    private static int runNodeEntrypoint(Path dir, String uidMap) throws Exception {
        Path cgroup = Files.createDirectory(dir.resolve("cgroup"));
        Files.writeString(cgroup.resolve("cgroup.controllers"), "cpuset cpu io memory pids\n");
        Files.writeString(cgroup.resolve("cgroup.procs"), "1\n7\n");
        Path bin = Files.createDirectory(dir.resolve("bin"));
        // echo is what xargs runs.
        HelperShellFixture.linkHostTools(bin, List.of("grep", "mkdir", "xargs", "echo", "sed"));
        HelperShellFixture.writeTool(bin, "mount", "exit 0\n");
        HelperShellFixture.writeTool(bin, "k3s", "printf '%s\\n' \"$@\" > '" + dir.resolve("k3s-args") + "'\n");
        String script = EksClusterManager.nodeEntrypointScript(
                Files.writeString(dir.resolve("uid_map"), uidMap).toString(), cgroup.toString(),
                bin.resolve("k3s").toString());
        return HelperShellFixture.run(new String[]{"sh", "-c", script, "floci-k3s", "server", "--disable=traefik"},
                dir, Map.of("PATH", bin.toString()));
    }

    @Test
    void rshareEntrypointWarnsOnStderrWhenMountFails() {
        String script = EksClusterManager.RSHARE_ENTRYPOINT.get(2);

        // A failed mount must be surfaced, not silently swallowed, so a later CNI failure
        // is traceable back to this step instead of looking unrelated.
        assertTrue(script.contains("|| echo"));
        assertTrue(script.contains(">&2"));
        assertFalse(script.contains("2>/dev/null"));
    }

    @Test
    void rshareWrappedCmdPreservesServerArgsAfterThePlaceholder() {
        List<String> serverArgs = EksClusterManager.buildServerArgs(true);
        List<String> wrapped = EksClusterManager.buildRshareWrappedCmd(serverArgs);

        // First element is an unused $0 placeholder consumed by sh -c, not part of serverArgs.
        assertEquals(serverArgs, wrapped.subList(1, wrapped.size()));
    }

    @Test
    void startClusterLabelsContainerWithResourceIdentity() {
        EmulatorConfig config = Mockito.mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = Mockito.mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.EksServiceConfig eks = Mockito.mock(EmulatorConfig.EksServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.eks()).thenReturn(eks);
        when(eks.defaultImage()).thenReturn("rancher/k3s:v1.30.0-k3s1");
        when(eks.apiServerBasePort()).thenReturn(6440);
        when(eks.apiServerMaxPort()).thenReturn(6499);
        when(eks.dockerNetwork()).thenReturn(Optional.empty());
        when(eks.disableCni()).thenReturn(false);
        when(eks.iamAuthWebhook()).thenReturn(false);
        when(eks.ecrRegistryMirror()).thenReturn(false);

        ContainerLifecycleManager lifecycleManager = Mockito.mock(ContainerLifecycleManager.class);
        when(lifecycleManager.create(any())).thenReturn("container-id");
        when(lifecycleManager.startCreated(any(), any())).thenReturn(
                new ContainerInfo("container-id", Map.of()));

        ContainerBuilder containerBuilder = Mockito.mock(ContainerBuilder.class);
        ContainerBuilder.Builder builder = Mockito.mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(new ContainerSpec("test-image"));

        RegionResolver regionResolver = Mockito.mock(RegionResolver.class);
        when(regionResolver.getAccountId()).thenReturn("000000000000");
        when(regionResolver.getDefaultRegion()).thenReturn("us-east-1");
        when(regionResolver.buildGlobalArn(anyString(), anyString(), anyString())).thenAnswer(invocation ->
                "arn:aws:" + invocation.getArgument(0) + "::" + invocation.getArgument(1) + ":" + invocation.getArgument(2));

        EksClusterManager manager = EksClusterManagers.create(containerBuilder, lifecycleManager,
                Mockito.mock(ContainerDetector.class), Mockito.mock(PortAllocator.class),
                Mockito.mock(DockerHostResolver.class), Mockito.mock(EcrRegistryManager.class),
                config, regionResolver);

        Cluster cluster = new Cluster();
        cluster.setName("my-cluster");

        manager.startCluster(cluster);

        verify(builder).withLabels(Map.ofEntries(
                Map.entry("io.floci", "aws"),
                Map.entry("io.floci.service", "eks"),
                Map.entry("io.floci.resource-id", "my-cluster"),
                Map.entry("io.floci.account", "000000000000"),
                Map.entry("io.floci.region", "us-east-1"),
                Map.entry("io.floci.eks.node-capacity", "m5.large:unbounded"),
                Map.entry("io.floci.eks.default-storage-class", "false"),
                Map.entry("io.floci.eks.shared-mounts", "true"),
                Map.entry("io.floci.eks.pod-network", "flannel"),
                Map.entry("io.floci.eks.service-lb", "true"),
                Map.entry("io.floci.eks.egress-selector", "disabled")));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void startClusterEmbeddedDnsFlag(boolean embeddedDns) {
        EmulatorConfig config = Mockito.mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS);
        when(config.services().eks().defaultImage()).thenReturn("rancher/k3s:v1.30.0-k3s1");
        when(config.services().eks().embeddedDns()).thenReturn(embeddedDns);

        ContainerLifecycleManager lifecycleManager = Mockito.mock(ContainerLifecycleManager.class, Mockito.RETURNS_DEEP_STUBS);
        when(lifecycleManager.create(any())).thenReturn("container-id");

        ContainerBuilder containerBuilder = Mockito.mock(ContainerBuilder.class);
        ContainerBuilder.Builder builder = Mockito.mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(new ContainerSpec("test-image"));

        EksClusterManager manager = EksClusterManagers.create(containerBuilder, lifecycleManager,
                Mockito.mock(ContainerDetector.class), Mockito.mock(PortAllocator.class),
                Mockito.mock(DockerHostResolver.class), Mockito.mock(EcrRegistryManager.class),
                config, new RegionResolver("us-east-1", "000000000000"));

        Cluster cluster = new Cluster();
        cluster.setName("my-cluster");

        manager.startCluster(cluster);

        if (embeddedDns) {
            verify(builder).withEmbeddedDns();
        } else {
            verify(builder, never()).withEmbeddedDns();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void startClusterSharesTheNodesMountsWhetherOrNotItsCniIsDisabled(boolean disableCni) {
        EmulatorConfig config = Mockito.mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS);
        when(config.services().eks().defaultImage()).thenReturn("rancher/k3s:v1.30.0-k3s1");
        when(config.services().eks().disableCni()).thenReturn(disableCni);

        ContainerLifecycleManager lifecycleManager = Mockito.mock(ContainerLifecycleManager.class, Mockito.RETURNS_DEEP_STUBS);
        when(lifecycleManager.create(any())).thenReturn("container-id");

        ContainerBuilder containerBuilder = Mockito.mock(ContainerBuilder.class);
        ContainerBuilder.Builder builder = Mockito.mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(new ContainerSpec("test-image"));

        EksClusterManager manager = EksClusterManagers.create(containerBuilder, lifecycleManager,
                Mockito.mock(ContainerDetector.class), Mockito.mock(PortAllocator.class),
                Mockito.mock(DockerHostResolver.class), Mockito.mock(EcrRegistryManager.class),
                config, new RegionResolver("us-east-1", "000000000000"));

        Cluster cluster = new Cluster();
        cluster.setName("my-cluster");

        manager.startCluster(cluster);

        // k3s starts behind `mount --make-rshared /`, so a CSI node plugin's Bidirectional mounts
        // work on every node, not only on one whose CNI is replaced.
        verify(builder).withEntrypoint(EksClusterManager.RSHARE_ENTRYPOINT);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> cmdCaptor = ArgumentCaptor.forClass(List.class);
        verify(builder).withCmd(cmdCaptor.capture());
        assertEquals(List.of("floci-k3s", "server"), cmdCaptor.getValue().subList(0, 2));
    }

    /**
     * The manifest installs the CSIDriver as AWS does, and keeps the local-path provisioner, under a name of its own,
     * for the volumes it made before Floci ran the driver.
     */
    @Test
    void theBlockStorageManifestHasTheCsiDriverAndKeepsTheLocalPathProvisionerUnderItsOwnName() {
        EmulatorConfig config = Mockito.mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS);
        when(config.services().eks().blockStorageProvisionerImage()).thenReturn("mirror.test/local-path:v1");
        when(config.services().eks().blockStorageHelperImage()).thenReturn("mirror.test/busybox:v2");
        EksClusterManager manager = EksClusterManagers.create(Mockito.mock(ContainerBuilder.class),
                Mockito.mock(ContainerLifecycleManager.class), Mockito.mock(ContainerDetector.class),
                Mockito.mock(PortAllocator.class), Mockito.mock(DockerHostResolver.class),
                Mockito.mock(EcrRegistryManager.class), config, new RegionResolver("us-east-1", "000000000000"));

        String manifest = manager.blockStorageManifest();

        assertTrue(manifest.contains("image: \"mirror.test/local-path:v1\""), manifest);
        assertTrue(manifest.contains("image: \"mirror.test/busybox:v2\""), manifest);
        assertTrue(manifest.contains("- --provisioner-name\n        - floci.io/auto-mode-local-path\n"), manifest);
        assertTrue(manifest.contains("kind: CSIDriver\nmetadata:\n  name: ebs.csi.eks.amazonaws.com\n"), manifest);
        assertFalse(manifest.contains("%"), manifest);
        assertFalse(manifest.contains("kind: StorageClass"), manifest);
    }

    /**
     * Auto Mode's capabilities are on together; the node carries the compute-type label unless the cluster turned
     * compute on after it was created (createdWithAutoMode false), or for one stored before Floci recorded it (empty).
     */
    @ParameterizedTest
    @CsvSource({"true,", "true,true", "true,false", "false,"})
    void aNodeOfAClusterWithAutoModeLoadBalancingStartsWithoutServiceLb(boolean loadBalancing,
                                                                        Boolean createdWithAutoMode) {
        EmulatorConfig config = Mockito.mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS);
        when(config.services().eks().defaultImage()).thenReturn("rancher/k3s:v1.30.0-k3s1");
        ContainerLifecycleManager lifecycleManager = Mockito.mock(ContainerLifecycleManager.class, Mockito.RETURNS_DEEP_STUBS);
        when(lifecycleManager.create(any())).thenReturn("container-id");
        ContainerBuilder containerBuilder = Mockito.mock(ContainerBuilder.class);
        ContainerBuilder.Builder builder = Mockito.mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(new ContainerSpec("test-image"));
        EksClusterManager manager = EksClusterManagers.create(containerBuilder, lifecycleManager,
                Mockito.mock(ContainerDetector.class), Mockito.mock(PortAllocator.class),
                Mockito.mock(DockerHostResolver.class), Mockito.mock(EcrRegistryManager.class),
                config, new RegionResolver("us-east-1", "000000000000"));
        Cluster cluster = new Cluster();
        cluster.setName("my-cluster");
        KubernetesNetworkConfig network = new KubernetesNetworkConfig();
        network.setElasticLoadBalancing(new ElasticLoadBalancing(loadBalancing));
        cluster.setKubernetesNetworkConfig(network);
        cluster.setComputeConfig(new ComputeConfig(loadBalancing, List.of(), null));
        cluster.setCreatedWithAutoModeCompute(createdWithAutoMode);

        manager.startCluster(cluster);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> cmd = ArgumentCaptor.forClass(List.class);
        verify(builder).withCmd(cmd.capture());
        assertEquals(loadBalancing, cmd.getValue().contains("--disable=servicelb"));
        assertEquals(loadBalancing && !Boolean.FALSE.equals(createdWithAutoMode),
                cmd.getValue().contains("--node-label=" + EksClusterManager.AUTO_COMPUTE_LABEL));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> labels = ArgumentCaptor.forClass(Map.class);
        verify(builder).withLabels(labels.capture());
        assertEquals(String.valueOf(!loadBalancing), labels.getValue().get(EksClusterManager.SERVICE_LB_LABEL));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void startClusterDefaultStorageClassFlag(boolean defaultStorageClass) {
        EmulatorConfig config = Mockito.mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS);
        when(config.services().eks().defaultImage()).thenReturn("rancher/k3s:v1.30.0-k3s1");
        when(config.services().eks().defaultStorageClass()).thenReturn(defaultStorageClass);

        ContainerLifecycleManager lifecycleManager = Mockito.mock(ContainerLifecycleManager.class, Mockito.RETURNS_DEEP_STUBS);
        when(lifecycleManager.create(any())).thenReturn("container-id");

        ContainerBuilder containerBuilder = Mockito.mock(ContainerBuilder.class);
        ContainerBuilder.Builder builder = Mockito.mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(new ContainerSpec("test-image"));

        EksClusterManager manager = EksClusterManagers.create(containerBuilder, lifecycleManager,
                Mockito.mock(ContainerDetector.class), Mockito.mock(PortAllocator.class),
                Mockito.mock(DockerHostResolver.class), Mockito.mock(EcrRegistryManager.class),
                config, new RegionResolver("us-east-1", "000000000000"));

        Cluster cluster = new Cluster();
        cluster.setName("my-cluster");

        manager.startCluster(cluster);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> cmdCaptor = ArgumentCaptor.forClass(List.class);
        verify(builder).withCmd(cmdCaptor.capture());
        List<String> cmd = cmdCaptor.getValue();

        if (defaultStorageClass) {
            assertFalse(cmd.contains("--disable=local-storage"));
        } else {
            assertTrue(cmd.contains("--disable=local-storage"));
        }
    }

    // Container's getters are final, so survivors are built from JSON instead of mocked.
    @Test
    void theVpcPodNetworkEntrypointSetsUpTheNodeBeforeStartingK3s() {
        String script = EksClusterManager.VPC_POD_NETWORK_ENTRYPOINT.get(2);

        assertEquals(List.of("sh", "-c"), EksClusterManager.VPC_POD_NETWORK_ENTRYPOINT.subList(0, 2));
        assertTrue(script.contains("ln -sf /bin/cni /opt/cni/bin/$plugin"), script);
        assertTrue(script.contains("> /etc/cni/net.d/10-floci-vpc.conflist"), script);
        assertTrue(script.contains("ip addr add \"$gateway\" dev cni0"), script);
        assertTrue(script.contains("echo 1 > \"/proc/sys/net/ipv4/conf/$iface/proxy_arp\""), script);
        assertTrue(script.contains("-s \"$prefix\" ! -d \"$FLOCI_VPC_CIDR\" -j MASQUERADE"), script);
        // It ends as every node's entrypoint does, sharing the mounts and starting k3s.
        assertTrue(script.endsWith(EksClusterManager.RSHARE_ENTRYPOINT.get(2)), script);
    }

    @Test
    void thePodCniConfigurationGivesEachPrefixItsOwnGatewayOnTheBridge() {
        // The bridge plugin gives a bridge one subnet's gateway, so the node puts each prefix's on cni0 itself.
        assertEquals("{\"cniVersion\": \"1.0.0\", \"name\": \"floci-vpc\", \"plugins\": [{\"type\": \"bridge\","
                        + " \"bridge\": \"cni0\", \"isGateway\": false, \"ipMasq\": false, \"hairpinMode\": true,"
                        + " \"ipam\": {\"type\": \"host-local\", \"ranges\": [[{\"subnet\": \"10.0.1.224/28\","
                        + " \"gateway\": \"10.0.1.225\"}, {\"subnet\": \"10.0.1.208/28\", \"gateway\": \"10.0.1.209\"}]],"
                        + " \"routes\": [{\"dst\": \"0.0.0.0/0\"}]}}, {\"type\": \"portmap\","
                        + " \"capabilities\": {\"portMappings\": true}}]}",
                EksClusterManager.podCniConfig(List.of("10.0.1.224/28", "10.0.1.208/28")));
    }

    private static Container survivingContainer(String id) {
        return containerFromJson("{\"Id\":\"" + id + "\","
                + "\"Labels\":{\"io.floci.eks.node-capacity\":\"m5.large:unbounded\",\"io.floci.eks.shared-mounts\":\"true\"}}");
    }

    /** A surviving node started on the VPC pod network with {@code prefixes}. */
    private static Container survivingVpcPodNode(String id, String prefixes) {
        return containerFromJson("{\"Id\":\"" + id + "\","
                + "\"Labels\":{\"io.floci.eks.node-capacity\":\"m5.large:unbounded\",\"io.floci.eks.shared-mounts\":\"true\","
                + "\"io.floci.eks.pod-network\":\"vpc:" + prefixes + "\"}}");
    }

    private static Container containerFromJson(String json) {
        try {
            return JacksonConfig.jsonMapper().readValue(json, Container.class);
        } catch (JacksonException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Re-latching persisted clusters after a Floci/Docker restart (#2609), without a Docker daemon. */
    @Nested
    class RestoreCluster {

        private EmulatorConfig config;
        private EmulatorConfig.StorageConfig storage;
        private ContainerLifecycleManager lifecycleManager;
        private PortAllocator portAllocator;
        private DockerClient dockerClient;
        private ContainerBuilder containerBuilder;
        private ContainerBuilder.Builder builder;
        private ContainerDetector containerDetector;
        private EcrRegistryManager registryManager;
        private EksClusterManager manager;

        @BeforeEach
        void setUp() {
            config = Mockito.mock(EmulatorConfig.class);
            EmulatorConfig.ServicesConfig services = Mockito.mock(EmulatorConfig.ServicesConfig.class);
            EmulatorConfig.EksServiceConfig eks = Mockito.mock(EmulatorConfig.EksServiceConfig.class);
            storage = Mockito.mock(EmulatorConfig.StorageConfig.class);
            when(config.services()).thenReturn(services);
            when(config.storage()).thenReturn(storage);
            when(services.eks()).thenReturn(eks);
            when(eks.defaultImage()).thenReturn("rancher/k3s:v1.30.0-k3s1");
            when(eks.apiServerBasePort()).thenReturn(6440);
            when(eks.apiServerMaxPort()).thenReturn(6499);
            when(eks.dockerNetwork()).thenReturn(Optional.empty());
            when(eks.endpointMode()).thenReturn("host");
            when(eks.disableCni()).thenReturn(false);
            when(eks.iamAuthWebhook()).thenReturn(false);
            when(eks.ecrRegistryMirror()).thenReturn(false);

            lifecycleManager = Mockito.mock(ContainerLifecycleManager.class);
            containerBuilder = Mockito.mock(ContainerBuilder.class);
            builder = Mockito.mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
            when(containerBuilder.newContainer(anyString())).thenReturn(builder);
            when(builder.build()).thenReturn(new ContainerSpec("test-image"));
            portAllocator = Mockito.mock(PortAllocator.class);
            dockerClient = Mockito.mock(DockerClient.class, Mockito.RETURNS_DEEP_STUBS);
            when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);

            containerDetector = Mockito.mock(ContainerDetector.class);
            registryManager = Mockito.mock(EcrRegistryManager.class);
            manager = EksClusterManagers.create(containerBuilder, lifecycleManager,
                    containerDetector, portAllocator,
                    Mockito.mock(DockerHostResolver.class), registryManager,
                    config, Mockito.mock(RegionResolver.class));
        }

        private Container survivingContainerOwnedBy(String id, String accountId) {
            return containerFromJson("{\"Id\":\"" + id + "\","
                    + "\"Labels\":{\"io.floci.account\":\"" + accountId + "\","
                    + "\"io.floci.eks.node-capacity\":\"m5.large:unbounded\",\"io.floci.eks.shared-mounts\":\"true\"}}");
        }

        private Cluster cluster() {
            Cluster cluster = new Cluster();
            cluster.setName("demo");
            return cluster;
        }

        private Cluster loadBalancingCluster(boolean loadBalancing) {
            Cluster cluster = cluster();
            KubernetesNetworkConfig network = new KubernetesNetworkConfig();
            network.setElasticLoadBalancing(new ElasticLoadBalancing(loadBalancing));
            cluster.setKubernetesNetworkConfig(network);
            return cluster;
        }

        /** A node whose labels are those every current node has, plus {@code key} set to {@code value} unless null. */
        private Container survivorWithLabel(String id, String key, String value) {
            return containerFromJson("{\"Id\":\"" + id + "\",\"Labels\":{"
                    + "\"io.floci.eks.node-capacity\":\"m5.large:unbounded\",\"io.floci.eks.shared-mounts\":\"true\""
                    + (value == null ? "" : ",\"" + key + "\":\"" + value + "\"") + "}}");
        }

        /**
         * A node from before its API server dialled kubelets directly, of a cluster with Auto Mode compute on, is
         * replaced on its volume: the Auto Mode nodes whose own kubelet registers them can't be reached through
         * k3s's agent tunnel.
         */
        @Test
        void replacesATunnellingSurvivorOfAClusterWithAutoModeCompute() {
            when(lifecycleManager.findByName("floci-eks-demo")).thenReturn(Optional.of(survivorWithLabel("cid-old",
                    EksClusterManager.EGRESS_SELECTOR_LABEL, null)));
            when(lifecycleManager.adopt(eq("cid-old"), eq(List.of(6443)), any()))
                    .thenReturn(new ContainerInfo("cid-old", Map.of(), Map.of(6443, 6440)));
            stubFreshStart("cid-new", 6440);
            // The surviving node's label command answers at once; an exec left silent waits out its 15-second timeout.
            ContainerExecStubs.completeEveryExec(dockerClient, "cid-old", 0L, "", "");

            Cluster cluster = computeCluster(true);
            manager.restoreCluster(cluster);

            assertEquals("cid-new", cluster.getContainerId());
            verify(lifecycleManager, never()).removeVolume(anyString());
        }

        /**
         * A node from before its API server asked the access-entries webhooks, of a cluster whose access entries
         * decide who its callers are, is replaced on its volume, and the new node carries the label: on the old one,
         * every IAM caller of the cluster's account is the legacy cluster-admin identity, whatever its entries say.
         */
        @Test
        void replacesASurvivorThatDoesNotAskTheAccessEntriesWebhooks(@TempDir Path dataPath) {
            accessEntries(true, true);
            // The replacement writes the webhooks' kubeconfigs under the data path.
            when(config.services().eks().dataPath()).thenReturn(dataPath.toString());
            when(lifecycleManager.findByName("floci-eks-demo")).thenReturn(Optional.of(
                    survivorWithLabel("cid-old", EksClusterManager.ACCESS_ENTRIES_WEBHOOK_LABEL, null)));
            when(lifecycleManager.adopt(eq("cid-old"), eq(List.of(6443)), any()))
                    .thenReturn(new ContainerInfo("cid-old", Map.of(), Map.of(6443, 6440)));
            stubFreshStart("cid-new", 6440);

            Cluster cluster = accessEntriesCluster("API_AND_CONFIG_MAP");
            manager.restoreCluster(cluster);

            assertEquals("cid-new", cluster.getContainerId());
            verify(lifecycleManager, never()).removeVolume(anyString());
            verify(builder).withLabels(Map.of("io.floci.eks.access-entries-webhook", "true"));
        }

        /**
         * A node that asks the access-entries webhooks is kept, as is one of a cluster whose access entries don't
         * decide who its callers are: without the token webhook, without IAM enforcement, or in CONFIG_MAP mode.
         */
        @ParameterizedTest(name = "webhook {0}, enforcement {1}, {2}, label {3}")
        @CsvSource(value = {
            "true,  true,  API,        true",
            "false, true,  API,        NULL",
            "true,  false, API,        NULL",
            "true,  true,  CONFIG_MAP, NULL"
        }, nullValues = "NULL")
        void keepsASurvivorThatAsksThemOrWhoseAccessEntriesDoNotDecide(boolean webhook, boolean enforcement,
                                                                       String mode, String label) {
            accessEntries(webhook, enforcement);
            when(lifecycleManager.findByName("floci-eks-demo")).thenReturn(Optional.of(
                    survivorWithLabel("cid-1", EksClusterManager.ACCESS_ENTRIES_WEBHOOK_LABEL, label)));
            when(lifecycleManager.adopt(eq("cid-1"), eq(List.of(6443)), any()))
                    .thenReturn(new ContainerInfo("cid-1", Map.of(), Map.of(6443, 6440)));

            Cluster cluster = accessEntriesCluster(mode);
            manager.restoreCluster(cluster);

            assertEquals("cid-1", cluster.getContainerId());
            verify(lifecycleManager, never()).create(any());
        }

        /**
         * A survivor that doesn't ask the access-entries webhooks is kept while their kubeconfigs can't be written: a
         * replacement would come up without them, and be replaced again at every restore. The put-off is logged.
         */
        @Test
        void keepsASurvivorThatDoesNotAskTheAccessEntriesWebhooksWhileTheyCannotBeWritten(@TempDir Path dir)
                throws IOException {
            accessEntries(true, true);
            // A file where the data path's directory would be: nothing can be written under it.
            Path notADirectory = Files.writeString(dir.resolve("data"), "");
            when(config.services().eks().dataPath()).thenReturn(notADirectory.toString());
            when(lifecycleManager.findByName("floci-eks-demo")).thenReturn(Optional.of(
                    survivorWithLabel("cid-1", EksClusterManager.ACCESS_ENTRIES_WEBHOOK_LABEL, null)));
            when(lifecycleManager.adopt(eq("cid-1"), eq(List.of(6443)), any()))
                    .thenReturn(new ContainerInfo("cid-1", Map.of(), Map.of(6443, 6440)));

            Cluster cluster = accessEntriesCluster("API");
            List<String> warnings = LogCapture.warnings(LogCapture.captureFromThisThread(EksClusterManager.class,
                    () -> manager.restoreCluster(cluster)));

            assertEquals("cid-1", cluster.getContainerId());
            verify(lifecycleManager, never()).create(any());
            assertTrue(warnings.contains("EKS cluster " + cluster.getName() + ": replacing its node for the "
                    + "access-entries webhooks is put off until their kubeconfigs can be written"), warnings.toString());
        }

        private void accessEntries(boolean webhook, boolean enforcement) {
            when(config.services().eks().iamAuthWebhook()).thenReturn(webhook);
            EmulatorConfig.IamServiceConfig iam = Mockito.mock(EmulatorConfig.IamServiceConfig.class);
            when(config.services().iam()).thenReturn(iam);
            when(iam.enforcementEnabled()).thenReturn(enforcement);
        }

        private Cluster accessEntriesCluster(String authenticationMode) {
            Cluster cluster = cluster();
            cluster.setAccessConfig(new AccessConfig(authenticationMode, true));
            return cluster;
        }

        /** A node that dials kubelets directly is kept, as is any node of a cluster without Auto Mode compute. */
        @ParameterizedTest
        @CsvSource(value = {"true,disabled", "false,NULL"}, nullValues = "NULL")
        void keepsASurvivorThatDialsKubeletsDirectlyOrHasNoAutoModeCompute(boolean compute, String egress) {
            when(lifecycleManager.findByName("floci-eks-demo")).thenReturn(Optional.of(survivorWithLabel("cid-1",
                    EksClusterManager.EGRESS_SELECTOR_LABEL, egress)));
            when(lifecycleManager.adopt(eq("cid-1"), eq(List.of(6443)), any()))
                    .thenReturn(new ContainerInfo("cid-1", Map.of(), Map.of(6443, 6440)));
            // The node's label command answers at once; an exec left silent waits out its 15-second timeout.
            ContainerExecStubs.completeEveryExec(dockerClient, "cid-1", 0L, "", "");

            Cluster cluster = computeCluster(compute);
            manager.restoreCluster(cluster);

            assertEquals("cid-1", cluster.getContainerId());
            verify(lifecycleManager, never()).create(any());
        }

        private Cluster computeCluster(boolean compute) {
            Cluster cluster = cluster();
            cluster.setComputeConfig(new ComputeConfig(compute, List.of("general-purpose"),
                    "arn:aws:iam::000000000000:role/auto-node"));
            return cluster;
        }

        /** A node runs ServiceLB unless load balancing is on: one started otherwise is replaced on its volume. */
        @ParameterizedTest
        @CsvSource(value = {"true,NULL", "true,true", "false,false"}, nullValues = "NULL")
        void replacesASurvivorWhoseServiceLbDisagreesWithLoadBalancing(boolean loadBalancing, String serviceLb) {
            when(lifecycleManager.findByName("floci-eks-demo"))
                    .thenReturn(Optional.of(survivorWithLabel("cid-old", EksClusterManager.SERVICE_LB_LABEL,
                            serviceLb)));
            when(lifecycleManager.adopt(eq("cid-old"), eq(List.of(6443)), any()))
                    .thenReturn(new ContainerInfo("cid-old", Map.of(), Map.of(6443, 6440)));
            stubFreshStart("cid-new", 6440);

            Cluster cluster = loadBalancingCluster(loadBalancing);
            manager.restoreCluster(cluster);

            assertEquals("cid-new", cluster.getContainerId());
            verify(lifecycleManager, never()).removeVolume(anyString());
        }

        @ParameterizedTest
        @CsvSource(value = {"true,false", "false,true", "false,NULL"}, nullValues = "NULL")
        void keepsASurvivorWhoseServiceLbAgreesWithLoadBalancing(boolean loadBalancing, String serviceLb) {
            when(lifecycleManager.findByName("floci-eks-demo"))
                    .thenReturn(Optional.of(survivorWithLabel("cid-1", EksClusterManager.SERVICE_LB_LABEL, serviceLb)));
            when(lifecycleManager.adopt(eq("cid-1"), eq(List.of(6443)), any()))
                    .thenReturn(new ContainerInfo("cid-1", Map.of(), Map.of(6443, 6440)));

            Cluster cluster = loadBalancingCluster(loadBalancing);
            manager.restoreCluster(cluster);

            assertEquals("cid-1", cluster.getContainerId());
            verify(lifecycleManager, never()).create(any());
        }

        @ParameterizedTest
        @CsvSource(value = {"false,true", "true,false", "NULL,false"}, nullValues = "NULL")
        void aNodeRunsWithoutServiceLbOnlyWhenItsLabelSaysSo(String serviceLb, boolean without) {
            when(lifecycleManager.findByName("floci-eks-demo"))
                    .thenReturn(Optional.of(survivorWithLabel("cid-1", EksClusterManager.SERVICE_LB_LABEL, serviceLb)));
            Cluster cluster = cluster();
            cluster.setDockerName("floci-eks-demo");

            assertEquals(without, manager.runsWithoutServiceLb(cluster));
        }

        /**
         * The prefixes a running node hands its pods are those its pod network label names, not those the cluster
         * leases: a node started on k3s's network, or for an external CNI, holds its lease but hands out none.
         */
        @Test
        void aNodesRunningPodPrefixesAreThoseOfThePodNetworkItWasStartedWith() {
            Cluster cluster = cluster();
            cluster.setDockerName("floci-eks-demo");
            cluster.setNodePodPrefixes(List.of("10.0.1.240/28", "10.0.1.224/28"));
            when(lifecycleManager.findByName("floci-eks-demo"))
                    .thenReturn(Optional.of(survivingVpcPodNode("cid-1", "10.0.1.240/28,10.0.1.224/28")));

            assertEquals(List.of("10.0.1.240/28", "10.0.1.224/28"), manager.runningPodPrefixes(cluster));

            when(lifecycleManager.findByName("floci-eks-demo")).thenReturn(Optional.of(containerFromJson(
                    "{\"Id\":\"cid-1\",\"Labels\":{\"io.floci.eks.pod-network\":\"flannel\"}}")));
            assertEquals(List.of(), manager.runningPodPrefixes(cluster));

            // Not found, as a failed Docker lookup is too: unknown, not k3s's network.
            when(lifecycleManager.findByName("floci-eks-demo")).thenReturn(Optional.empty());
            assertNull(manager.runningPodPrefixes(cluster));
        }

        private void stubFreshStart(String containerId, int allocatedPort) {
            when(lifecycleManager.create(any())).thenReturn(containerId);
            when(lifecycleManager.startCreated(any(), any()))
                    .thenReturn(new ContainerInfo(containerId, Map.of()));
            when(portAllocator.allocate(6440, 6499)).thenReturn(allocatedPort);
        }

        @Test
        void adoptsASurvivorThroughTheNetworkClustersAreCreatedOn() {
            // k3s starts on the default bridge and is then connected to Floci's network, so the
            // survivor is on both and only the second is reachable from Floci.
            when(containerBuilder.resolveDockerNetwork(Optional.empty())).thenReturn(Optional.of("floci_default"));
            when(lifecycleManager.findByName("floci-eks-demo"))
                    .thenReturn(Optional.of(survivingContainer("cid-1")));
            when(lifecycleManager.adopt("cid-1", List.of(6443), Optional.of("floci_default")))
                    .thenReturn(new ContainerInfo("cid-1", Map.of(), Map.of(6443, 6512)));

            Cluster cluster = cluster();
            manager.restoreCluster(cluster);

            assertEquals("cid-1", cluster.getContainerId());
            verify(lifecycleManager).adopt("cid-1", List.of(6443), Optional.of("floci_default"));
            verify(lifecycleManager, never()).create(any());
        }

        @Test
        void adoptsASurvivorThroughTheConfiguredEksNetwork() {
            when(config.services().eks().dockerNetwork()).thenReturn(Optional.of("eks-net"));
            when(containerBuilder.resolveDockerNetwork(Optional.of("eks-net"))).thenReturn(Optional.of("eks-net"));
            when(lifecycleManager.findByName("floci-eks-demo"))
                    .thenReturn(Optional.of(survivingContainer("cid-1")));
            when(lifecycleManager.adopt("cid-1", List.of(6443), Optional.of("eks-net")))
                    .thenReturn(new ContainerInfo("cid-1", Map.of(), Map.of(6443, 6512)));

            Cluster cluster = cluster();
            manager.restoreCluster(cluster);

            verify(lifecycleManager).adopt("cid-1", List.of(6443), Optional.of("eks-net"));
        }

        /** An adopted node whose container exited without Floci stopping it is adopted again, k3s crashing say. */
        @Test
        void aNodeThatExitedByItselfIsStartedAgain() {
            Ec2Service ec2 = Mockito.mock(Ec2Service.class);
            manager.setEc2Service(ec2);
            Cluster cluster = adoptedNode("cid-1");
            when(lifecycleManager.probeContainer("cid-1")).thenReturn(ContainerLiveness.NOT_RUNNING);

            manager.onNodeContainerExit(cluster, "cid-1", 1);

            verify(lifecycleManager, times(2)).adopt("cid-1", List.of(6443), Optional.empty());
            assertEquals("cid-1", cluster.getContainerId());
            // Its attached volumes' devices are made again in the started container.
            verify(ec2).restoreAttachedVolumesForInstance(anyString(),
                    argThat(node -> "cid-1".equals(node.getDockerContainerId())));
            // Its setup waits for its API server again, and the readiness poller is to finalize it.
            assertTrue(manager.awaitingGuestSetup("cid-1"));
            assertTrue(manager.nodeRestarted(cluster));
            long first = manager.nodeRestart(cluster);
            // Exiting again while the poller finalizes the first restart is a restart of its own, which stays.
            manager.onNodeContainerExit(cluster, "cid-1", 1);
            long second = manager.nodeRestart(cluster);
            assertNotEquals(first, second);
            manager.restartedNodeFinalized(cluster, first);
            assertEquals(second, manager.nodeRestart(cluster));
            manager.restartedNodeFinalized(cluster, second);
            assertFalse(manager.nodeRestarted(cluster));
        }

        /** A node running again by the time its exit is seen, started outside Floci, isn't adopted again. */
        @Test
        void aNodeRunningAgainIsNotAdoptedAgain() {
            Ec2Service ec2 = Mockito.mock(Ec2Service.class);
            manager.setEc2Service(ec2);
            Cluster cluster = adoptedNode("cid-1");
            when(lifecycleManager.probeContainer("cid-1")).thenReturn(ContainerLiveness.RUNNING);

            manager.onNodeContainerExit(cluster, "cid-1", 1);

            verify(lifecycleManager, times(1)).adopt("cid-1", List.of(6443), Optional.empty());
            // Started outside Floci, it still lost its volumes' devices and the setup executed in it.
            verify(ec2).restoreAttachedVolumesForInstance(anyString(),
                    argThat(node -> "cid-1".equals(node.getDockerContainerId())));
            assertTrue(manager.awaitingGuestSetup("cid-1"));
            assertTrue(manager.nodeRestarted(cluster));
            // A cluster deleted meanwhile has nothing left to finalize.
            manager.stopCluster(cluster);
            assertFalse(manager.nodeRestarted(cluster));
        }

        /** The node of a cluster Floci stopped, deleted or replaced, isn't started again; nor one Docker can't see. */
        @Test
        void aNodeFlociStoppedIsNotStartedAgain() {
            Cluster cluster = adoptedNode("cid-1");
            when(lifecycleManager.probeContainer("cid-1")).thenReturn(ContainerLiveness.NOT_RUNNING);
            manager.stopCluster(cluster);

            manager.onNodeContainerExit(cluster, "cid-1", 137);

            verify(lifecycleManager, times(1)).adopt("cid-1", List.of(6443), Optional.empty());
            assertFalse(manager.nodeRestarted(cluster));

            Cluster other = adoptedNode("cid-1");
            when(lifecycleManager.probeContainer("cid-1")).thenReturn(ContainerLiveness.UNKNOWN);
            manager.onNodeContainerExit(other, "cid-1", 1);
            verify(lifecycleManager, times(2)).adopt("cid-1", List.of(6443), Optional.empty());
        }

        /**
         * The node of a cluster that was never ready is made again on fresh data when it exits: its container goes,
         * then the data volume Docker made for it, and a node starts on a new one.
         */
        @Test
        void aNeverReadyClustersExitedNodeIsMadeAgainOnFreshData() {
            Cluster cluster = neverReadyNode(Optional.of(Set.of("another-volume")));
            stubFreshStart("cid-2", 6440);

            assertEquals(EksClusterManager.NodeExitOutcome.RECREATED, exit(cluster, "cid-1"));

            InOrder order = inOrder(lifecycleManager);
            order.verify(lifecycleManager).create(any());
            order.verify(lifecycleManager).removeIfExistsStrict("cid-1");
            order.verify(lifecycleManager).removeVolumeStrict("floci-aws-eks-demo");
            order.verify(lifecycleManager).create(any());
            assertEquals("cid-2", cluster.getContainerId());
            verify(lifecycleManager, never()).adopt(any(), any(), any());
        }

        /**
         * A volume that was there before the cluster, as DeleteCluster keeps one, or that Docker could not be asked
         * about, is kept, and the node starts again on it.
         */
        @ParameterizedTest
        @ValueSource(booleans = {true, false})
        void aDataVolumeNotMadeForTheClusterIsKept(boolean dockerAnswers) {
            Cluster cluster = neverReadyNode(dockerAnswers
                    ? Optional.of(Set.of("floci-aws-eks-demo")) : Optional.empty());
            survives("floci-aws-eks-demo", "cid-1");

            assertEquals(EksClusterManager.NodeExitOutcome.RESTARTED, exit(cluster, "cid-1"));

            verify(lifecycleManager).adopt("cid-1", List.of(6443), Optional.empty());
            verify(lifecycleManager, never()).removeVolumeStrict(any());
            verify(lifecycleManager, times(1)).create(any());
        }

        /** The volume of a cluster that was ready once, or whose certificate authority says so, holds its workloads. */
        @ParameterizedTest
        @ValueSource(booleans = {true, false})
        void aClusterThatWasReadyStartsAgainOnItsData(boolean finalizedHere) {
            Cluster cluster = neverReadyNode(Optional.of(Set.of()));
            if (finalizedHere) {
                manager.finalizeCluster(cluster);
                assertNull(cluster.getCertificateAuthority(), "its kubeconfig could not be read");
            } else {
                cluster.setCertificateAuthority(new CertificateAuthority("ca-data"));
            }
            survives("floci-aws-eks-demo", "cid-1");

            assertEquals(EksClusterManager.NodeExitOutcome.RESTARTED, exit(cluster, "cid-1"));

            verify(lifecycleManager, never()).removeVolumeStrict(any());
        }

        /** Fresh starts count as restarts do: the exit after three of them leaves the node and its volume. */
        @Test
        void aNeverReadyNodeThatKeepsExitingIsLeftStopped() {
            Cluster cluster = neverReadyNode(Optional.of(Set.of()));
            for (int i = 0; i < EksClusterManager.MAX_NODE_RESTARTS; i++) {
                stubFreshStart("again-" + i, 6440);
                assertEquals(EksClusterManager.NodeExitOutcome.RECREATED, exit(cluster, cluster.getContainerId()));
            }

            assertEquals(EksClusterManager.NodeExitOutcome.LEFT_STOPPED, exit(cluster, cluster.getContainerId()));

            verify(lifecycleManager, times(EksClusterManager.MAX_NODE_RESTARTS))
                    .removeVolumeStrict("floci-aws-eks-demo");
            verify(lifecycleManager, times(1 + EksClusterManager.MAX_NODE_RESTARTS)).create(any());
        }

        /** Docker cannot say whether the node runs: nothing is removed, and the cluster does not count as failed. */
        @Test
        void aNodeDockerCannotSeeIsLeftAsItIs() {
            Cluster cluster = neverReadyNode(Optional.of(Set.of()));
            when(lifecycleManager.probeContainer("cid-1")).thenReturn(ContainerLiveness.UNKNOWN);

            assertEquals(EksClusterManager.NodeExitOutcome.IGNORED, exit(cluster, "cid-1"));

            verify(lifecycleManager, never()).removeVolumeStrict(any());
        }

        /** The endpoint names the container's port here, so the host port the cluster holds is kept by itself. */
        @Test
        void aNodeMadeAgainWithANetworkEndpointKeepsItsHostPort() {
            when(containerDetector.isRunningInContainer()).thenReturn(true);
            when(config.services().eks().endpointMode()).thenReturn("network");
            Cluster cluster = neverReadyNode(Optional.of(Set.of()));
            stubFreshStart("cid-2", 6441);
            when(portAllocator.keepIfFree(6440)).thenReturn(OptionalInt.of(6440));

            assertEquals(EksClusterManager.NodeExitOutcome.RECREATED, exit(cluster, "cid-1"));

            assertEquals(6440, cluster.getHostPort());
            verify(portAllocator, times(1)).allocate(6440, 6499);
        }

        /** A volume Docker does not remove leaves the node stopped: no node starts on the data of the first start. */
        @Test
        void aDataVolumeThatCannotBeRemovedLeavesTheNodeStopped() {
            Cluster cluster = neverReadyNode(Optional.of(Set.of()));
            doThrow(new IllegalStateException("in use"))
                    .when(lifecycleManager).removeVolumeStrict("floci-aws-eks-demo");

            assertEquals(EksClusterManager.NodeExitOutcome.LEFT_STOPPED, exit(cluster, "cid-1"));

            verify(lifecycleManager, times(1)).create(any());
        }

        /**
         * A late exit of a cluster deleted and created again under its name touches nothing of the new one, whose
         * volume is the one the deleted cluster left.
         */
        @Test
        void aLateExitOfADeletedClusterLeavesTheNewOneOfItsNameAlone() {
            Cluster deleted = neverReadyNode(Optional.of(Set.of()));
            manager.stopCluster(deleted);
            Cluster createdAgain = started("cid-2", Optional.of(Set.of("floci-aws-eks-demo")));

            assertEquals(EksClusterManager.NodeExitOutcome.IGNORED,
                    manager.restartExitedNode(new EksClusterManager.NodeExit(deleted, "cid-1", 0), createdAgain));
            verify(lifecycleManager, never()).removeIfExistsStrict("cid-2");

            survives("floci-aws-eks-demo", "cid-2");
            assertEquals(EksClusterManager.NodeExitOutcome.RESTARTED, exit(createdAgain, "cid-2"));
            verify(lifecycleManager, never()).removeVolumeStrict(any());
        }

        /** The record read again under the cluster's lock decides: an exit of a node it does not name is ignored. */
        @Test
        void anExitOfANodeTheRecordDoesNotNameTouchesNothing() {
            Cluster cluster = neverReadyNode(Optional.of(Set.of()));
            Cluster stored = cluster();
            stored.setStatus(ClusterStatus.CREATING);
            stored.setContainerId("cid-2");

            assertEquals(EksClusterManager.NodeExitOutcome.IGNORED,
                    manager.restartExitedNode(new EksClusterManager.NodeExit(cluster, "cid-1", 0), stored));

            verify(lifecycleManager, never()).removeIfExistsStrict("cid-1");
            verify(lifecycleManager, never()).removeVolumeStrict(any());
            verify(lifecycleManager, times(1)).create(any());
        }

        /** A cluster started here and not ready yet, whose node has exited, with Docker's volumes before its start. */
        private Cluster neverReadyNode(Optional<Set<String>> volumesBefore) {
            return started("cid-1", volumesBefore);
        }

        private Cluster started(String containerId, Optional<Set<String>> volumesBefore) {
            when(lifecycleManager.tryListVolumeNames()).thenReturn(volumesBefore);
            when(lifecycleManager.probeContainer(any())).thenReturn(ContainerLiveness.NOT_RUNNING);
            stubFreshStart(containerId, 6440);
            Cluster cluster = cluster();
            cluster.setStatus(ClusterStatus.CREATING);
            manager.startCluster(cluster);
            return cluster;
        }

        /** Docker has the container {@code name}, which is adopted. */
        private void survives(String name, String containerId) {
            when(lifecycleManager.findByName(name))
                    .thenReturn(Optional.of(survivingContainer(containerId)));
            when(lifecycleManager.adopt(containerId, List.of(6443), Optional.empty()))
                    .thenReturn(new ContainerInfo(containerId, Map.of(), Map.of(6443, 6512)));
        }

        private EksClusterManager.NodeExitOutcome exit(Cluster cluster, String containerId) {
            return manager.restartExitedNode(new EksClusterManager.NodeExit(cluster, containerId, 0), cluster);
        }

        /** A node Floci let go of, as at a shutdown that leaves it running, isn't started again when it exits. */
        @Test
        void aDetachedNodeIsNotStartedAgain() {
            Cluster cluster = adoptedNode("cid-1");
            when(lifecycleManager.probeContainer("cid-1")).thenReturn(ContainerLiveness.NOT_RUNNING);
            manager.detachCluster(cluster);

            manager.onNodeContainerExit(cluster, "cid-1", 0);

            verify(lifecycleManager, times(1)).adopt("cid-1", List.of(6443), Optional.empty());
            assertFalse(manager.nodeRestarted(cluster));
        }

        /** A cluster made again under a deleted one's name doesn't inherit the deleted one's restarts. */
        @Test
        void aClusterMadeAgainUnderTheNameHasItsOwnRestarts() {
            Cluster cluster = adoptedNode("cid-1");
            when(lifecycleManager.probeContainer("cid-1")).thenReturn(ContainerLiveness.NOT_RUNNING);
            for (int i = 0; i <= EksClusterManager.MAX_NODE_RESTARTS; i++) {
                manager.onNodeContainerExit(cluster, "cid-1", 1);
            }
            manager.stopCluster(cluster);

            // Its own node container, which is started again on its first exit.
            Cluster again = adoptedNode("cid-2");
            when(lifecycleManager.probeContainer("cid-2")).thenReturn(ContainerLiveness.NOT_RUNNING);
            manager.onNodeContainerExit(again, "cid-2", 1);

            verify(lifecycleManager, times(1 + EksClusterManager.MAX_NODE_RESTARTS))
                    .adopt("cid-1", List.of(6443), Optional.empty());
            verify(lifecycleManager, times(2)).adopt("cid-2", List.of(6443), Optional.empty());
        }

        /** A node that keeps exiting is started again three times within ten minutes, then left stopped. */
        @Test
        void aNodeThatKeepsExitingIsLeftStoppedAfterThreeRestarts() {
            Cluster cluster = adoptedNode("cid-1");
            when(lifecycleManager.probeContainer("cid-1")).thenReturn(ContainerLiveness.NOT_RUNNING);

            for (int i = 0; i < 5; i++) {
                manager.onNodeContainerExit(cluster, "cid-1", 1);
            }

            verify(lifecycleManager, times(1 + EksClusterManager.MAX_NODE_RESTARTS))
                    .adopt("cid-1", List.of(6443), Optional.empty());
        }

        private Cluster adoptedNode(String containerId) {
            survives("floci-eks-demo", containerId);
            Cluster cluster = cluster();
            manager.restoreCluster(cluster);
            // Its setup ran once its API server answered, as a restart's adoption has it run.
            manager.setUpGuest(cluster);
            assertFalse(manager.awaitingGuestSetup(containerId));
            return cluster;
        }

        @Test
        void adoptsASurvivingContainerAndKeepsItsPublishedPort() {
            when(lifecycleManager.findByName("floci-eks-demo"))
                    .thenReturn(Optional.of(survivingContainer("cid-1")));
            // adopt() starts a stopped container — the Docker-reboot case from #2609.
            when(lifecycleManager.adopt("cid-1", List.of(6443), Optional.empty()))
                    .thenReturn(new ContainerInfo("cid-1", Map.of(), Map.of(6443, 6512)));

            Cluster cluster = cluster();
            manager.restoreCluster(cluster);

            assertEquals("cid-1", cluster.getContainerId());
            assertEquals(6512, cluster.getHostPort());
            assertEquals("https://localhost:6512", cluster.getEndpoint());
            assertEquals("https://localhost:6512", cluster.getInternalEndpoint());
            // The port Docker already holds must not be handed out to another cluster.
            verify(portAllocator).markReserved(6512);
            verify(lifecycleManager, never()).create(any());
        }

        /** A Floci restart sets the Pod Identity forward up again on the adopted node, as it was before. */
        @Test
        void adoptingASurvivorSetsUpItsPodIdentityForwardAgain() {
            when(lifecycleManager.findByName("floci-eks-demo"))
                    .thenReturn(Optional.of(survivingContainer("cid-1")));
            when(lifecycleManager.adopt("cid-1", List.of(6443), Optional.empty()))
                    .thenReturn(new ContainerInfo("cid-1", Map.of(), Map.of(6443, 6512)));
            EksClusterManager spyManager = Mockito.spy(manager);

            Cluster cluster = cluster();
            spyManager.restoreCluster(cluster);
            spyManager.setUpGuest(cluster);

            verify(spyManager).configurePodIdentityForward(cluster, "cid-1");
        }

        @Test
        void restoreClusterPreservesPreUpgradeLocalStorageWhenContainerSurvives() {
            when(lifecycleManager.findByName("floci-eks-demo"))
                    .thenReturn(Optional.of(survivingContainer("cid-pre-upgrade")));
            when(lifecycleManager.adopt("cid-pre-upgrade", List.of(6443), Optional.empty()))
                    .thenReturn(new ContainerInfo("cid-pre-upgrade", Map.of(), Map.of(6443, 6512)));

            Cluster cluster = cluster();
            manager.restoreCluster(cluster);

            assertEquals(Boolean.TRUE, cluster.getDefaultStorageClass());
        }

        @Test
        void restoreClusterPreservesDefaultStorageClassLabelFromSurvivingContainer() {
            Container container = containerFromJson("{\"Id\":\"cid-new\","
                    + "\"Labels\":{\"io.floci.eks.node-capacity\":\"m5.large:unbounded\",\"io.floci.eks.shared-mounts\":\"true\","
                    + "\"io.floci.eks.default-storage-class\":\"false\"}}");
            when(lifecycleManager.findByName("floci-eks-demo"))
                    .thenReturn(Optional.of(container));
            when(lifecycleManager.adopt("cid-new", List.of(6443), Optional.empty()))
                    .thenReturn(new ContainerInfo("cid-new", Map.of(), Map.of(6443, 6512)));

            Cluster cluster = cluster();
            manager.restoreCluster(cluster);

            assertEquals(Boolean.FALSE, cluster.getDefaultStorageClass());
        }

        @Test
        void replacesASurvivorLeftOnANetworkFlociNoLongerUses() {
            when(containerDetector.isRunningInContainer()).thenReturn(true);
            restoreSurvivorOn("\"bridge\":{\"IPAddress\":\"172.17.0.3\"}");
            stubFreshStart("cid-new", 6440);

            Cluster cluster = cluster();
            manager.restoreCluster(cluster);

            assertEquals("cid-new", cluster.getContainerId());
            verify(dockerClient).stopContainerCmd("cid-old");
        }

        @Test
        void keepsASurvivorOnTheNetworkFlociUsesBesideTheDefaultBridge() {
            when(containerDetector.isRunningInContainer()).thenReturn(true);
            restoreSurvivorOn("\"bridge\":{\"IPAddress\":\"172.17.0.3\"},"
                    + "\"floci_default\":{\"IPAddress\":\"172.18.0.4\"}");

            Cluster cluster = cluster();
            manager.restoreCluster(cluster);

            assertEquals("cid-old", cluster.getContainerId());
            verify(lifecycleManager, never()).create(any());
        }

        @Test
        void keepsASurvivorThatReportsNoNetworks() {
            when(containerDetector.isRunningInContainer()).thenReturn(true);
            restoreSurvivorOn("");

            Cluster cluster = cluster();
            manager.restoreCluster(cluster);

            assertEquals("cid-old", cluster.getContainerId());
            verify(lifecycleManager, never()).create(any());
        }

        @Test
        void keepsASurvivorOnAnotherNetworkWhenFlociRunsOnTheHost() {
            restoreSurvivorOn("\"bridge\":{\"IPAddress\":\"172.17.0.3\"}");

            Cluster cluster = cluster();
            manager.restoreCluster(cluster);

            assertEquals("cid-old", cluster.getContainerId());
            verify(lifecycleManager, never()).create(any());
        }

        private void restoreSurvivorOn(String networks) {
            when(containerBuilder.resolveDockerNetwork(Optional.empty())).thenReturn(Optional.of("floci_default"));
            when(lifecycleManager.findByName("floci-eks-demo")).thenReturn(Optional.of(containerFromJson(
                    "{\"Id\":\"cid-old\",\"Labels\":{\"io.floci.eks.node-capacity\":\"m5.large:unbounded\",\"io.floci.eks.shared-mounts\":\"true\"},"
                            + "\"NetworkSettings\":{\"Networks\":{" + networks + "}}}")));
            when(lifecycleManager.adopt(eq("cid-old"), eq(List.of(6443)), any()))
                    .thenReturn(new ContainerInfo("cid-old", Map.of(), Map.of(6443, 6440)));
        }

        @Test
        void replacesASurvivorStartedBeforeItsMountsWereShared() {
            // Created by an earlier Floci: no shared-mounts label, so its node's mounts are private.
            when(lifecycleManager.findByName("floci-eks-demo")).thenReturn(Optional.of(containerFromJson(
                    "{\"Id\":\"cid-old\",\"Labels\":{\"io.floci.eks.node-capacity\":\"m5.large:unbounded\"}}")));
            when(lifecycleManager.adopt(eq("cid-old"), eq(List.of(6443)), any()))
                    .thenReturn(new ContainerInfo("cid-old", Map.of(), Map.of(6443, 6440)));
            stubFreshStart("cid-new", 6440);

            Cluster cluster = cluster();
            manager.restoreCluster(cluster);

            assertEquals("cid-new", cluster.getContainerId());
            verify(dockerClient).stopContainerCmd("cid-old");
            // The replacement is started behind the entrypoint that shares the node's mounts.
            verify(containerBuilder.newContainer("rancher/k3s:v1.30.0-k3s1")).withEntrypoint(EksClusterManager.RSHARE_ENTRYPOINT);
        }

        @Test
        void replacesASurvivorStartedWithAnotherRegistryMirrorAndLabelsItsReplacement(@TempDir Path dataPath) {
            Cluster cluster = mirroredCluster(dataPath);
            String older = EksClusterManager.buildRegistriesYaml("000000000000", List.of("us-east-1"), 4566,
                    "http://floci:4566");
            restoreSurvivorWithMirror(EksClusterManager.registryMirrorLabel(older));
            stubFreshStart("cid-new", 6440);

            manager.restoreCluster(cluster);

            assertEquals("cid-new", cluster.getContainerId());
            @SuppressWarnings("unchecked")
            ArgumentCaptor<Map<String, String>> labels = ArgumentCaptor.forClass(Map.class);
            verify(builder).withLabels(labels.capture());
            assertEquals(EksClusterManager.registryMirrorLabel(manager.registriesYaml(cluster)),
                    labels.getValue().get("io.floci.eks.registry-mirror"));
        }

        @Test
        void keepsASurvivorStartedWithTheRegistryMirrorFlociGivesItNow(@TempDir Path dataPath) {
            Cluster cluster = mirroredCluster(dataPath);
            restoreSurvivorWithMirror(EksClusterManager.registryMirrorLabel(manager.registriesYaml(cluster)));

            manager.restoreCluster(cluster);

            assertEquals("cid-old", cluster.getContainerId());
            verify(lifecycleManager, never()).create(any());
        }

        /** The cluster, with the registry mirror on and ECR enabled. */
        private Cluster mirroredCluster(Path dataPath) {
            EmulatorConfig.EcrServiceConfig ecr = Mockito.mock(EmulatorConfig.EcrServiceConfig.class);
            when(config.services().ecr()).thenReturn(ecr);
            when(ecr.enabled()).thenReturn(true);
            when(config.services().eks().ecrRegistryMirror()).thenReturn(true);
            when(config.services().eks().dataPath()).thenReturn(dataPath.toString());
            when(config.port()).thenReturn(4566);
            when(registryManager.advertisedPort()).thenReturn(4566);
            Cluster cluster = cluster();
            cluster.setAccountId("000000000000");
            cluster.setArn("arn:aws:eks:us-east-1:000000000000:cluster/demo");
            cluster.setDockerName("floci-eks-demo");
            return cluster;
        }

        private void restoreSurvivorWithMirror(String mirrorLabel) {
            when(lifecycleManager.findByName("floci-eks-demo")).thenReturn(Optional.of(containerFromJson(
                    "{\"Id\":\"cid-old\",\"Labels\":{\"io.floci.eks.node-capacity\":\"m5.large:unbounded\","
                            + "\"io.floci.eks.shared-mounts\":\"true\",\"io.floci.eks.registry-mirror\":\""
                            + mirrorLabel + "\"}}")));
            when(lifecycleManager.adopt(eq("cid-old"), eq(List.of(6443)), any()))
                    .thenReturn(new ContainerInfo("cid-old", Map.of(), Map.of(6443, 6440)));
        }

        @Test
        void recreatesASurvivorWhoseCertificateLacksTheEndpointHost() {
            when(config.services().eks().endpointHost()).thenReturn(Optional.of("aws.example.test"));
            when(lifecycleManager.findByName("floci-eks-demo"))
                    .thenReturn(Optional.of(survivingContainer("cid-old")));
            when(lifecycleManager.adopt(eq("cid-old"), eq(List.of(6443)), any()))
                    .thenReturn(new ContainerInfo("cid-old", Map.of(), Map.of(6443, 6440)));
            stubFreshStart("cid-new", 6440);

            Cluster cluster = cluster();
            manager.restoreCluster(cluster);

            assertEquals("cid-new", cluster.getContainerId());
            assertEquals("https://aws.example.test:6440", cluster.getEndpoint());
            verify(dockerClient).stopContainerCmd("cid-old");
        }

        @Test
        void adoptsASurvivorCreatedForTheConfiguredEndpointHost() {
            when(config.services().eks().endpointHost()).thenReturn(Optional.of("aws.example.test"));
            when(lifecycleManager.findByName("floci-eks-demo")).thenReturn(Optional.of(containerFromJson(
                    "{\"Id\":\"cid-1\",\"Labels\":{\"io.floci.eks.node-capacity\":\"m5.large:unbounded\",\"io.floci.eks.shared-mounts\":\"true\","
                            + "\"io.floci.eks.endpoint-host\":\"aws.example.test\"}}")));
            when(lifecycleManager.adopt(eq("cid-1"), eq(List.of(6443)), any()))
                    .thenReturn(new ContainerInfo("cid-1", Map.of(), Map.of(6443, 6512)));

            Cluster cluster = cluster();
            manager.restoreCluster(cluster);

            assertEquals("cid-1", cluster.getContainerId());
            assertEquals("https://aws.example.test:6512", cluster.getEndpoint());
            verify(lifecycleManager, never()).create(any());
        }

        @Test
        void recreatesASurvivorCreatedForAnotherEndpointHostWhenTheHostIsUnset() {
            when(lifecycleManager.findByName("floci-eks-demo")).thenReturn(Optional.of(containerFromJson(
                    "{\"Id\":\"cid-old\",\"Labels\":{\"io.floci.eks.node-capacity\":\"m5.large:unbounded\",\"io.floci.eks.shared-mounts\":\"true\","
                            + "\"io.floci.eks.endpoint-host\":\"aws.example.test\"}}")));
            when(lifecycleManager.adopt(eq("cid-old"), eq(List.of(6443)), any()))
                    .thenReturn(new ContainerInfo("cid-old", Map.of(), Map.of(6443, 6440)));
            stubFreshStart("cid-new", 6440);

            Cluster cluster = cluster();
            manager.restoreCluster(cluster);

            assertEquals("cid-new", cluster.getContainerId());
            assertEquals("https://localhost:6440", cluster.getEndpoint());
        }

        @Test
        void aFailedReplacementKeepsAdvertisingTheHostTheOldCertificateCarries() {
            when(config.services().eks().endpointHost()).thenReturn(Optional.of("aws.example.test"));
            when(lifecycleManager.findByName("floci-eks-demo"))
                    .thenReturn(Optional.of(survivingContainer("cid-old")));
            when(lifecycleManager.adopt(eq("cid-old"), eq(List.of(6443)), any()))
                    .thenReturn(new ContainerInfo("cid-old", Map.of(), Map.of(6443, 6440)));
            when(lifecycleManager.create(any())).thenReturn("cid-new");
            when(lifecycleManager.startCreated(any(), any()))
                    .thenThrow(new RuntimeException("replacement failed"));

            Cluster cluster = cluster();
            manager.restoreCluster(cluster);

            assertEquals("cid-old", cluster.getContainerId());
            assertEquals("https://localhost:6440", cluster.getEndpoint());
        }

        @Test
        void replacesASurvivorMadeForTheEndpointHostWhenItsCapacityChanged() {
            when(config.services().eks().endpointHost()).thenReturn(Optional.of("aws.example.test"));
            when(lifecycleManager.findByName("floci-eks-demo")).thenReturn(Optional.of(containerFromJson(
                    "{\"Id\":\"cid-old\",\"Labels\":{\"io.floci.eks.node-capacity\":\"t3.small:unbounded\","
                            + "\"io.floci.eks.endpoint-host\":\"aws.example.test\"}}")));
            when(lifecycleManager.adopt(eq("cid-old"), eq(List.of(6443)), any()))
                    .thenReturn(new ContainerInfo("cid-old", Map.of(), Map.of(6443, 6440)));
            stubFreshStart("cid-new", 6440);

            Cluster cluster = cluster();
            manager.restoreCluster(cluster);

            assertEquals("cid-new", cluster.getContainerId());
            assertEquals("https://aws.example.test:6440", cluster.getEndpoint());
        }

        @Test
        void configuringTheSizingTypeReplacesASurvivorKeepingItsVolume() {
            when(config.services().eks().nodeInstanceType()).thenReturn(Optional.of("t2.2xlarge"));
            when(lifecycleManager.findByName("floci-eks-demo")).thenReturn(Optional.of(survivingContainer("cid-old")));
            when(lifecycleManager.adopt(eq("cid-old"), eq(List.of(6443)), any()))
                    .thenReturn(new ContainerInfo("cid-old", Map.of(), Map.of(6443, 6440)));
            stubFreshStart("cid-new", 6440);

            Cluster cluster = cluster();
            manager.restoreCluster(cluster);

            assertEquals("cid-new", cluster.getContainerId());
            verify(lifecycleManager, never()).removeVolume(anyString());
        }

        @Test
        void aSurvivorSizedFromTheConfiguredTypeIsKept() {
            when(config.services().eks().nodeInstanceType()).thenReturn(Optional.of("t2.2xlarge"));
            when(lifecycleManager.findByName("floci-eks-demo")).thenReturn(Optional.of(containerFromJson(
                    "{\"Id\":\"cid-1\",\"Labels\":{\"io.floci.eks.node-capacity\":\"m5.large@t2.2xlarge:unbounded\","
                    + "\"io.floci.eks.shared-mounts\":\"true\"}}")));
            when(lifecycleManager.adopt(eq("cid-1"), eq(List.of(6443)), any()))
                    .thenReturn(new ContainerInfo("cid-1", Map.of(), Map.of(6443, 6440)));

            Cluster cluster = cluster();
            manager.restoreCluster(cluster);

            assertEquals("cid-1", cluster.getContainerId());
            verify(lifecycleManager, never()).create(any());
        }

        @Test
        void networkModeIgnoresTheEndpointHost() {
            when(containerDetector.isRunningInContainer()).thenReturn(true);
            when(config.services().eks().endpointMode()).thenReturn("network");
            when(config.services().eks().endpointHost()).thenReturn(Optional.of("aws.example.test"));
            when(lifecycleManager.findByName("floci-eks-demo")).thenReturn(Optional.of(containerFromJson(
                    "{\"Id\":\"cid-1\",\"Labels\":{\"io.floci.eks.node-capacity\":\"m5.large:unbounded\",\"io.floci.eks.shared-mounts\":\"true\"}}")));
            when(lifecycleManager.adopt(eq("cid-1"), eq(List.of(6443)), any()))
                    .thenReturn(new ContainerInfo("cid-1", Map.of(), Map.of(6443, 6512)));

            Cluster cluster = cluster();
            manager.restoreCluster(cluster);

            assertEquals("cid-1", cluster.getContainerId());
            verify(lifecycleManager, never()).create(any());
        }

        @Test
        void recreatesAnOldSurvivorWithoutCapacityLimits() {
            when(lifecycleManager.findByName("floci-eks-demo"))
                    .thenReturn(Optional.of(containerFromJson("{\"Id\":\"cid-old\"}")));
            when(lifecycleManager.adopt("cid-old", List.of(6443), Optional.empty()))
                    .thenReturn(new ContainerInfo("cid-old", Map.of(), Map.of(6443, 6440)));
            stubFreshStart("cid-new", 6440);

            Cluster cluster = cluster();
            manager.restoreCluster(cluster);

            assertEquals("cid-new", cluster.getContainerId());
            verify(lifecycleManager).create(any());
            verify(portAllocator, never()).allocate(6440, 6499);
            verify(dockerClient).stopContainerCmd("cid-old");
        }

        @ParameterizedTest
        @ValueSource(booleans = {false, true})
        void restoresOldSurvivorWhenCapacityReplacementFails(boolean firstCleanupFails) {
            when(lifecycleManager.findByName("floci-eks-demo"))
                    .thenReturn(Optional.of(containerFromJson("{\"Id\":\"cid-old\"}")));
            when(lifecycleManager.adopt("cid-old", List.of(6443), Optional.empty()))
                    .thenReturn(new ContainerInfo("cid-old", Map.of(), Map.of(6443, 6440)));
            when(lifecycleManager.create(any())).thenReturn("cid-new");
            RuntimeException startup = new RuntimeException("replacement failed");
            RuntimeException cleanup = new IllegalStateException("temporary removal failure");
            when(lifecycleManager.startCreated(any(), any())).thenThrow(startup);
            if (firstCleanupFails) {
                Mockito.doThrow(cleanup).doNothing().when(lifecycleManager)
                        .removeIfExistsStrict("floci-eks-demo", true);
            }

            Cluster cluster = cluster();
            manager.restoreCluster(cluster);

            assertEquals("cid-old", cluster.getContainerId());
            assertEquals(6440, cluster.getHostPort());
            InOrder order = Mockito.inOrder(lifecycleManager, dockerClient);
            order.verify(lifecycleManager).removeIfExists("floci-eks-demo");
            order.verify(lifecycleManager).startCreated(any(), any());
            order.verify(lifecycleManager, Mockito.times(2)).removeIfExistsStrict("floci-eks-demo", true);
            order.verify(dockerClient).renameContainerCmd("cid-old");
            verify(lifecycleManager).removeIfExists("floci-eks-demo");
            assertEquals(firstCleanupFails ? 1 : 0, startup.getSuppressed().length);
            if (firstCleanupFails) {
                assertEquals(cleanup, startup.getSuppressed()[0]);
            }
            verify(dockerClient).stopContainerCmd("cid-old");
            verify(portAllocator, never()).allocate(6440, 6499);
        }

        /** UpdateClusterConfig's load balancing change: a node whose ServiceLB disagrees is replaced in place. */
        @ParameterizedTest
        @CsvSource({"true,true", "false,false"})
        void aNodeWhoseServiceLbDisagreesWithLoadBalancingIsReplacedKeepingItsEndpoint(boolean loadBalancing,
                                                                                      String serviceLb) {
            when(lifecycleManager.findByName("floci-eks-demo"))
                    .thenReturn(Optional.of(survivorWithLabel("cid-old", EksClusterManager.SERVICE_LB_LABEL,
                            serviceLb)));
            when(lifecycleManager.create(any())).thenReturn("cid-new");
            when(lifecycleManager.startCreated(any(), any())).thenReturn(new ContainerInfo("cid-new", Map.of()));
            Cluster cluster = loadBalancingCluster(loadBalancing);
            cluster.setDockerName("floci-eks-demo");
            cluster.setContainerId("cid-old");
            cluster.setHostPort(6441);

            assertTrue(manager.replaceNodeForServiceLb(cluster));

            assertEquals("cid-new", cluster.getContainerId());
            assertEquals("https://localhost:6441", cluster.getEndpoint());
            verify(dockerClient).stopContainerCmd("cid-old");
            verify(lifecycleManager, never()).removeVolume(anyString());
        }

        @ParameterizedTest
        @CsvSource({"true,false", "false,true"})
        void aNodeWhoseServiceLbAgreesWithLoadBalancingIsKept(boolean loadBalancing, String serviceLb) {
            when(lifecycleManager.findByName("floci-eks-demo"))
                    .thenReturn(Optional.of(survivorWithLabel("cid-1", EksClusterManager.SERVICE_LB_LABEL, serviceLb)));
            Cluster cluster = loadBalancingCluster(loadBalancing);
            cluster.setDockerName("floci-eks-demo");
            cluster.setContainerId("cid-1");

            assertTrue(manager.replaceNodeForServiceLb(cluster));

            assertEquals("cid-1", cluster.getContainerId());
            verify(lifecycleManager, never()).create(any());
        }

        @Test
        void firstNodeGroupReplacementKeepsTheClusterEndpoint() {
            when(lifecycleManager.create(any())).thenReturn("cid-new");
            when(lifecycleManager.startCreated(any(), any()))
                    .thenReturn(new ContainerInfo("cid-new", Map.of()));
            Cluster cluster = cluster();
            cluster.setDockerName("floci-eks-demo");
            cluster.setContainerId("cid-old");
            cluster.setHostPort(6441);
            cluster.setNodeInstanceType("t3.medium");

            assertTrue(manager.restartForNodeCapacity(cluster, "m5.large"));

            assertEquals("cid-new", cluster.getContainerId());
            assertEquals(6441, cluster.getHostPort());
            assertEquals("https://localhost:6441", cluster.getEndpoint());
            verify(portAllocator, never()).allocate(6440, 6499);
            verify(portAllocator, never()).release(6441);
            verify(dockerClient).stopContainerCmd("cid-old");
            verify(lifecycleManager, Mockito.times(2))
                    .removeIfExistsStrict("floci-aws-eks-capacity-backup.demo", true);
        }

        @Test
        void deletingAClusterHandsItsApiServerPortBackForTheNextCluster() {
            stubFreshStart("cid-1", 6441);
            Cluster cluster = cluster();
            manager.startCluster(cluster);

            manager.stopCluster(cluster);

            verify(portAllocator).release(6441);
        }

        @Test
        void deletingAClusterWhoseContainerDockerCouldNotRemoveKeepsItsPortReserved() {
            stubFreshStart("cid-1", 6441);
            Mockito.doThrow(new IllegalStateException("Failed to remove container cid-1"))
                    .when(lifecycleManager).stopAndRemoveStrict("cid-1", null, 5, true);
            Cluster cluster = cluster();
            manager.startCluster(cluster);

            assertThrows(IllegalStateException.class, () -> manager.stopCluster(cluster));

            verify(portAllocator, never()).release(6441);
        }

        @Test
        void retryingADeleteAfterContainerRemovalFailedHandsThePortBack() {
            stubFreshStart("cid-1", 6441);
            Mockito.doThrow(new IllegalStateException("Failed to remove container cid-1")).doNothing()
                    .when(lifecycleManager).stopAndRemoveStrict("cid-1", null, 5, true);
            Cluster cluster = cluster();
            manager.startCluster(cluster);

            assertThrows(IllegalStateException.class, () -> manager.stopCluster(cluster));
            manager.stopCluster(cluster);

            verify(portAllocator, Mockito.times(1)).release(6441);
        }

        @Test
        void retryingADeleteAfterBackupCleanupFailedHandsThePortBackOnlyOnce() {
            Cluster cluster = cluster();
            cluster.setDockerName("floci-eks-demo");
            cluster.setContainerId("cid-1");
            cluster.setHostPort(6441);
            Mockito.doThrow(new IllegalStateException("Docker cleanup failed")).doNothing()
                    .when(lifecycleManager).removeIfExistsStrict("floci-aws-eks-capacity-backup.demo", true);

            assertThrows(IllegalStateException.class, () -> manager.stopCluster(cluster));
            manager.stopCluster(cluster);

            verify(portAllocator, Mockito.times(1)).release(6441);
        }

        @Test
        void aClusterWhoseContainerCannotBeCreatedHandsItsPortBackExactlyOnce() {
            when(portAllocator.allocate(6440, 6499)).thenReturn(6441);
            when(lifecycleManager.create(any())).thenThrow(new IllegalStateException("Docker unreachable"));
            Cluster cluster = cluster();

            assertThrows(IllegalStateException.class, () -> manager.startCluster(cluster));
            assertEquals(0, cluster.getHostPort());
            manager.stopCluster(cluster);

            verify(portAllocator, Mockito.times(1)).release(6441);
        }

        @Test
        void capacityBackupDoesNotCollideWithAnotherClusterName() {
            when(lifecycleManager.create(any())).thenReturn("cid-new");
            when(lifecycleManager.startCreated(any(), any()))
                    .thenReturn(new ContainerInfo("cid-new", Map.of()));
            Cluster cluster = cluster();
            cluster.setName("foo");
            cluster.setDockerName("floci-eks-foo");
            cluster.setContainerId("cid-foo");
            cluster.setHostPort(6441);
            cluster.setNodeInstanceType("t3.medium");
            Cluster other = cluster();
            other.setName("foo-capacity-backup");
            other.setDockerName("floci-eks-foo-capacity-backup");
            other.setContainerId("cid-other");

            assertTrue(manager.restartForNodeCapacity(cluster, "m5.large"));
            manager.stopCluster(cluster);

            assertTrue(other.getName().matches(EksService.CLUSTER_NAME_REGEX));
            assertFalse("foo.capacity-backup".matches(EksService.CLUSTER_NAME_REGEX));
            assertEquals("floci-eks-foo-capacity-backup", manager.clusterResourceName(other));
            verify(lifecycleManager, Mockito.times(3))
                    .removeIfExistsStrict("floci-aws-eks-capacity-backup.foo", true);
            verify(lifecycleManager, never()).removeIfExistsStrict(other.getDockerName(), true);
            verify(lifecycleManager, never()).stopAndRemoveStrict("cid-other", null, 5, true);
        }

        @ParameterizedTest
        @ValueSource(strings = {"floci-eks-", "floci-aws-eks-"})
        void deletingNumericClusterDoesNotRemoveAnotherAccountsCluster(String prefix) {
            when(config.defaultAccountId()).thenReturn("000000000000");
            Cluster cluster = cluster();
            cluster.setAccountId("000000000000");
            cluster.setName("999999999999");
            cluster.setDockerName(prefix + cluster.getName());
            cluster.setContainerId("cid-numeric");
            String otherClusterName = "capacity-backup";
            String otherDockerName = prefix + "999999999999." + otherClusterName;

            assertTrue(cluster.getName().matches(EksService.CLUSTER_NAME_REGEX));
            assertTrue(otherClusterName.matches(EksService.CLUSTER_NAME_REGEX));

            manager.stopCluster(cluster);

            verify(lifecycleManager).stopAndRemoveStrict("cid-numeric", null, 5, true);
            verify(lifecycleManager).removeIfExistsStrict("floci-aws-eks-capacity-backup.999999999999", true);
            verify(lifecycleManager, never()).removeIfExistsStrict(otherDockerName, true);
        }

        @ParameterizedTest
        @ValueSource(strings = {"floci-eks-", "floci-aws-eks-"})
        void replacingNumericClusterDoesNotRemoveAnotherAccountsCluster(String prefix) {
            when(config.defaultAccountId()).thenReturn("000000000000");
            stubFreshStart("cid-new", 6441);
            Cluster cluster = cluster();
            cluster.setAccountId("000000000000");
            cluster.setName("999999999999");
            cluster.setDockerName(prefix + cluster.getName());
            cluster.setContainerId("cid-numeric");
            cluster.setHostPort(6441);
            cluster.setNodeInstanceType("t3.medium");
            String otherDockerName = prefix + "999999999999.capacity-backup";

            assertTrue(manager.restartForNodeCapacity(cluster, "m5.large"));

            assertEquals("cid-new", cluster.getContainerId());
            verify(lifecycleManager, Mockito.times(2))
                    .removeIfExistsStrict("floci-aws-eks-capacity-backup.999999999999", true);
            verify(dockerClient.renameContainerCmd("cid-numeric"))
                    .withName("floci-aws-eks-capacity-backup.999999999999");
            verify(lifecycleManager, never()).removeIfExistsStrict(otherDockerName, true);
            verify(dockerClient.renameContainerCmd("cid-numeric"), never()).withName(otherDockerName);
        }

        @ParameterizedTest
        @ValueSource(strings = {"000000000000", "111111111111", "999999999999"})
        void capacityBackupsRespectAccountAndResourceNamespace(String accountId) {
            when(config.defaultAccountId()).thenReturn("000000000000");
            EmulatorConfig.DockerConfig docker = Mockito.mock(EmulatorConfig.DockerConfig.class);
            when(config.docker()).thenReturn(docker);
            when(docker.resourceNamespace()).thenReturn(Optional.of("isolated"));
            Cluster cluster = cluster();
            cluster.setAccountId(accountId);
            cluster.setName("demo");
            cluster.setDockerName(manager.clusterResourceName(cluster));
            cluster.setContainerId("cid-node");
            String qualifiedName = accountId.equals("000000000000")
                    ? cluster.getName() : accountId + "." + cluster.getName();

            manager.stopCluster(cluster);

            verify(lifecycleManager).removeIfExistsStrict(
                    "floci-aws-isolated-eks-capacity-backup." + qualifiedName, true);
            verify(lifecycleManager, never()).removeIfExistsStrict(cluster.getDockerName() + ".capacity-backup", true);
            assertEquals("floci-aws-isolated-eks-" + qualifiedName, cluster.getDockerName());
        }

        @Test
        void failedFirstNodeGroupReplacementRestoresPreviousContainerAndType() {
            when(lifecycleManager.create(any())).thenReturn("cid-new");
            when(lifecycleManager.startCreated(any(), any()))
                    .thenThrow(new IllegalStateException("replacement failed"));
            when(lifecycleManager.adopt("cid-old", List.of(6443), Optional.empty()))
                    .thenReturn(new ContainerInfo("cid-old", Map.of(), Map.of(6443, 6441)));
            Cluster cluster = cluster();
            cluster.setDockerName("floci-eks-demo");
            cluster.setContainerId("cid-old");
            cluster.setHostPort(6441);
            cluster.setNodeInstanceType("t3.medium");

            assertFalse(manager.restartForNodeCapacity(cluster, "m5.large"));

            assertEquals("m5.large", cluster.getNodeInstanceType());
            assertEquals("cid-old", cluster.getContainerId());
            assertEquals(6441, cluster.getHostPort());
            assertEquals("https://localhost:6441", cluster.getEndpoint());
            verify(portAllocator, never()).allocate(6440, 6499);
            verify(portAllocator, never()).release(6441);
            verify(lifecycleManager, never()).removeVolume(anyString());
        }

        @Test
        void backupCleanupFailureKeepsTheNewNodeRunning() {
            when(lifecycleManager.findByName("floci-eks-demo"))
                    .thenReturn(Optional.of(containerFromJson("{\"Id\":\"cid-old\"}")));
            when(lifecycleManager.adopt("cid-old", List.of(6443), Optional.empty()))
                    .thenReturn(new ContainerInfo("cid-old", Map.of(), Map.of(6443, 6440)));
            stubFreshStart("cid-new", 6440);
            Mockito.doNothing().doThrow(new IllegalStateException("Docker cleanup failed"))
                    .when(lifecycleManager).removeIfExistsStrict("floci-aws-eks-capacity-backup.demo", true);

            Cluster cluster = cluster();
            manager.restoreCluster(cluster);

            assertEquals("cid-new", cluster.getContainerId());
            verify(lifecycleManager, Mockito.times(1)).adopt("cid-old", List.of(6443), Optional.empty());
            verify(lifecycleManager, never()).removeIfExistsStrict("floci-eks-demo", true);
        }

        @Test
        void recreatesTheContainerWhenNoneSurvives() {
            when(lifecycleManager.findByName("floci-eks-demo")).thenReturn(Optional.empty());
            stubFreshStart("cid-new", 6440);

            Cluster cluster = cluster();
            manager.restoreCluster(cluster);

            assertEquals("cid-new", cluster.getContainerId());
            assertEquals(6440, cluster.getHostPort());
            verify(lifecycleManager).create(any());
            verify(lifecycleManager, never()).adopt(anyString(), any(), any());
        }

        @Test
        void recreatesWhenTheSurvivingContainerPublishesNoPort() {
            when(lifecycleManager.findByName("floci-eks-demo"))
                    .thenReturn(Optional.of(survivingContainer("cid-1")));
            when(lifecycleManager.adopt("cid-1", List.of(6443), Optional.empty()))
                    .thenReturn(new ContainerInfo("cid-1", Map.of()));
            stubFreshStart("cid-new", 6440);

            Cluster cluster = cluster();
            manager.restoreCluster(cluster);

            assertEquals("cid-new", cluster.getContainerId());
            verify(portAllocator, never()).markReserved(6440);
        }

        @Test
        void recreatesWhenAdoptionFails() {
            when(lifecycleManager.findByName("floci-eks-demo"))
                    .thenReturn(Optional.of(survivingContainer("cid-1")));
            when(lifecycleManager.adopt(anyString(), any(), any())).thenThrow(new RuntimeException("broken"));
            stubFreshStart("cid-new", 6440);

            Cluster cluster = cluster();
            manager.restoreCluster(cluster);

            assertEquals("cid-new", cluster.getContainerId());
            // startCluster removes the broken survivor before reusing its name.
            verify(lifecycleManager).removeIfExists("floci-eks-demo");
        }

        @Test
        void recreatingAMissingContainerKeepsTheApiServerPortTheEndpointNames() {
            when(lifecycleManager.findByName("floci-eks-demo")).thenReturn(Optional.empty());
            stubFreshStart("cid-new", 6440);
            when(portAllocator.allocateIfFree(6453)).thenReturn(OptionalInt.of(6453));
            Cluster cluster = cluster();
            cluster.setEndpoint("https://localhost:6453");

            manager.restoreCluster(cluster);

            assertEquals("cid-new", cluster.getContainerId());
            assertEquals(6453, cluster.getHostPort());
            assertEquals("https://localhost:6453", cluster.getEndpoint());
            verify(builder).withPortBinding(6443, 6453);
            verify(portAllocator, never()).allocate(6440, 6499);
        }

        @Test
        void recreatingASurvivorThatPublishesNoPortKeepsTheApiServerPortTheEndpointNames() {
            when(lifecycleManager.findByName("floci-eks-demo"))
                    .thenReturn(Optional.of(survivingContainer("cid-1")));
            when(lifecycleManager.adopt("cid-1", List.of(6443), Optional.empty()))
                    .thenReturn(new ContainerInfo("cid-1", Map.of()));
            stubFreshStart("cid-new", 6440);
            when(portAllocator.allocateIfFree(6457)).thenReturn(OptionalInt.of(6457));
            Cluster cluster = cluster();
            cluster.setEndpoint("https://localhost:6457");

            manager.restoreCluster(cluster);

            assertEquals("cid-new", cluster.getContainerId());
            assertEquals("https://localhost:6457", cluster.getEndpoint());
            verify(builder).withPortBinding(6443, 6457);
            verify(portAllocator, never()).allocate(6440, 6499);
        }

        /**
         * A survivor that can't be adopted may still publish the port the endpoint names. It is removed before the
         * port is asked for, so the new container takes that port and the endpoint stays.
         */
        @Test
        void recreatingASurvivorThatCannotBeAdoptedRemovesItBeforeTakingTheEndpointsPort() {
            when(lifecycleManager.findByName("floci-eks-demo"))
                    .thenReturn(Optional.of(survivingContainer("cid-1")));
            when(lifecycleManager.adopt("cid-1", List.of(6443), Optional.empty()))
                    .thenThrow(new RuntimeException("the survivor did not start"));
            stubFreshStart("cid-new", 6440);
            when(portAllocator.allocateIfFree(6457)).thenReturn(OptionalInt.of(6457));
            Cluster cluster = cluster();
            cluster.setEndpoint("https://localhost:6457");

            manager.restoreCluster(cluster);

            InOrder order = inOrder(lifecycleManager, portAllocator);
            order.verify(lifecycleManager).removeIfExistsStrict("floci-eks-demo");
            order.verify(portAllocator).allocateIfFree(6457);
            assertEquals("cid-new", cluster.getContainerId());
            assertEquals("https://localhost:6457", cluster.getEndpoint());
            verify(portAllocator, never()).allocate(6440, 6499);
        }

        /**
         * A node this process recreates, as one restarted after it exited by itself whose survivor can't be adopted,
         * still holds the endpoint's port from its adoption: it keeps it, rather than finding it taken by its own
         * cluster, without ever releasing it for another to take.
         */
        @Test
        void recreatingANodeThisProcessAdoptedKeepsTheApiServerPortItHolds() {
            when(lifecycleManager.findByName("floci-eks-demo"))
                    .thenReturn(Optional.of(survivingContainer("cid-1")));
            when(lifecycleManager.adopt("cid-1", List.of(6443), Optional.empty()))
                    .thenThrow(new RuntimeException("the survivor did not start"));
            stubFreshStart("cid-new", 6440);
            // The allocator refuses the port to anyone else, as this process reserved it for the cluster.
            when(portAllocator.allocateIfFree(6457)).thenReturn(OptionalInt.empty());
            when(portAllocator.keepIfFree(6457)).thenReturn(OptionalInt.of(6457));
            Cluster cluster = cluster();
            cluster.setEndpoint("https://localhost:6457");
            cluster.setHostPort(6457);

            manager.restoreCluster(cluster);

            assertEquals("cid-new", cluster.getContainerId());
            assertEquals(6457, cluster.getHostPort());
            assertEquals("https://localhost:6457", cluster.getEndpoint());
            verify(builder).withPortBinding(6443, 6457);
            verify(portAllocator, never()).allocate(6440, 6499);
            // Kept in one step, never released for another cluster to take.
            verify(portAllocator, never()).release(6457);
        }

        @Test
        void recreatingAMissingContainerMovesToAFreePortWhenTheEndpointPortIsTaken() {
            when(lifecycleManager.findByName("floci-eks-demo")).thenReturn(Optional.empty());
            stubFreshStart("cid-new", 6440);
            when(portAllocator.allocateIfFree(6457)).thenReturn(OptionalInt.empty());
            Cluster cluster = cluster();
            cluster.setEndpoint("https://localhost:6457");

            List<LogRecord> logs = LogCapture.capture(EksClusterManager.class, () -> manager.restoreCluster(cluster));

            assertEquals(6440, cluster.getHostPort());
            assertEquals("https://localhost:6440", cluster.getEndpoint());
            verify(builder).withPortBinding(6443, 6440);
            verify(portAllocator).allocate(6440, 6499);
            String warning = "API server port 6457 of EKS cluster demo is taken; moving the cluster to another port "
                    + "changes its endpoint";
            // Compared by severity, not identity: JBoss LogManager has its own Level constants.
            List<String> warnings = logs.stream()
                    .filter(record -> record.getLevel().intValue() >= Level.WARNING.intValue())
                    .map(LogCapture::formatted)
                    .toList();
            assertTrue(warnings.contains(warning), String.valueOf(warnings));
        }

        /**
         * A network-mode endpoint names the container's own API server port, 6443, which says nothing
         * about the host port the container had, so it is not asked for even inside the range.
         */
        @Test
        void recreatingAMissingContainerInNetworkModeDoesNotAskForTheEndpointsContainerPort() {
            when(containerDetector.isRunningInContainer()).thenReturn(true);
            when(config.services().eks().endpointMode()).thenReturn("network");
            when(lifecycleManager.findByName("floci-eks-demo")).thenReturn(Optional.empty());
            stubFreshStart("cid-new", 6440);
            Cluster cluster = cluster();
            cluster.setEndpoint("https://floci-eks-demo:6443");

            manager.restoreCluster(cluster);

            assertEquals(6440, cluster.getHostPort());
            assertEquals("https://" + cluster.getDockerName() + ":6443", cluster.getEndpoint());
            verify(builder).withPortBinding(6443, 6440);
            verify(portAllocator, never()).allocateIfFree(6443);
        }

        @Test
        void recreatingAMissingContainerIgnoresAnEndpointPortOutsideTheConfiguredRange() {
            when(lifecycleManager.findByName("floci-eks-demo")).thenReturn(Optional.empty());
            stubFreshStart("cid-new", 6440);
            Cluster cluster = cluster();
            cluster.setEndpoint("https://localhost:6512");

            manager.restoreCluster(cluster);

            assertEquals(6440, cluster.getHostPort());
            assertEquals("https://localhost:6440", cluster.getEndpoint());
            verify(portAllocator, never()).allocateIfFree(6512);
        }

        @Test
        void stopClusterRetainsTheDataVolumeInPersistentStorageMode() {
            when(storage.mode()).thenReturn("hybrid");
            when(storage.pruneVolumesOnDelete()).thenReturn(false);

            Cluster cluster = cluster();
            cluster.setContainerId("cid-1");
            manager.stopCluster(cluster);

            verify(lifecycleManager).stopAndRemoveStrict("cid-1", null, 5, true);
            // The volume must survive so restoreCluster can bring the workloads back.
            verify(lifecycleManager, never()).removeVolume(anyString());
        }

        @Test
        void backupCleanupFailureDoesNotLeaveTheLiveNodeRunning() {
            Cluster cluster = cluster();
            cluster.setDockerName("floci-eks-demo");
            cluster.setContainerId("cid-new");
            Mockito.doThrow(new IllegalStateException("Docker cleanup failed"))
                    .when(lifecycleManager).removeIfExistsStrict("floci-aws-eks-capacity-backup.demo", true);

            assertThrows(IllegalStateException.class, () -> manager.stopCluster(cluster));

            verify(lifecycleManager).stopAndRemoveStrict("cid-new", null, 5, true);
            verify(lifecycleManager, never()).removeVolume(anyString());
        }

        @Test
        void stopClusterRemovesTheDataVolumeInMemoryStorageMode() {
            when(storage.mode()).thenReturn("memory");

            Cluster cluster = cluster();
            cluster.setContainerId("cid-1");
            manager.stopCluster(cluster);

            verify(lifecycleManager).stopAndRemoveStrict("cid-1", null, 5, true);
            verify(lifecycleManager).removeVolume("floci-aws-eks-demo");
        }

        @Test
        void nonDefaultAccountClustersGetAccountQualifiedDockerNames() {
            // Cluster names are unique only per account: an unqualified name would cross-bind two
            // accounts' same-named clusters to one container and data volume.
            when(config.defaultAccountId()).thenReturn("000000000000");
            when(lifecycleManager.findByName("floci-eks-demo")).thenReturn(Optional.empty());
            when(lifecycleManager.findByName("floci-eks-999999999999.demo"))
                    .thenReturn(Optional.of(survivingContainer("cid-9")));
            when(lifecycleManager.adopt("cid-9", List.of(6443), Optional.empty()))
                    .thenReturn(new ContainerInfo("cid-9", Map.of(), Map.of(6443, 6520)));

            Cluster cluster = cluster();
            cluster.setAccountId("999999999999");
            manager.restoreCluster(cluster);

            assertEquals("cid-9", cluster.getContainerId());
            assertEquals("floci-eks-999999999999.demo", cluster.getDockerName());
        }

        @Test
        void defaultAccountClustersKeepTheHistoricalUnqualifiedName() {
            when(config.defaultAccountId()).thenReturn("000000000000");

            Cluster cluster = cluster();
            cluster.setAccountId("000000000000");

            assertEquals("floci-aws-eks-demo", manager.clusterResourceName(cluster));
        }

        @Test
        void regionQualifiedClustersLeadWithTheirRegion() {
            // Cluster names are unique only per Region (#7966): two Regions' same-named clusters
            // must not share a container and data volume.
            when(config.defaultAccountId()).thenReturn("000000000000");

            Cluster defaultAccount = cluster();
            defaultAccount.setAccountId("000000000000");
            defaultAccount.setDockerNameRegion("eu-west-1");
            Cluster otherAccount = cluster();
            otherAccount.setAccountId("999999999999");
            otherAccount.setDockerNameRegion("eu-west-1");

            assertEquals("floci-aws-eks-eu-west-1.demo", manager.clusterResourceName(defaultAccount));
            assertEquals("floci-aws-eks-eu-west-1.999999999999.demo", manager.clusterResourceName(otherAccount));
        }

        @Test
        void aRegionQualifiedClusterNeverClaimsTheUnqualifiedContainer() {
            // The unqualified container may belong to the same-named cluster in another Region,
            // created before Region qualification.
            when(config.defaultAccountId()).thenReturn("000000000000");
            when(lifecycleManager.findByName("floci-aws-eks-eu-west-1.demo"))
                    .thenReturn(Optional.of(survivingContainer("cid-eu")));
            when(lifecycleManager.adopt("cid-eu", List.of(6443), Optional.empty()))
                    .thenReturn(new ContainerInfo("cid-eu", Map.of(), Map.of(6443, 6521)));

            Cluster cluster = cluster();
            cluster.setAccountId("000000000000");
            cluster.setDockerNameRegion("eu-west-1");
            manager.restoreCluster(cluster);

            assertEquals("cid-eu", cluster.getContainerId());
            assertEquals("floci-aws-eks-eu-west-1.demo", cluster.getDockerName());
            verify(lifecycleManager, never()).findByName("floci-aws-eks-demo");
            verify(lifecycleManager, never()).findByName("floci-eks-demo");
        }

        @Test
        void legacyNamedContainerIsKeptWhenItsAccountLabelMatchesTheOwner() {
            // A non-default-account cluster created before account-qualified naming left its
            // container (and mounted data volume) under floci-eks-<name>. Restoration must keep
            // that name — recreating under the qualified name would orphan the workloads.
            when(config.defaultAccountId()).thenReturn("000000000000");
            when(lifecycleManager.findByName("floci-eks-demo"))
                    .thenReturn(Optional.of(survivingContainerOwnedBy("cid-legacy", "999999999999")));
            when(lifecycleManager.adopt("cid-legacy", List.of(6443), Optional.empty()))
                    .thenReturn(new ContainerInfo("cid-legacy", Map.of(), Map.of(6443, 6512)));

            Cluster cluster = cluster();
            cluster.setAccountId("999999999999");
            manager.restoreCluster(cluster);

            assertEquals("cid-legacy", cluster.getContainerId());
            assertEquals("floci-eks-demo", cluster.getDockerName());
            verify(lifecycleManager, never()).create(any());
        }

        @Test
        void legacyNamedContainerOfAnotherAccountIsNeverClaimed() {
            // The legacy container belongs to whoever's label it carries. A different account's
            // restored cluster must start fresh under its qualified name, leaving the survivor
            // (and its data) untouched.
            when(config.defaultAccountId()).thenReturn("000000000000");
            when(lifecycleManager.findByName("floci-eks-demo"))
                    .thenReturn(Optional.of(survivingContainerOwnedBy("cid-other", "111111111111")));
            when(lifecycleManager.findByName("floci-eks-999999999999.demo")).thenReturn(Optional.empty());
            stubFreshStart("cid-new", 6440);

            Cluster cluster = cluster();
            cluster.setAccountId("999999999999");
            manager.restoreCluster(cluster);

            assertEquals("floci-aws-eks-999999999999.demo", cluster.getDockerName());
            assertEquals("cid-new", cluster.getContainerId());
            verify(lifecycleManager, never()).adopt(anyString(), any(), any());
            verify(lifecycleManager, never()).removeIfExists("floci-eks-demo");
        }

        @Test
        void legacyNamedContainerWithoutAnOwnerLabelIsNeverClaimed() {
            // No label means no verifiable owner — adopting on a guess could hand another
            // account's workloads over. The cluster starts fresh under its qualified name and
            // the unclaimed survivor is only reported.
            when(config.defaultAccountId()).thenReturn("000000000000");
            when(lifecycleManager.findByName("floci-eks-demo"))
                    .thenReturn(Optional.of(survivingContainer("cid-unlabeled")));
            when(lifecycleManager.findByName("floci-eks-999999999999.demo")).thenReturn(Optional.empty());
            stubFreshStart("cid-new", 6440);

            Cluster cluster = cluster();
            cluster.setAccountId("999999999999");
            manager.restoreCluster(cluster);

            assertEquals("floci-aws-eks-999999999999.demo", cluster.getDockerName());
            verify(lifecycleManager, never()).adopt(anyString(), any(), any());
            verify(lifecycleManager, never()).removeIfExists("floci-eks-demo");
        }

        @Test
        void legacyVolumeWithoutItsContainerIsNeverClaimed() {
            // A surviving volume carries no ownership label at all, so it cannot be verified for
            // any account — the cluster starts fresh under its qualified name and the volume is
            // reported for manual migration instead of being silently mounted or orphaned.
            when(config.defaultAccountId()).thenReturn("000000000000");
            DockerClient dockerClient = Mockito.mock(DockerClient.class);
            InspectVolumeCmd inspectVolumeCmd = Mockito.mock(InspectVolumeCmd.class);
            when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
            when(dockerClient.inspectVolumeCmd("floci-eks-demo")).thenReturn(inspectVolumeCmd);
            stubFreshStart("cid-new", 6440);

            Cluster cluster = cluster();
            cluster.setAccountId("999999999999");
            manager.restoreCluster(cluster);

            assertEquals("floci-aws-eks-999999999999.demo", cluster.getDockerName());
            assertEquals("cid-new", cluster.getContainerId());
            verify(inspectVolumeCmd).exec();
        }

        @Test
        void startClusterAssignsTheAccountQualifiedDockerName() {
            when(config.defaultAccountId()).thenReturn("000000000000");
            stubFreshStart("cid-new", 6440);

            Cluster cluster = cluster();
            cluster.setAccountId("999999999999");
            manager.startCluster(cluster);

            assertEquals("floci-aws-eks-999999999999.demo", cluster.getDockerName());
            verify(lifecycleManager).removeIfExists("floci-aws-eks-999999999999.demo");
        }
    }

    /** Mirror-injection guard behavior, without a Docker daemon. */
    @Nested
    class InjectEcrRegistryMirror {

        @TempDir
        Path tempDir;

        private ContainerLifecycleManager lifecycleManager;
        private DockerClient dockerClient;
        private CopyArchiveToContainerCmd copyCmd;
        private EcrRegistryManager registryManager;
        private EmulatorConfig config;
        private EmulatorConfig.EksServiceConfig eks;
        private EmulatorConfig.EcrServiceConfig ecr;
        private EksClusterManager manager;

        @BeforeEach
        void setUp() {
            lifecycleManager = Mockito.mock(ContainerLifecycleManager.class);
            dockerClient = Mockito.mock(DockerClient.class);
            copyCmd = Mockito.mock(CopyArchiveToContainerCmd.class, Mockito.RETURNS_SELF);
            when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
            when(dockerClient.copyArchiveToContainerCmd(anyString())).thenReturn(copyCmd);

            registryManager = Mockito.mock(EcrRegistryManager.class);
            when(registryManager.advertisedPort()).thenReturn(4566);
            config = Mockito.mock(EmulatorConfig.class);
            eks = Mockito.mock(EmulatorConfig.EksServiceConfig.class);
            ecr = Mockito.mock(EmulatorConfig.EcrServiceConfig.class);
            when(config.services()).thenReturn(Mockito.mock(EmulatorConfig.ServicesConfig.class));
            when(config.services().eks()).thenReturn(eks);
            when(config.services().ecr()).thenReturn(ecr);
            when(config.port()).thenReturn(4566);
            when(config.defaultRegion()).thenReturn("us-east-1");
            when(config.defaultAccountId()).thenReturn("000000000000");
            when(eks.ecrRegistryMirror()).thenReturn(true);
            when(eks.dataPath()).thenReturn(tempDir.toString());
            when(ecr.enabled()).thenReturn(true);

            DockerHostResolver dockerHostResolver = Mockito.mock(DockerHostResolver.class);
            when(dockerHostResolver.resolve()).thenReturn("floci");
            manager = EksClusterManagers.create(
                    Mockito.mock(ContainerBuilder.class), lifecycleManager,
                    Mockito.mock(ContainerDetector.class), Mockito.mock(PortAllocator.class),
                    dockerHostResolver, registryManager, config,
                    new RegionResolver("us-east-1", "000000000000"));
        }

        private Cluster demoCluster() {
            Cluster cluster = new Cluster();
            cluster.setName("demo");
            return cluster;
        }

        private Cluster clusterWithArn(String arn) {
            Cluster cluster = demoCluster();
            cluster.setArn(arn);
            return cluster;
        }

        /** Injects the mirror a node created now gets, as a launch does. */
        private void inject(Cluster cluster) {
            manager.injectEcrRegistryMirror("container-1", cluster, manager.startingRegistriesYaml(cluster));
        }

        @Test
        void aDefaultCommercialClusterKeepsTheDeploymentWideMirror() throws Exception {
            inject(clusterWithArn("arn:aws:eks:us-east-1:000000000000:cluster/demo"));

            assertEquals(EksClusterManager.buildRegistriesYaml("000000000000", AwsRegions.advertised("aws"),
                    4566, "http://floci:4566"), Files.readString(tempDir.resolve("registries/000000000000/us-east-1/demo/registries.yaml")));
        }

        @Test
        void aChinaClusterInACommercialDeploymentMirrorsItsOwnPartitionsRegions() throws Exception {
            inject(clusterWithArn("arn:aws-cn:eks:cn-north-1:000000000000:cluster/demo"));

            String yaml = Files.readString(tempDir.resolve("registries/000000000000/cn-north-1/demo/registries.yaml"));
            assertTrue(yaml.contains("\"000000000000.dkr.ecr.cn-north-1.localhost:4566\":"));
            assertTrue(yaml.contains("\"000000000000.dkr.ecr.cn-northwest-1.localhost:4566\":"));
            assertFalse(yaml.contains(".us-east-1."), "a China cluster pulls from China regions only");
        }

        @Test
        void aClusterInAnotherAccountMirrorsItsOwnAccountAndTheDefaultOne() throws Exception {
            Cluster cluster = clusterWithArn("arn:aws:eks:eu-west-1:111122223333:cluster/demo");
            cluster.setAccountId("111122223333");

            inject(cluster);

            String yaml = Files.readString(tempDir.resolve("registries/111122223333/eu-west-1/demo/registries.yaml"));
            assertTrue(yaml.contains("\"111122223333.dkr.ecr.eu-west-1.localhost:4566\":"));
            assertTrue(yaml.contains("\"000000000000.dkr.ecr.eu-west-1.localhost:4566\":"));
        }

        @Test
        void injectsTheMirrorIntoTheContainer() throws Exception {
            inject(demoCluster());

            verify(registryManager).ensureStarted();
            verify(copyCmd).withRemotePath("/etc");
            verify(copyCmd).exec();
            verify(config, never()).tls();
            String yaml = Files.readString(manager.localClusterFile(demoCluster(), "registries", "registries.yaml"));
            assertFalse(yaml.contains("localhost.floci.io"));
        }

        @Test
        void mirrorsTheAdvertisedRegistryPortToTheInNetworkDataPlane() throws Exception {
            // Floci published as -p 54321:4566: pods name the advertised repository URI, while
            // k3s still reaches Floci on its own port inside the Docker network.
            when(registryManager.advertisedPort()).thenReturn(54321);

            inject(demoCluster());

            String yaml = Files.readString(manager.localClusterFile(demoCluster(), "registries", "registries.yaml"));
            assertTrue(yaml.contains("\"000000000000.dkr.ecr.us-east-1.localhost:54321\":"));
            assertTrue(yaml.contains("\"localhost:54321\":"));
            assertFalse(yaml.contains("localhost:4566\":"));
            assertTrue(yaml.contains("- \"http://floci:4566\""));
            verify(copyCmd).exec();
        }

        @Test
        void injectsTlsAliasesWhenTlsAndTlsUrisAreEnabled() throws Exception {
            EmulatorConfig.TlsConfig tls = Mockito.mock(EmulatorConfig.TlsConfig.class);
            when(config.tls()).thenReturn(tls);
            when(tls.enabled()).thenReturn(true);
            when(ecr.tlsUri()).thenReturn(true);

            inject(demoCluster());

            String yaml = Files.readString(manager.localClusterFile(demoCluster(), "registries", "registries.yaml"));
            assertTrue(yaml.contains("\"000000000000.dkr.ecr.us-east-1.localhost.floci.io:4566\":"));
            assertTrue(yaml.contains("\"localhost.floci.io:4566\":"));
            assertTrue(yaml.contains("- \"http://floci:4566\""));
            assertFalse(yaml.contains("https://"));
            verify(copyCmd).exec();
        }

        @Test
        void omitsTlsAliasesWhenTlsIsDisabled() throws Exception {
            EmulatorConfig.TlsConfig tls = Mockito.mock(EmulatorConfig.TlsConfig.class);
            when(config.tls()).thenReturn(tls);
            when(ecr.tlsUri()).thenReturn(true);

            inject(demoCluster());

            String yaml = Files.readString(manager.localClusterFile(demoCluster(), "registries", "registries.yaml"));
            assertFalse(yaml.contains("localhost.floci.io"));
            assertTrue(yaml.contains("\"localhost:4566\":"));
            verify(copyCmd).exec();
        }

        @Test
        void skipsWhenTheKnobIsOff() {
            when(eks.ecrRegistryMirror()).thenReturn(false);

            inject(demoCluster());

            verifyNoInteractions(registryManager);
            verify(lifecycleManager, never()).getDockerClient();
        }

        @Test
        void skipsWhenEcrIsDisabled() {
            when(ecr.enabled()).thenReturn(false);

            inject(demoCluster());

            verifyNoInteractions(registryManager);
            verify(lifecycleManager, never()).getDockerClient();
        }

        @Test
        void registryStartupFailureSkipsTheMirrorWithoutAborting() {
            Mockito.doThrow(new RuntimeException("no docker")).when(registryManager).ensureStarted();

            inject(demoCluster());

            verify(lifecycleManager, never()).getDockerClient();
        }

        @Test
        void copyFailureDoesNotAbortClusterCreation() {
            when(copyCmd.exec()).thenThrow(new RuntimeException("copy failed"));

            inject(demoCluster());

            verify(copyCmd).exec();
        }

        @Test
        void aSurvivorIsReplacedWhenItRunsAnotherMirrorThanFlociGivesItNow() {
            Cluster cluster = demoCluster();
            String current = manager.registriesYaml(cluster);

            // Started with the mirror Floci gives it now: kept.
            assertFalse(manager.registryMirrorChanged(cluster,
                    Map.of("io.floci.eks.registry-mirror", EksClusterManager.registryMirrorLabel(current))));
            // Started with one written before the mirror set grew: replaced.
            String older = EksClusterManager.buildRegistriesYaml("000000000000", List.of("us-east-1"), 4566,
                    "http://floci:4566");
            assertTrue(manager.registryMirrorChanged(cluster,
                    Map.of("io.floci.eks.registry-mirror", EksClusterManager.registryMirrorLabel(older))));
            // Started before the label, or without a mirror: replaced, to get it.
            assertTrue(manager.registryMirrorChanged(cluster, Map.of()));
            assertTrue(manager.registryMirrorChanged(cluster, null));
        }

        @Test
        void aSurvivorIsKeptWhenItsReplacementWouldGetNoMirrorEither() {
            Mockito.doThrow(new RuntimeException("no docker")).when(registryManager).ensureStarted();
            assertFalse(manager.registryMirrorChanged(demoCluster(), Map.of()), "the registry is unavailable");

            when(eks.ecrRegistryMirror()).thenReturn(false);
            assertFalse(manager.registryMirrorChanged(demoCluster(), Map.of()), "the mirror is off");
        }
    }

    @Nested
    class LinkContainerdCertsDir {

        private ContainerLifecycleManager lifecycleManager;
        private DockerClient dockerClient;
        private CopyArchiveToContainerCmd copyCmd;
        private EksClusterManager manager;

        @BeforeEach
        void setUp() {
            lifecycleManager = Mockito.mock(ContainerLifecycleManager.class);
            dockerClient = Mockito.mock(DockerClient.class);
            copyCmd = Mockito.mock(CopyArchiveToContainerCmd.class, Mockito.RETURNS_SELF);
            when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
            when(dockerClient.copyArchiveToContainerCmd(anyString())).thenReturn(copyCmd);

            manager = EksClusterManagers.create(
                    Mockito.mock(ContainerBuilder.class), lifecycleManager,
                    Mockito.mock(ContainerDetector.class), Mockito.mock(PortAllocator.class),
                    Mockito.mock(DockerHostResolver.class), Mockito.mock(EcrRegistryManager.class),
                    Mockito.mock(EmulatorConfig.class), Mockito.mock(RegionResolver.class));
        }

        @Test
        void copiesArchiveWithTargetDirectoryAndSymlinkAtContainerRoot() throws Exception {
            ArgumentCaptor<InputStream> archive = ArgumentCaptor.forClass(InputStream.class);
            when(copyCmd.withTarInputStream(archive.capture())).thenReturn(copyCmd);
            ByteArrayOutputStream archiveBytes = new ByteArrayOutputStream();
            when(copyCmd.exec()).thenAnswer(invocation -> {
                archive.getValue().transferTo(archiveBytes);
                return null;
            });

            manager.linkContainerdCertsDir("container-1", "demo");

            verify(dockerClient).copyArchiveToContainerCmd("container-1");
            verify(copyCmd).withRemotePath("/");
            verify(copyCmd).exec();

            verify(copyCmd).withTarInputStream(any());
            try (TarArchiveInputStream tar = new TarArchiveInputStream(
                    new ByteArrayInputStream(archiveBytes.toByteArray()))) {
                TarArchiveEntry targetDir = tar.getNextEntry();
                assertNotNull(targetDir);
                assertEquals("var/lib/rancher/k3s/agent/etc/containerd/certs.d/", targetDir.getName());
                assertTrue(targetDir.isDirectory());

                TarArchiveEntry etcDir = tar.getNextEntry();
                assertNotNull(etcDir);
                assertEquals("etc/containerd/", etcDir.getName());
                assertTrue(etcDir.isDirectory());

                TarArchiveEntry symlink = tar.getNextEntry();
                assertNotNull(symlink);
                assertEquals("etc/containerd/certs.d", symlink.getName());
                assertTrue(symlink.isSymbolicLink());
                assertEquals("/var/lib/rancher/k3s/agent/etc/containerd/certs.d", symlink.getLinkName());
            }
        }

        @Test
        void copyFailureDoesNotPropagate() {
            when(copyCmd.exec()).thenThrow(new RuntimeException("docker copy failed"));

            assertDoesNotThrow(() -> manager.linkContainerdCertsDir("container-1", "demo"));
        }
    }

    @Nested
    class ConfigureLinkLocalMetadataEndpoint {

        private EmulatorConfig config;
        private EmulatorConfig.EksServiceConfig eks;
        private EmulatorConfig.Ec2ServiceConfig ec2;
        private ContainerLifecycleManager lifecycleManager;
        private DockerClient dockerClient;
        private Ec2MetadataServer metadataServer;
        private DockerHostResolver dockerHostResolver;
        private RegionResolver regionResolver;
        private EksClusterManager manager;
        private ExecCreateCmd execCreate;
        private List<String[]> capturedCmds;

        @BeforeEach
        void setUp() {
            config = Mockito.mock(EmulatorConfig.class);
            EmulatorConfig.ServicesConfig services = Mockito.mock(EmulatorConfig.ServicesConfig.class);
            eks = Mockito.mock(EmulatorConfig.EksServiceConfig.class);
            ec2 = Mockito.mock(EmulatorConfig.Ec2ServiceConfig.class);
            when(config.services()).thenReturn(services);
            when(config.defaultAccountId()).thenReturn("000000000000");
            when(services.eks()).thenReturn(eks);
            when(services.ec2()).thenReturn(ec2);
            when(ec2.imdsPort()).thenReturn(9169);
            when(eks.imds()).thenReturn(true);

            lifecycleManager = Mockito.mock(ContainerLifecycleManager.class);
            dockerClient = Mockito.mock(DockerClient.class);
            when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);

            metadataServer = Mockito.mock(Ec2MetadataServer.class);
            dockerHostResolver = Mockito.mock(DockerHostResolver.class);
            when(dockerHostResolver.resolve()).thenReturn("floci-host");

            regionResolver = Mockito.mock(RegionResolver.class);
            when(regionResolver.getAccountId()).thenReturn("000000000000");
            when(regionResolver.getDefaultRegion()).thenReturn("us-east-1");
            when(regionResolver.getRegion()).thenReturn("us-east-1");
            when(regionResolver.buildGlobalArn(anyString(), anyString(), anyString())).thenAnswer(invocation ->
                    "arn:aws:" + invocation.getArgument(0) + "::" + invocation.getArgument(1) + ":" + invocation.getArgument(2));

            capturedCmds = new ArrayList<>();
            execCreate = Mockito.mock(ExecCreateCmd.class, Mockito.withSettings().defaultAnswer(Mockito.RETURNS_SELF));
            ExecCreateCmdResponse execResponse = Mockito.mock(ExecCreateCmdResponse.class);
            when(execResponse.getId()).thenReturn("exec-123");
            when(dockerClient.execCreateCmd(anyString())).thenReturn(execCreate);
            when(execCreate.withCmd(any(String[].class))).thenAnswer(inv -> {
                Object[] args = inv.getArguments();
                if (args.length == 1 && args[0] instanceof String[] command) {
                    capturedCmds.add(command);
                } else {
                    capturedCmds.add(Arrays.copyOf(args, args.length, String[].class));
                }
                return execCreate;
            });
            when(execCreate.exec()).thenReturn(execResponse);

            ExecStartCmd execStart = Mockito.mock(ExecStartCmd.class);
            when(dockerClient.execStartCmd(anyString())).thenReturn(execStart);
            when(execStart.exec(any())).thenAnswer(inv -> {
                ResultCallback<Frame> cb = inv.getArgument(0);
                cb.onComplete();
                return cb;
            });

            InspectExecCmd inspectExec = Mockito.mock(InspectExecCmd.class);
            InspectExecResponse inspectResponse = Mockito.mock(InspectExecResponse.class);
            when(inspectResponse.getExitCodeLong()).thenReturn(0L);
            when(inspectExec.exec()).thenReturn(inspectResponse);
            when(dockerClient.inspectExecCmd(anyString())).thenReturn(inspectExec);

            InspectContainerCmd inspectContainer = Mockito.mock(InspectContainerCmd.class);
            InspectContainerResponse containerResponse = Mockito.mock(InspectContainerResponse.class);
            NetworkSettings netSettings = Mockito.mock(NetworkSettings.class);
            when(inspectContainer.exec()).thenReturn(containerResponse);
            when(dockerClient.inspectContainerCmd(anyString())).thenReturn(inspectContainer);
            when(containerResponse.getNetworkSettings()).thenReturn(netSettings);
            when(netSettings.getIpAddress()).thenReturn("172.17.0.2");

            manager = EksClusterManagers.create(
                    Mockito.mock(ContainerBuilder.class), lifecycleManager,
                    Mockito.mock(ContainerDetector.class), Mockito.mock(PortAllocator.class),
                    dockerHostResolver, Mockito.mock(EcrRegistryManager.class),
                    config, regionResolver, metadataServer);
        }

        @Test
        void synthesizesClusterNodeInstance() {
            Cluster cluster = new Cluster();
            cluster.setName("prod-cluster");
            cluster.setRoleArn("arn:aws:iam::123456789012:role/eks-node-role");

            Instance instance = manager.synthesizeClusterNodeInstance(cluster, "172.17.0.2", "us-west-2", "123456789012");
            assertNotNull(instance);
            assertTrue(instance.getInstanceId().startsWith("i-"));
            assertTrue(instance.getInstanceId().length() >= 19);
            assertEquals("ami-eks-k3s", instance.getImageId());
            assertEquals("m5.large", instance.getInstanceType());
            assertEquals("us-west-2a", instance.getPlacement().getAvailabilityZone());
            assertEquals("us-west-2", instance.getRegion());
            assertEquals("172.17.0.2", instance.getPrivateIpAddress());
            assertEquals("i-0e413a1bfb5c3cd79.us-west-2.compute.internal", instance.getPrivateDnsName());
            assertEquals("arn:aws:iam::123456789012:instance-profile/prod-cluster-node-profile", instance.getIamInstanceProfileArn());
            assertEquals("AIPA0E413A1BFB5C3CD79", instance.getIamInstanceProfileId());
            assertNotEquals(cluster.getRoleArn(), instance.getIamInstanceProfileArn());
            assertEquals("running", instance.getState().getName());
        }

        @Test
        void sameNameClustersInDifferentRegionsGetDistinctInstanceIds() {
            Cluster cluster = new Cluster();
            cluster.setName("prod-cluster");

            Instance inst1 = manager.synthesizeClusterNodeInstance(cluster, "172.17.0.2", "us-east-1", "123456789012");
            Instance inst2 = manager.synthesizeClusterNodeInstance(cluster, "172.17.0.2", "us-west-2", "123456789012");

            assertNotNull(inst1);
            assertNotNull(inst2);
            assertNotEquals(inst1.getInstanceId(), inst2.getInstanceId());
            assertEquals(inst1.getInstanceId() + ".ec2.internal", inst1.getPrivateDnsName());
            assertEquals(inst2.getInstanceId() + ".us-west-2.compute.internal", inst2.getPrivateDnsName());
        }

        @Test
        void derivesClusterNodeProviderIdMatchingExpectedFormat() {
            Cluster cluster = new Cluster();
            cluster.setName("prod-cluster");

            String providerId = manager.deriveClusterNodeProviderId(cluster, "us-west-2", "123456789012");
            assertEquals("aws:///us-west-2a/i-0e413a1bfb5c3cd79", providerId);
        }

        @Test
        void derivedProviderIdAgreesWithSynthesizedClusterNodeInstance() {
            Cluster cluster = new Cluster();
            cluster.setName("prod-cluster");
            cluster.setRoleArn("arn:aws:iam::123456789012:role/eks-node-role");

            Instance instance = manager.synthesizeClusterNodeInstance(cluster, "172.17.0.2", "us-west-2", "123456789012");
            String providerId = manager.deriveClusterNodeProviderId(cluster, "us-west-2", "123456789012");

            String expectedProviderId = "aws:///" + instance.getPlacement().getAvailabilityZone() + "/" + instance.getInstanceId();
            assertEquals(expectedProviderId, providerId);
            assertEquals(instance.getInstanceId(), manager.deriveClusterNodeInstanceId(cluster, "us-west-2", "123456789012"));
            assertEquals(instance.getPlacement().getAvailabilityZone(), manager.deriveClusterNodeAvailabilityZone(cluster, "us-west-2"));
        }

        @Test
        void deriveClusterNodeAvailabilityZoneDerivesFromClusterArn() {
            Cluster cluster = new Cluster();
            cluster.setArn("arn:aws:eks:ap-southeast-1:123456789012:cluster/test-cluster");
            assertEquals("ap-southeast-1a", manager.deriveClusterNodeAvailabilityZone(cluster));
        }

        @Test
        void derivesClusterNodeInstanceIdMatchingExpectedAwsFormat() {
            Cluster cluster = new Cluster();
            cluster.setName("prod-cluster");

            String instanceId = manager.deriveClusterNodeInstanceId(cluster, "us-west-2", "123456789012");
            assertEquals("i-0e413a1bfb5c3cd79", instanceId);
            assertTrue(instanceId.matches("^i-[0-9a-f]{17}$"));
        }

        @Test
        void deriveClusterNodeInstanceIdDerivesFromClusterArn() {
            Cluster cluster = new Cluster();
            cluster.setName("test-cluster");
            cluster.setArn("arn:aws:eks:ap-southeast-1:123456789012:cluster/test-cluster");

            String instanceId = manager.deriveClusterNodeInstanceId(cluster);
            assertNotNull(instanceId);
            assertEquals(manager.deriveClusterNodeInstanceId(cluster, "ap-southeast-1", "123456789012"), instanceId);
        }

        @Test
        void twoClustersGetDistinctNodeNames() {
            Cluster cluster1 = new Cluster();
            cluster1.setName("cluster-alpha");
            cluster1.setArn("arn:aws:eks:us-west-2:123456789012:cluster/cluster-alpha");

            Cluster cluster2 = new Cluster();
            cluster2.setName("cluster-beta");
            cluster2.setArn("arn:aws:eks:us-west-2:123456789012:cluster/cluster-beta");

            String name1 = manager.deriveClusterNodePrivateDnsName(cluster1);
            String name2 = manager.deriveClusterNodePrivateDnsName(cluster2);

            assertNotEquals(name1, name2);
        }

        @Test
        void recreatingClusterContainerProducesSameNodeName() {
            Cluster cluster = new Cluster();
            cluster.setName("prod-cluster");
            cluster.setArn("arn:aws:eks:us-west-2:123456789012:cluster/prod-cluster");

            String initialName = manager.deriveClusterNodePrivateDnsName(cluster);
            String recreatedName = manager.deriveClusterNodePrivateDnsName(cluster);

            assertEquals(initialName, recreatedName);
        }

        @Test
        void derivesClusterNodePrivateDnsDomainForUsEast1AndOtherRegions() {
            assertEquals("ec2.internal", manager.deriveClusterNodePrivateDnsDomain("us-east-1"));
            assertEquals("us-west-2.compute.internal", manager.deriveClusterNodePrivateDnsDomain("us-west-2"));
            assertEquals("eu-central-1.compute.internal", manager.deriveClusterNodePrivateDnsDomain("eu-central-1"));
        }

        @Test
        void derivesClusterNodePrivateDnsNameMatchingExpectedAwsFormat() {
            Cluster cluster = new Cluster();
            cluster.setName("prod-cluster");

            String dnsNameUsEast1 = manager.deriveClusterNodePrivateDnsName(cluster, "us-east-1", "123456789012");
            assertTrue(dnsNameUsEast1.matches("^i-[0-9a-f]{17}\\.ec2\\.internal$"));

            String dnsNameUsWest2 = manager.deriveClusterNodePrivateDnsName(cluster, "us-west-2", "123456789012");
            assertEquals("i-0e413a1bfb5c3cd79.us-west-2.compute.internal", dnsNameUsWest2);
        }

        @Test
        void configuresMetadataProxyWhenEnabled() {
            Cluster cluster = new Cluster();
            cluster.setName("test-cluster");

            manager.configureLinkLocalMetadataEndpoint(cluster, "container-42");

            verify(metadataServer).reconcileClusterNodeAddresses(any(), any());
            // imds=true, imdsPodNetwork=false (default): the node's requests alone go to the metadata service
            assertEquals(1, capturedCmds.size());
            assertArrayEquals(EksPodNetworkRouting.buildImdsForwardCommand(null, false, "floci-host", 9169),
                    capturedCmds.get(0));

            assertNotNull(manager.getRegisteredClusterNodeInstance(cluster));
        }

        @Test
        void onTheVpcPodNetworkThePodRulesMatchTheNodesPrefixes() {
            when(eks.imdsPodNetwork()).thenReturn(true);
            when(eks.vpcPodNetwork()).thenReturn(true);
            Ec2Service ec2 = Mockito.mock(Ec2Service.class);
            when(ec2.effectiveVpcCidr(anyString(), anyString(), eq("vpc-1"))).thenReturn(Optional.of("10.0.0.0/16"));
            manager.setEc2Service(ec2);
            Cluster cluster = new Cluster();
            cluster.setName("test-cluster");
            ResourcesVpcConfig vpcConfig = new ResourcesVpcConfig();
            vpcConfig.setVpcId("vpc-1");
            vpcConfig.setSubnetIds(List.of("subnet-1"));
            cluster.setResourcesVpcConfig(vpcConfig);
            cluster.setNodePrivateIp("10.0.1.25");
            cluster.setNodePodPrefixes(List.of("10.0.1.224/28", "10.0.1.208/28"));

            manager.configureLinkLocalMetadataEndpoint(cluster, "container-42");

            assertArrayEquals(EksPodNetworkRouting.buildImdsForwardCommand("10.0.1.224/28,10.0.1.208/28", true,
                    "floci-host", 9169), capturedCmds.get(0));
        }

        @Test
        void configuresPodNetworkRoutingWhenImdsPodNetworkEnabled() {
            when(eks.imdsPodNetwork()).thenReturn(true);

            Cluster cluster = new Cluster();
            cluster.setName("test-cluster");

            manager.configureLinkLocalMetadataEndpoint(cluster, "container-42");

            verify(metadataServer).reconcileClusterNodeAddresses(any(), any());
            // The node's and the pod network's requests go to the metadata service, in one command
            assertEquals(1, capturedCmds.size());
            assertArrayEquals(EksPodNetworkRouting.buildImdsForwardCommand(null, true, "floci-host", 9169),
                    capturedCmds.get(0));

            assertNotNull(manager.getRegisteredClusterNodeInstance(cluster));
        }

        @Test
        void skipsWhenImdsIsDisabled() {
            when(eks.imds()).thenReturn(false);
            when(eks.imdsPodNetwork()).thenReturn(true);

            Cluster cluster = new Cluster();
            cluster.setName("test-cluster");

            manager.configureLinkLocalMetadataEndpoint(cluster, "container-42");

            verifyNoInteractions(metadataServer);
            verifyNoInteractions(dockerClient);
            assertNull(manager.getRegisteredClusterNodeInstance(cluster));
        }

        @Test
        void registerClusterNodeInstanceRegistersWithoutImds() {
            Cluster cluster = new Cluster();
            cluster.setName("no-imds-cluster");
            ResourcesVpcConfig vpcConfig = new ResourcesVpcConfig();
            vpcConfig.setVpcId("vpc-12345678");
            vpcConfig.setSubnetIds(List.of("subnet-87654321"));
            cluster.setResourcesVpcConfig(vpcConfig);

            manager.registerClusterNodeInstance(cluster, "container-no-imds");
            Instance instance = manager.getRegisteredClusterNodeInstance(cluster);
            assertNotNull(instance);
            assertEquals("vpc-12345678", instance.getVpcId());
            assertEquals("subnet-87654321", instance.getSubnetId());
            assertNotNull(instance.getLaunchTime());
            assertTrue(instance.getTags().stream().anyMatch(t -> "Name".equals(t.getKey()) && "no-imds-cluster-node".equals(t.getValue())));
            assertTrue(instance.getTags().stream().anyMatch(t -> "kubernetes.io/cluster/no-imds-cluster".equals(t.getKey()) && "owned".equals(t.getValue())));
            assertTrue(instance.getTags().stream().anyMatch(t -> "eks:cluster-name".equals(t.getKey()) && "no-imds-cluster".equals(t.getValue())));
        }

        @Test
        void clusterNodeAddressesResolveToTheClustersVpcForResolverRules() {
            Cluster cluster = new Cluster();
            cluster.setName("dns-cluster");
            ResourcesVpcConfig vpcConfig = new ResourcesVpcConfig();
            vpcConfig.setVpcId("vpc-12345678");
            cluster.setResourcesVpcConfig(vpcConfig);

            manager.registerClusterNodeInstance(cluster, "container-dns");

            assertEquals(Optional.of(new ClientVpc("000000000000", "us-east-1", "vpc-12345678")),
                    manager.vpcForClient("172.17.0.2"));
            assertTrue(manager.vpcForClient("172.17.0.99").isEmpty());
            assertTrue(manager.vpcForClient(null).isEmpty());

            manager.unregisterMetadataEndpoint(cluster);
            assertTrue(manager.vpcForClient("172.17.0.2").isEmpty());
        }

        @Test
        void aClusterWithoutAVpcClaimsNoAddress() {
            Cluster cluster = new Cluster();
            cluster.setName("no-vpc-cluster");

            manager.registerClusterNodeInstance(cluster, "container-no-vpc");

            assertTrue(manager.vpcForClient("172.17.0.2").isEmpty());
        }

        @Test
        void aClusterWhoseAddressesCannotBeDeterminedClaimsNoneAndSaysWhy() {
            // Inspection failing leaves resolver rules quietly not applying rather than failing
            // anything, so the warning is the only way a reader finds out. See #4538 review.
            when(dockerClient.inspectContainerCmd(anyString()))
                    .thenThrow(new RuntimeException("docker is unreachable"));
            Cluster cluster = new Cluster();
            cluster.setName("unreachable-cluster");
            ResourcesVpcConfig vpcConfig = new ResourcesVpcConfig();
            vpcConfig.setVpcId("vpc-12345678");
            cluster.setResourcesVpcConfig(vpcConfig);

            List<LogRecord> logs = LogCapture.capture(EksClusterManager.class,
                    () -> manager.registerClusterNodeInstance(cluster, "container-unreachable"));

            assertTrue(manager.vpcForClient("172.17.0.2").isEmpty());
            // Compared by severity, not identity: JBoss LogManager has its own Level constants, so
            // its WARN is not the same object as java.util.logging's WARNING.
            assertTrue(logs.stream().anyMatch(
                            record -> record.getLevel().intValue() >= Level.WARNING.intValue()
                                    && String.valueOf(record.getMessage()).contains("Resolver rules will not apply")),
                    "the cluster must say why its rules stopped applying, got: "
                            + logs.stream().map(LogRecord::getMessage).toList());
        }

        @Test
        void aRegisteredNodeIsReachedAtItsPrivateAddress() {
            Cluster cluster = new Cluster();
            cluster.setName("reach-cluster");

            manager.registerClusterNodeInstance(cluster, "container-reach");

            Instance node = manager.getRegisteredClusterNodeInstance(cluster);
            assertEquals("container-reach", node.getDockerContainerId());
            assertEquals("172.17.0.2", node.getPrivateIpAddress());
            assertEquals("172.17.0.2", node.getContainerBridgeIp());
        }

        @Test
        void aNodeOnSeveralNetworksIsReachedAtThePrivateAddressItsContainerHolds() {
            // The first network that isn't the default bridge, the one EC2 would pick, is Floci's own here, but the
            // node reports its VPC address, and that is where an instance target's traffic goes.
            InspectContainerCmd inspect = Mockito.mock(InspectContainerCmd.class);
            InspectContainerResponse response = Mockito.mock(InspectContainerResponse.class);
            NetworkSettings settings = Mockito.mock(NetworkSettings.class);
            Map<String, ContainerNetwork> networks = new LinkedHashMap<>();
            networks.put("floci_default", new ContainerNetwork().withIpv4Address("172.18.0.4"));
            networks.put("floci-vpc", new ContainerNetwork().withIpv4Address("10.10.0.3"));
            when(dockerClient.inspectContainerCmd(anyString())).thenReturn(inspect);
            when(inspect.exec()).thenReturn(response);
            when(response.getNetworkSettings()).thenReturn(settings);
            when(settings.getNetworks()).thenReturn(networks);
            Cluster cluster = new Cluster();
            cluster.setName("vpc-cluster");
            cluster.setNodePrivateIp("10.10.0.3");

            manager.registerClusterNodeInstance(cluster, "container-vpc");

            Instance node = manager.getRegisteredClusterNodeInstance(cluster);
            assertEquals("10.10.0.3", node.getPrivateIpAddress());
            assertEquals("10.10.0.3", node.getContainerBridgeIp());
        }

        @Test
        void aNodeWhosePrivateAddressItsContainerDoesNotHoldIsReachedAtTheContainersAddress() {
            Cluster cluster = new Cluster();
            cluster.setName("moved-cluster");
            cluster.setNodePrivateIp("10.10.0.9");

            manager.registerClusterNodeInstance(cluster, "container-moved");

            Instance node = manager.getRegisteredClusterNodeInstance(cluster);
            assertEquals("10.10.0.9", node.getPrivateIpAddress());
            assertEquals("172.17.0.2", node.getContainerBridgeIp());
        }

        @Test
        void aNodeWhoseAddressesCannotBeDeterminedRecordsNoneToReachItAt() {
            when(dockerClient.inspectContainerCmd(anyString()))
                    .thenThrow(new RuntimeException("docker is unreachable"));
            Cluster cluster = new Cluster();
            cluster.setName("unknown-cluster");

            manager.registerClusterNodeInstance(cluster, "container-unknown");

            Instance node = manager.getRegisteredClusterNodeInstance(cluster);
            assertEquals("10.0.0.1", node.getPrivateIpAddress());
            assertNull(node.getContainerBridgeIp());
        }

        @Test
        void theMetadataEndpointRecordsANodeItRegistersAsRegistrationDoes() {
            Cluster cluster = new Cluster();
            cluster.setName("imds-first-cluster");

            manager.configureLinkLocalMetadataEndpoint(cluster, "container-42");

            Instance node = manager.getRegisteredClusterNodeInstance(cluster);
            assertEquals("container-42", node.getDockerContainerId());
            assertEquals("172.17.0.2", node.getContainerBridgeIp());
        }

        @Test
        void clusterNodeInstanceProviderFindsAndListsRegisteredInstances() {
            Cluster cluster = new Cluster();
            cluster.setName("prov-cluster");
            cluster.setArn("arn:aws:eks:us-east-1:123456789012:cluster/prov-cluster");

            manager.registerClusterNodeInstance(cluster, "container-prov");
            Instance registered = manager.getRegisteredClusterNodeInstance(cluster);
            assertNotNull(registered);

            assertTrue(manager.findInstance("123456789012", "us-east-1", registered.getInstanceId()).isPresent());
            assertEquals(registered.getInstanceId(), manager.findInstance("123456789012", "us-east-1", registered.getInstanceId()).get().getInstanceId());
            assertTrue(manager.findInstance(null, null, registered.getInstanceId()).isEmpty());
            assertTrue(manager.findInstance("123456789012", null, registered.getInstanceId()).isPresent());
            assertTrue(manager.findInstance("999999999999", "us-east-1", registered.getInstanceId()).isEmpty());
            assertTrue(manager.findInstance("123456789012", "eu-central-1", registered.getInstanceId()).isEmpty());

            List<Instance> eastInstances = manager.listInstances("123456789012", "us-east-1");
            assertTrue(eastInstances.stream().anyMatch(i -> registered.getInstanceId().equals(i.getInstanceId())));
            assertTrue(manager.listInstances(null, "us-east-1").isEmpty());
            assertTrue(manager.listInstances("999999999999", "us-east-1").isEmpty());
            assertTrue(manager.listInstances("123456789012", "eu-central-1").isEmpty());

            manager.unregisterMetadataEndpoint(cluster);
            assertTrue(manager.findInstance("123456789012", "us-east-1", registered.getInstanceId()).isEmpty());
            assertTrue(manager.listInstances("123456789012", "us-east-1").isEmpty());
        }

        @Test
        void dnsRecordSourceResolvesRegisteredNodePrivateDnsName() {
            Cluster cluster = new Cluster();
            cluster.setName("dns-cluster");
            cluster.setArn("arn:aws:eks:us-east-1:123456789012:cluster/dns-cluster");

            manager.registerClusterNodeInstance(cluster, "container-dns");
            Instance registered = manager.getRegisteredClusterNodeInstance(cluster);
            assertNotNull(registered);

            String dnsName = registered.getPrivateDnsName();
            assertNotNull(dnsName);
            String ip = registered.getPrivateIpAddress();
            assertNotNull(ip);

            // Exact match
            Optional<DnsAnswer> answer = manager.resolveIpv4(dnsName);
            assertTrue(answer.isPresent());
            assertEquals(List.of(ip), answer.get().addresses());

            // Case-insensitive match
            Optional<DnsAnswer> upperAnswer = manager.resolveIpv4(dnsName.toUpperCase(Locale.ROOT));
            assertTrue(upperAnswer.isPresent());
            assertEquals(List.of(ip), upperAnswer.get().addresses());

            // Trailing dot match
            Optional<DnsAnswer> trailingDotAnswer = manager.resolveIpv4(dnsName + ".");
            assertTrue(trailingDotAnswer.isPresent());
            assertEquals(List.of(ip), trailingDotAnswer.get().addresses());

            // Unknown host
            assertTrue(manager.resolveIpv4("unknown.ec2.internal").isEmpty());
            assertTrue(manager.resolveIpv4(null).isEmpty());
            assertTrue(manager.resolveIpv4("").isEmpty());

            // Other DNS types preserve ownership
            assertTrue(manager.resolve(dnsName, 1).isPresent());
            assertTrue(manager.resolve(dnsName, 28).isPresent());

            // After unregistering, name no longer resolves
            manager.unregisterMetadataEndpoint(cluster);
            assertTrue(manager.resolveIpv4(dnsName).isEmpty());
        }

        @Test
        void dnsForwardingRuleSourceEmitsSystemRuleForRegisteredNode() {
            Cluster cluster = new Cluster();
            cluster.setName("fwd-cluster");
            cluster.setArn("arn:aws:eks:us-east-1:123456789012:cluster/fwd-cluster");
            ResourcesVpcConfig vpcConfig = new ResourcesVpcConfig();
            vpcConfig.setVpcId("vpc-12345678");
            cluster.setResourcesVpcConfig(vpcConfig);

            manager.registerClusterNodeInstance(cluster, "container-fwd");
            Instance registered = manager.getRegisteredClusterNodeInstance(cluster);
            assertNotNull(registered);

            String dnsName = registered.getPrivateDnsName();
            assertNotNull(dnsName);

            // Matching VPC and account
            List<DnsForwardingRule> rules = manager.rulesFor("123456789012", "us-east-1", "vpc-12345678");
            assertEquals(1, rules.size());
            assertEquals(DnsForwardingRule.system(dnsName), rules.getFirst());
            assertFalse(rules.getFirst().forwards());

            // Wrong account or VPC returns no rules
            assertTrue(manager.rulesFor("999999999999", "us-east-1", "vpc-12345678").isEmpty());
            assertTrue(manager.rulesFor("123456789012", "us-east-1", "vpc-other").isEmpty());
            assertTrue(manager.rulesFor("123456789012", "us-east-1", null).isEmpty());
            assertTrue(manager.rulesFor("123456789012", "us-east-1", "").isEmpty());

            // Cluster without VPC does not emit rules for any VPC
            Cluster clusterNoVpc = new Cluster();
            clusterNoVpc.setName("novpc-cluster");
            clusterNoVpc.setArn("arn:aws:eks:us-east-1:123456789012:cluster/novpc-cluster");
            manager.registerClusterNodeInstance(clusterNoVpc, "container-novpc");
            assertTrue(manager.rulesFor("123456789012", "us-east-1", "vpc-12345678").stream()
                    .noneMatch(r -> r.domainName().contains("novpc-cluster")));
            manager.unregisterMetadataEndpoint(clusterNoVpc);

            // After unregistering, rule disappears
            manager.unregisterMetadataEndpoint(cluster);
            assertTrue(manager.rulesFor("123456789012", "us-east-1", "vpc-12345678").isEmpty());
        }

        @Test
        void failureToWireLogsAndDoesNotAbort() {
            when(dockerClient.execCreateCmd(anyString())).thenThrow(new RuntimeException("docker exec failed"));

            Cluster cluster = new Cluster();
            cluster.setName("test-cluster");

            // Failure to wire proxy should log warning and continue without throwing
            manager.configureLinkLocalMetadataEndpoint(cluster, "container-42");
        }

        @Test
        void aForwardThatFailsLogsAWarningAndDoesNotAbort() {
            when(eks.imdsPodNetwork()).thenReturn(true);

            InspectExecCmd inspectExec = Mockito.mock(InspectExecCmd.class);
            InspectExecResponse inspectResponse = Mockito.mock(InspectExecResponse.class);
            when(inspectResponse.getExitCodeLong()).thenReturn(1L);
            when(inspectExec.exec()).thenReturn(inspectResponse);
            when(dockerClient.inspectExecCmd(anyString())).thenReturn(inspectExec);

            Cluster cluster = new Cluster();
            cluster.setName("test-cluster");

            // The forward's failure logs a warning and continues without throwing
            manager.configureLinkLocalMetadataEndpoint(cluster, "container-42");

            assertEquals(1, capturedCmds.size());
            assertNotNull(manager.getRegisteredClusterNodeInstance(cluster));
        }

        @Test
        void unregisterMetadataEndpointRemovesInstance() {
            Cluster cluster = new Cluster();
            cluster.setName("test-cluster");

            manager.configureLinkLocalMetadataEndpoint(cluster, "container-42");
            assertNotNull(manager.getRegisteredClusterNodeInstance(cluster));

            manager.unregisterMetadataEndpoint(cluster);
            verify(metadataServer).unregisterInstance(any());
            assertNull(manager.getRegisteredClusterNodeInstance(cluster));
        }

        @Test
        void aDeleteThatCouldNotRemoveTheContainerKeepsItsNodeOnTheMetadataServer() {
            Cluster cluster = new Cluster();
            cluster.setName("test-cluster");
            manager.configureLinkLocalMetadataEndpoint(cluster, "container-42");
            cluster.setContainerId("container-42");
            Mockito.doThrow(new IllegalStateException("Failed to remove container container-42"))
                    .when(lifecycleManager).stopAndRemoveStrict("container-42", null, 5, true);

            assertThrows(IllegalStateException.class, () -> manager.stopCluster(cluster));

            verify(metadataServer, never()).unregisterInstance(any());
            assertNotNull(manager.getRegisteredClusterNodeInstance(cluster));
        }

        @Test
        void retryingADeleteAfterContainerRemovalFailedRemovesTheNodeFromTheMetadataServer() {
            EmulatorConfig.StorageConfig storage = Mockito.mock(EmulatorConfig.StorageConfig.class);
            when(config.storage()).thenReturn(storage);
            when(storage.mode()).thenReturn("memory");
            Cluster cluster = new Cluster();
            cluster.setName("test-cluster");
            manager.configureLinkLocalMetadataEndpoint(cluster, "container-42");
            cluster.setContainerId("container-42");
            Mockito.doThrow(new IllegalStateException("Failed to remove container container-42"))
                    .doNothing()
                    .when(lifecycleManager).stopAndRemoveStrict("container-42", null, 5, true);
            assertThrows(IllegalStateException.class, () -> manager.stopCluster(cluster));

            manager.stopCluster(cluster);

            assertNull(manager.getRegisteredClusterNodeInstance(cluster));
        }
    }

    @Nested
    class ConfigurePodIdentityForward {

        private EmulatorConfig config;
        private EmulatorConfig.EksServiceConfig eks;
        private EmulatorConfig.TlsConfig tls;
        private ContainerLifecycleManager lifecycleManager;
        private DockerClient dockerClient;
        private DockerHostResolver dockerHostResolver;
        private EksAddonService addons;
        private EksClusterManager manager;
        private List<String[]> capturedCmds;

        @BeforeEach
        void setUp() {
            config = Mockito.mock(EmulatorConfig.class);
            EmulatorConfig.ServicesConfig services = Mockito.mock(EmulatorConfig.ServicesConfig.class);
            eks = Mockito.mock(EmulatorConfig.EksServiceConfig.class);
            tls = Mockito.mock(EmulatorConfig.TlsConfig.class);
            when(config.services()).thenReturn(services);
            when(services.eks()).thenReturn(eks);
            when(eks.podIdentityWebhook()).thenReturn(true);
            when(config.tls()).thenReturn(tls);
            when(tls.enabled()).thenReturn(true);
            when(config.port()).thenReturn(4566);

            lifecycleManager = Mockito.mock(ContainerLifecycleManager.class);
            dockerClient = Mockito.mock(DockerClient.class);
            when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);

            dockerHostResolver = Mockito.mock(DockerHostResolver.class);
            when(dockerHostResolver.resolve()).thenReturn("floci-host");

            capturedCmds = new CopyOnWriteArrayList<>();
            ExecCreateCmd execCreate = Mockito.mock(ExecCreateCmd.class, Mockito.withSettings().defaultAnswer(Mockito.RETURNS_SELF));
            ExecCreateCmdResponse execResponse = Mockito.mock(ExecCreateCmdResponse.class);
            when(execResponse.getId()).thenReturn("exec-123");
            when(dockerClient.execCreateCmd(anyString())).thenReturn(execCreate);
            when(execCreate.withCmd(any(String[].class))).thenAnswer(inv -> {
                Object[] args = inv.getArguments();
                if (args.length == 1 && args[0] instanceof String[] command) {
                    capturedCmds.add(command);
                } else {
                    capturedCmds.add(Arrays.copyOf(args, args.length, String[].class));
                }
                return execCreate;
            });
            when(execCreate.exec()).thenReturn(execResponse);

            ExecStartCmd execStart = Mockito.mock(ExecStartCmd.class);
            when(dockerClient.execStartCmd(anyString())).thenReturn(execStart);
            when(execStart.exec(any())).thenAnswer(inv -> {
                ResultCallback<Frame> cb = inv.getArgument(0);
                cb.onComplete();
                return cb;
            });

            InspectExecCmd inspectExec = Mockito.mock(InspectExecCmd.class);
            InspectExecResponse inspectResponse = Mockito.mock(InspectExecResponse.class);
            when(inspectResponse.getExitCodeLong()).thenReturn(0L);
            when(inspectExec.exec()).thenReturn(inspectResponse);
            when(dockerClient.inspectExecCmd(anyString())).thenReturn(inspectExec);

            addons = Mockito.mock(EksAddonService.class);
            when(addons.isInstalled(any(), eq(EksPodIdentityWebhook.POD_IDENTITY_ADDON))).thenReturn(true);

            manager = EksClusterManagers.create(
                    Mockito.mock(ContainerBuilder.class), lifecycleManager,
                    Mockito.mock(ContainerDetector.class), Mockito.mock(PortAllocator.class),
                    dockerHostResolver, Mockito.mock(EcrRegistryManager.class),
                    config, Mockito.mock(RegionResolver.class), null);
            manager.setAddonService(addons);
        }

        private Cluster cluster() {
            Cluster cluster = new Cluster();
            cluster.setName("test-cluster");
            return cluster;
        }

        @Test
        void forwardsThePodIdentityAddressToFlociWhileTheAgentIsInstalled() {
            manager.configurePodIdentityForward(cluster(), "cid-1");

            assertEquals(1, capturedCmds.size());
            assertArrayEquals(EksPodNetworkRouting.buildPodIdentityForwardCommand(null, "floci-host", 4566),
                    capturedCmds.get(0));
            String script = capturedCmds.get(0)[2];
            assertFalse(script.contains("install"), "nothing is installed in the node");
            assertFalse(script.contains("nohup socat"), "no relay is started in the node");
            assertFalse(script.contains("169.254.169.254"), "pod identity forwarding must not route IMDS traffic");
        }

        @Test
        void forwardsTheClustersOwnPodNetwork() {
            Cluster cluster = cluster();
            cluster.setPodCidr("10.244.0.0/16");

            manager.configurePodIdentityForward(cluster, "cid-1");

            assertEquals(1, capturedCmds.size());
            assertArrayEquals(EksPodNetworkRouting.buildPodIdentityForwardCommand("10.244.0.0/16", "floci-host", 4566),
                    capturedCmds.get(0));
        }

        /** A node that starts or is adopted without the agent answers nothing, whatever an earlier Floci left. */
        @Test
        void removesTheForwardWhenTheAgentIsNotInstalled() {
            when(addons.isInstalled(any(), eq(EksPodIdentityWebhook.POD_IDENTITY_ADDON))).thenReturn(false);

            manager.configurePodIdentityForward(cluster(), "cid-1");

            assertEquals(1, capturedCmds.size());
            assertArrayEquals(EksPodNetworkRouting.buildPodIdentityRemoveCommand(), capturedCmds.get(0));
        }

        /**
         * A node that stands for EKS Auto Mode's nodes answers without the add-on, as AWS pre-installs the agent on Auto
         * Mode clusters. Once compute is off it stops answering when it next starts, as after a preserved add-on.
         */
        @Test
        void anAutoModeNodeForwardsWithoutTheAgentAddonAndStopsAtItsNextStartOnceComputeIsOff() {
            when(addons.isInstalled(any(), eq(EksPodIdentityWebhook.POD_IDENTITY_ADDON))).thenReturn(false);
            Cluster cluster = autoModeCluster(true);

            manager.configurePodIdentityForward(cluster, "cid-1");
            cluster.setComputeConfig(new ComputeConfig(false, List.of(), null));
            manager.configurePodIdentityForward(cluster, "cid-1");

            assertEquals(2, capturedCmds.size());
            assertArrayEquals(EksPodNetworkRouting.buildPodIdentityForwardCommand(null, "floci-host", 4566),
                    capturedCmds.get(0));
            assertArrayEquals(EksPodNetworkRouting.buildPodIdentityRemoveCommand(), capturedCmds.get(1));
        }

        /** Turning compute on reaches the node that stands for Auto Mode's nodes, and no worker: their state is the same. */
        @Test
        void turningComputeOnForwardsTheAutoModeNodeAndLeavesWorkersAlone() {
            runningCluster();
            when(addons.isInstalled(any(), eq(EksPodIdentityWebhook.POD_IDENTITY_ADDON))).thenReturn(false);
            manager.instanceNetworkReady(workerNode("i-mng", "test-cluster", "000000000000", "eu-central-1"),
                    "10.10.0.2");
            awaitCommands(1);
            capturedCmds.clear();
            Cluster cluster = autoModeCluster(true);
            cluster.setContainerId("cid-1");

            manager.autoModeComputeTurnedOn(cluster);

            assertEquals(1, capturedCmds.size());
            assertArrayEquals(EksPodNetworkRouting.buildPodIdentityForwardCommand(null, "floci-host", 4566),
                    capturedCmds.get(0));
            verify(dockerClient, times(1)).execCreateCmd("worker-i-mng");
        }

        /**
         * Turning compute on leaves a node kept from before compute as it is: the forward the add-on set up, left by a
         * {@code DeleteAddon} with {@code preserve}, stays, as the agent EKS leaves running does.
         */
        @Test
        void turningComputeOnLeavesTheForwardAPreservedAddonLeftOnANodeKeptFromBeforeCompute() {
            when(addons.isInstalled(any(), eq(EksPodIdentityWebhook.POD_IDENTITY_ADDON))).thenReturn(true);
            Cluster cluster = autoModeCluster(false);
            cluster.setCreatedWithAutoModeCompute(false);
            cluster.setContainerId("cid-1");
            manager.configurePodIdentityForward(cluster, "cid-1");
            when(addons.isInstalled(any(), eq(EksPodIdentityWebhook.POD_IDENTITY_ADDON))).thenReturn(false);
            cluster.setComputeConfig(new ComputeConfig(true, List.of("general-purpose"),
                    "arn:aws:iam::000000000000:role/auto-node"));

            manager.autoModeComputeTurnedOn(cluster);

            assertEquals(1, capturedCmds.size());
            assertArrayEquals(EksPodNetworkRouting.buildPodIdentityForwardCommand(null, "floci-host", 4566),
                    capturedCmds.get(0));
        }

        /** A failed read of the stored cluster leaves the node as it is rather than deciding from a stale copy. */
        @Test
        void aFailedReadOfTheStoredClusterLeavesTheForwardAsItIs() {
            when(addons.isInstalled(any(), eq(EksPodIdentityWebhook.POD_IDENTITY_ADDON))).thenReturn(false);
            Cluster stale = autoModeCluster(false);
            stale.setContainerId("cid-1");
            EksService eksService = Mockito.mock(EksService.class);
            when(eksService.findAuthenticationCluster(any(), any(), eq("test-cluster")))
                    .thenThrow(new IllegalStateException("store unavailable"));
            @SuppressWarnings("unchecked")
            jakarta.enterprise.inject.Instance<EksService> eksServiceInstance =
                    Mockito.mock(jakarta.enterprise.inject.Instance.class);
            when(eksServiceInstance.get()).thenReturn(eksService);
            manager.eksServiceInstance = eksServiceInstance;

            manager.podIdentityAgentChanged(stale);

            assertEquals(List.of(), capturedCmds);
        }

        /** The add-on alone decides when it is stored: a failed read of the stored cluster doesn't hold the forward back. */
        @Test
        void aStoredAddonForwardsEvenWhenTheStoredClusterCantBeRead() {
            when(addons.isInstalled(any(), eq(EksPodIdentityWebhook.POD_IDENTITY_ADDON))).thenReturn(true);
            Cluster cluster = autoModeCluster(false);
            cluster.setContainerId("cid-1");
            EksService eksService = Mockito.mock(EksService.class);
            when(eksService.findAuthenticationCluster(any(), any(), eq("test-cluster")))
                    .thenThrow(new IllegalStateException("store unavailable"));
            @SuppressWarnings("unchecked")
            jakarta.enterprise.inject.Instance<EksService> eksServiceInstance =
                    Mockito.mock(jakarta.enterprise.inject.Instance.class);
            when(eksServiceInstance.get()).thenReturn(eksService);
            manager.eksServiceInstance = eksServiceInstance;

            manager.configurePodIdentityForward(cluster, "cid-1");

            assertEquals(1, capturedCmds.size());
            assertArrayEquals(EksPodNetworkRouting.buildPodIdentityForwardCommand(null, "floci-host", 4566),
                    capturedCmds.get(0));
        }

        /** A worker carrying the node-pool tag but not Auto Mode's launch tag follows the add-on. */
        @Test
        void aWorkerWithOnlyTheNodePoolTagNeedsTheAgentAddon() {
            Instance instance = new Instance();
            instance.setTags(List.of(new Tag(EksAutoModeCompute.POOL_TAG, "general-purpose")));
            assertFalse(EksClusterManager.autoModeNode(instance));
            instance.setTags(List.of(new Tag(EksAutoModeCompute.POOL_TAG, "general-purpose"),
                    new Tag(EksAutoModeCompute.MANAGED_LAUNCH_TAG, EksAutoModeCompute.MANAGED_LAUNCH)));
            assertTrue(EksClusterManager.autoModeNode(instance));
        }

        /**
         * The node follows the cluster as stored, not the copy a caller read before a concurrent UpdateClusterConfig
         * turned compute on: a DeleteAddon racing it doesn't take the forward away.
         */
        @Test
        void theForwardFollowsTheClusterAsStoredNotAStaleCopy() {
            when(addons.isInstalled(any(), eq(EksPodIdentityWebhook.POD_IDENTITY_ADDON))).thenReturn(false);
            Cluster stale = autoModeCluster(false);
            stale.setContainerId("cid-1");
            Cluster stored = autoModeCluster(true);
            EksService eksService = Mockito.mock(EksService.class);
            when(eksService.findAuthenticationCluster(any(), any(), eq("test-cluster"))).thenReturn(Optional.of(stored));
            @SuppressWarnings("unchecked")
            jakarta.enterprise.inject.Instance<EksService> eksServiceInstance =
                    Mockito.mock(jakarta.enterprise.inject.Instance.class);
            when(eksServiceInstance.get()).thenReturn(eksService);
            manager.eksServiceInstance = eksServiceInstance;

            manager.podIdentityAgentChanged(stale);

            assertEquals(1, capturedCmds.size());
            assertArrayEquals(EksPodNetworkRouting.buildPodIdentityForwardCommand(null, "floci-host", 4566),
                    capturedCmds.get(0));
        }

        /** A cluster that turned compute on later keeps its node as it was, so that node still needs the add-on. */
        @Test
        void aNodeKeptFromBeforeComputeWasTurnedOnNeedsTheAgentAddon() {
            when(addons.isInstalled(any(), eq(EksPodIdentityWebhook.POD_IDENTITY_ADDON))).thenReturn(false);
            Cluster cluster = autoModeCluster(true);
            cluster.setCreatedWithAutoModeCompute(false);

            manager.configurePodIdentityForward(cluster, "cid-1");

            assertEquals(1, capturedCmds.size());
            assertArrayEquals(EksPodNetworkRouting.buildPodIdentityRemoveCommand(), capturedCmds.get(0));
        }

        private Cluster autoModeCluster(boolean compute) {
            Cluster cluster = cluster();
            cluster.setComputeConfig(new ComputeConfig(compute, List.of("general-purpose"),
                    "arn:aws:iam::000000000000:role/auto-node"));
            cluster.setCreatedWithAutoModeCompute(true);
            return cluster;
        }

        @Test
        void creatingTheAgentForwardsAndDeletingItRemovesTheForward() {
            Cluster cluster = cluster();
            cluster.setContainerId("cid-1");
            when(addons.isInstalled(any(), eq(EksPodIdentityWebhook.POD_IDENTITY_ADDON))).thenReturn(true, false);

            manager.podIdentityAgentChanged(cluster);
            manager.podIdentityAgentChanged(cluster);

            assertEquals(2, capturedCmds.size());
            assertArrayEquals(EksPodNetworkRouting.buildPodIdentityForwardCommand(null, "floci-host", 4566),
                    capturedCmds.get(0));
            assertArrayEquals(EksPodNetworkRouting.buildPodIdentityRemoveCommand(), capturedCmds.get(1));
            verify(dockerClient, Mockito.times(2)).execCreateCmd("cid-1");
        }

        /**
         * A DeleteAddon arriving while a CreateAddon's forward runs in the node waits for it, then
         * reads the store, which no longer holds the agent, and removes the forward: the node ends as
         * the store does. Without the lock, the removal runs first and the forward stays.
         */
        @Test
        void aChangeWaitsForTheExecInFlightAndLeavesTheNodeAsTheStoreEnds() throws Exception {
            Cluster cluster = cluster();
            cluster.setContainerId("cid-1");
            when(addons.isInstalled(any(), eq(EksPodIdentityWebhook.POD_IDENTITY_ADDON))).thenReturn(true, false);
            CountDownLatch forwarding = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            ExecStartCmd parkedFirst = Mockito.mock(ExecStartCmd.class);
            when(parkedFirst.exec(any())).thenAnswer(inv -> {
                if (forwarding.getCount() > 0) {
                    forwarding.countDown();
                    assertTrue(release.await(10, TimeUnit.SECONDS));
                }
                ResultCallback<Frame> cb = inv.getArgument(0);
                cb.onComplete();
                return cb;
            });
            when(dockerClient.execStartCmd(anyString())).thenReturn(parkedFirst);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<?> create = pool.submit(() -> manager.podIdentityAgentChanged(cluster));
                assertTrue(forwarding.await(10, TimeUnit.SECONDS));
                AtomicReference<Thread> deleting = new AtomicReference<>();
                Future<?> delete = pool.submit(() -> {
                    deleting.set(Thread.currentThread());
                    manager.podIdentityAgentChanged(cluster);
                });

                ThreadStates.awaitBlockedOrDone(deleting, delete);
                assertEquals(Thread.State.BLOCKED, deleting.get().getState());
                assertEquals(1, capturedCmds.size());

                release.countDown();
                create.get(10, TimeUnit.SECONDS);
                delete.get(10, TimeUnit.SECONDS);
            } finally {
                release.countDown();
                pool.shutdownNow();
            }

            assertEquals(2, capturedCmds.size());
            assertArrayEquals(EksPodNetworkRouting.buildPodIdentityForwardCommand(null, "floci-host", 4566),
                    capturedCmds.get(0));
            assertArrayEquals(EksPodNetworkRouting.buildPodIdentityRemoveCommand(), capturedCmds.get(1));
        }

        /** As the relay's setup was, the forward is best effort: an add-on store that can't be read fails no start. */
        @Test
        void anAddonStoreThatCannotBeReadLeavesTheNodeAndDoesNotThrow() {
            when(addons.isInstalled(any(), eq(EksPodIdentityWebhook.POD_IDENTITY_ADDON)))
                    .thenThrow(new IllegalStateException("store unavailable"));

            List<LogRecord> records = LogCapture.capture(EksClusterManager.class,
                    () -> manager.configurePodIdentityForward(cluster(), "cid-1"));

            assertTrue(capturedCmds.isEmpty());
            List<LogRecord> warnings = records.stream()
                    .filter(record -> record.getLevel().intValue() == Level.WARNING.intValue()).toList();
            assertEquals(1, warnings.size());
            assertEquals(List.of(EksPodIdentityWebhook.POD_IDENTITY_ADDON, "test-cluster", "store unavailable"),
                    Arrays.asList(warnings.getFirst().getParameters()));
        }

        private Instance workerNode(String instanceId, String clusterName, String ownerId, String region) {
            Instance instance = new Instance();
            instance.setInstanceId(instanceId);
            instance.setOwnerId(ownerId);
            instance.setRegion(region);
            instance.setDockerContainerId("worker-" + instanceId);
            instance.setTags(new ArrayList<>(List.of(new Tag("kubernetes.io/cluster/" + clusterName, "owned"))));
            return instance;
        }

        private Cluster runningCluster() {
            Cluster cluster = cluster();
            cluster.setArn("arn:aws:eks:eu-central-1:000000000000:cluster/test-cluster");
            manager.markRunning(cluster);
            return cluster;
        }

        /** Worker forwards run in the background: waits until {@code count} commands ran. */
        private void awaitCommands(int count) {
            await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(20))
                    .untilAsserted(() -> assertEquals(count, capturedCmds.size()));
        }

        /**
         * A worker node's namespace coming up, an EC2 instance the cluster owns, gets the forward to Floci at the
         * address the instance reaches it on, as the cluster's own node gets it, while the agent is installed: on EKS
         * every node of the cluster answers the Pod Identity address.
         */
        @Test
        void aWorkerNodeOfTheClusterForwardsThePodIdentityAddressToFloci() {
            runningCluster();

            manager.instanceNetworkReady(workerNode("i-worker1", "test-cluster", "000000000000", "eu-central-1"),
                    "10.10.0.2");

            awaitCommands(1);
            assertArrayEquals(EksPodNetworkRouting.buildPodIdentityForwardCommand(null, "10.10.0.2", 4566),
                    capturedCmds.get(0));
            verify(dockerClient).execCreateCmd("worker-i-worker1");
        }

        /** A node EKS Auto Mode launched runs the agent built in: it answers without the add-on. */
        @Test
        void aWorkerAutoModeLaunchedForwardsWithoutTheAgentAddon() {
            runningCluster();
            when(addons.isInstalled(any(), eq(EksPodIdentityWebhook.POD_IDENTITY_ADDON))).thenReturn(false);
            Instance autoModeNode = workerNode("i-auto", "test-cluster", "000000000000", "eu-central-1");
            autoModeNode.getTags().add(new Tag(EksAutoModeCompute.MANAGED_LAUNCH_TAG, EksAutoModeCompute.MANAGED_LAUNCH));

            manager.instanceNetworkReady(autoModeNode, "10.10.0.2");

            awaitCommands(1);
            assertArrayEquals(EksPodNetworkRouting.buildPodIdentityForwardCommand(null, "10.10.0.2", 4566),
                    capturedCmds.get(0));
            verify(dockerClient).execCreateCmd("worker-i-auto");
        }

        /** Instances of another cluster, account or Region, shared ones, or nodes without the agent get no forward. */
        @Test
        void onlyTheClustersOwnWorkerNodesGetTheForwardAndOnlyWithTheAgent() {
            runningCluster();
            when(addons.isInstalled(any(), eq(EksPodIdentityWebhook.POD_IDENTITY_ADDON))).thenReturn(false);

            manager.instanceNetworkReady(workerNode("i-a", "other-cluster", "000000000000", "eu-central-1"), "10.10.0.2");
            manager.instanceNetworkReady(workerNode("i-b", "test-cluster", "111111111111", "eu-central-1"), "10.10.0.2");
            manager.instanceNetworkReady(workerNode("i-c", "test-cluster", "000000000000", "eu-west-1"), "10.10.0.2");
            Instance shared = workerNode("i-d", "test-cluster", "000000000000", "eu-central-1");
            shared.setTags(new ArrayList<>(List.of(new Tag("kubernetes.io/cluster/test-cluster", "shared"))));
            manager.instanceNetworkReady(shared, "10.10.0.2");
            manager.instanceNetworkReady(workerNode("i-e", "test-cluster", "000000000000", "eu-central-1"), "10.10.0.2");

            awaitCommands(1);
            assertArrayEquals(EksPodNetworkRouting.buildPodIdentityRemoveCommand(), capturedCmds.get(0));
            verify(dockerClient).execCreateCmd("worker-i-e");
            verify(dockerClient, never()).execCreateCmd("worker-i-a");
            verify(dockerClient, never()).execCreateCmd("worker-i-b");
            verify(dockerClient, never()).execCreateCmd("worker-i-c");
            verify(dockerClient, never()).execCreateCmd("worker-i-d");
        }

        /**
         * With a network helper, a worker's forward runs in the instance's network namespace from it, as EC2 programs
         * the instance's routes there (an EC2 workload isn't privileged, and one whose security groups are enforced
         * lives in its helper's namespace), to the address EC2 gives when it is set up.
         */
        @Test
        void aWorkersForwardRunsInItsNamespaceFromTheNetworkHelperToFlocisAddressThen() {
            runningCluster();
            Ec2Service ec2 = Mockito.mock(Ec2Service.class);
            when(ec2.runInInstanceNetworkNamespace(any(), anyString(), anyInt()))
                    .thenReturn(Optional.of(new ContainerExec.Result(0, "", "", false)));
            when(ec2.flociHostFor(any())).thenReturn("10.10.0.2");
            manager.setEc2Service(ec2);
            Instance worker = workerNode("i-vpc", "test-cluster", "000000000000", "eu-central-1");

            // Told the Docker host, as a worker restored before Floci attached itself to its VPC network again is.
            manager.instanceNetworkReady(worker, "floci-host");

            verify(ec2, timeout(10_000)).runInInstanceNetworkNamespace(worker,
                    EksPodNetworkRouting.buildPodIdentityForwardCommand(null, "10.10.0.2", 4566)[2], 30);
            assertTrue(capturedCmds.isEmpty(), "nothing runs in the instance's own container");
        }

        /** A worker whose address can't be read now keeps the one it was told; nothing is thrown. */
        @Test
        void aWorkerWhoseAddressCannotBeReadNowKeepsTheOneItWasTold() {
            runningCluster();
            Ec2Service ec2 = Mockito.mock(Ec2Service.class);
            when(ec2.runInInstanceNetworkNamespace(any(), anyString(), anyInt())).thenReturn(Optional.empty());
            when(ec2.flociHostFor(any())).thenThrow(new IllegalStateException("container gone"));
            manager.setEc2Service(ec2);

            manager.instanceNetworkReady(workerNode("i-gone", "test-cluster", "000000000000", "eu-central-1"),
                    "10.10.0.2");

            awaitCommands(1);
            assertArrayEquals(EksPodNetworkRouting.buildPodIdentityForwardCommand(null, "10.10.0.2", 4566),
                    capturedCmds.get(0));
        }

        /**
         * EC2 restores its running instances before EKS adopts its clusters, and a worker may come up while its
         * cluster is being adopted: a worker seen while its cluster isn't running gets the forward once the cluster
         * runs.
         */
        @Test
        void aWorkerSeenBeforeItsClusterRunsGetsTheForwardOnceTheClusterRuns() {
            Cluster cluster = cluster();
            cluster.setArn("arn:aws:eks:eu-central-1:000000000000:cluster/test-cluster");

            manager.instanceNetworkReady(workerNode("i-early", "test-cluster", "000000000000", "eu-central-1"),
                    "10.10.0.2");
            assertTrue(capturedCmds.isEmpty());

            manager.markRunning(cluster);

            awaitCommands(1);
            assertArrayEquals(EksPodNetworkRouting.buildPodIdentityForwardCommand(null, "10.10.0.2", 4566),
                    capturedCmds.get(0));
            verify(dockerClient).execCreateCmd("worker-i-early");
        }

        /**
         * On the VPC pod network a worker's pods may take addresses from the cluster VPC's range, so its forward takes
         * requests from that range as well as the cluster's pod CIDR.
         */
        @Test
        void aWorkerOnTheVpcPodNetworkTakesRequestsFromTheClustersVpcToo() {
            when(eks.vpcPodNetwork()).thenReturn(true);
            Cluster cluster = cluster();
            cluster.setArn("arn:aws:eks:eu-central-1:000000000000:cluster/test-cluster");
            ResourcesVpcConfig vpcConfig = new ResourcesVpcConfig();
            vpcConfig.setVpcId("vpc-1");
            vpcConfig.setSubnetIds(List.of("subnet-1"));
            cluster.setResourcesVpcConfig(vpcConfig);
            cluster.setNodePrivateIp("10.0.1.25");
            cluster.setNodePodPrefixes(new ArrayList<>(List.of("10.0.1.224/28")));
            Ec2Service ec2 = Mockito.mock(Ec2Service.class);
            when(ec2.effectiveVpcCidr(anyString(), anyString(), eq("vpc-1"))).thenReturn(Optional.of("10.0.0.0/16"));
            when(ec2.runInInstanceNetworkNamespace(any(), anyString(), anyInt())).thenReturn(Optional.empty());
            when(ec2.flociHostFor(any())).thenReturn("10.10.0.2");
            manager.setEc2Service(ec2);
            manager.markRunning(cluster);

            manager.instanceNetworkReady(workerNode("i-vpc", "test-cluster", "000000000000", "eu-central-1"),
                    "10.10.0.2");

            awaitCommands(1);
            assertArrayEquals(EksPodNetworkRouting.buildPodIdentityForwardCommand(
                    EksPodNetworkRouting.DEFAULT_POD_CIDR + ",10.0.0.0/16", "10.10.0.2", 4566), capturedCmds.get(0));
        }

        /**
         * A run acts on the cluster running under its cluster's name when it runs: the add-on calls hand over the
         * cluster as stored, a different object from the one that started running, and still reach the workers.
         */
        @Test
        void theAgentChangingReachesTheWorkersThroughTheStoredCluster() {
            Cluster running = runningCluster();
            manager.instanceNetworkReady(workerNode("i-w", "test-cluster", "000000000000", "eu-central-1"), "10.10.0.2");
            awaitCommands(1);
            capturedCmds.clear();
            when(addons.isInstalled(any(), eq(EksPodIdentityWebhook.POD_IDENTITY_ADDON))).thenReturn(false);
            Cluster stored = cluster();
            stored.setArn(running.getArn());

            manager.podIdentityAgentChanged(stored);

            awaitCommands(1);
            assertArrayEquals(EksPodNetworkRouting.buildPodIdentityRemoveCommand(), capturedCmds.get(0));
        }

        /**
         * The cluster node's guest setup sets its workers up again, with the address read then: one set up when the
         * cluster started running may have been given an address read before Floci attached itself to its VPC networks
         * again.
         */
        @Test
        void theClusterNodesSetupSetsItsWorkersUpAgainWithTheAddressReadThen() {
            Cluster cluster = runningCluster();
            Ec2Service ec2 = Mockito.mock(Ec2Service.class);
            when(ec2.runInInstanceNetworkNamespace(any(), anyString(), anyInt())).thenReturn(Optional.empty());
            when(ec2.flociHostFor(any())).thenReturn("floci-host");
            manager.setEc2Service(ec2);
            manager.instanceNetworkReady(workerNode("i-w", "test-cluster", "000000000000", "eu-central-1"), "floci-host");
            awaitCommands(1);
            when(ec2.flociHostFor(any())).thenReturn("10.10.0.2");

            manager.configurePodIdentityForward(cluster, "cid-1");

            awaitCommands(3);
            verify(dockerClient, Mockito.times(2)).execCreateCmd("worker-i-w");
            assertTrue(capturedCmds.stream().anyMatch(c -> Arrays.equals(c,
                    EksPodNetworkRouting.buildPodIdentityForwardCommand(null, "10.10.0.2", 4566))));
        }

        /**
         * A restored cluster may run under the Docker name an older Floci gave it, while the cluster the add-on calls
         * hand over, as stored, has none: its workers are still found by account, Region and name.
         */
        @Test
        void theAgentChangingReachesTheWorkersOfAClusterRunningUnderAnOlderDockerName() {
            Cluster running = cluster();
            running.setArn("arn:aws:eks:eu-central-1:000000000000:cluster/test-cluster");
            running.setDockerName("floci-eks-test-cluster");
            manager.markRunning(running);
            manager.instanceNetworkReady(workerNode("i-w", "test-cluster", "000000000000", "eu-central-1"), "10.10.0.2");
            awaitCommands(1);
            capturedCmds.clear();
            when(addons.isInstalled(any(), eq(EksPodIdentityWebhook.POD_IDENTITY_ADDON))).thenReturn(false);
            Cluster stored = cluster();
            stored.setArn(running.getArn());

            manager.podIdentityAgentChanged(stored);

            awaitCommands(1);
            assertArrayEquals(EksPodNetworkRouting.buildPodIdentityRemoveCommand(), capturedCmds.get(0));
        }

        /**
         * A reboot's namespace event can arrive after the instance was terminated: a terminated worker, or one not
         * running, is not taken back, so later runs don't keep trying a container that is gone.
         */
        @Test
        void aTerminatedWorkersLateNamespaceEventDoesNotBringItBack() {
            Cluster cluster = runningCluster();
            Instance terminated = workerNode("i-term", "test-cluster", "000000000000", "eu-central-1");
            terminated.setState(InstanceState.running());
            manager.instanceNetworkReady(terminated, "10.10.0.2");
            awaitCommands(1);
            terminated.setState(InstanceState.shuttingDown());
            manager.instanceNetworkGone(terminated);
            Instance stopped = workerNode("i-stopped", "test-cluster", "000000000000", "eu-central-1");
            stopped.setState(InstanceState.stopped());

            terminated.setState(InstanceState.running());
            manager.instanceNetworkReady(terminated, "10.10.0.2");
            manager.instanceNetworkReady(stopped, "10.10.0.2");
            assertNull(manager.podIdentityWorker(terminated));
            assertNull(manager.podIdentityWorker(stopped));
            Instance running = workerNode("i-running", "test-cluster", "000000000000", "eu-central-1");
            running.setState(InstanceState.running());
            manager.instanceNetworkReady(running, "10.10.0.2");
            awaitCommands(2);
            capturedCmds.clear();

            manager.podIdentityAgentChanged(cluster);

            // Only the worker Floci knows is set up again: the others aren't recorded, so nothing is queued for them.
            awaitCommands(1);
            verify(dockerClient, Mockito.times(2)).execCreateCmd("worker-i-running");
            verify(dockerClient, Mockito.times(1)).execCreateCmd("worker-i-term");
            verify(dockerClient, never()).execCreateCmd("worker-i-stopped");
        }

        /**
         * Creating or deleting the agent changes the running worker nodes as well as the cluster's own node; a worker
         * whose namespace went (stopped) is left alone.
         */
        @Test
        void theAgentChangingReachesTheRunningWorkerNodes() {
            Cluster cluster = runningCluster();
            Instance stays = workerNode("i-stays", "test-cluster", "000000000000", "eu-central-1");
            Instance stops = workerNode("i-stops", "test-cluster", "000000000000", "eu-central-1");
            manager.instanceNetworkReady(stays, "10.10.0.2");
            manager.instanceNetworkReady(stops, "10.10.0.2");
            awaitCommands(2);
            manager.instanceNetworkGone(stops);
            capturedCmds.clear();
            when(addons.isInstalled(any(), eq(EksPodIdentityWebhook.POD_IDENTITY_ADDON))).thenReturn(false);

            manager.podIdentityAgentChanged(cluster);

            awaitCommands(1);
            assertArrayEquals(EksPodNetworkRouting.buildPodIdentityRemoveCommand(), capturedCmds.get(0));
            verify(dockerClient, Mockito.times(2)).execCreateCmd("worker-i-stays");
            verify(dockerClient, Mockito.times(1)).execCreateCmd("worker-i-stops");
        }

        /** A mocked cluster has no node, so there is nothing to change. */
        @Test
        void theAgentOfAClusterWithoutANodeChangesNothing() {
            manager.podIdentityAgentChanged(cluster());

            assertTrue(capturedCmds.isEmpty());
        }

        @Test
        void skipsTheForwardWhenPodIdentityIsDisabled() {
            when(eks.podIdentityWebhook()).thenReturn(false);
            Cluster cluster = cluster();
            cluster.setContainerId("cid-1");

            manager.configurePodIdentityForward(cluster, "cid-1");
            manager.podIdentityAgentChanged(cluster);
            manager.markRunning(cluster);
            manager.instanceNetworkReady(workerNode("i-worker1", "test-cluster", "000000000000", "us-east-1"),
                    "10.10.0.2");

            assertTrue(capturedCmds.isEmpty());
        }

        @Test
        void skipsTheForwardWhenTlsIsDisabled() {
            when(tls.enabled()).thenReturn(false);
            Cluster cluster = cluster();
            cluster.setContainerId("cid-1");

            manager.configurePodIdentityForward(cluster, "cid-1");
            manager.podIdentityAgentChanged(cluster);
            manager.markRunning(cluster);
            manager.instanceNetworkReady(workerNode("i-worker1", "test-cluster", "000000000000", "us-east-1"),
                    "10.10.0.2");

            assertTrue(capturedCmds.isEmpty());
        }

        @Test
        void aForwardThatFailsIsLoggedAndDoesNotThrow() {
            InspectExecCmd inspectExec = Mockito.mock(InspectExecCmd.class);
            InspectExecResponse inspectResponse = Mockito.mock(InspectExecResponse.class);
            when(inspectResponse.getExitCodeLong()).thenReturn(1L);
            when(inspectExec.exec()).thenReturn(inspectResponse);
            when(dockerClient.inspectExecCmd(anyString())).thenReturn(inspectExec);

            List<LogRecord> records = LogCapture.capture(EksClusterManager.class,
                    () -> manager.configurePodIdentityForward(cluster(), "cid-1"));

            List<LogRecord> warnings = records.stream()
                    .filter(record -> record.getLevel().intValue() == Level.WARNING.intValue()).toList();
            assertEquals(1, warnings.size());
            assertEquals("Could not forward the Pod Identity address for EKS cluster {0} to Floci: {1}",
                    warnings.getFirst().getMessage());
            assertEquals(List.of("test-cluster", "(no output)"), Arrays.asList(warnings.getFirst().getParameters()));
        }
    }

    @Nested
    class IrsaSigningKey {

        private EmulatorConfig config;
        private EmulatorConfig.EksServiceConfig eks;
        private ContainerLifecycleManager lifecycleManager;
        private ContainerBuilder.Builder builder;
        private DockerClient dockerClient;
        private CopyArchiveToContainerCmd copyCmd;
        private EksOidcService oidcService;
        private RegionResolver regionResolver;
        private EksClusterManager manager;
        private StorageBackend<String, Nodegroup> nodeGroupStorage;

        @BeforeEach
        void setUp() {
            config = Mockito.mock(EmulatorConfig.class);
            EmulatorConfig.ServicesConfig services = Mockito.mock(EmulatorConfig.ServicesConfig.class);
            eks = Mockito.mock(EmulatorConfig.EksServiceConfig.class);
            when(config.services()).thenReturn(services);
            when(services.eks()).thenReturn(eks);
            when(eks.defaultImage()).thenReturn("rancher/k3s:v1.30.0-k3s1");
            when(eks.apiServerBasePort()).thenReturn(6440);
            when(eks.apiServerMaxPort()).thenReturn(6499);
            when(eks.dockerNetwork()).thenReturn(Optional.empty());
            when(eks.disableCni()).thenReturn(false);
            when(eks.iamAuthWebhook()).thenReturn(false);
            when(eks.ecrRegistryMirror()).thenReturn(false);
            when(eks.imds()).thenReturn(false);
            when(eks.endpointMode()).thenReturn("host");
            when(config.defaultAccountId()).thenReturn("000000000000");

            lifecycleManager = Mockito.mock(ContainerLifecycleManager.class);
            dockerClient = Mockito.mock(DockerClient.class);
            copyCmd = Mockito.mock(CopyArchiveToContainerCmd.class, Mockito.RETURNS_SELF);
            when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
            when(dockerClient.copyArchiveToContainerCmd(anyString())).thenReturn(copyCmd);
            when(lifecycleManager.create(any())).thenReturn("container-id");
            when(lifecycleManager.startCreated(any(), any())).thenReturn(
                    new ContainerInfo("container-id", Map.of()));

            ContainerBuilder containerBuilder = Mockito.mock(ContainerBuilder.class);
            builder = Mockito.mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
            when(containerBuilder.newContainer(anyString())).thenReturn(builder);
            when(builder.build()).thenReturn(new ContainerSpec("test-image"));

            regionResolver = Mockito.mock(RegionResolver.class);
            when(regionResolver.getAccountId()).thenReturn("000000000000");
            when(regionResolver.getDefaultRegion()).thenReturn("us-east-1");
            when(regionResolver.buildGlobalArn(anyString(), anyString(), anyString())).thenAnswer(invocation ->
                    "arn:aws:" + invocation.getArgument(0) + "::" + invocation.getArgument(1) + ":" + invocation.getArgument(2));

            oidcService = Mockito.mock(EksOidcService.class);
            when(oidcService.newIssuerUrl(anyString())).thenReturn(
                    "https://oidc.eks.us-east-1.amazonaws.com/id/TESTISSUER12345678901234567890");

            nodeGroupStorage = new InMemoryStorage<>();
            manager = EksClusterManagers.create(containerBuilder, lifecycleManager,
                    Mockito.mock(ContainerDetector.class), Mockito.mock(PortAllocator.class),
                    Mockito.mock(DockerHostResolver.class), Mockito.mock(EcrRegistryManager.class),
                    config, regionResolver, null, oidcService, null, null, nodeGroupStorage);
        }

        @Test
        void buildIrsaServerArgsProducesCorrectFlagsAndAudiences() {
            String issuer = "https://oidc.eks.us-west-2.amazonaws.com/id/MYISSUER";
            List<String> args = EksClusterManager.buildIrsaServerArgs(issuer);

            assertTrue(args.contains("--kube-apiserver-arg=service-account-signing-key-file=/etc/sa-signing-key.pem"));
            assertTrue(args.contains("--kube-apiserver-arg=service-account-key-file=/etc/sa-public-key.pem"));
            assertTrue(args.contains("--kube-apiserver-arg=service-account-issuer=" + issuer));
            assertTrue(args.contains("--kube-apiserver-arg=service-account-issuer=https://kubernetes.default.svc.cluster.local"));
            assertTrue(args.contains("--kube-apiserver-arg=api-audiences=https://kubernetes.default.svc.cluster.local,sts.amazonaws.com"));
            // A Secret's service-account token is signed with the key the API server checks it against.
            assertTrue(args.contains(
                    "--kube-controller-manager-arg=service-account-private-key-file=/etc/sa-signing-key.pem"));

            assertThrows(IllegalArgumentException.class, () -> EksClusterManager.buildIrsaServerArgs(null));
            assertThrows(IllegalArgumentException.class, () -> EksClusterManager.buildIrsaServerArgs("  "));
        }

        @Test
        void startClusterInjectsKeysAndConfiguresArgsWhenEnabled(@TempDir Path tempDir) {
            when(eks.irsaSigningKey()).thenReturn(true);
            when(eks.dataPath()).thenReturn(tempDir.toString());

            String issuer = "https://oidc.eks.us-east-1.amazonaws.com/id/TESTISSUER";
            ClusterOidcKey key = new ClusterOidcKey(issuer, "kid-1", "pubKeyBase64", "privKeyBase64");
            when(oidcService.ensureKeyForAccount(anyString(), anyString(), anyString())).thenReturn(key);
            when(oidcService.exportSigningKeyPem(key)).thenReturn("-----BEGIN PRIVATE KEY-----\npriv\n-----END PRIVATE KEY-----\n");
            when(oidcService.exportPublicKeyPem(key)).thenReturn("-----BEGIN PUBLIC KEY-----\npub\n-----END PUBLIC KEY-----\n");

            Cluster cluster = new Cluster();
            cluster.setName("my-cluster");
            cluster.setIdentity(new ClusterIdentity(new OidcIdentity(issuer)));

            manager.startCluster(cluster);

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<String>> cmdCaptor = ArgumentCaptor.forClass(List.class);
            verify(builder).withCmd(cmdCaptor.capture());
            List<String> cmd = cmdCaptor.getValue();

            assertTrue(cmd.contains("--kube-apiserver-arg=service-account-signing-key-file=/etc/sa-signing-key.pem"));
            assertTrue(cmd.contains("--kube-apiserver-arg=service-account-key-file=/etc/sa-public-key.pem"));
            assertTrue(cmd.contains("--kube-apiserver-arg=service-account-issuer=" + issuer));
            assertTrue(cmd.contains("--kube-apiserver-arg=service-account-issuer=https://kubernetes.default.svc.cluster.local"));
            assertTrue(cmd.contains("--kube-apiserver-arg=api-audiences=https://kubernetes.default.svc.cluster.local,sts.amazonaws.com"));

            Path keysDir = manager.resolveKeysDir(cluster);
            Path privFile = keysDir.resolve(EksClusterManager.SA_SIGNING_KEY_FILE);
            Path pubFile = keysDir.resolve(EksClusterManager.SA_PUBLIC_KEY_FILE);
            assertEquals(tempDir.resolve("keys").resolve("000000000000").resolve("us-east-1").resolve("my-cluster"), keysDir);
            // The key k3s signs with is the one EksService creates and JWKS publishes, under the
            // cluster's Regional key, not a second key minted under the bare name (#7966).
            verify(oidcService).ensureKeyForAccount("000000000000", "us-east-1::my-cluster", issuer);
            verify(oidcService, never()).ensureKeyForAccount(anyString(), eq("my-cluster"), anyString());
            assertTrue(Files.exists(privFile));
            assertTrue(Files.exists(pubFile));

            verify(copyCmd).withHostResource(privFile.toString());
            verify(copyCmd).withHostResource(pubFile.toString());
            verify(copyCmd, atLeastOnce()).withRemotePath("/etc");
            verify(copyCmd, atLeastOnce()).exec();
        }

        @Test
        void startClusterAddsTheConfiguredEndpointHostToTheCertificate(@TempDir Path tempDir) {
            when(eks.irsaSigningKey()).thenReturn(false);
            when(eks.dataPath()).thenReturn(tempDir.toString());
            when(eks.endpointHost()).thenReturn(Optional.of("aws.example.test"));

            Cluster cluster = new Cluster();
            cluster.setName("my-cluster");

            manager.startCluster(cluster);

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<String>> cmdCaptor = ArgumentCaptor.forClass(List.class);
            verify(builder).withCmd(cmdCaptor.capture());
            List<String> cmd = cmdCaptor.getValue();

            assertTrue(cmd.contains("--tls-san=localhost"));
            assertTrue(cmd.contains("--tls-san=aws.example.test"));

            @SuppressWarnings("unchecked")
            ArgumentCaptor<Map<String, String>> labels = ArgumentCaptor.forClass(Map.class);
            verify(builder).withLabels(labels.capture());
            assertEquals("aws.example.test", labels.getValue().get("io.floci.eks.endpoint-host"));
        }

        @Test
        void startClusterAddsABareIpv6EndpointHostToTheCertificate(@TempDir Path tempDir) {
            when(eks.irsaSigningKey()).thenReturn(false);
            when(eks.dataPath()).thenReturn(tempDir.toString());
            when(eks.endpointHost()).thenReturn(Optional.of("[fd00::24]"));

            Cluster cluster = new Cluster();
            cluster.setName("my-cluster");

            manager.startCluster(cluster);

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<String>> cmdCaptor = ArgumentCaptor.forClass(List.class);
            verify(builder).withCmd(cmdCaptor.capture());

            assertTrue(cmdCaptor.getValue().contains("--tls-san=fd00::24"), cmdCaptor.getValue()::toString);
        }

        @Test
        void startClusterAddsLocalhostOnceWhenItIsTheConfiguredEndpointHost(@TempDir Path tempDir) {
            when(eks.irsaSigningKey()).thenReturn(false);
            when(eks.dataPath()).thenReturn(tempDir.toString());
            when(eks.endpointHost()).thenReturn(Optional.of("LOCALHOST"));

            Cluster cluster = new Cluster();
            cluster.setName("my-cluster");

            manager.startCluster(cluster);

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<String>> cmdCaptor = ArgumentCaptor.forClass(List.class);
            verify(builder).withCmd(cmdCaptor.capture());

            assertEquals(List.of("--tls-san=localhost"),
                    cmdCaptor.getValue().stream().filter(a -> a.startsWith("--tls-san=")).toList());
        }

        @Test
        void startClusterAddsNoExtraCertificateNameWithoutAnEndpointHost(@TempDir Path tempDir) {
            when(eks.irsaSigningKey()).thenReturn(false);
            when(eks.dataPath()).thenReturn(tempDir.toString());

            Cluster cluster = new Cluster();
            cluster.setName("my-cluster");

            manager.startCluster(cluster);

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<String>> cmdCaptor = ArgumentCaptor.forClass(List.class);
            verify(builder).withCmd(cmdCaptor.capture());
            List<String> cmd = cmdCaptor.getValue();

            assertEquals(List.of("--tls-san=localhost"),
                    cmd.stream().filter(a -> a.startsWith("--tls-san=")).toList());
        }

        @Test
        void startClusterOmitsIrsaArgsAndKeyInjectionWhenDisabled(@TempDir Path tempDir) {
            when(eks.irsaSigningKey()).thenReturn(false);
            when(eks.dataPath()).thenReturn(tempDir.toString());

            Cluster cluster = new Cluster();
            cluster.setName("my-cluster");

            manager.startCluster(cluster);

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<String>> cmdCaptor = ArgumentCaptor.forClass(List.class);
            verify(builder).withCmd(cmdCaptor.capture());
            List<String> cmd = cmdCaptor.getValue();

            assertFalse(cmd.stream().anyMatch(a -> a.contains("service-account-signing-key-file")));
            assertFalse(cmd.stream().anyMatch(a -> a.contains("service-account-key-file")));
            assertFalse(cmd.stream().anyMatch(a -> a.contains("service-account-issuer")));
            assertFalse(cmd.stream().anyMatch(a -> a.contains("api-audiences")));

            verify(copyCmd, never()).withHostResource(anyString());
            assertFalse(Files.exists(tempDir.resolve("keys")));
        }

        @Test
        void startClusterContinuesWhenSigningKeyInjectionFails(@TempDir Path tempDir) {
            when(eks.irsaSigningKey()).thenReturn(true);
            when(eks.dataPath()).thenReturn(tempDir.toString());

            String issuer = "https://oidc.eks.us-east-1.amazonaws.com/id/TESTISSUER";
            ClusterOidcKey key = new ClusterOidcKey(issuer, "kid-1", "pubKeyBase64", "privKeyBase64");
            when(oidcService.ensureKeyForAccount(anyString(), anyString(), anyString())).thenReturn(key);
            when(oidcService.exportSigningKeyPem(key)).thenReturn("-----BEGIN PRIVATE KEY-----\npriv\n-----END PRIVATE KEY-----\n");
            when(oidcService.exportPublicKeyPem(key)).thenReturn("-----BEGIN PUBLIC KEY-----\npub\n-----END PUBLIC KEY-----\n");

            when(copyCmd.exec()).thenThrow(new RuntimeException("Docker copy failed"));

            Cluster cluster = new Cluster();
            cluster.setName("my-cluster");

            // Must not throw despite injection failure
            manager.startCluster(cluster);
            assertEquals("container-id", cluster.getContainerId());
        }

        @Test
        void startClusterContinuesWhenWritingKeysFails(@TempDir Path tempDir) throws Exception {
            when(eks.irsaSigningKey()).thenReturn(true);
            when(eks.dataPath()).thenReturn(tempDir.toString());

            Cluster cluster = new Cluster();
            cluster.setName("my-cluster");

            // Create a regular file where the keys directory would be, causing createDirectories to fail
            Path blocker = manager.resolveKeysDir(cluster);
            Files.createDirectories(blocker.getParent());
            Files.writeString(blocker, "blocker");

            String issuer = "https://oidc.eks.us-east-1.amazonaws.com/id/TESTISSUER";
            ClusterOidcKey key = new ClusterOidcKey(issuer, "kid-1", "pubKeyBase64", "privKeyBase64");
            when(oidcService.ensureKeyForAccount(anyString(), anyString(), anyString())).thenReturn(key);

            // Must not throw despite file write failure
            manager.startCluster(cluster);
            assertEquals("container-id", cluster.getContainerId());
        }

        @Test
        void restoreClusterReinjectsSigningKeysForSurvivingContainer(@TempDir Path tempDir) {
            when(eks.irsaSigningKey()).thenReturn(true);
            when(eks.dataPath()).thenReturn(tempDir.toString());

            String issuer = "https://oidc.eks.us-east-1.amazonaws.com/id/TESTISSUER";
            ClusterOidcKey key = new ClusterOidcKey(issuer, "kid-1", "pubKeyBase64", "privKeyBase64");
            when(oidcService.ensureKeyForAccount(anyString(), anyString(), anyString())).thenReturn(key);
            when(oidcService.exportSigningKeyPem(key)).thenReturn("-----BEGIN PRIVATE KEY-----\npriv\n-----END PRIVATE KEY-----\n");
            when(oidcService.exportPublicKeyPem(key)).thenReturn("-----BEGIN PUBLIC KEY-----\npub\n-----END PUBLIC KEY-----\n");

            Container container = Mockito.mock(Container.class);
            when(container.getId()).thenReturn("surviving-container-id");
            when(container.getLabels()).thenReturn(Map.of(
                    "io.floci.eks.node-capacity", "m5.large:unbounded"));
            when(lifecycleManager.findByName("floci-eks-my-cluster")).thenReturn(Optional.of(container));
            when(lifecycleManager.adopt(anyString(), any(), any())).thenReturn(
                    new ContainerInfo("surviving-container-id", Map.of(6443, new ContainerLifecycleManager.EndpointInfo("localhost", 6500)), Map.of(6443, 6500)));

            Cluster cluster = new Cluster();
            cluster.setName("my-cluster");
            cluster.setIdentity(new ClusterIdentity(new OidcIdentity(issuer)));

            manager.restoreCluster(cluster);

            Path keysDir = manager.resolveKeysDir(cluster);
            Path privFile = keysDir.resolve(EksClusterManager.SA_SIGNING_KEY_FILE);
            Path pubFile = keysDir.resolve(EksClusterManager.SA_PUBLIC_KEY_FILE);
            assertTrue(Files.exists(privFile));
            assertTrue(Files.exists(pubFile));

            verify(copyCmd).withHostResource(privFile.toString());
            verify(copyCmd).withHostResource(pubFile.toString());
        }

        @Test
        void startClusterConfiguresNodeNameArg() {
            Cluster cluster = new Cluster();
            cluster.setName("prod-cluster");
            cluster.setAccountId("123456789012");
            cluster.setArn("arn:aws:eks:us-west-2:123456789012:cluster/prod-cluster");

            manager.startCluster(cluster);

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<String>> cmdCaptor = ArgumentCaptor.forClass(List.class);
            verify(builder).withCmd(cmdCaptor.capture());
            List<String> cmd = cmdCaptor.getValue();

            String expectedNodeName = manager.deriveClusterNodePrivateDnsName(cluster);
            assertEquals("i-0e413a1bfb5c3cd79.us-west-2.compute.internal", expectedNodeName);
            assertTrue(cmd.contains("--node-name=" + expectedNodeName));
        }

        @Test
        void startClusterContinuesWhenNodeNameDerivationFails() {
            EksClusterManager spyManager = Mockito.spy(manager);
            Mockito.doThrow(new RuntimeException("derivation failure"))
                    .when(spyManager).deriveClusterNodePrivateDnsName(any());

            Cluster cluster = new Cluster();
            cluster.setName("fail-cluster");

            assertDoesNotThrow(() -> spyManager.startCluster(cluster));

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<String>> cmdCaptor = ArgumentCaptor.forClass(List.class);
            verify(builder).withCmd(cmdCaptor.capture());
            List<String> cmd = cmdCaptor.getValue();

            assertFalse(cmd.stream().anyMatch(arg -> arg.startsWith("--node-name=")));
        }

        @Test
        void nodeNameMatchesProviderIdInstanceId() {
            Cluster cluster = new Cluster();
            cluster.setName("prod-cluster");
            cluster.setAccountId("123456789012");
            cluster.setArn("arn:aws:eks:eu-central-1:123456789012:cluster/prod-cluster");

            manager.startCluster(cluster);

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<String>> cmdCaptor = ArgumentCaptor.forClass(List.class);
            verify(builder).withCmd(cmdCaptor.capture());
            List<String> cmd = cmdCaptor.getValue();

            String nodeNameArg = cmd.stream()
                    .filter(arg -> arg.startsWith("--node-name="))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("node-name arg missing"));
            String nodeName = nodeNameArg.substring("--node-name=".length());

            String providerIdArg = cmd.stream()
                    .filter(arg -> arg.startsWith("--kubelet-arg=provider-id="))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("provider-id arg missing"));
            String providerId = providerIdArg.substring("--kubelet-arg=provider-id=".length());
            String[] parts = providerId.split("/");
            String providerInstanceId = parts[parts.length - 1];

            assertEquals(providerInstanceId, manager.deriveClusterNodeInstanceId(cluster));
            assertEquals(nodeName, manager.deriveClusterNodePrivateDnsName(cluster));
            assertTrue(nodeName.startsWith(providerInstanceId + "."));
        }

        @Test
        void startClusterConfiguresKubeletProviderIdArg() {
            Cluster cluster = new Cluster();
            cluster.setName("prod-cluster");
            cluster.setAccountId("123456789012");
            cluster.setArn("arn:aws:eks:us-west-2:123456789012:cluster/prod-cluster");

            manager.startCluster(cluster);

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<String>> cmdCaptor = ArgumentCaptor.forClass(List.class);
            verify(builder).withCmd(cmdCaptor.capture());
            List<String> cmd = cmdCaptor.getValue();

            String expectedProviderId = manager.deriveClusterNodeProviderId(cluster);
            assertEquals("aws:///us-west-2a/i-0e413a1bfb5c3cd79", expectedProviderId);
            assertTrue(cmd.contains("--kubelet-arg=provider-id=" + expectedProviderId));
        }

        @Test
        void startClusterContinuesWhenProviderIdDerivationFails() {
            EksClusterManager spyManager = Mockito.spy(manager);
            Mockito.doThrow(new RuntimeException("derivation failure"))
                    .when(spyManager).deriveClusterNodeProviderId(any());

            Cluster cluster = new Cluster();
            cluster.setName("fail-cluster");

            assertDoesNotThrow(() -> spyManager.startCluster(cluster));

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<String>> cmdCaptor = ArgumentCaptor.forClass(List.class);
            verify(builder).withCmd(cmdCaptor.capture());
            List<String> cmd = cmdCaptor.getValue();

            assertFalse(cmd.stream().anyMatch(arg -> arg.startsWith("--kubelet-arg=provider-id=")));
        }

        @Test
        void startClusterConfiguresKubeletTopologyLabelsArg() {
            Cluster cluster = new Cluster();
            cluster.setName("prod-cluster");
            cluster.setAccountId("123456789012");
            cluster.setArn("arn:aws:eks:us-west-2:123456789012:cluster/prod-cluster");

            manager.startCluster(cluster);

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<String>> cmdCaptor = ArgumentCaptor.forClass(List.class);
            verify(builder).withCmd(cmdCaptor.capture());
            List<String> cmd = cmdCaptor.getValue();

            String expectedAz = manager.deriveClusterNodeAvailabilityZone(cluster, "us-west-2");
            assertEquals("us-west-2a", expectedAz);
            assertTrue(cmd.contains("--kubelet-arg=node-labels=topology.kubernetes.io/zone=" + expectedAz
                    + ",topology.kubernetes.io/region=us-west-2"));
        }

        @Test
        void topologyLabelZoneMatchesProviderIdZone() {
            Cluster cluster = new Cluster();
            cluster.setName("prod-cluster");
            cluster.setAccountId("123456789012");
            cluster.setArn("arn:aws:eks:eu-central-1:123456789012:cluster/prod-cluster");

            manager.startCluster(cluster);

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<String>> cmdCaptor = ArgumentCaptor.forClass(List.class);
            verify(builder).withCmd(cmdCaptor.capture());
            List<String> cmd = cmdCaptor.getValue();

            String providerIdArg = cmd.stream()
                    .filter(arg -> arg.startsWith("--kubelet-arg=provider-id="))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("provider-id arg missing"));
            String providerId = providerIdArg.substring("--kubelet-arg=provider-id=".length());
            String[] parts = providerId.split("/");
            assertTrue(parts.length >= 4, "Provider ID should have format aws:///<zone>/<instance-id>");
            String providerZone = parts[3];

            String nodeLabelsArg = cmd.stream()
                    .filter(arg -> arg.startsWith("--kubelet-arg=node-labels="))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("node-labels arg missing"));
            String labelZone = null;
            String labelsPart = nodeLabelsArg.substring("--kubelet-arg=node-labels=".length());
            for (String pair : labelsPart.split(",")) {
                String[] kv = pair.split("=", 2);
                if ("topology.kubernetes.io/zone".equals(kv[0])) {
                    labelZone = kv[1];
                    break;
                }
            }
            assertNotNull(labelZone, "topology.kubernetes.io/zone must be present in node-labels arg");
            assertEquals(providerZone, labelZone);
        }

        @Test
        void startClusterContinuesWhenTopologyLabelsDerivationFails() {
            EksClusterManager spyManager = Mockito.spy(manager);
            Mockito.doThrow(new RuntimeException("derivation failure"))
                    .when(spyManager).deriveClusterNodeAvailabilityZone(any(), any());

            Cluster cluster = new Cluster();
            cluster.setName("fail-cluster");

            assertDoesNotThrow(() -> spyManager.startCluster(cluster));

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<String>> cmdCaptor = ArgumentCaptor.forClass(List.class);
            verify(builder).withCmd(cmdCaptor.capture());
            List<String> cmd = cmdCaptor.getValue();

            assertFalse(cmd.stream().anyMatch(arg -> arg.startsWith("--kubelet-arg=node-labels=")));
        }

        @Test
        void nodegroupLabelsAppearOnNode() {
            Cluster cluster = new Cluster();
            cluster.setName("prod-cluster");
            cluster.setAccountId("123456789012");
            cluster.setArn("arn:aws:eks:us-west-2:123456789012:cluster/prod-cluster");

            Nodegroup nodegroup = new Nodegroup();
            nodegroup.setNodegroupName("worker-group-1");
            nodegroup.setCapacityType("ON_DEMAND");
            nodegroup.setInstanceTypes(List.of("t3.medium"));
            nodegroup.setLabels(Map.of("environment", "production", "team", "platform"));
            nodeGroupStorage.put("us-west-2::prod-cluster/worker-group-1", nodegroup);

            manager.startCluster(cluster);

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<String>> cmdCaptor = ArgumentCaptor.forClass(List.class);
            verify(builder).withCmd(cmdCaptor.capture());
            List<String> cmd = cmdCaptor.getValue();

            String nodeLabelsArg = cmd.stream()
                    .filter(arg -> arg.startsWith("--kubelet-arg=node-labels="))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("node-labels arg missing"));
            Map<String, String> labels = parseNodeLabels(nodeLabelsArg);

            assertEquals("us-west-2a", labels.get("topology.kubernetes.io/zone"));
            assertEquals("us-west-2", labels.get("topology.kubernetes.io/region"));
            assertEquals("worker-group-1", labels.get("eks.amazonaws.com/nodegroup"));
            assertEquals("ON_DEMAND", labels.get("eks.amazonaws.com/capacityType"));
            assertEquals("ami-eks-k3s", labels.get("eks.amazonaws.com/nodegroup-image"));
            assertEquals("t3.medium", labels.get("node.kubernetes.io/instance-type"));
            assertEquals("production", labels.get("environment"));
            assertEquals("platform", labels.get("team"));
        }

        @Test
        void nodegroupTaintsAppearWithKubernetesEffectSpelling() {
            Cluster cluster = new Cluster();
            cluster.setName("prod-cluster");
            cluster.setAccountId("123456789012");
            cluster.setArn("arn:aws:eks:us-west-2:123456789012:cluster/prod-cluster");

            Nodegroup nodegroup = new Nodegroup();
            nodegroup.setNodegroupName("gpu-group");
            nodegroup.setTaints(List.of(
                    Map.of("key", "dedicated", "value", "gpu", "effect", "NO_SCHEDULE"),
                    Map.of("key", "evict", "value", "true", "effect", "NO_EXECUTE"),
                    Map.of("key", "spot", "value", "preemptible", "effect", "PREFER_NO_SCHEDULE")
            ));
            nodeGroupStorage.put("us-west-2::prod-cluster/gpu-group", nodegroup);

            manager.startCluster(cluster);

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<String>> cmdCaptor = ArgumentCaptor.forClass(List.class);
            verify(builder).withCmd(cmdCaptor.capture());
            List<String> cmd = cmdCaptor.getValue();

            assertTrue(cmd.contains("--kubelet-arg=register-with-taints="
                    + "dedicated=gpu:NoSchedule,evict=true:NoExecute,spot=preemptible:PreferNoSchedule"));
        }

        @Test
        void nodegroupCapacityTypeSpot() {
            Cluster cluster = new Cluster();
            cluster.setName("prod-cluster");
            cluster.setAccountId("123456789012");
            cluster.setArn("arn:aws:eks:us-west-2:123456789012:cluster/prod-cluster");

            Nodegroup nodegroup = new Nodegroup();
            nodegroup.setNodegroupName("spot-group");
            nodegroup.setCapacityType("SPOT");
            nodeGroupStorage.put("us-west-2::prod-cluster/spot-group", nodegroup);

            manager.startCluster(cluster);

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<String>> cmdCaptor = ArgumentCaptor.forClass(List.class);
            verify(builder).withCmd(cmdCaptor.capture());
            List<String> cmd = cmdCaptor.getValue();

            String nodeLabelsArg = cmd.stream()
                    .filter(arg -> arg.startsWith("--kubelet-arg=node-labels="))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("node-labels arg missing"));
            Map<String, String> labels = parseNodeLabels(nodeLabelsArg);
            assertEquals("SPOT", labels.get("eks.amazonaws.com/capacityType"));
            assertEquals("spot-group", labels.get("eks.amazonaws.com/nodegroup"));
        }

        @Test
        void nodegroupCapacityTypeCapacityBlock() {
            Cluster cluster = new Cluster();
            cluster.setName("prod-cluster");
            cluster.setAccountId("123456789012");
            cluster.setArn("arn:aws:eks:us-west-2:123456789012:cluster/prod-cluster");

            Nodegroup nodegroup = new Nodegroup();
            nodegroup.setNodegroupName("block-group");
            nodegroup.setCapacityType("CAPACITY_BLOCK");
            nodeGroupStorage.put("us-west-2::prod-cluster/block-group", nodegroup);

            manager.startCluster(cluster);

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<String>> cmdCaptor = ArgumentCaptor.forClass(List.class);
            verify(builder).withCmd(cmdCaptor.capture());
            List<String> cmd = cmdCaptor.getValue();

            String nodeLabelsArg = cmd.stream()
                    .filter(arg -> arg.startsWith("--kubelet-arg=node-labels="))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("node-labels arg missing"));
            Map<String, String> labels = parseNodeLabels(nodeLabelsArg);
            assertEquals("CAPACITY_BLOCK", labels.get("eks.amazonaws.com/capacityType"));
            assertEquals("block-group", labels.get("eks.amazonaws.com/nodegroup"));
        }

        /**
         * A cluster with no node group and no Auto Mode runs user pods on its node by default: the node registers
         * untainted, and carries no node group labels.
         */
        @Test
        void clusterWithNoNodegroupsProducesSameArgumentsAsBefore() {
            when(eks.controlPlaneRunsPodsWithoutNodes()).thenReturn(true);
            Cluster cluster = new Cluster();
            cluster.setName("prod-cluster");
            cluster.setAccountId("123456789012");
            cluster.setArn("arn:aws:eks:us-west-2:123456789012:cluster/prod-cluster");

            manager.startCluster(cluster);

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<String>> cmdCaptor = ArgumentCaptor.forClass(List.class);
            verify(builder).withCmd(cmdCaptor.capture());
            List<String> cmd = cmdCaptor.getValue();

            String expectedAz = manager.deriveClusterNodeAvailabilityZone(cluster, "us-west-2");
            assertTrue(cmd.contains("--kubelet-arg=node-labels=topology.kubernetes.io/zone=" + expectedAz
                    + ",topology.kubernetes.io/region=us-west-2"));
            assertFalse(cmd.stream().anyMatch(arg -> arg.startsWith("--kubelet-arg=register-with-taints=")));
            assertFalse(cmd.stream().anyMatch(arg -> arg.contains("eks.amazonaws.com/")));
        }

        /**
         * Set not to run user pods without nodes, a cluster with no node group and no Auto Mode registers its node
         * tainted as a control plane, so they stay {@code Pending}, as on EKS.
         */
        @Test
        void clusterSetToLeavePodsPendingWithoutNodesRegistersItsNodeAsAControlPlane() {
            when(eks.controlPlaneRunsPodsWithoutNodes()).thenReturn(false);
            Cluster cluster = new Cluster();
            cluster.setName("prod-cluster");
            cluster.setAccountId("123456789012");
            cluster.setArn("arn:aws:eks:us-west-2:123456789012:cluster/prod-cluster");

            manager.startCluster(cluster);

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<String>> cmdCaptor = ArgumentCaptor.forClass(List.class);
            verify(builder).withCmd(cmdCaptor.capture());
            assertEquals(List.of("--kubelet-arg=register-with-taints=node-role.kubernetes.io/control-plane:NoSchedule"),
                    cmdCaptor.getValue().stream().filter(arg -> arg.startsWith("--kubelet-arg=register-with-taints="))
                            .toList());
        }

        /**
         * With Auto Mode compute on, the node stands in for Auto Mode's nodes unless, for every architecture a NodePool
         * that takes user pods can launch, the cluster version's image runs a kubelet that registers its node:
         * <ul>
         *   <li>the built-in pools (general-purpose amd64; system also arm64, but its {@code CriticalAddonsOnly} taint
         *   keeps user pods off) with a self-registering x86_64 image refuse user pods;</li>
         *   <li>a pool allowing arm64, or with no architecture requirement, keeps them, as no arm64 image registers
         *   its node;</li>
         *   <li>Floci's own catalog, whose images all are registered by Floci, keeps them;</li>
         *   <li>whatever {@code control-plane-runs-pods-without-nodes} says, which only a cluster with neither node
         *   groups nor Auto Mode follows: it keeps them by default, and refuses them set to false.</li>
         * </ul>
         */
        @ParameterizedTest
        @CsvSource({
                "src/test/resources/eks/auto-mode-x86-kubelet-catalog.yaml, built-in, true, true, true",
                "src/test/resources/eks/auto-mode-x86-kubelet-catalog.yaml, built-in, true, false, true",
                "src/test/resources/eks/auto-mode-x86-kubelet-catalog.yaml, amd64 arm64, true, true, false",
                "src/test/resources/eks/auto-mode-x86-kubelet-catalog.yaml, any, true, true, false",
                ", built-in, true, false, false",
                ", built-in, false, true, false",
                ", built-in, false, false, true"
        })
        void anAutoModeClusterRefusesUserPodsOnlyWhenItsPoolsNodesRunThem(String catalog, String pools,
                                                                          boolean computeOn,
                                                                          boolean runsPodsWithoutNodes,
                                                                          boolean refuses) {
            when(eks.controlPlaneRunsPodsWithoutNodes()).thenReturn(runsPodsWithoutNodes);
            EksClusterManager autoMode = autoModeManager(catalog);
            Cluster cluster = autoModeCluster(computeOn);

            assertEquals(refuses, autoMode.controlPlaneRefusesPods(cluster, "built-in".equals(pools)
                    ? autoMode.builtInPools(cluster) : customPool(pools)));
        }

        @Test
        void autoModeWorkerImageOnlyReturnsArchitecturesWithARegisteringKubelet() {
            Cluster cluster = autoModeCluster(true);
            EksClusterManager mixed = autoModeManager("src/test/resources/eks/auto-mode-x86-kubelet-catalog.yaml");
            Ec2ImageCatalog catalog = mixed.imageCatalog();

            assertEquals(Optional.of("ami-eks-worker-x86-64"),
                    EksClusterManager.autoModeWorkerImage(catalog, cluster.getVersion(), "amd64")
                            .map(image -> image.imageId));
            assertTrue(EksClusterManager.autoModeWorkerImage(catalog, cluster.getVersion(), "arm64").isEmpty());
            assertTrue(EksClusterManager.autoModeWorkerImage(catalog, cluster.getVersion(), "unknown").isEmpty());
            assertTrue(EksClusterManager.autoModeWorkerImage(autoModeManager(null).imageCatalog(),
                    cluster.getVersion(), "amd64").isEmpty());
        }

        /**
         * Auto Mode's pass moves the taint as the cluster's NodePools change, and writes the node only when its taint
         * should change: an amd64 pool with a self-registering x86_64 image taints the untainted node, a pool then
         * allowing arm64 takes the taint off, and a node already as it should be is left alone.
         */
        @Test
        void autoModesPassMovesTheTaintWithTheNodePoolsAndLeavesAMatchingNodeAlone() {
            EksClusterManager autoMode = Mockito.spy(autoModeManager("src/test/resources/eks/auto-mode-x86-kubelet-catalog.yaml"));
            doReturn(new ContainerExec.Result(0L, "", "", false)).when(autoMode)
                    .execInContainerForResult(anyString(), any(), anyInt());
            Cluster cluster = autoModeCluster(true);
            String name = autoMode.deriveClusterNodePrivateDnsName(cluster);
            JsonNode untainted = node(name, "");
            JsonNode tainted = node(name, "{\"key\": \"node-role.kubernetes.io/control-plane\", \"effect\": \"NoSchedule\"}");

            Map<String, Ec2ImageCatalog.CatalogImage> workerImages = autoMode.autoModeWorkerImages(cluster);
            autoMode.applyControlPlaneTaint(cluster, "container-1", customPool("amd64"), Map.of(name, untainted),
                    workerImages);
            autoMode.applyControlPlaneTaint(cluster, "container-1", customPool("amd64"), Map.of(name, tainted),
                    workerImages);
            autoMode.applyControlPlaneTaint(cluster, "container-1", customPool("amd64 arm64"), Map.of(name, tainted),
                    workerImages);
            autoMode.applyControlPlaneTaint(cluster, "container-1", customPool("amd64 arm64"), Map.of(name, untainted),
                    workerImages);

            InOrder order = Mockito.inOrder(autoMode);
            order.verify(autoMode).execInContainerForResult("container-1", new String[]{"kubectl", "taint", "node",
                    name, "node-role.kubernetes.io/control-plane:NoSchedule", "--overwrite"}, 15);
            order.verify(autoMode).execInContainerForResult("container-1", new String[]{"kubectl", "taint", "node",
                    name, "node-role.kubernetes.io/control-plane:NoSchedule-"}, 15);
            verify(autoMode, times(2)).execInContainerForResult(anyString(), any(), anyInt());
        }

        /**
         * A cluster's taint is decided and written by one call at a time: a second call, as a node group change on
         * another request makes it, waits while the first reads the node, so it decides on the node groups as the
         * first left them, not in the opposite order.
         */
        @Test
        void taintDecisionsOfOneClusterTakeTurns() throws Exception {
            EksClusterManager manager = Mockito.spy(autoModeManager(null));
            Cluster cluster = autoModeCluster(false);
            CountDownLatch reading = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            AtomicInteger calls = new AtomicInteger();
            doAnswer(invocation -> {
                if (calls.getAndIncrement() == 0) {
                    reading.countDown();
                    release.await();
                }
                return new ContainerExec.Result(0L, "", "", false);
            }).when(manager).execInContainerForResult(anyString(), any(), anyInt());
            ExecutorService executor = Executors.newFixedThreadPool(2);
            try {
                Future<?> first = executor.submit(() -> manager.applyControlPlaneTaint(cluster, "container-1"));
                assertTrue(reading.await(10, TimeUnit.SECONDS));
                AtomicReference<Thread> waiting = new AtomicReference<>();
                Future<?> second = executor.submit(() -> {
                    waiting.set(Thread.currentThread());
                    manager.applyControlPlaneTaint(cluster, "container-1");
                });

                ThreadStates.awaitBlockedOrDone(waiting, second);

                assertEquals(Thread.State.BLOCKED, waiting.get().getState());
                release.countDown();
                first.get(10, TimeUnit.SECONDS);
                second.get(10, TimeUnit.SECONDS);
            } finally {
                release.countDown();
                executor.shutdownNow();
            }
        }

        /** Outside Auto Mode's pass, an Auto Mode cluster's taint is left to that pass, which reads the NodePools. */
        @Test
        void anAutoModeClustersTaintIsLeftToAutoModesPass() {
            EksClusterManager autoMode = Mockito.spy(autoModeManager("src/test/resources/eks/auto-mode-x86-kubelet-catalog.yaml"));

            autoMode.applyControlPlaneTaint(autoModeCluster(true), "container-1");

            verify(autoMode, never()).execInContainerForResult(anyString(), any(), anyInt());
        }

        private EksClusterManager autoModeManager(String catalog) {
            EmulatorConfig.Ec2ServiceConfig ec2 = Mockito.mock(EmulatorConfig.Ec2ServiceConfig.class);
            when(config.services().ec2()).thenReturn(ec2);
            when(ec2.imageCatalogPath()).thenReturn(Optional.ofNullable(catalog));
            return new EksClusterManager(Mockito.mock(ContainerBuilder.class), lifecycleManager,
                    Mockito.mock(ContainerDetector.class), Mockito.mock(PortAllocator.class),
                    Mockito.mock(DockerHostResolver.class), Mockito.mock(EcrRegistryManager.class), config,
                    regionResolver, null, oidcService, null, null, nodeGroupStorage, 0, new Ec2ImageCatalog(config),
                    EksTestEndpoints.dockerHostEndpoint());
        }

        private Cluster autoModeCluster(boolean computeOn) {
            Cluster cluster = new Cluster();
            cluster.setName("auto-cluster");
            cluster.setVersion("1.33");
            cluster.setArn("arn:aws:eks:us-west-2:123456789012:cluster/auto-cluster");
            cluster.setComputeConfig(new ComputeConfig(computeOn, List.of("general-purpose", "system"),
                    "arn:aws:iam::123456789012:role/node"));
            return cluster;
        }

        /** One untainted NodePool allowing {@code architectures} (space-separated), or any with {@code any}. */
        private List<EksAutoModeNodes.NodePool> customPool(String architectures) {
            String requirements = "any".equals(architectures) ? "[]"
                    : "[{\"key\": \"kubernetes.io/arch\", \"operator\": \"In\", \"values\": [\""
                            + String.join("\", \"", architectures.split(" ")) + "\"]}]";
            try {
                return EksAutoModeNodes.nodePools(JacksonConfig.jsonMapper().readTree("{\"items\": [{\"metadata\": "
                        + "{\"name\": \"custom\"}, \"spec\": {\"template\": {\"spec\": {\"requirements\": "
                        + requirements + "}}}}]}"));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }

        private JsonNode node(String name, String taint) {
            try {
                return JacksonConfig.jsonMapper().readTree("{\"metadata\": {\"name\": \"" + name + "\"}, \"spec\": "
                        + "{\"taints\": [" + taint + "]}}");
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }

        /**
         * The running node of a cluster without Auto Mode carries the control plane taint exactly while it has no node
         * group and is set not to run pods without nodes: added then, taken off once a node group stands for its nodes
         * or by default, and left as it is when it already matches.
         */
        @ParameterizedTest
        @CsvSource({
                "false, '', false, node-role.kubernetes.io/control-plane:NoSchedule",
                "false, 'node-role.kubernetes.io/control-plane:NoSchedule', true, node-role.kubernetes.io/control-plane:NoSchedule-",
                "true, 'node-role.kubernetes.io/control-plane:NoSchedule', false, node-role.kubernetes.io/control-plane:NoSchedule-",
                "false, 'node-role.kubernetes.io/control-plane:NoSchedule', false, ",
                "false, '', true, "
        })
        void theRunningNodeIsTaintedWhileTheClusterHasNoNodegroup(boolean runsPodsWithoutNodes, String taints,
                                                                   boolean withNodegroup, String expected) {
            when(eks.controlPlaneRunsPodsWithoutNodes()).thenReturn(runsPodsWithoutNodes);
            Cluster cluster = new Cluster();
            cluster.setName("prod-cluster");
            cluster.setAccountId("123456789012");
            cluster.setArn("arn:aws:eks:us-west-2:123456789012:cluster/prod-cluster");
            if (withNodegroup) {
                Nodegroup nodegroup = new Nodegroup();
                nodegroup.setNodegroupName("workers");
                nodeGroupStorage.put("us-west-2::prod-cluster/workers", nodegroup);
            }
            EksClusterManager spyManager = Mockito.spy(manager);
            doReturn(new ContainerExec.Result(0L, taints.isEmpty() ? "" : taints + "\n", "", false)).when(spyManager)
                    .execInContainerForResult(anyString(), any(), anyInt());
            String node = spyManager.deriveClusterNodePrivateDnsName(cluster);

            spyManager.applyControlPlaneTaint(cluster, "container-1");

            verify(spyManager).execInContainerForResult("container-1", new String[]{"kubectl", "get", "node", node,
                    "-o", "jsonpath={range .spec.taints[*]}{.key}:{.effect}{\"\\n\"}{end}"}, 15);
            if (expected == null) {
                verify(spyManager, times(1)).execInContainerForResult(anyString(), any(), anyInt());
            } else {
                // Adding overwrites a taint with that key already there; removing has nothing to overwrite.
                String[] command = expected.endsWith("-")
                        ? new String[]{"kubectl", "taint", "node", node, expected}
                        : new String[]{"kubectl", "taint", "node", node, expected, "--overwrite"};
                verify(spyManager).execInContainerForResult("container-1", command, 15);
                verify(spyManager, times(2)).execInContainerForResult(anyString(), any(), anyInt());
            }
        }

        @Test
        void multipleNodegroupsAppliesFirstAndIgnoresLater() {
            Cluster cluster = new Cluster();
            cluster.setName("prod-cluster");
            cluster.setAccountId("123456789012");
            cluster.setArn("arn:aws:eks:us-west-2:123456789012:cluster/prod-cluster");

            Instant now = Instant.now();
            Nodegroup first = new Nodegroup();
            first.setNodegroupName("first-ng");
            first.setCreatedAt(now.minusSeconds(60));
            first.setLabels(Map.of("role", "frontend"));
            first.setTaints(List.of(Map.of("key", "tier", "value", "frontend", "effect", "NO_SCHEDULE")));

            Nodegroup second = new Nodegroup();
            second.setNodegroupName("second-ng");
            second.setCreatedAt(now);
            second.setLabels(Map.of("role", "backend", "secondary", "true"));
            second.setTaints(List.of(Map.of("key", "tier", "value", "backend", "effect", "NO_SCHEDULE")));

            nodeGroupStorage.put("us-west-2::prod-cluster/second-ng", second);
            nodeGroupStorage.put("us-west-2::prod-cluster/first-ng", first);

            manager.startCluster(cluster);

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<String>> cmdCaptor = ArgumentCaptor.forClass(List.class);
            verify(builder).withCmd(cmdCaptor.capture());
            List<String> cmd = cmdCaptor.getValue();

            String nodeLabelsArg = cmd.stream()
                    .filter(arg -> arg.startsWith("--kubelet-arg=node-labels="))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("node-labels arg missing"));
            Map<String, String> labels = parseNodeLabels(nodeLabelsArg);

            assertEquals("first-ng", labels.get("eks.amazonaws.com/nodegroup"));
            assertEquals("frontend", labels.get("role"));
            assertNull(labels.get("secondary"));

            String taintsArg = cmd.stream()
                    .filter(arg -> arg.startsWith("--kubelet-arg=register-with-taints="))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("register-with-taints arg missing"));
            assertEquals("--kubelet-arg=register-with-taints=tier=frontend:NoSchedule", taintsArg);
        }

        @Test
        void topologyLabelsAndProviderIdPreservedWithNodegroup() {
            Cluster cluster = new Cluster();
            cluster.setName("prod-cluster");
            cluster.setAccountId("123456789012");
            cluster.setArn("arn:aws:eks:us-west-2:123456789012:cluster/prod-cluster");

            Nodegroup nodegroup = new Nodegroup();
            nodegroup.setNodegroupName("app-workers");
            nodegroup.setLabels(Map.of("app", "test"));
            nodeGroupStorage.put("us-west-2::prod-cluster/app-workers", nodegroup);

            manager.startCluster(cluster);

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<String>> cmdCaptor = ArgumentCaptor.forClass(List.class);
            verify(builder).withCmd(cmdCaptor.capture());
            List<String> cmd = cmdCaptor.getValue();

            String expectedProviderId = manager.deriveClusterNodeProviderId(cluster);
            assertTrue(cmd.contains("--kubelet-arg=provider-id=" + expectedProviderId));

            String nodeLabelsArg = cmd.stream()
                    .filter(arg -> arg.startsWith("--kubelet-arg=node-labels="))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("node-labels arg missing"));
            Map<String, String> labels = parseNodeLabels(nodeLabelsArg);
            assertEquals("us-west-2a", labels.get("topology.kubernetes.io/zone"));
            assertEquals("us-west-2", labels.get("topology.kubernetes.io/region"));
        }

        @Test
        void userLabelsCannotOverwriteReservedKeys() {
            Cluster cluster = new Cluster();
            cluster.setName("prod-cluster");
            cluster.setAccountId("123456789012");
            cluster.setArn("arn:aws:eks:us-west-2:123456789012:cluster/prod-cluster");

            Nodegroup nodegroup = new Nodegroup();
            nodegroup.setNodegroupName("worker-group");
            nodegroup.setCapacityType("ON_DEMAND");
            nodegroup.setInstanceTypes(List.of("m5.large"));
            nodegroup.setLabels(Map.of(
                    "topology.kubernetes.io/zone", "fake-zone",
                    "topology.kubernetes.io/region", "fake-region",
                    "eks.amazonaws.com/capacityType", "FAKE_CAPACITY",
                    "eks.amazonaws.com/nodegroup", "fake-group",
                    "eks.amazonaws.com/nodegroup-image", "fake-image",
                    "node.kubernetes.io/instance-type", "fake-type",
                    "custom-label", "valid-value"
            ));
            nodeGroupStorage.put("us-west-2::prod-cluster/worker-group", nodegroup);

            manager.startCluster(cluster);

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<String>> cmdCaptor = ArgumentCaptor.forClass(List.class);
            verify(builder).withCmd(cmdCaptor.capture());
            List<String> cmd = cmdCaptor.getValue();

            String nodeLabelsArg = cmd.stream()
                    .filter(arg -> arg.startsWith("--kubelet-arg=node-labels="))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("node-labels arg missing"));
            Map<String, String> labels = parseNodeLabels(nodeLabelsArg);

            assertEquals("us-west-2a", labels.get("topology.kubernetes.io/zone"));
            assertEquals("us-west-2", labels.get("topology.kubernetes.io/region"));
            assertEquals("ON_DEMAND", labels.get("eks.amazonaws.com/capacityType"));
            assertEquals("worker-group", labels.get("eks.amazonaws.com/nodegroup"));
            assertEquals("ami-eks-k3s", labels.get("eks.amazonaws.com/nodegroup-image"));
            assertEquals("m5.large", labels.get("node.kubernetes.io/instance-type"));
            assertEquals("valid-value", labels.get("custom-label"));
        }

        @Test
        void unrecognizedInstanceTypeFallsBackToDefaultCatalogType() {
            Cluster cluster = new Cluster();
            cluster.setName("prod-cluster");
            cluster.setAccountId("123456789012");
            cluster.setArn("arn:aws:eks:us-west-2:123456789012:cluster/prod-cluster");

            Nodegroup nodegroup = new Nodegroup();
            nodegroup.setNodegroupName("custom-group");
            nodegroup.setInstanceTypes(List.of("nonexistent.nano"));
            nodeGroupStorage.put("us-west-2::prod-cluster/custom-group", nodegroup);

            manager.startCluster(cluster);

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<String>> cmdCaptor = ArgumentCaptor.forClass(List.class);
            verify(builder).withCmd(cmdCaptor.capture());
            List<String> cmd = cmdCaptor.getValue();

            String nodeLabelsArg = cmd.stream()
                    .filter(arg -> arg.startsWith("--kubelet-arg=node-labels="))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("node-labels arg missing"));
            Map<String, String> labels = parseNodeLabels(nodeLabelsArg);
            assertEquals("m5.large", labels.get("node.kubernetes.io/instance-type"));
        }

        @Test
        void nodegroupImageLabelIsTheCustomAmiOfALaunchTemplateInTheClustersRegion() {
            Cluster cluster = new Cluster();
            cluster.setName("prod-cluster");
            cluster.setAccountId("123456789012");
            cluster.setArn("arn:aws:eks:us-west-2:123456789012:cluster/prod-cluster");

            Nodegroup nodegroup = new Nodegroup();
            nodegroup.setNodegroupName("custom-ami-group");
            nodegroup.setVersion("1.30");
            nodegroup.setAmiType("AL2_x86_64");
            nodegroup.setLaunchTemplate(Map.of("id", "lt-0123456789abcdef0", "version", "2"));
            nodeGroupStorage.put("us-west-2::prod-cluster/custom-ami-group", nodegroup);

            LaunchTemplateData launchTemplate = new LaunchTemplateData();
            launchTemplate.setImageId("ami-0fedcba9876543210");
            Ec2Service ec2 = Mockito.mock(Ec2Service.class);
            when(ec2.resolveLaunchTemplateData("us-west-2", "lt-0123456789abcdef0", null, "2")).thenReturn(launchTemplate);
            manager.setEc2Service(ec2);

            manager.startCluster(cluster);

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<String>> cmdCaptor = ArgumentCaptor.forClass(List.class);
            verify(builder).withCmd(cmdCaptor.capture());
            String nodeLabelsArg = cmdCaptor.getValue().stream()
                    .filter(arg -> arg.startsWith("--kubelet-arg=node-labels="))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("node-labels arg missing"));
            assertEquals("ami-0fedcba9876543210", parseNodeLabels(nodeLabelsArg).get("eks.amazonaws.com/nodegroup-image"));
        }

        @Test
        void nodegroupImageLabelIsTheRecommendedAmiOfItsVersionAndAmiTypeNotItsReleaseVersion() {
            Cluster cluster = new Cluster();
            cluster.setName("prod-cluster");
            cluster.setAccountId("123456789012");
            cluster.setArn("arn:aws:eks:us-west-2:123456789012:cluster/prod-cluster");

            Nodegroup nodegroup = new Nodegroup();
            nodegroup.setNodegroupName("versioned-group");
            nodegroup.setVersion("1.30");
            nodegroup.setAmiType("AL2_x86_64");
            nodegroup.setReleaseVersion("1.30.10-20230404");
            nodeGroupStorage.put("us-west-2::prod-cluster/versioned-group", nodegroup);

            manager.startCluster(cluster);

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<String>> cmdCaptor = ArgumentCaptor.forClass(List.class);
            verify(builder).withCmd(cmdCaptor.capture());
            List<String> cmd = cmdCaptor.getValue();

            String nodeLabelsArg = cmd.stream()
                    .filter(arg -> arg.startsWith("--kubelet-arg=node-labels="))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("node-labels arg missing"));
            Map<String, String> labels = parseNodeLabels(nodeLabelsArg);
            assertEquals("ami-0abcdef1234567890", labels.get("eks.amazonaws.com/nodegroup-image"));
        }

        private static Map<String, String> parseNodeLabels(String nodeLabelsArg) {
            String raw = nodeLabelsArg.substring("--kubelet-arg=node-labels=".length());
            Map<String, String> map = new LinkedHashMap<>();
            for (String pair : raw.split(",")) {
                String[] kv = pair.split("=", 2);
                map.put(kv[0], kv.length > 1 ? kv[1] : "");
            }
            return map;
        }

        @Test
        void signingKeyFilesWrittenWithRestrictivePermissions(@TempDir Path tempDir) throws Exception {
            when(eks.irsaSigningKey()).thenReturn(true);
            when(eks.dataPath()).thenReturn(tempDir.toString());

            String issuer = "https://oidc.eks.us-east-1.amazonaws.com/id/TESTISSUER";
            ClusterOidcKey key = new ClusterOidcKey(issuer, "kid-1", "pubKeyBase64", "privKeyBase64");
            when(oidcService.ensureKeyForAccount(anyString(), anyString(), anyString())).thenReturn(key);
            when(oidcService.exportSigningKeyPem(key)).thenReturn("-----BEGIN PRIVATE KEY-----\npriv\n-----END PRIVATE KEY-----\n");
            when(oidcService.exportPublicKeyPem(key)).thenReturn("-----BEGIN PUBLIC KEY-----\npub\n-----END PUBLIC KEY-----\n");

            Cluster cluster = new Cluster();
            cluster.setName("perm-cluster");

            manager.startCluster(cluster);

            Path keysDir = manager.resolveKeysDir(cluster);
            Path privFile = keysDir.resolve(EksClusterManager.SA_SIGNING_KEY_FILE);
            Path pubFile = keysDir.resolve(EksClusterManager.SA_PUBLIC_KEY_FILE);

            try {
                Set<PosixFilePermission> dirPerms = Files.getPosixFilePermissions(keysDir);
                assertEquals(PosixFilePermissions.fromString("rwx------"), dirPerms);

                Set<PosixFilePermission> privPerms = Files.getPosixFilePermissions(privFile);
                assertEquals(PosixFilePermissions.fromString("rw-------"), privPerms);

                Set<PosixFilePermission> pubPerms = Files.getPosixFilePermissions(pubFile);
                assertEquals(PosixFilePermissions.fromString("rw-------"), pubPerms);
            } catch (UnsupportedOperationException ignored) {
                // Ignore on non-POSIX platforms
            }
        }

        @Test
        void twoAccountsWithSameClusterNameHaveIsolatedSigningKeyFiles(@TempDir Path tempDir) throws Exception {
            when(eks.irsaSigningKey()).thenReturn(true);
            when(eks.dataPath()).thenReturn(tempDir.toString());

            String clusterName = "shared-cluster";

            Cluster cluster1 = new Cluster();
            cluster1.setName(clusterName);
            cluster1.setAccountId("111122223333");
            cluster1.setArn("arn:aws:eks:us-east-1:111122223333:cluster/" + clusterName);
            String issuer1 = "https://oidc.eks.us-east-1.amazonaws.com/id/ISSUER1111";
            cluster1.setIdentity(new ClusterIdentity(new OidcIdentity(issuer1)));
            ClusterOidcKey key1 = new ClusterOidcKey(issuer1, "kid-1", "pub1", "priv1");

            Cluster cluster2 = new Cluster();
            cluster2.setName(clusterName);
            cluster2.setAccountId("444455556666");
            cluster2.setArn("arn:aws:eks:us-east-1:444455556666:cluster/" + clusterName);
            String issuer2 = "https://oidc.eks.us-east-1.amazonaws.com/id/ISSUER4444";
            cluster2.setIdentity(new ClusterIdentity(new OidcIdentity(issuer2)));
            ClusterOidcKey key2 = new ClusterOidcKey(issuer2, "kid-2", "pub2", "priv2");

            Cluster cluster3 = new Cluster();
            cluster3.setName(clusterName);
            cluster3.setAccountId("111122223333");
            cluster3.setArn("arn:aws:eks:eu-west-1:111122223333:cluster/" + clusterName);
            String issuer3 = "https://oidc.eks.eu-west-1.amazonaws.com/id/ISSUER3333";
            cluster3.setIdentity(new ClusterIdentity(new OidcIdentity(issuer3)));
            ClusterOidcKey key3 = new ClusterOidcKey(issuer3, "kid-3", "pub3", "priv3");

            when(oidcService.exportSigningKeyPem(key1)).thenReturn("priv-key-1");
            when(oidcService.exportPublicKeyPem(key1)).thenReturn("pub-key-1");
            when(oidcService.exportSigningKeyPem(key2)).thenReturn("priv-key-2");
            when(oidcService.exportPublicKeyPem(key2)).thenReturn("pub-key-2");
            when(oidcService.exportSigningKeyPem(key3)).thenReturn("priv-key-3");
            when(oidcService.exportPublicKeyPem(key3)).thenReturn("pub-key-3");

            EksClusterManager.SigningKeyFiles files1 = manager.writeSigningKeyFiles(cluster1, key1);
            EksClusterManager.SigningKeyFiles files2 = manager.writeSigningKeyFiles(cluster2, key2);
            EksClusterManager.SigningKeyFiles files3 = manager.writeSigningKeyFiles(cluster3, key3);

            assertNotNull(files1);
            assertNotNull(files2);
            assertNotNull(files3);
            assertNotEquals(files1.signingKeyPath(), files2.signingKeyPath());
            assertNotEquals(files1.signingKeyPath(), files3.signingKeyPath());
            assertNotEquals(files2.signingKeyPath(), files3.signingKeyPath());

            Path expectedDir1 = tempDir.resolve("keys").resolve("111122223333").resolve("us-east-1").resolve(clusterName);
            Path expectedDir2 = tempDir.resolve("keys").resolve("444455556666").resolve("us-east-1").resolve(clusterName);
            Path expectedDir3 = tempDir.resolve("keys").resolve("111122223333").resolve("eu-west-1").resolve(clusterName);
            assertEquals(expectedDir1, manager.resolveKeysDir(cluster1));
            assertEquals(expectedDir2, manager.resolveKeysDir(cluster2));
            assertEquals(expectedDir3, manager.resolveKeysDir(cluster3));

            assertEquals("priv-key-1", Files.readString(files1.signingKeyPath()));
            assertEquals("pub-key-1", Files.readString(files1.publicKeyPath()));
            assertEquals("priv-key-2", Files.readString(files2.signingKeyPath()));
            assertEquals("pub-key-2", Files.readString(files2.publicKeyPath()));
            assertEquals("priv-key-3", Files.readString(files3.signingKeyPath()));
            assertEquals("pub-key-3", Files.readString(files3.publicKeyPath()));
        }
    }

    @Nested
    class NativeClusterRuntime {

        private EmulatorConfig config;
        private EmulatorConfig.EksServiceConfig eks;
        private ContainerLifecycleManager lifecycleManager;
        private ContainerBuilder containerBuilder;
        private ContainerBuilder.Builder builder;
        private PortAllocator portAllocator;
        private EksClusterManager manager;

        @BeforeEach
        void setUp() {
            config = Mockito.mock(EmulatorConfig.class);
            EmulatorConfig.ServicesConfig services = Mockito.mock(EmulatorConfig.ServicesConfig.class);
            eks = Mockito.mock(EmulatorConfig.EksServiceConfig.class);
            when(config.services()).thenReturn(services);
            when(services.eks()).thenReturn(eks);
            when(eks.defaultImage()).thenReturn("rancher/k3s:v1.36.0-k3s1");
            when(eks.imageTemplate()).thenReturn(Optional.empty());
            when(eks.apiServerBasePort()).thenReturn(6500);
            when(eks.apiServerMaxPort()).thenReturn(6599);
            when(eks.dockerNetwork()).thenReturn(Optional.empty());
            when(eks.disableCni()).thenReturn(false);
            when(eks.iamAuthWebhook()).thenReturn(false);
            when(eks.ecrRegistryMirror()).thenReturn(false);
            when(eks.imds()).thenReturn(false);
            when(eks.endpointMode()).thenReturn("host");
            when(config.defaultAccountId()).thenReturn("000000000000");

            lifecycleManager = Mockito.mock(ContainerLifecycleManager.class);
            when(lifecycleManager.create(any())).thenReturn("container-id");
            when(lifecycleManager.startCreated(any(), any())).thenReturn(
                    new ContainerInfo("container-id", Map.of()));

            containerBuilder = Mockito.mock(ContainerBuilder.class);
            builder = Mockito.mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
            when(containerBuilder.newContainer(anyString())).thenReturn(builder);
            when(builder.build()).thenReturn(new ContainerSpec("test-image"));

            portAllocator = Mockito.mock(PortAllocator.class);
            when(portAllocator.allocate(6500, 6599)).thenReturn(6500);

            RegionResolver regionResolver = Mockito.mock(RegionResolver.class);
            when(regionResolver.getAccountId()).thenReturn("000000000000");
            when(regionResolver.getDefaultRegion()).thenReturn("us-east-1");
            when(regionResolver.buildGlobalArn(anyString(), anyString(), anyString())).thenAnswer(invocation ->
                    "arn:aws:" + invocation.getArgument(0) + "::" + invocation.getArgument(1) + ":" + invocation.getArgument(2));

            manager = EksClusterManagers.create(containerBuilder, lifecycleManager,
                    Mockito.mock(ContainerDetector.class), portAllocator,
                    Mockito.mock(DockerHostResolver.class), Mockito.mock(EcrRegistryManager.class),
                    config, regionResolver, null, Mockito.mock(EksOidcService.class));
        }

        @Test
        void nodeGroupTypeControlsContainerAndSynthesizedInstance() {
            DockerClient dockerClient = Mockito.mock(DockerClient.class, Mockito.RETURNS_DEEP_STUBS);
            Info host = Mockito.mock(Info.class);
            when(host.getMemTotal()).thenReturn(16L * 1024 * 1024 * 1024);
            when(host.getNCPU()).thenReturn(8);
            when(dockerClient.infoCmd().exec()).thenReturn(host);
            when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);

            Cluster cluster = new Cluster();
            cluster.setName("capacity-cluster");
            cluster.setNodeInstanceType(manager.selectNodeInstanceType("t3.medium"));
            manager.startCluster(cluster);

            Ec2InstanceTypeCatalog catalog = new Ec2InstanceTypeCatalog();
            EksNodeCapacity.Limits limits = EksNodeCapacity.calculate(
                    catalog.find("t3.medium").orElseThrow(), host.getMemTotal(), host.getNCPU(), 0, 0);
            verify(builder).withMemoryBytes(limits.memoryBytes());
            verify(builder).withCpuUnits(limits.vcpus() * 1024);
            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<String>> cmdCaptor = ArgumentCaptor.forClass(List.class);
            verify(builder).withCmd(cmdCaptor.capture());
            List<String> expectedArgs = new ArrayList<>();
            limits.addKubeletArgs(expectedArgs);
            assertTrue(cmdCaptor.getValue().containsAll(expectedArgs));
            assertEquals("t3.medium", manager.synthesizeClusterNodeInstance(
                    cluster, "172.17.0.2", "us-east-1", "000000000000").getInstanceType());
        }

        @Test
        void configuredSizingTypeSizesTheContainerButNotWhatTheApiReports() {
            when(eks.nodeInstanceType()).thenReturn(Optional.of(" t2.2xlarge "));
            Info host = stubDockerHost(64L * 1024 * 1024 * 1024, 16);

            Cluster cluster = new Cluster();
            cluster.setName("sized-cluster");
            cluster.setNodeInstanceType(manager.selectNodeInstanceType("t3.small"));
            manager.startCluster(cluster);

            Ec2InstanceTypeCatalog catalog = new Ec2InstanceTypeCatalog();
            EksNodeCapacity.Limits limits = EksNodeCapacity.calculate(
                    catalog.find("t2.2xlarge").orElseThrow(), host.getMemTotal(), host.getNCPU(), 0, 0);
            verify(builder).withMemoryBytes(limits.memoryBytes());
            verify(builder).withCpuUnits(limits.vcpus() * 1024);
            assertEquals("t3.small", cluster.getNodeInstanceType());
            assertEquals("t3.small", manager.synthesizeClusterNodeInstance(
                    cluster, "172.17.0.2", "us-east-1", "000000000000").getInstanceType());
            assertEquals("t2.2xlarge", manager.sizingInstanceType(cluster));
        }

        @Test
        void ceilingsStillApplyOnTopOfTheConfiguredSizingType() {
            when(eks.nodeInstanceType()).thenReturn(Optional.of("t2.2xlarge"));
            when(eks.maxMemoryMib()).thenReturn(4096);
            when(eks.maxVcpus()).thenReturn(2);
            Info host = stubDockerHost(64L * 1024 * 1024 * 1024, 16);

            Cluster cluster = new Cluster();
            cluster.setName("capped-sized-cluster");
            manager.startCluster(cluster);

            EksNodeCapacity.Limits limits = EksNodeCapacity.calculate(new Ec2InstanceTypeCatalog()
                    .find("t2.2xlarge").orElseThrow(), host.getMemTotal(), host.getNCPU(), 4096, 2);
            verify(builder).withMemoryBytes(limits.memoryBytes());
            verify(builder).withCpuUnits(2 * 1024);
        }

        @Test
        void sizingTypeAbsentFromTheCatalogIsIgnored() {
            when(eks.nodeInstanceType()).thenReturn(Optional.of("x9.imaginary"));
            Cluster cluster = new Cluster();
            cluster.setNodeInstanceType("t3.small");

            assertEquals("t3.small", manager.sizingInstanceType(cluster));

            when(eks.nodeInstanceType()).thenReturn(Optional.of("  "));
            assertEquals("t3.small", manager.sizingInstanceType(cluster));
        }

        private Info stubDockerHost(long memoryBytes, int cpus) {
            DockerClient dockerClient = Mockito.mock(DockerClient.class, Mockito.RETURNS_DEEP_STUBS);
            Info host = Mockito.mock(Info.class);
            when(host.getMemTotal()).thenReturn(memoryBytes);
            when(host.getNCPU()).thenReturn(cpus);
            when(dockerClient.infoCmd().exec()).thenReturn(host);
            when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
            return host;
        }

        /**
         * The IMDS forward resolves Floci's host in the node, which on a Linux host is {@code host.docker.internal}
         * when Floci runs natively: the node is given that name whenever IMDS is on, as for the ECR mirror and the
         * token webhook, which are both off here.
         */
        @ParameterizedTest
        @ValueSource(booleans = {true, false})
        void aNodeWithImdsResolvesFlocisHostOnLinux(boolean imds) {
            when(eks.imds()).thenReturn(imds);
            stubDockerHost(16L * 1024 * 1024 * 1024, 8);

            Cluster cluster = new Cluster();
            cluster.setName("imds-host-cluster");
            manager.startCluster(cluster);

            verify(builder, imds ? Mockito.times(1) : never()).withHostDockerInternalOnLinux();
        }

        @Test
        void hostTooSmallLeavesClusterUnboundedAndStarting() {
            DockerClient dockerClient = Mockito.mock(DockerClient.class, Mockito.RETURNS_DEEP_STUBS);
            Info host = Mockito.mock(Info.class);
            when(host.getMemTotal()).thenReturn(1024L * 1024 * 1024);
            when(host.getNCPU()).thenReturn(2);
            when(dockerClient.infoCmd().exec()).thenReturn(host);
            when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);

            Cluster cluster = new Cluster();
            cluster.setName("small-host");
            assertDoesNotThrow(() -> manager.startCluster(cluster));
            verify(builder, never()).withMemoryBytes(Mockito.anyLong());
            verify(builder, never()).withCpuUnits(Mockito.anyInt());
            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<String>> cmdCaptor = ArgumentCaptor.forClass(List.class);
            verify(builder).withCmd(cmdCaptor.capture());
            assertFalse(cmdCaptor.getValue().stream().anyMatch(arg -> arg.contains("reserved=")
                    || arg.contains("eviction-hard=")));
        }

        @Test
        void explicitCeilingSurvivesMissingDockerHostInformation() {
            when(eks.maxMemoryMib()).thenReturn(512);
            when(eks.maxVcpus()).thenReturn(1);
            Cluster cluster = new Cluster();
            cluster.setName("capped-cluster");

            manager.startCluster(cluster);

            verify(builder).withMemoryBytes(512L * 1024 * 1024);
            verify(builder).withCpuUnits(1024);
            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<String>> cmdCaptor = ArgumentCaptor.forClass(List.class);
            verify(builder).withCmd(cmdCaptor.capture());
            assertFalse(cmdCaptor.getValue().stream().anyMatch(arg -> arg.contains("reserved=")
                    || arg.contains("eviction-hard=")));
        }

        @Test
        void resolveClusterImageMapsSupportedVersions() {
            Cluster cluster = new Cluster();
            cluster.setName("test-cluster");
            cluster.setExplicitVersion(true);

            cluster.setVersion("1.28");
            assertEquals("rancher/k3s:v1.28.15-k3s1", manager.resolveClusterImage(cluster));

            cluster.setVersion("1.29");
            assertEquals("rancher/k3s:v1.29.14-k3s1", manager.resolveClusterImage(cluster));

            cluster.setVersion("1.30");
            assertEquals("rancher/k3s:v1.30.10-k3s1", manager.resolveClusterImage(cluster));

            cluster.setVersion("1.31");
            assertEquals("rancher/k3s:v1.31.5-k3s1", manager.resolveClusterImage(cluster));

            cluster.setVersion("1.32");
            assertEquals("rancher/k3s:v1.32.2-k3s1", manager.resolveClusterImage(cluster));

            cluster.setVersion("1.33");
            assertEquals("rancher/k3s:v1.33.1-k3s1", manager.resolveClusterImage(cluster));

            cluster.setVersion("1.34");
            assertEquals("rancher/k3s:v1.34.1-k3s1", manager.resolveClusterImage(cluster));

            cluster.setVersion("1.35");
            assertEquals("rancher/k3s:v1.35.0-k3s1", manager.resolveClusterImage(cluster));

            cluster.setVersion("1.36");
            assertEquals("rancher/k3s:v1.36.0-k3s1", manager.resolveClusterImage(cluster));

            cluster.setVersion("1.37");
            assertEquals("rancher/k3s:v1.37.0-k3s1", manager.resolveClusterImage(cluster));
        }

        @Test
        void resolveClusterImageDynamicallyFormatsUnmappedVersions() {
            Cluster cluster = new Cluster();
            cluster.setName("future-cluster");
            cluster.setExplicitVersion(true);
            cluster.setVersion("1.38");

            assertEquals("rancher/k3s:v1.38.0-k3s1", manager.resolveClusterImage(cluster));
        }

        @Test
        void resolveClusterImageFallsBackToDefaultWhenVersionNullOrDefaultWithoutExplicit() {
            Cluster cluster = new Cluster();
            cluster.setName("test-cluster");
            cluster.setVersion(null);
            assertEquals("rancher/k3s:v1.36.0-k3s1", manager.resolveClusterImage(cluster));

            cluster.setVersion("1.29");
            cluster.setExplicitVersion(false);
            assertEquals("rancher/k3s:v1.36.0-k3s1", manager.resolveClusterImage(cluster));

            cluster.setExplicitVersion(true);
            assertEquals("rancher/k3s:v1.29.14-k3s1", manager.resolveClusterImage(cluster));
        }

        @Test
        void resolveClusterImageFallsBackToThePinnedK3sImageWhenNoDefaultIsConfigured() {
            when(eks.defaultImage()).thenReturn(" ");
            Cluster cluster = new Cluster();
            cluster.setName("test-cluster");

            assertEquals(EksClusterManager.DEFAULT_K3S_IMAGE, manager.resolveClusterImage(cluster));
            assertTrue(EksClusterManager.SUPPORTED_K8S_VERSIONS.containsValue(EksClusterManager.DEFAULT_K3S_IMAGE));
        }

        @Test
        void resolveClusterImagePreservesExplicitVersionAcrossSerializationRoundTrip() throws Exception {
            ObjectMapper mapper = JacksonConfig.jsonMapper();

            // Cluster with explicit version 1.29 (matching default version string)
            Cluster explicit129 = new Cluster();
            explicit129.setName("explicit-129");
            explicit129.setVersion("1.29");
            explicit129.setExplicitVersion(true);

            String jsonExplicit = mapper.writeValueAsString(explicit129);
            assertTrue(jsonExplicit.contains("\"explicitVersion\":true"));

            Cluster reloadedExplicit = mapper.readValue(jsonExplicit, Cluster.class);
            assertTrue(reloadedExplicit.isExplicitVersion());
            assertEquals("rancher/k3s:v1.29.14-k3s1", manager.resolveClusterImage(reloadedExplicit));

            // Cluster without explicit version
            Cluster unversioned = new Cluster();
            unversioned.setName("unversioned");
            unversioned.setVersion("1.29");
            unversioned.setExplicitVersion(false);

            String jsonUnversioned = mapper.writeValueAsString(unversioned);
            assertFalse(jsonUnversioned.contains("explicitVersion"));

            Cluster reloadedUnversioned = mapper.readValue(jsonUnversioned, Cluster.class);
            assertFalse(reloadedUnversioned.isExplicitVersion());
            assertEquals("rancher/k3s:v1.36.0-k3s1", manager.resolveClusterImage(reloadedUnversioned));
        }

        @Test
        void resolveClusterImageUsesConfiguredImageTemplate() {
            when(eks.imageTemplate()).thenReturn(Optional.of("internal.registry.io/k3s:v%s-custom"));

            Cluster cluster = new Cluster();
            cluster.setName("test-cluster");
            cluster.setVersion("1.31");

            assertEquals("internal.registry.io/k3s:v1.31-custom", manager.resolveClusterImage(cluster));
        }

        @Test
        void defaultPodCidrConstantIsK3sStandard() {
            assertEquals("10.42.0.0/16", EksClusterManager.DEFAULT_POD_CIDR);
        }

        @Test
        void buildServerArgsPropagatesServiceAndPodCidr() {
            List<String> args = EksClusterManager.buildServerArgs(false, "172.20.0.0/16", "10.44.0.0/16");
            assertTrue(args.contains("--service-cidr=172.20.0.0/16"));
            assertTrue(args.contains("--cluster-cidr=10.44.0.0/16"));
            assertTrue(args.contains("--disable=local-storage"));
            assertFalse(args.contains("--flannel-backend=none"));
        }

        @Test
        void buildServerArgsWithDisableCniAndCidrs() {
            List<String> args = EksClusterManager.buildServerArgs(true, "10.100.0.0/16", "10.42.0.0/16");
            assertTrue(args.contains("--flannel-backend=none"));
            assertTrue(args.contains("--disable-network-policy"));
            assertTrue(args.contains("--disable-kube-proxy"));
            assertTrue(args.contains("--disable=local-storage"));
            assertTrue(args.contains("--service-cidr=10.100.0.0/16"));
            assertTrue(args.contains("--cluster-cidr=10.42.0.0/16"));
        }

        @Test
        void startClusterCleansUpContainerOnStartFailure() {
            when(lifecycleManager.startCreated(any(), any()))
                    .thenThrow(new RuntimeException("Container failed to boot"));

            Cluster cluster = new Cluster();
            cluster.setName("fail-cluster");
            cluster.setVersion("1.30");

            assertThrows(RuntimeException.class, () -> manager.startCluster(cluster));
            verify(lifecycleManager).removeIfExists("floci-aws-eks-fail-cluster");
            verify(lifecycleManager).removeIfExistsStrict("floci-aws-eks-fail-cluster", true);
        }
    }

    @Nested
    class RegisterPodIdentityWebhook {

        @TempDir
        Path tempDir;

        private static final String CA_PEM = "-----BEGIN CERTIFICATE-----\nfloci-root-ca\n-----END CERTIFICATE-----\n";

        private EmulatorConfig config;
        private EmulatorConfig.EksServiceConfig eks;
        private EmulatorConfig.TlsConfig tls;
        private ContainerLifecycleManager lifecycleManager;
        private DockerClient dockerClient;
        private CopyArchiveToContainerCmd copyCmd;
        private ContainerBuilder containerBuilder;
        private ContainerReachableEndpoint reachableEndpoint;
        private EksClusterManager manager;

        @BeforeEach
        void setUp() {
            config = Mockito.mock(EmulatorConfig.class);
            EmulatorConfig.ServicesConfig services = Mockito.mock(EmulatorConfig.ServicesConfig.class);
            eks = Mockito.mock(EmulatorConfig.EksServiceConfig.class);
            tls = Mockito.mock(EmulatorConfig.TlsConfig.class);
            when(config.services()).thenReturn(services);
            when(services.eks()).thenReturn(eks);
            when(config.tls()).thenReturn(tls);
            when(config.port()).thenReturn(4566);
            when(eks.podIdentityWebhook()).thenReturn(true);
            when(eks.dataPath()).thenReturn(tempDir.toString());
            when(eks.defaultImage()).thenReturn("rancher/k3s:v1.30.0-k3s1");
            when(eks.dockerNetwork()).thenReturn(Optional.empty());
            when(eks.endpointMode()).thenReturn("host");
            when(config.defaultAccountId()).thenReturn("000000000000");
            when(tls.enabled()).thenReturn(true);

            lifecycleManager = Mockito.mock(ContainerLifecycleManager.class);
            dockerClient = Mockito.mock(DockerClient.class);
            copyCmd = Mockito.mock(CopyArchiveToContainerCmd.class, Mockito.RETURNS_SELF);
            when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
            when(dockerClient.copyArchiveToContainerCmd(anyString())).thenReturn(copyCmd);
            when(lifecycleManager.create(any())).thenReturn("container-1");
            when(lifecycleManager.startCreated(any(), any()))
                    .thenReturn(new ContainerInfo("container-1", Map.of()));

            containerBuilder = Mockito.mock(ContainerBuilder.class);
            ContainerBuilder.Builder builder = Mockito.mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
            when(containerBuilder.newContainer(anyString())).thenReturn(builder);
            when(builder.build()).thenReturn(new ContainerSpec("test-image"));

            DockerHostResolver dockerHostResolver = Mockito.mock(DockerHostResolver.class);
            when(dockerHostResolver.resolve()).thenReturn("host.docker.internal");

            RegionResolver regionResolver = Mockito.mock(RegionResolver.class);
            when(regionResolver.getAccountId()).thenReturn("000000000000");
            when(regionResolver.getDefaultRegion()).thenReturn("us-east-1");
            when(regionResolver.buildGlobalArn(anyString(), anyString(), anyString())).thenAnswer(invocation ->
                    "arn:aws:" + invocation.getArgument(0) + "::" + invocation.getArgument(1) + ":" + invocation.getArgument(2));

            FlociCertificateAuthority certificateAuthority = inlineMock(FlociCertificateAuthority.class);
            when(certificateAuthority.caPem()).thenReturn(CA_PEM);

            reachableEndpoint = EksTestEndpoints.dockerHostEndpoint();

            manager = new EksClusterManager(
                    containerBuilder, lifecycleManager,
                    Mockito.mock(ContainerDetector.class), Mockito.mock(PortAllocator.class),
                    dockerHostResolver, Mockito.mock(EcrRegistryManager.class), config,
                    regionResolver, null, null, certificateAuthority, null, null, 0L, new Ec2ImageCatalog(),
                    reachableEndpoint);
        }

        @Test
        void aClusterThatHadTheBlockStorageProvisionerGetsTheEmptyManifestOnceBlockStorageIsOff() throws Exception {
            Path localCopy = blockStorageCopy();
            Files.createDirectories(localCopy.getParent());
            Files.writeString(localCopy, "kind: Deployment\n");

            manager.applyBlockStorage("container-1", cluster());

            verify(dockerClient).copyArchiveToContainerCmd("container-1");
            verify(copyCmd).withRemotePath("/var/lib/rancher/k3s");
            assertEquals(EksClusterManager.BLOCK_STORAGE_MANIFEST_REMOVED, Files.readString(localCopy));
        }

        @Test
        void aClusterThatNeverHadTheBlockStorageProvisionerGetsNoCopy() {
            manager.applyBlockStorage("container-1", cluster());

            verify(dockerClient, never()).copyArchiveToContainerCmd(anyString());
            assertFalse(Files.exists(blockStorageCopy()));
        }

        @Test
        void aClusterWithBlockStorageGetsTheProvisioner() throws Exception {
            when(eks.blockStorageProvisionerImage()).thenReturn("rancher/local-path-provisioner:v0.0.35");
            when(eks.blockStorageHelperImage()).thenReturn("rancher/mirrored-library-busybox:1.37.0");
            Cluster cluster = cluster();
            cluster.setStorageConfig(new StorageConfig(new BlockStorage(true)));

            manager.applyBlockStorage("container-1", cluster);

            verify(dockerClient).copyArchiveToContainerCmd("container-1");
            assertEquals(manager.blockStorageManifest(), Files.readString(blockStorageCopy()));
        }

        @Test
        void aClusterWithComputeGetsTheKindsTheDefaultNodeClassAndTheNamedPoolsAndLosesThemOnceItIsOff()
                throws Exception {
            Cluster cluster = cluster();
            cluster.setComputeConfig(new ComputeConfig(true, List.of("system"), "arn:aws:iam::000000000000:role/eks/auto-node"));
            ResourcesVpcConfig vpc = new ResourcesVpcConfig();
            vpc.setSubnetIds(List.of("subnet-a", "subnet-b"));
            vpc.setClusterSecurityGroupId("sg-cluster");
            cluster.setResourcesVpcConfig(vpc);
            Path localCopy = tempDir.resolve("auto-mode/000000000000/us-east-1/demo")
                    .resolve(EksClusterManager.COMPUTE_MANIFEST_FILE);

            manager.applyCompute("container-1", cluster);

            String manifest = Files.readString(localCopy);
            assertTrue(manifest.contains("name: nodepools.karpenter.sh"));
            assertTrue(manifest.contains("name: nodeclasses.eks.amazonaws.com"));
            assertTrue(manifest.contains("""
                      role: "auto-node"
                      subnetSelectorTerms:
                      - id: subnet-a
                      - id: subnet-b
                      securityGroupSelectorTerms:
                      - id: sg-cluster
                    """));
            assertTrue(manifest.contains("  name: system\n"));
            assertFalse(manifest.contains("name: general-purpose"));

            cluster.setComputeConfig(new ComputeConfig(false, List.of(), null));
            manager.applyCompute("container-1", cluster);

            assertEquals(EksClusterManager.COMPUTE_MANIFEST_REMOVED, Files.readString(localCopy));
        }

        /** A role named like a YAML boolean or number stays a string. */
        @ParameterizedTest
        @ValueSource(strings = {"true", "123", "null"})
        void theNodeClassRoleIsAStringWhateverItsName(String role) throws Exception {
            Cluster cluster = cluster();
            cluster.setComputeConfig(new ComputeConfig(true, List.of(), "arn:aws:iam::000000000000:role/" + role));

            List<JsonNode> objects = JacksonConfig.yamlMapper().readerFor(JsonNode.class)
                    .<JsonNode>readValues(manager.computeManifest(cluster)).readAll();

            JsonNode spec = objects.stream().filter(o -> "NodeClass".equals(o.path("kind").asString())).findFirst()
                    .orElseThrow().path("spec");
            assertTrue(spec.path("role").isString());
            assertEquals(role, spec.path("role").asString());
        }

        /** The running node gets the Auto Mode label while compute is on and loses it once it is off. */
        @Test
        void theRunningNodeIsLabelledAsComputeIsOnOrOff() {
            EksClusterManager spyManager = Mockito.spy(manager);
            doReturn(new ContainerExec.Result(0L, "", "", false)).when(spyManager)
                    .execInContainerForResult(anyString(), any(), anyInt());
            Cluster cluster = cluster();
            String node = spyManager.deriveClusterNodePrivateDnsName(cluster);

            spyManager.applyComputeLabel(cluster, "container-1");
            cluster.setComputeConfig(new ComputeConfig(true, List.of(), null));
            spyManager.applyComputeLabel(cluster, "container-1");
            cluster.setComputeConfig(new ComputeConfig(false, List.of(), null));
            spyManager.applyComputeLabel(cluster, "container-1");

            InOrder order = Mockito.inOrder(spyManager);
            order.verify(spyManager).execInContainerForResult("container-1", new String[]{"kubectl", "label", "node",
                    node, "--overwrite", "eks.amazonaws.com/compute-type=auto"}, 15);
            order.verify(spyManager).execInContainerForResult("container-1", new String[]{"kubectl", "label", "node",
                    node, "--overwrite", "eks.amazonaws.com/compute-type-"}, 15);
            verify(spyManager, times(2)).execInContainerForResult(anyString(), any(), anyInt());
        }

        /**
         * A cluster that turned compute on after it was created keeps its node as it was: the running node loses the
         * label rather than gaining it, and a new node starts without it.
         */
        @Test
        void aNodeOfAClusterThatTurnedComputeOnLaterIsNotLabelled() {
            EksClusterManager spyManager = Mockito.spy(manager);
            doReturn(new ContainerExec.Result(0L, "", "", false)).when(spyManager)
                    .execInContainerForResult(anyString(), any(), anyInt());
            Cluster cluster = cluster();
            cluster.setComputeConfig(new ComputeConfig(true, List.of(), null));
            cluster.setCreatedWithAutoModeCompute(false);
            String node = spyManager.deriveClusterNodePrivateDnsName(cluster);

            spyManager.applyComputeLabel(cluster, "container-1");

            verify(spyManager).execInContainerForResult("container-1", new String[]{"kubectl", "label", "node",
                    node, "--overwrite", "eks.amazonaws.com/compute-type-"}, 15);
            verify(spyManager, times(1)).execInContainerForResult(anyString(), any(), anyInt());
        }

        /** With no subnets or security group known, the terms are empty lists on their keys' lines, which k3s parses. */
        @Test
        void aNodeClassWithoutSubnetsOrASecurityGroupHasEmptyTerms() {
            Cluster cluster = cluster();
            cluster.setComputeConfig(new ComputeConfig(true, List.of("general-purpose"), "arn:aws:iam::000000000000:role/node"));

            String manifest = manager.computeManifest(cluster);

            assertTrue(manifest.contains("  subnetSelectorTerms: []\n  securityGroupSelectorTerms: []\n"));
        }

        @Test
        void computeWithoutANodeRoleGetsTheKindsAlone() {
            Cluster cluster = cluster();
            cluster.setComputeConfig(new ComputeConfig(true, List.of(), null));

            String manifest = manager.computeManifest(cluster);

            assertTrue(manifest.contains("name: nodeclasses.eks.amazonaws.com"));
            assertFalse(manifest.contains("kind: NodeClass\nmetadata:\n  name: default"));
            assertFalse(manifest.contains("kind: NodePool\nmetadata"));
        }

        @Test
        void aClusterWithLoadBalancingGetsTheIngressClassParamsKindAndLosesItOnceItIsOff() throws Exception {
            Cluster cluster = cluster();
            KubernetesNetworkConfig network = new KubernetesNetworkConfig();
            network.setElasticLoadBalancing(new ElasticLoadBalancing(true));
            cluster.setKubernetesNetworkConfig(network);
            Path localCopy = tempDir.resolve("auto-mode/000000000000/us-east-1/demo")
                    .resolve(EksClusterManager.LOAD_BALANCING_MANIFEST_FILE);

            manager.applyLoadBalancing("container-1", cluster);

            assertEquals(manager.loadBalancingManifest(), Files.readString(localCopy));
            assertTrue(manager.loadBalancingManifest().contains("name: ingressclassparams.eks.amazonaws.com"));

            network.setElasticLoadBalancing(new ElasticLoadBalancing(false));
            manager.applyLoadBalancing("container-1", cluster);

            assertEquals(EksClusterManager.LOAD_BALANCING_MANIFEST_REMOVED, Files.readString(localCopy));
            verify(dockerClient, Mockito.times(2)).copyArchiveToContainerCmd("container-1");
        }

        @Test
        void aClusterThatNeverHadLoadBalancingGetsNoCopy() {
            manager.applyLoadBalancing("container-1", cluster());

            verify(dockerClient, never()).copyArchiveToContainerCmd(anyString());
        }

        @Test
        void aClusterWithTheVpcCniAddonGetsTheEniConfigKindAndLosesItOnceTheAddonIsGone() throws Exception {
            EksAddonService addons = Mockito.mock(EksAddonService.class);
            manager.setAddonService(addons);
            Cluster cluster = cluster();
            Path localCopy = tempDir.resolve("addons/000000000000/us-east-1/demo")
                    .resolve(EksClusterManager.VPC_CNI_MANIFEST_FILE);

            when(addons.isInstalled(cluster, EksClusterManager.VPC_CNI_ADDON)).thenReturn(true);
            manager.applyVpcCni("container-1", cluster);

            assertEquals(manager.vpcCniManifest(), Files.readString(localCopy));
            assertTrue(manager.vpcCniManifest().contains("name: eniconfigs.crd.k8s.amazonaws.com"));
            assertTrue(manager.vpcCniManifest().contains("kind: ENIConfig"));

            when(addons.isInstalled(cluster, EksClusterManager.VPC_CNI_ADDON)).thenReturn(false);
            manager.applyVpcCni("container-1", cluster);

            assertEquals(EksClusterManager.VPC_CNI_MANIFEST_REMOVED, Files.readString(localCopy));
            verify(dockerClient, Mockito.times(2)).copyArchiveToContainerCmd("container-1");
        }

        @Test
        void aClusterThatNeverHadTheVpcCniAddonGetsNoCopy() {
            EksAddonService addons = Mockito.mock(EksAddonService.class);
            manager.setAddonService(addons);

            manager.applyVpcCni("container-1", cluster());

            verify(dockerClient, never()).copyArchiveToContainerCmd(anyString());
        }

        @Test
        void anAddonStoreThatCannotBeReadLeavesTheNodeAsItIs() {
            EksAddonService addons = Mockito.mock(EksAddonService.class);
            manager.setAddonService(addons);
            Cluster cluster = cluster();
            when(addons.isInstalled(cluster, EksClusterManager.VPC_CNI_ADDON)).thenThrow(new IllegalStateException("store"));

            manager.applyVpcCni("container-1", cluster);

            verify(dockerClient, never()).copyArchiveToContainerCmd(anyString());
        }

        @Test
        void creatingTheVpcCniAddonInstallsTheKindWithoutAskingTheNode() {
            EksAddonService addons = Mockito.mock(EksAddonService.class);
            manager.setAddonService(addons);
            EksClusterManager spied = Mockito.spy(manager);
            Cluster cluster = cluster();
            cluster.setContainerId("container-1");
            when(addons.isInstalled(cluster, EksClusterManager.VPC_CNI_ADDON)).thenReturn(true);

            assertTrue(spied.vpcCniChanged(cluster));

            verify(spied, never()).execInContainerForResult(anyString(), any(), anyInt());
        }

        @Test
        void theKindIsServedOnceTheNodeReportsItEstablished() {
            EksClusterManager spied = Mockito.spy(manager);
            Cluster cluster = cluster();
            cluster.setContainerId("container-1");
            doReturn(new ContainerExec.Result(0, "", "", false))
                    .when(spied).execInContainerForResult(eq("container-1"), any(), anyInt());

            assertTrue(spied.vpcCniKindServed(cluster));

            verify(spied, Mockito.times(1)).execInContainerForResult(eq("container-1"),
                    argThat(cmd -> cmd != null && List.of(cmd).contains("crd/" + EksClusterManager.VPC_CNI_KIND_CRD)),
                    anyInt());
        }

        @Test
        void theKindIsNotServedWhileTheNodeDoesNotHaveItYet() {
            EksClusterManager spied = Mockito.spy(manager);
            Cluster cluster = cluster();
            cluster.setContainerId("container-1");
            doReturn(new ContainerExec.Result(1, "", "not found", false))
                    .when(spied).execInContainerForResult(eq("container-1"), any(), anyInt());

            assertFalse(spied.vpcCniKindServed(cluster));
        }

        @Test
        void theKindIsNotServedWhenTheNodeCannotBeAsked() {
            EksClusterManager spied = Mockito.spy(manager);
            Cluster cluster = cluster();
            cluster.setContainerId("container-1");
            doThrow(new IllegalStateException("container is not running"))
                    .when(spied).execInContainerForResult(eq("container-1"), any(), anyInt());

            assertFalse(spied.vpcCniKindServed(cluster));
        }

        @Test
        void aNodeThatStartedAgainIsNotAskedForTheKindBeforeItsApiServerAnswered() {
            EksClusterManager spied = Mockito.spy(manager);
            Cluster cluster = cluster();
            cluster.setContainerId("container-1");
            spied.deferGuestSetup("container-1", false);

            assertFalse(spied.vpcCniKindServed(cluster));

            verify(spied, never()).execInContainerForResult(anyString(), any(), anyInt());
        }

        @Test
        void aClusterWithoutANodeServesNoKind() {
            EksClusterManager spied = Mockito.spy(manager);
            Cluster cluster = cluster();
            cluster.setContainerId(null);

            assertFalse(spied.vpcCniKindServed(cluster));

            verify(spied, never()).execInContainerForResult(anyString(), any(), anyInt());
        }

        @Test
        void deletingTheVpcCniAddonDoesNotAskTheNodeForTheKind() {
            EksAddonService addons = Mockito.mock(EksAddonService.class);
            manager.setAddonService(addons);
            EksClusterManager spied = Mockito.spy(manager);
            Cluster cluster = cluster();
            cluster.setContainerId("container-1");
            when(addons.isInstalled(cluster, EksClusterManager.VPC_CNI_ADDON)).thenReturn(true);
            spied.applyVpcCni("container-1", cluster);
            Mockito.clearInvocations(spied);
            when(addons.isInstalled(cluster, EksClusterManager.VPC_CNI_ADDON)).thenReturn(false);

            assertFalse(spied.vpcCniChanged(cluster));

            verify(spied, never()).execInContainerForResult(anyString(), any(), anyInt());
        }

        @Test
        void theVpcCniAddonIsNotReadyWhenTheCopyFailed() {
            EksAddonService addons = Mockito.mock(EksAddonService.class);
            manager.setAddonService(addons);
            EksClusterManager spied = Mockito.spy(manager);
            Cluster cluster = cluster();
            cluster.setContainerId("container-1");
            when(addons.isInstalled(cluster, EksClusterManager.VPC_CNI_ADDON)).thenReturn(true);
            doReturn(false).when(spied).applyVpcCni("container-1", cluster);

            assertTrue(spied.vpcCniChanged(cluster));
        }

        @Test
        void aFailedCopyOfTheKindIsTriedAgainWhenTheNodeIsAskedForIt() throws Exception {
            EksAddonService addons = Mockito.mock(EksAddonService.class);
            manager.setAddonService(addons);
            EksClusterManager spied = Mockito.spy(manager);
            Cluster cluster = cluster();
            cluster.setContainerId("container-1");
            when(addons.isInstalled(cluster, EksClusterManager.VPC_CNI_ADDON)).thenReturn(true);
            doReturn(new ContainerExec.Result(1, "", "not found", false))
                    .when(spied).execInContainerForResult(eq("container-1"), any(), anyInt());
            doThrow(new RuntimeException("Docker copy failed")).when(copyCmd).exec();
            assertFalse(spied.applyVpcCni("container-1", cluster));
            Mockito.doNothing().when(copyCmd).exec();

            assertFalse(spied.vpcCniKindServed(cluster));
            assertFalse(spied.vpcCniKindServed(cluster));

            // the first call above copied again, and the copy that worked is not repeated by the second
            verify(spied, Mockito.times(2)).applyVpcCni("container-1", cluster);
        }

        @Test
        void aCopyThatWorkedIsNotRepeatedWhenTheNodeIsAskedForTheKind() {
            EksAddonService addons = Mockito.mock(EksAddonService.class);
            manager.setAddonService(addons);
            EksClusterManager spied = Mockito.spy(manager);
            Cluster cluster = cluster();
            cluster.setContainerId("container-1");
            when(addons.isInstalled(cluster, EksClusterManager.VPC_CNI_ADDON)).thenReturn(true);
            doReturn(new ContainerExec.Result(1, "", "not found", false))
                    .when(spied).execInContainerForResult(eq("container-1"), any(), anyInt());
            assertTrue(spied.applyVpcCni("container-1", cluster));

            assertFalse(spied.vpcCniKindServed(cluster));

            verify(spied, Mockito.times(1)).applyVpcCni("container-1", cluster);
        }

        @Test
        void theVpcCniAddonIsNotReadyWhileTheNodeIsStillStarting() {
            EksAddonService addons = Mockito.mock(EksAddonService.class);
            manager.setAddonService(addons);
            EksClusterManager spied = Mockito.spy(manager);
            Cluster cluster = cluster();
            cluster.setContainerId("container-1");
            when(addons.isInstalled(cluster, EksClusterManager.VPC_CNI_ADDON)).thenReturn(true);
            spied.deferGuestSetup("container-1", false);

            assertTrue(spied.vpcCniChanged(cluster));

            verify(spied, never()).execInContainerForResult(anyString(), any(), anyInt());
        }

        @Test
        void aVpcCniAddonStoreThatCannotBeReadIsNotReported() {
            EksAddonService addons = Mockito.mock(EksAddonService.class);
            manager.setAddonService(addons);
            Cluster cluster = cluster();
            cluster.setContainerId("container-1");
            when(addons.isInstalled(cluster, EksClusterManager.VPC_CNI_ADDON)).thenThrow(new IllegalStateException("store"));

            assertFalse(manager.vpcCniChanged(cluster));
        }

        @Test
        void aVpcCniChangeOnAClusterWithoutANodeTouchesNothing() {
            EksAddonService addons = Mockito.mock(EksAddonService.class);
            manager.setAddonService(addons);
            Cluster cluster = cluster();
            cluster.setContainerId(null);
            when(addons.isInstalled(cluster, EksClusterManager.VPC_CNI_ADDON)).thenReturn(true);

            manager.vpcCniChanged(cluster);

            Mockito.verifyNoInteractions(addons);
            verify(dockerClient, never()).copyArchiveToContainerCmd(any());
        }

        private Path blockStorageCopy() {
            return tempDir.resolve("auto-mode/000000000000/us-east-1/demo")
                    .resolve(EksClusterManager.BLOCK_STORAGE_MANIFEST_FILE);
        }

        private String writtenManifest() throws Exception {
            return Files.readString(tempDir.resolve("webhook/000000000000/us-east-1/demo")
                    .resolve("floci-eks-pod-identity.yaml"));
        }

        private String writtenCaBundle() throws Exception {
            String encoded = writtenManifest().split("caBundle: \"")[1].split("\"")[0];
            return new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8);
        }

        private void assertTheWebhookIsRemoved(String containerId) throws Exception {
            verify(dockerClient).copyArchiveToContainerCmd(containerId);
            verify(copyCmd).withRemotePath("/var/lib/rancher/k3s");
            assertEquals(EksClusterManager.POD_IDENTITY_MANIFEST_REMOVED, writtenManifest());
        }

        private Cluster adoptSurvivingCluster() {
            when(lifecycleManager.findByName("floci-eks-demo")).thenReturn(Optional.of(containerFromJson(
                    "{\"Id\":\"cid-1\",\"Labels\":{\"io.floci.eks.node-capacity\":\"m5.large:unbounded\","
                            + "\"io.floci.eks.shared-mounts\":\"true\"}}")));
            when(lifecycleManager.adopt("cid-1", List.of(6443), Optional.empty()))
                    .thenReturn(new ContainerInfo("cid-1", Map.of(), Map.of(6443, 6512)));
            Cluster cluster = cluster();
            cluster.setDockerName("floci-eks-demo");
            manager.restoreCluster(cluster);
            return cluster;
        }

        private void flocisDnsServerIsUp() {
            when(eks.embeddedDns()).thenReturn(true);
            when(containerBuilder.embeddedDnsServerIpReachableOn(Optional.empty())).thenReturn(Optional.of("172.18.0.2"));
            when(reachableEndpoint.httpsBaseUrl(true)).thenReturn(Optional.of("https://localhost.floci.io:4566"));
        }

        private void survivingNodeResolvesThrough(String... resolvers) {
            survivingNodeStartedWith(List.of("floci-k3s", "server"), resolvers);
        }

        private void survivingNodeStartedWith(List<String> cmd, String... resolvers) {
            InspectContainerCmd inspect = Mockito.mock(InspectContainerCmd.class);
            InspectContainerResponse response = Mockito.mock(InspectContainerResponse.class);
            ContainerConfig config = Mockito.mock(ContainerConfig.class);
            when(dockerClient.inspectContainerCmd("cid-1")).thenReturn(inspect);
            when(inspect.exec()).thenReturn(response);
            when(response.getHostConfig()).thenReturn(HostConfig.newHostConfig().withDns(resolvers));
            when(response.getConfig()).thenReturn(config);
            when(config.getCmd()).thenReturn(cmd.toArray(String[]::new));
        }

        private Cluster cluster() {
            Cluster cluster = new Cluster();
            cluster.setName("demo");
            cluster.setAccountId("000000000000");
            return cluster;
        }

        @Test
        void configurationCarriesTheCaBundleAndAnHttpsUrl() {
            String manifest = EksClusterManager.buildPodIdentityWebhookConfiguration(
                    "https://host.docker.internal:4566/_floci/eks/clusters/demo/pod-identity-webhook/scope/000000000000", CA_PEM);

            assertTrue(manifest.contains("kind: MutatingWebhookConfiguration"));
            assertTrue(manifest.contains("url: \"https://host.docker.internal:4566"
                    + "/_floci/eks/clusters/demo/pod-identity-webhook/scope/000000000000\""));
            assertTrue(manifest.contains("caBundle: \""
                    + Base64.getEncoder().encodeToString(CA_PEM.getBytes(StandardCharsets.UTF_8)) + "\""));
            assertTrue(manifest.contains("failurePolicy: Ignore"));
            assertTrue(manifest.contains("timeoutSeconds: 3"));
            assertTrue(manifest.contains("operations: [\"CREATE\"]"));
            assertTrue(manifest.contains("resources: [\"pods\"]"));
            assertFalse(manifest.contains("url: \"http://"), "Kubernetes rejects a non-https webhook URL");
        }

        @Test
        void writesTheManifestIntoTheK3sManifestsDirectory() throws Exception {
            manager.registerPodIdentityWebhook("container-1", cluster());

            verify(copyCmd).withRemotePath("/var/lib/rancher/k3s");
            verify(copyCmd).exec();
            String written = Files.readString(tempDir.resolve("webhook/000000000000/us-east-1/demo")
                    .resolve("floci-eks-pod-identity.yaml"));
            assertTrue(written.contains("https://host.docker.internal:4566"
                    + "/_floci/eks/clusters/demo/pod-identity-webhook/scope/000000000000/us-east-1"));
        }

        @Test
        void sameNamedClustersInTwoRegionsKeepTheirLocalFilesApart() {
            // Cluster names are unique only within a Region (#7966); a shared path would let one
            // cluster's token-webhook kubeconfig be copied into the other's container.
            Cluster west = cluster();
            west.setArn("arn:aws:eks:eu-west-1:000000000000:cluster/demo");
            Cluster central = cluster();
            central.setArn("arn:aws:eks:eu-central-1:000000000000:cluster/demo");

            assertEquals(tempDir.resolve("webhook/000000000000/eu-west-1/demo/token-webhook.yaml"),
                    manager.localClusterFile(west, "webhook", "token-webhook.yaml"));
            assertNotEquals(manager.localClusterFile(west, "webhook", "token-webhook.yaml"),
                    manager.localClusterFile(central, "webhook", "token-webhook.yaml"));
        }

        @Test
        void theApiServerCallsFlociByItsHostnameWhenTheNodeResolvesThroughFlocisDns() throws Exception {
            // Floci's own certificate names its hostname but not the container IP the Docker host is
            // in a container, and the node finds the hostname through Floci's DNS server.
            when(eks.embeddedDns()).thenReturn(true);
            when(containerBuilder.embeddedDnsServerIpReachableOn(Optional.empty())).thenReturn(Optional.of("172.18.0.2"));
            when(reachableEndpoint.httpsBaseUrl(true)).thenReturn(Optional.of("https://localhost.floci.io:4566"));

            manager.registerPodIdentityWebhook("container-1", cluster());

            assertTrue(writtenManifest().contains("url: \"https://localhost.floci.io:4566"
                    + "/_floci/eks/clusters/demo/pod-identity-webhook/scope/000000000000/us-east-1\""));
        }

        @Test
        void theApiServerCallsTheDockerHostWhenTheClusterCannotReachFlocisDns() throws Exception {
            when(eks.embeddedDns()).thenReturn(true);
            when(containerBuilder.embeddedDnsServerIpReachableOn(Optional.empty())).thenReturn(Optional.empty());
            when(reachableEndpoint.httpsBaseUrl(true)).thenReturn(Optional.of("https://localhost.floci.io:4566"));

            manager.registerPodIdentityWebhook("container-1", cluster());

            assertTrue(writtenManifest().contains("url: \"https://host.docker.internal:4566/"));
        }

        @Test
        void theApiServerCallsTheDockerHostWhenTheNodeIsNotGivenFlocisDns() throws Exception {
            when(eks.embeddedDns()).thenReturn(false);
            when(containerBuilder.embeddedDnsServerIpReachableOn(Optional.empty())).thenReturn(Optional.of("172.18.0.2"));
            when(reachableEndpoint.httpsBaseUrl(true)).thenReturn(Optional.of("https://localhost.floci.io:4566"));

            manager.registerPodIdentityWebhook("container-1", cluster());

            assertTrue(writtenManifest().contains("url: \"https://host.docker.internal:4566/"));
        }

        @Test
        void aCertificateThatDoesNotNameTheHostRemovesTheWebhook() throws Exception {
            // The API server checks the host against Floci's certificate, so it would refuse every call, and the
            // cluster's data volume may hold a webhook registered under an earlier certificate.
            when(reachableEndpoint.httpsBaseUrl(false)).thenReturn(Optional.empty());

            manager.registerPodIdentityWebhook("container-1", cluster());

            assertTheWebhookIsRemoved("container-1");
        }

        @Test
        void theManifestThatRemovesTheWebhookHoldsNoObjects() {
            // k3s prunes what an earlier version of a manifest created when the new one no longer holds it.
            assertTrue(EksClusterManager.POD_IDENTITY_MANIFEST_REMOVED.lines()
                    .allMatch(line -> line.isBlank() || line.startsWith("#")));
        }

        @Test
        void theCaBundleTrustsAConfiguredCertificateAndKeepsTheLocalCa() throws Exception {
            FlociCertificateAuthority configured = FlociCertificateAuthority.loadOrCreate(tempDir.resolve("configured"));
            when(tls.certPath()).thenReturn(Optional.of(configured.certificatePath().toString()));
            when(tls.keyPath()).thenReturn(Optional.of(tempDir.resolve("server.key").toString()));

            manager.registerPodIdentityWebhook("container-1", cluster());

            assertEquals(configured.caPem() + CA_PEM, writtenCaBundle());
        }

        @Test
        void adoptingASurvivingClusterRewritesItsManifest() throws Exception {
            // The manifest written at creation names the address and certificate Floci had then.
            Cluster cluster = adoptSurvivingCluster();

            assertEquals("cid-1", cluster.getContainerId());
            verify(lifecycleManager, never()).create(any());
            verify(dockerClient).copyArchiveToContainerCmd("cid-1");
            assertTrue(writtenManifest().contains("url: \"https://host.docker.internal:4566"
                    + "/_floci/eks/clusters/demo/pod-identity-webhook/scope/000000000000/us-east-1\""));
        }

        @Test
        void anAdoptedNodeCreatedWithFlocisDnsCallsFlociByItsHostname() throws Exception {
            flocisDnsServerIsUp();
            survivingNodeResolvesThrough("172.18.0.2", "8.8.8.8");

            adoptSurvivingCluster();

            assertTrue(writtenManifest().contains("url: \"https://localhost.floci.io:4566/"));
        }

        @Test
        void anAdoptedNodeCreatedWithoutFlocisDnsCallsTheDockerHost() throws Exception {
            // A container keeps the resolvers it was created with, so the node cannot find Floci's hostname
            // through a DNS server that was not up, or had another address, when it was created.
            flocisDnsServerIsUp();
            survivingNodeResolvesThrough("172.18.0.9");

            adoptSurvivingCluster();

            assertTrue(writtenManifest().contains("url: \"https://host.docker.internal:4566/"));
        }

        @Test
        void anAdoptedNodeStartedWithFlocisResolverFileHandsItsPodsFlocisDns() {
            flocisDnsServerIsUp();
            survivingNodeStartedWith(
                    List.of("floci-k3s", "server", "--resolv-conf=" + EksClusterManager.POD_RESOLV_CONF_PATH),
                    "172.18.0.2");

            assertTrue(manager.podsResolveThroughFloci(adoptSurvivingCluster()));
        }

        @Test
        void anAdoptedNodeStartedWithoutFlocisResolverFileLeavesItsPodsOnK3sResolver() {
            // Created by a Floci that handed pods no resolver file, or by a cluster setting the kubelet's own.
            flocisDnsServerIsUp();
            survivingNodeStartedWith(List.of("floci-k3s", "server"), "172.18.0.2");

            assertFalse(manager.podsResolveThroughFloci(adoptSurvivingCluster()));
        }

        @Test
        void anAdoptedNodeCreatedWhenFlocisDnsHadAnotherAddressLeavesItsPodsWithoutIt() {
            // Its resolver file names the address the DNS server had then.
            flocisDnsServerIsUp();
            survivingNodeStartedWith(
                    List.of("floci-k3s", "server", "--resolv-conf=" + EksClusterManager.POD_RESOLV_CONF_PATH),
                    "172.18.0.9");

            assertFalse(manager.podsResolveThroughFloci(adoptSurvivingCluster()));
        }

        @Test
        void anAdoptedNodeWhoseCommandCannotBeReadHandsItsPodsNoName() {
            flocisDnsServerIsUp();
            InspectContainerCmd inspect = Mockito.mock(InspectContainerCmd.class);
            InspectContainerResponse response = Mockito.mock(InspectContainerResponse.class);
            when(dockerClient.inspectContainerCmd("cid-1")).thenReturn(inspect);
            when(response.getHostConfig()).thenReturn(HostConfig.newHostConfig().withDns(new String[] {"172.18.0.2"}));
            when(response.getConfig()).thenThrow(new IllegalStateException("Docker is not answering"));
            when(inspect.exec()).thenReturn(response);

            assertFalse(manager.podsResolveThroughFloci(adoptSurvivingCluster()));
        }

        @Test
        void aNodeAdoptedWhileFlocisDnsIsDownHandsItsPodsNoName() {
            // As the webhook's URL: decided at adoption, from what the server's address was then.
            survivingNodeStartedWith(
                    List.of("floci-k3s", "server", "--resolv-conf=" + EksClusterManager.POD_RESOLV_CONF_PATH),
                    "172.18.0.2");

            assertFalse(manager.podsResolveThroughFloci(adoptSurvivingCluster()));
        }

        @Test
        void tlsOffRemovesTheWebhook() throws Exception {
            when(tls.enabled()).thenReturn(false);

            manager.registerPodIdentityWebhook("container-1", cluster());

            assertTheWebhookIsRemoved("container-1");
        }

        @Test
        void adoptingAClusterOnceTlsIsOffRemovesItsWebhook() throws Exception {
            when(tls.enabled()).thenReturn(false);

            adoptSurvivingCluster();

            assertTheWebhookIsRemoved("cid-1");
        }

        @Test
        void skipsWhenTheKnobIsOff() {
            when(eks.podIdentityWebhook()).thenReturn(false);

            manager.registerPodIdentityWebhook("container-1", cluster());

            verify(lifecycleManager, never()).getDockerClient();
        }

        @Test
        void registrationFailureLeavesTheClusterRunning() {
            when(copyCmd.exec()).thenThrow(new RuntimeException("no such container"));
            Cluster cluster = cluster();

            manager.startCluster(cluster);

            verify(copyCmd, atLeastOnce()).exec();
            verify(lifecycleManager).startCreated(any(), any());
            assertEquals("container-1", cluster.getContainerId());
        }
    }

    @Nested
    class ControlPlaneLogs {

        private EmulatorConfig config;
        private EmulatorConfig.EksServiceConfig eks;
        private ContainerLifecycleManager lifecycleManager;
        private ContainerLogStreamer logStreamer;
        private EksClusterManager manager;
        private Closeable mockHandle;
        private ContainerBuilder.Builder builder;

        @BeforeEach
        void setUp() {
            config = Mockito.mock(EmulatorConfig.class);
            EmulatorConfig.ServicesConfig services = Mockito.mock(EmulatorConfig.ServicesConfig.class);
            eks = Mockito.mock(EmulatorConfig.EksServiceConfig.class);
            when(config.services()).thenReturn(services);
            when(services.eks()).thenReturn(eks);
            when(eks.defaultImage()).thenReturn("rancher/k3s:v1.30.0-k3s1");
            when(eks.imageTemplate()).thenReturn(Optional.empty());
            when(eks.apiServerBasePort()).thenReturn(6440);
            when(eks.apiServerMaxPort()).thenReturn(6499);
            when(eks.dockerNetwork()).thenReturn(Optional.empty());
            when(eks.disableCni()).thenReturn(false);
            when(eks.iamAuthWebhook()).thenReturn(false);
            when(eks.ecrRegistryMirror()).thenReturn(false);
            when(eks.imds()).thenReturn(false);
            when(eks.endpointMode()).thenReturn("host");
            when(eks.keepRunningOnShutdown()).thenReturn(false);
            when(config.defaultAccountId()).thenReturn("000000000000");
            when(config.defaultRegion()).thenReturn("us-east-1");

            EmulatorConfig.StorageConfig storage = Mockito.mock(EmulatorConfig.StorageConfig.class);
            when(config.storage()).thenReturn(storage);
            when(storage.mode()).thenReturn("memory");
            when(storage.pruneVolumesOnDelete()).thenReturn(false);

            lifecycleManager = Mockito.mock(ContainerLifecycleManager.class);
            when(lifecycleManager.create(any())).thenReturn("container-id-123456789012345678901234567890");
            when(lifecycleManager.startCreated(any(), any())).thenReturn(
                    new ContainerInfo("container-id-123456789012345678901234567890", Map.of()));

            ContainerBuilder containerBuilder = Mockito.mock(ContainerBuilder.class);
            builder = Mockito.mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
            when(containerBuilder.newContainer(anyString())).thenReturn(builder);
            when(builder.build()).thenReturn(new ContainerSpec("test-image"));

            PortAllocator portAllocator = Mockito.mock(PortAllocator.class);
            when(portAllocator.allocate(6440, 6499)).thenReturn(6443);

            RegionResolver regionResolver = Mockito.mock(RegionResolver.class);
            when(regionResolver.getAccountId()).thenReturn("000000000000");
            when(regionResolver.getDefaultRegion()).thenReturn("us-east-1");
            when(regionResolver.buildGlobalArn(anyString(), anyString(), anyString())).thenAnswer(invocation ->
                    "arn:aws:" + invocation.getArgument(0) + "::" + invocation.getArgument(1) + ":" + invocation.getArgument(2));

            logStreamer = Mockito.mock(ContainerLogStreamer.class);
            mockHandle = Mockito.mock(Closeable.class);
            when(logStreamer.attachPolledForAccount(anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
                    .thenReturn(mockHandle);
            when(logStreamer.attachPolledFromNowForAccount(anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
                    .thenReturn(mockHandle);

            manager = EksClusterManagers.create(containerBuilder, lifecycleManager,
                    Mockito.mock(ContainerDetector.class), portAllocator,
                    Mockito.mock(DockerHostResolver.class), Mockito.mock(EcrRegistryManager.class),
                    config, regionResolver, null, null, logStreamer);
        }

        @Test
        void clusterWithEnabledTypesCreatesLogGroupAndAttachesStream() {
            Cluster cluster = new Cluster();
            cluster.setName("prod-cluster");
            cluster.setLogging(new Logging(List.of(new LogSetup(List.of("api"), true))));

            manager.startCluster(cluster);

            manager.setUpGuest(cluster);

            verify(logStreamer).attachPolledForAccount(
                    eq("000000000000"),
                    eq("container-id-123456789012345678901234567890"),
                    eq("/aws/eks/prod-cluster/cluster"),
                    eq("kube-apiserver-container-id-1234567890123456789"),
                    eq("us-east-1"),
                    eq("eks:prod-cluster")
            );
            assertEquals(mockHandle, manager.getLogHandle(cluster));
        }

        @Test
        void clusterWithNoEnabledTypesDoesNeither() {
            Cluster cluster = new Cluster();
            cluster.setName("no-logs-cluster");
            cluster.setLogging(new Logging(List.of(new LogSetup(List.of("api"), false))));

            manager.startCluster(cluster);

            verifyNoInteractions(logStreamer);
            assertNull(manager.getLogHandle(cluster));
        }

        @Test
        void clusterWithNonApiEnabledTypeDoesNeither() {
            Cluster cluster = new Cluster();
            cluster.setName("scheduler-only-cluster");
            cluster.setLogging(new Logging(List.of(new LogSetup(List.of("scheduler"), true))));

            manager.startCluster(cluster);

            verifyNoInteractions(logStreamer);
            assertNull(manager.getLogHandle(cluster));
        }

        @Test
        void clusterWithNullLoggingDoesNeither() {
            Cluster cluster = new Cluster();
            cluster.setName("null-logs-cluster");
            cluster.setLogging(null);

            manager.startCluster(cluster);

            verifyNoInteractions(logStreamer);
            assertNull(manager.getLogHandle(cluster));
        }

        @Test
        void attachmentFailureLogsWarningAndContinuesWithoutAborting() {
            when(logStreamer.attachPolledForAccount(anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
                    .thenThrow(new RuntimeException("Docker attach connection failed"));

            Cluster cluster = new Cluster();
            cluster.setName("prod-cluster");
            cluster.setLogging(new Logging(List.of(new LogSetup(List.of("api", "audit"), true))));

            manager.startCluster(cluster);

            assertNull(manager.getLogHandle(cluster));
            assertEquals("container-id-123456789012345678901234567890", cluster.getContainerId());
        }

        @Test
        void logHandleSurvivesADeleteThatCouldNotRemoveTheContainer() {
            Cluster cluster = new Cluster();
            cluster.setName("prod-cluster");
            cluster.setLogging(new Logging(List.of(new LogSetup(List.of("api"), true))));
            manager.startCluster(cluster);
            manager.setUpGuest(cluster);
            Mockito.doThrow(new IllegalStateException("Failed to remove container"))
                    .when(lifecycleManager).stopAndRemoveStrict("container-id-123456789012345678901234567890", mockHandle, 5, true);

            assertThrows(IllegalStateException.class, () -> manager.stopCluster(cluster));

            assertEquals(mockHandle, manager.getLogHandle(cluster));
        }

        @Test
        void aRecreatedClusterReplacesALogHandleLeftBehindUnderItsName() throws Exception {
            Cluster stale = new Cluster();
            stale.setName("prod-cluster");
            stale.setLogging(new Logging(List.of(new LogSetup(List.of("api"), true))));
            manager.startCluster(stale);
            manager.setUpGuest(stale);
            Closeable freshHandle = Mockito.mock(Closeable.class);
            when(logStreamer.attachPolledForAccount(anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
                    .thenReturn(freshHandle);
            Cluster recreated = new Cluster();
            recreated.setName("prod-cluster");
            recreated.setLogging(new Logging(List.of(new LogSetup(List.of("api"), true))));

            manager.startCluster(recreated);

            manager.setUpGuest(recreated);

            verify(mockHandle).close();
            assertEquals(freshHandle, manager.getLogHandle(recreated));
        }

        @Test
        void retryingADeleteAfterContainerRemovalFailedReleasesTheLogHandle() {
            Cluster cluster = new Cluster();
            cluster.setName("prod-cluster");
            cluster.setLogging(new Logging(List.of(new LogSetup(List.of("api"), true))));
            manager.startCluster(cluster);
            manager.setUpGuest(cluster);
            Mockito.doThrow(new IllegalStateException("Failed to remove container"))
                    .doNothing()
                    .when(lifecycleManager).stopAndRemoveStrict("container-id-123456789012345678901234567890", mockHandle, 5, true);
            assertThrows(IllegalStateException.class, () -> manager.stopCluster(cluster));

            manager.stopCluster(cluster);

            assertNull(manager.getLogHandle(cluster));
        }

        @Test
        void aFailedDeleteOverlappingASuccessfulOneLeavesNoLogHandleBehind() {
            Cluster cluster = new Cluster();
            cluster.setName("prod-cluster");
            cluster.setLogging(new Logging(List.of(new LogSetup(List.of("api"), true))));
            manager.startCluster(cluster);
            String containerId = "container-id-123456789012345678901234567890";
            Mockito.doAnswer(failing -> {
                manager.stopCluster(cluster);
                throw new IllegalStateException("Failed to remove container");
            }).doNothing().when(lifecycleManager).stopAndRemoveStrict(eq(containerId), any(), eq(5), eq(true));

            assertThrows(IllegalStateException.class, () -> manager.stopCluster(cluster));

            assertNull(manager.getLogHandle(cluster));
        }

        @Test
        void logHandleIsReleasedOnClusterStop() {
            Cluster cluster = new Cluster();
            cluster.setName("prod-cluster");
            cluster.setLogging(new Logging(List.of(new LogSetup(List.of("api"), true))));

            manager.startCluster(cluster);

            manager.setUpGuest(cluster);
            assertEquals(mockHandle, manager.getLogHandle(cluster));

            manager.stopCluster(cluster);

            verify(lifecycleManager).stopAndRemoveStrict("container-id-123456789012345678901234567890", mockHandle, 5, true);
            assertNull(manager.getLogHandle(cluster));
        }

        /**
         * Explicit DeleteCluster tears down through {@code stopCluster}. The shutdown retention
         * option is decided by {@link EksService#shutdown()}, so it must not leave a deleted
         * cluster's container running.
         */
        @Test
        void stopClusterRemovesTheContainerEvenWhenShutdownRetentionIsEnabled() {
            when(eks.keepRunningOnShutdown()).thenReturn(true);

            Cluster cluster = new Cluster();
            cluster.setName("prod-cluster");
            cluster.setLogging(new Logging(List.of(new LogSetup(List.of("api"), true))));

            manager.startCluster(cluster);

            manager.setUpGuest(cluster);
            manager.stopCluster(cluster);

            verify(lifecycleManager).stopAndRemoveStrict("container-id-123456789012345678901234567890", mockHandle, 5, true);
            assertNull(manager.getLogHandle(cluster));
        }

        @Test
        void detachClusterClosesTheLogStreamAndLeavesTheContainerRunning() throws Exception {
            Cluster cluster = new Cluster();
            cluster.setName("prod-cluster");
            cluster.setLogging(new Logging(List.of(new LogSetup(List.of("api"), true))));

            manager.startCluster(cluster);

            manager.setUpGuest(cluster);
            manager.detachCluster(cluster);

            verify(mockHandle).close();
            verify(lifecycleManager, never()).stopAndRemoveStrict(anyString(), any(), eq(5), eq(true));
            assertNull(manager.getLogHandle(cluster));
        }

        @Test
        void restoreClusterAttachesLogsForAdoptedContainer() {
            Container container = Mockito.mock(Container.class);
            when(container.getId()).thenReturn("adopted-container-id-12345678901234567890");
            when(container.getLabels()).thenReturn(Map.of(
                    "io.floci.eks.node-capacity", "m5.large:unbounded"));
            when(lifecycleManager.findByName("floci-eks-prod-cluster")).thenReturn(Optional.of(container));
            when(lifecycleManager.adopt(anyString(), any(), any())).thenReturn(
                    new ContainerInfo("adopted-container-id-12345678901234567890",
                            Map.of(6443, new ContainerLifecycleManager.EndpointInfo("localhost", 6500)),
                            Map.of(6443, 6500)));

            Cluster cluster = new Cluster();
            cluster.setName("prod-cluster");
            cluster.setLogging(new Logging(List.of(new LogSetup(List.of("api"), true))));

            manager.restoreCluster(cluster);

            manager.setUpGuest(cluster);

            verify(logStreamer).attachPolledFromNowForAccount(
                    eq("000000000000"),
                    eq("adopted-container-id-12345678901234567890"),
                    eq("/aws/eks/prod-cluster/cluster"),
                    eq("kube-apiserver-adopted-container-id-12345678901"),
                    eq("us-east-1"),
                    eq("eks:prod-cluster")
            );
            assertEquals(mockHandle, manager.getLogHandle(cluster));
        }

        @Test
        void hasLoggingEnabledVerification() {
            assertFalse(EksClusterManager.hasLoggingEnabled(null));

            Cluster cluster = new Cluster();
            assertFalse(EksClusterManager.hasLoggingEnabled(cluster));

            cluster.setLogging(new Logging(List.of()));
            assertFalse(EksClusterManager.hasLoggingEnabled(cluster));

            cluster.setLogging(new Logging(List.of(new LogSetup(List.of("api"), false))));
            assertFalse(EksClusterManager.hasLoggingEnabled(cluster));

            cluster.setLogging(new Logging(List.of(new LogSetup(List.of(), true))));
            assertFalse(EksClusterManager.hasLoggingEnabled(cluster));

            cluster.setLogging(new Logging(List.of(new LogSetup(null, true))));
            assertFalse(EksClusterManager.hasLoggingEnabled(cluster));

            cluster.setLogging(new Logging(List.of(
                    new LogSetup(List.of("api"), false),
                    new LogSetup(List.of("scheduler"), true)
            )));
            assertFalse(EksClusterManager.hasLoggingEnabled(cluster));
            assertTrue(EksClusterManager.hasLoggingEnabled(cluster, "scheduler"));

            cluster.setLogging(new Logging(List.of(
                    new LogSetup(List.of("api"), true),
                    new LogSetup(List.of("scheduler"), false)
            )));
            assertTrue(EksClusterManager.hasLoggingEnabled(cluster));

            cluster.setLogging(new Logging(List.of(
                    new LogSetup(List.of("audit"), true)
            )));
            assertTrue(EksClusterManager.hasLoggingEnabled(cluster));
            assertTrue(EksClusterManager.hasLoggingEnabled(cluster, "audit"));
            assertFalse(EksClusterManager.hasLoggingEnabled(cluster, "api"));
        }

        @Test
        void clusterWithAuditLoggingAddsAuditArgsAndInjectsPolicyFile(@TempDir Path tempDir) {
            when(eks.dataPath()).thenReturn(tempDir.toString());
            DockerClient dockerClient = Mockito.mock(DockerClient.class);
            CopyArchiveToContainerCmd copyCmd = Mockito.mock(CopyArchiveToContainerCmd.class, Mockito.RETURNS_SELF);
            when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
            when(dockerClient.copyArchiveToContainerCmd(anyString())).thenReturn(copyCmd);

            Cluster cluster = new Cluster();
            cluster.setName("audit-cluster");
            cluster.setLogging(new Logging(List.of(new LogSetup(List.of("audit"), true))));

            manager.startCluster(cluster);

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<String>> cmdCaptor = ArgumentCaptor.forClass(List.class);
            verify(builder).withCmd(cmdCaptor.capture());
            List<String> cmd = cmdCaptor.getValue();

            assertTrue(cmd.contains("--kube-apiserver-arg=audit-policy-file=/etc/audit-policy.yaml"));
            assertTrue(cmd.contains("--kube-apiserver-arg=audit-log-path=/var/log/audit.log"));
            assertTrue(cmd.contains("--kube-apiserver-arg=audit-log-maxage=30"));
            assertTrue(cmd.contains("--kube-apiserver-arg=audit-log-maxbackup=10"));
            assertTrue(cmd.contains("--kube-apiserver-arg=audit-log-maxsize=100"));

            verify(dockerClient, atLeastOnce()).copyArchiveToContainerCmd("container-id-123456789012345678901234567890");
            verify(copyCmd).withRemotePath("/etc");
        }

        @Test
        void clusterWithoutAuditLoggingDoesNotAddAuditArgsOrInjectPolicyFile(@TempDir Path tempDir) {
            when(eks.dataPath()).thenReturn(tempDir.toString());
            DockerClient dockerClient = Mockito.mock(DockerClient.class);
            CopyArchiveToContainerCmd copyCmd = Mockito.mock(CopyArchiveToContainerCmd.class, Mockito.RETURNS_SELF);
            when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
            when(dockerClient.copyArchiveToContainerCmd(anyString())).thenReturn(copyCmd);

            Cluster cluster = new Cluster();
            cluster.setName("no-audit-cluster");
            cluster.setLogging(new Logging(List.of(new LogSetup(List.of("api"), true))));

            manager.startCluster(cluster);

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<String>> cmdCaptor = ArgumentCaptor.forClass(List.class);
            verify(builder).withCmd(cmdCaptor.capture());
            List<String> cmd = cmdCaptor.getValue();

            assertFalse(cmd.stream().anyMatch(arg -> arg.contains("audit-policy-file")));
            assertFalse(cmd.stream().anyMatch(arg -> arg.contains("audit-log-path")));

            verify(copyCmd, never()).withRemotePath("/etc");
        }

        @Test
        void copyAuditPolicyFailureLogsWarningAndContinuesStartup(@TempDir Path tempDir) {
            when(eks.dataPath()).thenReturn(tempDir.toString());
            DockerClient dockerClient = Mockito.mock(DockerClient.class);
            CopyArchiveToContainerCmd copyCmd = Mockito.mock(CopyArchiveToContainerCmd.class, Mockito.RETURNS_SELF);
            when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
            when(dockerClient.copyArchiveToContainerCmd(anyString())).thenReturn(copyCmd);
            doThrow(new RuntimeException("Docker copy failed")).when(copyCmd).exec();

            Cluster cluster = new Cluster();
            cluster.setName("audit-cluster");
            cluster.setLogging(new Logging(List.of(new LogSetup(List.of("audit"), true))));

            assertDoesNotThrow(() -> manager.startCluster(cluster));
            assertEquals("container-id-123456789012345678901234567890", cluster.getContainerId());
        }

        @Test
        void auditFollowerHandleIsReleasedOnClusterStop() throws Exception {
            DockerClient dockerClient = Mockito.mock(DockerClient.class);
            when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
            ExecCreateCmd execCreateCmd = Mockito.mock(ExecCreateCmd.class, Mockito.RETURNS_SELF);
            ExecCreateCmdResponse execCreate = Mockito.mock(ExecCreateCmdResponse.class);
            when(execCreate.getId()).thenReturn("exec-123");
            when(dockerClient.execCreateCmd(anyString())).thenReturn(execCreateCmd);
            when(execCreateCmd.exec()).thenReturn(execCreate);

            ExecStartCmd execStartCmd = Mockito.mock(ExecStartCmd.class, Mockito.RETURNS_SELF);
            // The audit follower runs tail -F for the cluster's lifetime, so it streams on the streaming client.
            DockerClient streamingDockerClient = Mockito.mock(DockerClient.class);
            when(lifecycleManager.getStreamingDockerClient()).thenReturn(streamingDockerClient);
            when(streamingDockerClient.execStartCmd("exec-123")).thenReturn(execStartCmd);
            ResultCallback.Adapter<?> mockAuditHandle = Mockito.mock(ResultCallback.Adapter.class);
            Mockito.doReturn(mockAuditHandle).when(execStartCmd).exec(any());

            Cluster cluster = new Cluster();
            cluster.setName("audit-cluster");
            cluster.setLogging(new Logging(List.of(new LogSetup(List.of("audit"), true))));

            manager.startCluster(cluster);

            manager.setUpGuest(cluster);
            assertEquals(mockAuditHandle, manager.getLogHandle(cluster));
            verify(logStreamer).execLogCallbackForAccount(
                    "000000000000", "/aws/eks/audit-cluster/cluster",
                    "kube-apiserver-audit-container-id-1234567890123456789",
                    "us-east-1", "eks-audit:audit-cluster", false);

            manager.stopCluster(cluster);
            verify(lifecycleManager).stopAndRemoveStrict("container-id-123456789012345678901234567890", mockAuditHandle, 5, true);
            assertNull(manager.getLogHandle(cluster));
        }

        @Test
        void auditPolicyMatchesExpectedAwsEksRules() {
            String policy = EksClusterManager.buildAuditPolicy();
            assertNotNull(policy);
            assertTrue(policy.contains("apiVersion: audit.k8s.io/v1"));
            assertTrue(policy.contains("kind: Policy"));
            assertTrue(policy.contains("resourceNames: [\"aws-auth\"]"));
            assertTrue(policy.contains("users: [\"system:kube-proxy\"]"));
            assertTrue(policy.contains("userGroups: [\"system:nodes\"]"));
            assertTrue(policy.contains("users: [\"kubelet\"]"));
            assertTrue(policy.contains("resources: [\"secrets\", \"configmaps\"]"));
            assertTrue(policy.contains("resources: [\"tokenreviews\"]"));
            assertTrue(policy.contains("resources: [\"events\"]"));
            assertTrue(policy.contains("nonResourceURLs:"));
            assertTrue(policy.contains("/healthz*"));
            assertTrue(policy.contains("/version"));
        }
    }

    @Nested
    class ClusterArgsPassthrough {

        private ContainerBuilder containerBuilder;
        private ContainerBuilder.Builder builder;
        private ContainerLifecycleManager lifecycleManager;
        private EksClusterManager manager;

        @BeforeEach
        void setUp() {
            EmulatorConfig config = Mockito.mock(EmulatorConfig.class);
            EmulatorConfig.ServicesConfig services = Mockito.mock(EmulatorConfig.ServicesConfig.class);
            EmulatorConfig.EksServiceConfig eks = Mockito.mock(EmulatorConfig.EksServiceConfig.class);
            when(config.services()).thenReturn(services);
            when(services.eks()).thenReturn(eks);
            when(eks.defaultImage()).thenReturn("rancher/k3s:v1.30.0-k3s1");
            when(eks.apiServerBasePort()).thenReturn(6440);
            when(eks.apiServerMaxPort()).thenReturn(6499);
            when(eks.dockerNetwork()).thenReturn(Optional.empty());
            when(eks.disableCni()).thenReturn(false);
            when(eks.iamAuthWebhook()).thenReturn(false);
            when(eks.ecrRegistryMirror()).thenReturn(false);

            lifecycleManager = Mockito.mock(ContainerLifecycleManager.class);
            when(lifecycleManager.create(any())).thenReturn("container-id");
            when(lifecycleManager.startCreated(any(), any())).thenReturn(
                    new ContainerInfo("container-id", Map.of()));

            containerBuilder = Mockito.mock(ContainerBuilder.class);
            builder = Mockito.mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
            when(containerBuilder.newContainer(anyString())).thenReturn(builder);
            when(builder.build()).thenReturn(new ContainerSpec("test-image"));

            RegionResolver regionResolver = Mockito.mock(RegionResolver.class);
            when(regionResolver.getAccountId()).thenReturn("000000000000");
            when(regionResolver.getDefaultRegion()).thenReturn("us-east-1");
            when(regionResolver.buildGlobalArn(anyString(), anyString(), anyString())).thenAnswer(invocation ->
                    "arn:aws:" + invocation.getArgument(0) + "::" + invocation.getArgument(1) + ":" + invocation.getArgument(2));

            manager = EksClusterManagers.create(containerBuilder, lifecycleManager,
                    Mockito.mock(ContainerDetector.class), Mockito.mock(PortAllocator.class),
                    Mockito.mock(DockerHostResolver.class), Mockito.mock(EcrRegistryManager.class),
                    config, regionResolver);
        }

        @Test
        void callerArgsAppearAlongsideFlociArgs() {
            Cluster cluster = new Cluster();
            cluster.setName("my-cluster");
            cluster.setClusterArgs(List.of(
                    "--kubelet-arg=max-pods=250",
                    "--kube-apiserver-arg=feature-gates=CSIStorageCapacity=true"
            ));

            manager.startCluster(cluster);

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<String>> cmdCaptor = ArgumentCaptor.forClass(List.class);
            verify(builder).withCmd(cmdCaptor.capture());
            List<String> cmd = cmdCaptor.getValue();

            assertTrue(cmd.contains("server"));
            assertTrue(cmd.contains("--kubelet-arg=max-pods=250"));
            assertTrue(cmd.contains("--kube-apiserver-arg=feature-gates=CSIStorageCapacity=true"));
        }

        @Test
        void twoClustersWithDifferentArgsGetTheirOwn() {
            Cluster cluster1 = new Cluster();
            cluster1.setName("cluster-one");
            cluster1.setClusterArgs(List.of("--kubelet-arg=max-pods=250"));

            Cluster cluster2 = new Cluster();
            cluster2.setName("cluster-two");
            cluster2.setClusterArgs(List.of("--kubelet-arg=max-pods=500"));

            manager.startCluster(cluster1);
            manager.startCluster(cluster2);

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<String>> cmdCaptor = ArgumentCaptor.forClass(List.class);
            verify(builder, Mockito.times(2)).withCmd(cmdCaptor.capture());
            List<List<String>> allCmds = cmdCaptor.getAllValues();

            List<String> cmd1 = allCmds.get(0);
            List<String> cmd2 = allCmds.get(1);

            assertTrue(cmd1.contains("--kubelet-arg=max-pods=250"));
            assertFalse(cmd1.contains("--kubelet-arg=max-pods=500"));

            assertTrue(cmd2.contains("--kubelet-arg=max-pods=500"));
            assertFalse(cmd2.contains("--kubelet-arg=max-pods=250"));
        }

        @Test
        void clusterWithoutCustomArgsProducesExactExistingArguments() {
            Cluster clusterWithNoArgs = new Cluster();
            clusterWithNoArgs.setName("plain-cluster");

            manager.startCluster(clusterWithNoArgs);

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<String>> cmdCaptor = ArgumentCaptor.forClass(List.class);
            verify(builder).withCmd(cmdCaptor.capture());
            List<String> cmd = cmdCaptor.getValue();

            assertFalse(cmd.stream().anyMatch(a -> a.contains("max-pods")));
        }

        @Test
        void collisionThrowsExpectedException() {
            Cluster cluster = new Cluster();
            cluster.setName("colliding-cluster");
            cluster.setClusterArgs(List.of("--kubelet-arg=provider-id=custom-id"));

            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> manager.startCluster(cluster));
            assertTrue(e.getMessage().contains("collides with Floci-managed kubelet argument"));
        }

        @Test
        void malformedInputLogsWarningAndStartsCluster() {
            Cluster cluster = new Cluster();
            cluster.setName("malformed-cluster");
            cluster.setTags(Map.of(
                    "floci:kubelet-arg:", "",
                    "floci:kubelet-arg:max-pods=250", "true"
            ));

            assertDoesNotThrow(() -> manager.startCluster(cluster));

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<String>> cmdCaptor = ArgumentCaptor.forClass(List.class);
            verify(builder).withCmd(cmdCaptor.capture());
            List<String> cmd = cmdCaptor.getValue();
            assertTrue(cmd.contains("--kubelet-arg=max-pods=250"));
        }
    }

    /** The service account lookup the pod identity webhook makes, through kubectl in the server container. */
    @Nested
    class ServiceAccountLookupTest {

        private EksClusterManager manager;
        private final Cluster cluster = new Cluster();
        private final ContainerLifecycleManager lifecycle = Mockito.mock(ContainerLifecycleManager.class);

        @BeforeEach
        void setUp() {
            EmulatorConfig config = Mockito.mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS);
            manager = Mockito.spy(new EksClusterManager(Mockito.mock(ContainerBuilder.class),
                    lifecycle, Mockito.mock(ContainerDetector.class),
                    Mockito.mock(PortAllocator.class), Mockito.mock(DockerHostResolver.class),
                    Mockito.mock(EcrRegistryManager.class), config, new RegionResolver("us-east-1", "000000000000"),
                    Mockito.mock(Ec2MetadataServer.class), Mockito.mock(EksOidcService.class),
                    inlineMock(FlociCertificateAuthority.class), Mockito.mock(ContainerLogStreamer.class),
                    new InMemoryStorage<>(), 0, Mockito.mock(Ec2ImageCatalog.class),
                    EksTestEndpoints.dockerHostEndpoint()));
            cluster.setName("demo");
            cluster.setContainerId("server-1");
        }

        @Test
        void theServiceAccountsAreReadAsKubectlPrintsThem() {
            doReturn(new ContainerExec.Result(0L, "{\"kind\":\"List\"}", "a warning", false)).when(manager)
                    .execInContainerSeparatingStderr(anyString(), any(), anyInt());

            assertEquals(EksClusterManager.ServiceAccountRead.found("{\"kind\":\"List\"}"),
                    manager.serviceAccounts(cluster, 30));
            verify(manager).execInContainerSeparatingStderr("server-1", new String[]{"kubectl",
                    "--request-timeout=30s", "get", "serviceaccounts", "--all-namespaces", "--output", "json"}, 30);
        }

        /** A failed read says nothing about the service accounts, so it is not taken for a cluster with none. */
        @Test
        void aReadThatFailsOrTimesOutFails() {
            doReturn(new ContainerExec.Result(1L, "", "Unable to connect to the server", false),
                    new ContainerExec.Result(-1L, "{", "", true)).when(manager)
                    .execInContainerSeparatingStderr(anyString(), any(), anyInt());

            assertEquals(EksClusterManager.ServiceAccountRead.failed(), manager.serviceAccounts(cluster, 30));
            assertEquals(EksClusterManager.ServiceAccountRead.failed(), manager.serviceAccounts(cluster, 30));
        }

        @Test
        void aFailedExecFails() {
            doThrow(new IllegalStateException("container gone")).when(manager)
                    .execInContainerSeparatingStderr(anyString(), any(), anyInt());

            assertEquals(EksClusterManager.ServiceAccountRead.failed(), manager.serviceAccounts(cluster, 30));
        }

        @Test
        void aClusterWithNoContainerIsNotAsked() {
            cluster.setContainerId(null);

            assertEquals(EksClusterManager.ServiceAccountRead.absent(), manager.serviceAccounts(cluster, 30));
            verify(manager, never()).execInContainerSeparatingStderr(any(), any(), anyInt());
        }

        /** A stopped node is not asked, so the read made every few seconds logs no warning for it. */
        @Test
        void aClusterWhoseContainerIsStoppedIsNotAskedAndKeepsWhatWasRead() {
            when(lifecycle.probeContainer("server-1")).thenReturn(ContainerLiveness.NOT_RUNNING);

            assertEquals(EksClusterManager.ServiceAccountRead.failed(), manager.serviceAccounts(cluster, 30));
            verify(manager, never()).execInContainerSeparatingStderr(any(), any(), anyInt());
        }

        @Test
        void aRunningContainerOrOneWhoseStateCannotBeReadIsAsked() {
            when(lifecycle.probeContainer("server-1")).thenReturn(ContainerLiveness.RUNNING, ContainerLiveness.UNKNOWN);
            doReturn(new ContainerExec.Result(0L, "{\"kind\":\"List\"}", "", false)).when(manager)
                    .execInContainerSeparatingStderr(anyString(), any(), anyInt());

            assertEquals(EksClusterManager.ServiceAccountRead.found("{\"kind\":\"List\"}"),
                    manager.serviceAccounts(cluster, 30));
            assertEquals(EksClusterManager.ServiceAccountRead.found("{\"kind\":\"List\"}"),
                    manager.serviceAccounts(cluster, 30));
            verify(manager, times(2)).execInContainerSeparatingStderr(anyString(), any(), anyInt());
        }
    }

    @Nested
    class JoinedInstancesTest {

        private EksClusterManager manager;
        private EmulatorConfig config;

        @BeforeEach
        void setUp() {
            config = Mockito.mock(EmulatorConfig.class);
            EmulatorConfig.ServicesConfig services = Mockito.mock(EmulatorConfig.ServicesConfig.class);
            when(config.services()).thenReturn(services);
            when(services.eks()).thenReturn(Mockito.mock(EmulatorConfig.EksServiceConfig.class));
            EmulatorConfig.Ec2ServiceConfig ec2 = Mockito.mock(EmulatorConfig.Ec2ServiceConfig.class);
            when(services.ec2()).thenReturn(ec2);
            when(ec2.imageCatalogPath()).thenReturn(Optional.of("src/test/resources/ec2/kubelet-image-catalog.yaml"));
            manager = Mockito.spy(new EksClusterManager(Mockito.mock(ContainerBuilder.class),
                    Mockito.mock(ContainerLifecycleManager.class), Mockito.mock(ContainerDetector.class),
                    Mockito.mock(PortAllocator.class), Mockito.mock(DockerHostResolver.class),
                    Mockito.mock(EcrRegistryManager.class), config, new RegionResolver("us-east-1", "000000000000"),
                    Mockito.mock(Ec2MetadataServer.class), Mockito.mock(EksOidcService.class),
                    inlineMock(FlociCertificateAuthority.class), Mockito.mock(ContainerLogStreamer.class),
                    new InMemoryStorage<>(), 0, new Ec2ImageCatalog(config), EksTestEndpoints.dockerHostEndpoint()));
        }

        private Cluster clusterNamed(String name, String containerId) {
            Cluster c = new Cluster();
            c.setName(name);
            c.setContainerId(containerId);
            return c;
        }

        /** The API server's VPC address is the node's address in its subnet, on the API server's port. */
        @Test
        void theApiServersVpcEndpointIsTheNodesSubnetAddress() {
            Cluster cluster = new Cluster();
            assertEquals(Optional.empty(), manager.vpcApiServerEndpoint(cluster));
            cluster.setNodePrivateIp(" ");
            assertEquals(Optional.empty(), manager.vpcApiServerEndpoint(cluster));
            cluster.setNodePrivateIp("10.0.1.10");
            assertEquals(Optional.of("https://10.0.1.10:6443"), manager.vpcApiServerEndpoint(cluster));
        }

        @Test
        void deriveInstanceNodeNameAndProviderId() {
            Instance inst = createInstance("i-0123456789abcdef0", "us-east-1b", null, null, null);
            inst.setPrivateDnsName("ip-10-0-1-50.ec2.internal");
            assertEquals("ip-10-0-1-50.ec2.internal", manager.deriveInstanceNodeName(inst, "us-east-1"));
            assertEquals("aws:///us-east-1b/i-0123456789abcdef0", manager.deriveInstanceNodeProviderId(inst, "us-east-1"));
            Instance euInst = createInstance("i-0abcdef1234567890", "eu-west-1c", null, null, null);
            assertEquals("i-0abcdef1234567890.eu-west-1.compute.internal", manager.deriveInstanceNodeName(euInst, "eu-west-1"));
            assertEquals("aws:///eu-west-1c/i-0abcdef1234567890", manager.deriveInstanceNodeProviderId(euInst, "eu-west-1"));
        }

        @Test
        void joinAndQueryJoinedInstances() {
            Cluster cluster = clusterNamed("track-cluster", null);
            cluster.setEndpoint("https://public:6443");
            cluster.setInternalEndpoint("https://internal:6443");
            Instance inst = createInstance("i-0123456789abcdef0", "us-east-1a", null, null, "10.0.1.50");
            assertFalse(manager.isInstanceJoined(cluster, "i-0123456789abcdef0"));
            manager.joinInstance(cluster, inst);
            assertTrue(manager.isInstanceJoined(cluster, "i-0123456789abcdef0"));
            assertEquals(1, manager.getJoinedInstances(cluster).size());
            assertEquals("i-0123456789abcdef0", manager.getJoinedInstances(cluster).getFirst().getInstanceId());
            Optional<DnsAnswer> ans = manager.resolveIpv4("i-0123456789abcdef0.ec2.internal");
            assertTrue(ans.isPresent() && ans.get().addresses().contains("10.0.1.50"));
            manager.unregisterMetadataEndpoint(cluster);
            assertFalse(manager.isInstanceJoined(cluster, "i-0123456789abcdef0"));
        }

        @ParameterizedTest
        @ValueSource(strings = {"ami-kubelet-worker", "ami-kubelet-alias"})
        void kubeletOwnsNodeRegistrationIncludingClusterReplay(String imageId) {
            Cluster cluster = clusterNamed("kubelet-cluster", "kubelet-container");
            Instance inst = createInstance("i-kubelet", "us-east-1a", "t4g.medium", "arm64", "10.0.1.51");
            inst.setImageId(imageId);
            doReturn(new ContainerExec.Result(0L, "", "", false)).when(manager)
                    .execInContainerForResult(anyString(), any(), anyInt());
            List<Instance> notifications = new ArrayList<>();
            manager.addNodeRegistrationListener(notifications::add);

            manager.joinInstance(cluster, inst);
            manager.joinInstance(cluster, inst);
            assertTrue(manager.isInstanceJoined(cluster, inst.getInstanceId()));
            assertTrue(manager.isJoinedNode(cluster, manager.deriveInstanceNodeName(inst, inst.getRegion())));
            assertEquals(List.of(inst), manager.getJoinedInstances(cluster));
            assertEquals(Map.of(inst.getInstanceId(), "us-east-1"), cluster.getJoinedInstanceIds());
            assertEquals(List.of(inst), notifications);
            assertThrows(AwsException.class, () -> manager.joinInstance(clusterNamed("other", "other-container"), inst));

            manager.registerAllJoinedNodes(cluster, "recreated-container");
            manager.unregisterMetadataEndpoint(cluster);
            // Process restore rebuilds the manager's join map from the persisted instance IDs.
            manager.joinInstance(cluster, inst);
            assertEquals(Map.of(inst.getInstanceId(), "us-east-1"), cluster.getJoinedInstanceIds());
            assertEquals(List.of(inst, inst), notifications);
            verify(manager, never()).execInContainerForResult(anyString(), any(), anyInt());
        }

        @ParameterizedTest
        @ValueSource(strings = {"ami-systemd-guest", "ami-simulated-worker", "ami-unknown"})
        void imagesWithoutKubeletOwnershipKeepSyntheticRegistrationOnJoinAndReplay(String imageId) {
            Cluster cluster = clusterNamed("simulated-cluster", "simulated-container");
            Instance inst = createInstance("i-simulated", "us-east-1a", "t3.medium", "x86_64", "10.0.1.52");
            inst.setImageId(imageId);
            ArgumentCaptor<String[]> commands = ArgumentCaptor.forClass(String[].class);
            doReturn(new ContainerExec.Result(0L, "", "", false)).when(manager)
                    .execInContainerForResult(anyString(), commands.capture(), anyInt());

            Instance kubelet = createInstance("i-kubelet", "us-east-1a", "t4g.medium", "arm64", "10.0.1.53");
            kubelet.setImageId("ami-kubelet-worker");
            manager.joinInstance(cluster, kubelet);
            manager.joinInstance(cluster, inst);
            manager.registerAllJoinedNodes(cluster, "recreated-container");

            assertEquals(2, manager.getJoinedInstances(cluster).size());
            assertEquals(4, commands.getAllValues().size());
            for (int offset : List.of(0, 2)) {
                assertTrue(commands.getAllValues().get(offset)[2].contains("kubectl create -f -"));
                String[] patch = commands.getAllValues().get(offset + 1);
                assertEquals("--subresource=status", patch[4]);
                assertTrue(patch[7].contains("KubeletReady"));
                assertTrue(patch[7].contains("\"memory\":\"4096Mi\""));
                assertTrue(patch[7].contains("\"allocatable\":{\"cpu\":\"2\",\"memory\":\"4096Mi\",\"pods\":\"110\"}"));
            }
        }

        @Test
        void aFailedUpdateOfAnExistingNodeLeavesItForTheNextJoinAttempt() {
            Cluster cluster = clusterNamed("retry-cluster", "retry-container");
            Instance inst = createInstance("i-retry", "us-east-1a", "t3.medium", "x86_64", "10.0.1.85");
            List<String[]> commands = new ArrayList<>();
            AtomicInteger statusPatches = new AtomicInteger();
            doAnswer(inv -> {
                String[] command = inv.getArgument(1);
                commands.add(command);
                if (command.length > 2 && command[2].contains("kubectl create -f -")) {
                    return new ContainerExec.Result(1L, "", "Error from server (AlreadyExists): nodes \""
                            + manager.deriveInstanceNodeName(inst, "us-east-1") + "\" already exists", false);
                }
                if (command.length > 4 && "--subresource=status".equals(command[4])
                        && statusPatches.getAndIncrement() == 0) {
                    return new ContainerExec.Result(1L, "", "status write failed", false);
                }
                return new ContainerExec.Result(0L, "", "", false);
            }).when(manager).execInContainerForResult(eq("retry-container"), any(), anyInt());

            assertThrows(IllegalStateException.class, () -> manager.joinInstance(cluster, inst));
            assertFalse(manager.isInstanceJoined(cluster, inst.getInstanceId()));
            assertTrue(commands.stream().noneMatch(command -> command.length > 1 && "delete".equals(command[1])));

            manager.joinInstance(cluster, inst);
            assertTrue(manager.isInstanceJoined(cluster, inst.getInstanceId()));
        }

        @Test
        void aFailedStatusWriteRemovesOnlyTheNodeCreatedByThatJoin() {
            Cluster cluster = clusterNamed("new-cluster", "new-container");
            Instance inst = createInstance("i-new", "us-east-1a", "t3.medium", "x86_64", "10.0.1.86");
            List<String[]> commands = new ArrayList<>();
            doAnswer(inv -> {
                String[] command = inv.getArgument(1);
                commands.add(command);
                if (command.length > 4 && "--subresource=status".equals(command[4])) {
                    return new ContainerExec.Result(1L, "", "status write failed", false);
                }
                return new ContainerExec.Result(0L, "", "", false);
            }).when(manager).execInContainerForResult(eq("new-container"), any(), anyInt());

            assertThrows(IllegalStateException.class, () -> manager.joinInstance(cluster, inst));

            assertFalse(manager.isInstanceJoined(cluster, inst.getInstanceId()));
            assertTrue(commands.stream().anyMatch(command -> command.length > 1 && "delete".equals(command[1])
                    && manager.deriveInstanceNodeName(inst, "us-east-1").equals(command[3])));
        }

        @Test
        void replayPreservesOperatorTaintsOnAnExistingAutoModeNode() {
            Cluster cluster = clusterNamed("auto-cluster", "live-container");
            Instance inst = createInstance("i-0auto1234567890ad", "us-east-1a", "t3.medium", "x86_64", "10.0.1.83");
            inst.setTags(List.of(new Tag(EksAutoModeCompute.MANAGED_LAUNCH_TAG, EksAutoModeCompute.MANAGED_LAUNCH)));
            inst.setUserData("apiVersion: node.eks.aws/v1alpha1\nkind: NodeConfig\nspec:\n  kubelet:\n    flags:\n"
                    + "    - --register-with-taints=CriticalAddonsOnly:NoSchedule\n");
            doReturn(new ContainerExec.Result(0L, "", "", false)).when(manager)
                    .execInContainerForResult(eq("live-container"), any(), anyInt());
            manager.joinInstance(cluster, inst);

            List<String[]> commands = new ArrayList<>();
            doAnswer(inv -> {
                String[] command = inv.getArgument(1);
                commands.add(command);
                if (command.length > 2 && command[2].contains("kubectl create -f -")) {
                    return new ContainerExec.Result(1L, "", "Error from server (AlreadyExists): nodes \""
                            + inst.getInstanceId() + "\" already exists", false);
                }
                return new ContainerExec.Result(0L, "", "", false);
            }).when(manager).execInContainerForResult(eq("recreated-container"), any(), anyInt());

            manager.registerAllJoinedNodes(cluster, "recreated-container");

            assertTrue(manager.isInstanceJoined(cluster, inst.getInstanceId()));
            assertTrue(commands.stream().noneMatch(command -> String.join(" ", command).contains("kubectl apply -f -")));
            assertTrue(commands.stream().anyMatch(command -> command.length > 6 && "patch".equals(command[1])
                    && "--type=merge".equals(command[4]) && !command[6].contains("\"taints\"")));
            assertTrue(commands.stream().anyMatch(command -> command.length > 3 && "taint".equals(command[1])
                    && String.join(" ", command).contains("io.floci.eks/no-kubelet:NoSchedule")));
        }

        @Test
        void joinInstanceRegistersNodeInRunningContainerWithExpectedManifest() {
            Cluster cluster = clusterNamed("live-cluster", "live-container-123");
            Instance inst = createInstance("i-0123456789abcdef0", "us-east-1a", "t3.medium", "x86_64", "10.0.1.50");

            ArgumentCaptor<String[]> cmdCaptor = ArgumentCaptor.forClass(String[].class);
            doReturn(new ContainerExec.Result(0L, "", "", false)).when(manager)
                    .execInContainerForResult(eq("live-container-123"), cmdCaptor.capture(), anyInt());

            manager.joinInstance(cluster, inst);
            assertTrue(manager.isInstanceJoined(cluster, "i-0123456789abcdef0"));
            List<String[]> capturedCmds = cmdCaptor.getAllValues();
            assertEquals(2, capturedCmds.size());

            String applyScript = capturedCmds.getFirst()[2];
            assertTrue(applyScript.contains("i-0123456789abcdef0.ec2.internal")
                    && applyScript.contains("aws:///us-east-1a/i-0123456789abcdef0")
                    && applyScript.contains("\"topology.kubernetes.io/zone\":\"us-east-1a\"")
                    && applyScript.contains("\"topology.kubernetes.io/region\":\"us-east-1\"")
                    && applyScript.contains("\"node.kubernetes.io/instance-type\":\"t3.medium\"")
                    && applyScript.contains("\"kubernetes.io/arch\":\"amd64\""));

            String[] patchCmd = capturedCmds.get(1);
            assertEquals("node", patchCmd[2]);
            assertEquals("i-0123456789abcdef0.ec2.internal", patchCmd[3]);
            assertTrue(patchCmd[7].contains("10.0.1.50") && patchCmd[7].contains("KubeletReady"));
        }

        /**
         * As AWS names Auto Mode's nodes: by the instance ID, which the hostname label carries too, the private DNS
         * name kept as its InternalDNS and Hostname addresses and for DNS.
         */
        @Test
        void anAutoModeInstancesNodeIsNamedByItsInstanceId() throws Exception {
            Cluster cluster = clusterNamed("auto-cluster", "auto-container");
            Instance inst = createInstance("i-0auto1234567890ab", "us-east-1a", "t3.medium", "x86_64", "10.0.1.80");
            inst.setPrivateDnsName("ip-10-0-1-80.ec2.internal");
            inst.setTags(List.of(new Tag(EksAutoModeCompute.MANAGED_LAUNCH_TAG, EksAutoModeCompute.MANAGED_LAUNCH)));
            ArgumentCaptor<String[]> commands = ArgumentCaptor.forClass(String[].class);
            doReturn(new ContainerExec.Result(0L, "", "", false)).when(manager)
                    .execInContainerForResult(eq("auto-container"), commands.capture(), anyInt());

            manager.joinInstance(cluster, inst);

            assertEquals("i-0auto1234567890ab", manager.deriveInstanceNodeName(inst, "us-east-1"));
            assertEquals("ip-10-0-1-80.ec2.internal", manager.deriveInstanceDnsName(inst, "us-east-1"));
            String applyScript = commands.getAllValues().getFirst()[2];
            assertTrue(applyScript.contains("\"name\":\"i-0auto1234567890ab\""), applyScript);
            assertTrue(applyScript.contains("\"kubernetes.io/hostname\":\"i-0auto1234567890ab\""), applyScript);
            assertTrue(applyScript.contains("\"unschedulable\":true"), applyScript);
            assertTrue(applyScript.contains("\"key\":\"io.floci.eks/no-kubelet\""), applyScript);
            assertTrue(applyScript.contains("\"effect\":\"NoSchedule\""), applyScript);
            String[] patch = commands.getAllValues().get(1);
            assertEquals("i-0auto1234567890ab", patch[3]);
            assertTrue(patch[7].contains("\"allocatable\":{\"cpu\":\"2\",\"memory\":\"4096Mi\",\"pods\":\"0\"}"), patch[7]);
            assertTrue(patch[7].contains("{\"type\":\"InternalIP\",\"address\":\"10.0.1.80\"},"
                    + "{\"type\":\"InternalDNS\",\"address\":\"ip-10-0-1-80.ec2.internal\"},"
                    + "{\"type\":\"Hostname\",\"address\":\"ip-10-0-1-80.ec2.internal\"}"), patch[7]);
            assertEquals(Optional.of(List.of("10.0.1.80")), manager.resolveIpv4("ip-10-0-1-80.ec2.internal")
                    .map(DnsAnswer::addresses));
            // Registration leaves any node under the private DNS name alone: Auto Mode's sweep removes this
            // instance's, by its provider ID.
            assertEquals(2, commands.getAllValues().size());
        }

        /**
         * An Auto Mode instance whose image's own kubelet registers the node is named by its instance ID too, as its
         * NodeConfig tells nodeadm and as the node is authenticated; another instance's kubelet keeps its private DNS
         * name.
         */
        @Test
        void anAutoModeKubeletImagesNodeIsNamedByItsInstanceId() {
            Instance auto = createInstance("i-0auto1234567890ac", "us-east-1a", "t3.medium", "x86_64", "10.0.1.81");
            auto.setPrivateDnsName("ip-10-0-1-81.ec2.internal");
            auto.setImageId("ami-kubelet-worker");
            auto.setTags(List.of(new Tag(EksAutoModeCompute.MANAGED_LAUNCH_TAG, EksAutoModeCompute.MANAGED_LAUNCH)));
            Instance worker = createInstance("i-0work1234567890ac", "us-east-1a", "t3.medium", "x86_64", "10.0.1.82");
            worker.setPrivateDnsName("ip-10-0-1-82.ec2.internal");
            worker.setImageId("ami-kubelet-worker");

            assertTrue(manager.kubeletRegistersNode(auto));
            assertEquals("i-0auto1234567890ac", manager.deriveInstanceNodeName(auto, "us-east-1"));
            assertEquals("ip-10-0-1-81.ec2.internal", manager.deriveInstanceDnsName(auto, "us-east-1"));
            assertEquals("ip-10-0-1-82.ec2.internal", manager.deriveInstanceNodeName(worker, "us-east-1"));
        }

        /** As a kubelet does: the node registers with the labels and taints its NodeConfig's kubelet flags name. */
        @Test
        void aSyntheticNodeRegistersWithItsNodeConfigsLabelsAndTaints() {
            Cluster cluster = clusterNamed("flags-cluster", "flags-container");
            Instance inst = createInstance("i-0flags1234567890a", "us-east-1a", "t3.medium", "x86_64", "10.0.1.70");
            inst.setUserData("apiVersion: node.eks.aws/v1alpha1\nkind: NodeConfig\nspec:\n  cluster:\n"
                    + "    name: flags-cluster\n  kubelet:\n    flags:\n"
                    + "    - --node-labels=karpenter.sh/nodepool=system,kubernetes.io/arch=arm64\n"
                    + "    - --register-with-taints=CriticalAddonsOnly:NoSchedule\n");
            ArgumentCaptor<String[]> cmdCaptor = ArgumentCaptor.forClass(String[].class);
            doReturn(new ContainerExec.Result(0L, "", "", false)).when(manager)
                    .execInContainerForResult(eq("flags-container"), cmdCaptor.capture(), anyInt());

            manager.joinInstance(cluster, inst);

            String applyScript = cmdCaptor.getAllValues().getFirst()[2];
            assertTrue(applyScript.contains("\"karpenter.sh/nodepool\":\"system\""), applyScript);
            assertTrue(applyScript.contains(
                    "\"taints\":[{\"key\":\"CriticalAddonsOnly\",\"value\":\"\",\"effect\":\"NoSchedule\"}]"), applyScript);
            // The node's own labels stay what the instance is, whatever the flags say.
            assertTrue(applyScript.contains("\"kubernetes.io/arch\":\"amd64\""), applyScript);
        }

        /**
         * A removed node's instance is forgotten by the cluster too, and isn't joined again, so neither the readiness
         * poller nor a join that waited for the removal brings its node back while it shuts down; a node that can't
         * be deleted keeps both.
         */
        @Test
        void aRemovedNodesInstanceIsForgottenByTheCluster() {
            Cluster cluster = clusterNamed("remove-cluster", "remove-container");
            Instance inst = createInstance("i-0remove123456789a", "us-east-1a", "t3.medium", "x86_64", "10.0.1.71");
            doReturn(new ContainerExec.Result(0L, "", "", false)).when(manager)
                    .execInContainerForResult(eq("remove-container"), any(), anyInt());
            manager.joinInstance(cluster, inst);
            manager.recordJoinedInstanceId(cluster, inst);
            doReturn(new ContainerExec.Result(1L, "", "refused", false)).when(manager)
                    .execInContainerForResult(eq("remove-container"), any(), anyInt());

            assertThrows(IllegalStateException.class, () -> manager.removeJoinedNode(cluster, inst));
            assertEquals(Map.of(inst.getInstanceId(), "us-east-1"), cluster.getJoinedInstanceIds());
            assertTrue(manager.isInstanceJoined(cluster, inst.getInstanceId()));

            doReturn(new ContainerExec.Result(0L, "", "", false)).when(manager)
                    .execInContainerForResult(eq("remove-container"), any(), anyInt());
            manager.removeJoinedNode(cluster, inst);

            assertEquals(Map.of(), cluster.getJoinedInstanceIds());
            assertFalse(manager.isInstanceJoined(cluster, inst.getInstanceId()));
            // A join that was waiting while it was removed doesn't bring its node back.
            manager.joinInstance(cluster, inst);
            assertFalse(manager.isInstanceJoined(cluster, inst.getInstanceId()));
            assertEquals(Map.of(), cluster.getJoinedInstanceIds());
        }

        @Test
        void joinArmInstanceRegistersWithArm64Label() {
            Cluster cluster = clusterNamed("arm-cluster", "arm-container-123");
            Instance inst = createInstance("i-0arm1234567890abc", "us-east-1b", "t4g.medium", "arm64", "10.0.2.60");

            ArgumentCaptor<String[]> cmdCaptor = ArgumentCaptor.forClass(String[].class);
            doReturn(new ContainerExec.Result(0L, "", "", false)).when(manager)
                    .execInContainerForResult(eq("arm-container-123"), cmdCaptor.capture(), anyInt());

            manager.joinInstance(cluster, inst);
            assertTrue(cmdCaptor.getAllValues().getFirst()[2].contains("\"kubernetes.io/arch\":\"arm64\""));
        }

        @Test
        void joinInstanceRegistrationFailureCleansUpAndThrows() {
            Cluster c1 = clusterNamed("fail-apply", "c1");
            doReturn(new ContainerExec.Result(1L, "", "apply failed", false))
                    .when(manager).execInContainerForResult(eq("c1"), any(), anyInt());
            assertThrows(IllegalStateException.class, () ->
                    manager.joinInstance(c1, createInstance("i-fail1", "us-east-1a", null, null, null)));
            assertFalse(manager.isInstanceJoined(c1, "i-fail1"));

            Cluster c2 = clusterNamed("fail-patch", "c2");
            ArgumentCaptor<String[]> captor = ArgumentCaptor.forClass(String[].class);
            doReturn(new ContainerExec.Result(0L, "", "", false),
                    new ContainerExec.Result(1L, "", "patch failed", false),
                    new ContainerExec.Result(0L, "", "", false))
                    .when(manager).execInContainerForResult(eq("c2"), captor.capture(), anyInt());
            assertThrows(IllegalStateException.class, () ->
                    manager.joinInstance(c2, createInstance("i-fail2", "us-east-1a", null, null, null)));
            assertFalse(manager.isInstanceJoined(c2, "i-fail2"));
            assertEquals("delete", captor.getAllValues().get(2)[1]);
        }

        @Test
        void joinInstanceSameClusterIsIdempotent() {
            Cluster cluster = clusterNamed("idem-cluster", null);
            Instance inst = createInstance("i-idem123456789", "us-east-1a", null, null, null);
            manager.joinInstance(cluster, inst);
            assertTrue(manager.isInstanceJoined(cluster, "i-idem123456789"));
            manager.joinInstance(cluster, inst);
            assertEquals(1, manager.getJoinedInstances(cluster).size());
        }

        @Test
        void joinInstanceRejectsInstanceAlreadyJoinedToAnotherCluster() {
            Cluster c1 = clusterNamed("c1", null), c2 = clusterNamed("c2", null);
            Instance inst = createInstance("i-shared1234567890", "us-east-1a", null, null, null);
            manager.joinInstance(c1, inst);
            assertTrue(manager.isInstanceJoined(c1, "i-shared1234567890"));
            assertThrows(AwsException.class, () -> manager.joinInstance(c2, inst));
            assertFalse(manager.isInstanceJoined(c2, "i-shared1234567890"));
        }

        @Test
        void recordJoinedInstanceIdConcurrentSafety() throws Exception {
            Cluster cluster = clusterNamed("concurrent-cluster", null);
            ExecutorService executor = Executors.newFixedThreadPool(8);
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                final int idx = i;
                futures.add(executor.submit(() ->
                        manager.recordJoinedInstanceId(cluster, createInstance("i-c" + idx, "us-east-1a", null, null, null))));
            }
            for (Future<?> f : futures) {
                f.get();
            }
            executor.shutdown();
            assertEquals(20, cluster.getJoinedInstanceIds().size());
        }

        /**
         * The nodes Floci registered are kept Ready as a kubelet keeps its node: a running instance's node has its
         * Lease renewed, owned by the node, and one the node lifecycle controller marked Unknown posts Ready again. A
         * stopped instance's node, a kubelet image's, and a node not there are left alone.
         */
        @Test
        void registeredNodesAreRenewedAsAKubeletRenewsThem() throws Exception {
            Cluster cluster = clusterNamed("renew-cluster", "renew-container");
            Instance ready = createInstance("i-ready", "us-east-1a", "t3.medium", "x86_64", "10.0.1.60");
            Instance unknown = createInstance("i-unknown", "us-east-1a", "t3.medium", "x86_64", "10.0.1.61");
            Instance stopped = createInstance("i-stopped", "us-east-1a", "t3.medium", "x86_64", "10.0.1.62");
            Instance kubelet = createInstance("i-kubelet", "us-east-1a", "t3.medium", "x86_64", "10.0.1.63");
            Instance absent = createInstance("i-absent", "us-east-1a", "t3.medium", "x86_64", "10.0.1.64");
            kubelet.setImageId("ami-kubelet-worker");
            for (Instance instance : List.of(ready, unknown, stopped, kubelet, absent)) {
                instance.setState(instance == stopped ? InstanceState.stopped() : InstanceState.running());
            }
            doReturn(new ContainerExec.Result(0L, "", "", false)).when(manager)
                    .execInContainerForResult(anyString(), any(), anyInt());
            for (Instance instance : List.of(ready, unknown, stopped, kubelet, absent)) {
                manager.joinInstance(cluster, instance);
            }
            String readyNode = manager.deriveInstanceNodeName(ready, "us-east-1");
            String unknownNode = manager.deriveInstanceNodeName(unknown, "us-east-1");
            String nodes = "{\"items\":["
                    + node(readyNode, "uid-ready", "True") + "," + node(unknownNode, "uid-unknown", "Unknown") + ","
                    + node(manager.deriveInstanceNodeName(stopped, "us-east-1"), "uid-stopped", "True") + ","
                    + node(manager.deriveInstanceNodeName(kubelet, "us-east-1"), "uid-kubelet", "True") + "]}";
            ArgumentCaptor<String[]> commands = ArgumentCaptor.forClass(String[].class);
            doReturn(new ContainerExec.Result(0L, "", "", false)).when(manager)
                    .execInContainerForResult(anyString(), commands.capture(), anyInt());
            doReturn(new ContainerExec.Result(0L, nodes, "", false)).when(manager).execInContainerForResult(
                    "renew-container", new String[]{"kubectl", "get", "nodes", "-o", "json"}, 15);

            manager.renewRegisteredNodes(cluster);

            List<String[]> sent = commands.getAllValues();
            assertEquals(2, sent.size());
            String apply = sent.get(0)[2];
            JsonNode leases = JacksonConfig.jsonMapper().readTree(apply.substring(apply.indexOf('\'') + 1,
                    apply.lastIndexOf("' | kubectl apply -f -")));
            assertEquals("List", leases.path("kind").asString());
            assertEquals(2, leases.path("items").size());
            for (int i = 0; i < 2; i++) {
                JsonNode lease = leases.path("items").get(i);
                String name = i == 0 ? readyNode : unknownNode;
                assertEquals("Lease", lease.path("kind").asString());
                assertEquals(name, lease.path("metadata").path("name").asString());
                assertEquals("kube-node-lease", lease.path("metadata").path("namespace").asString());
                JsonNode owner = lease.path("metadata").path("ownerReferences").get(0);
                assertEquals("Node " + name + " " + (i == 0 ? "uid-ready" : "uid-unknown"),
                        owner.path("kind").asString() + " " + owner.path("name").asString() + " " + owner.path("uid").asString());
                assertEquals(name, lease.path("spec").path("holderIdentity").asString());
                assertEquals(40, lease.path("spec").path("leaseDurationSeconds").asInt());
                assertTrue(lease.path("spec").path("renewTime").asString().matches("\\d{4}-\\d{2}-\\d{2}T[0-9:]{8}\\.\\d{6}Z"));
            }
            String[] patch = sent.get(1);
            assertArrayEquals(new String[]{"kubectl", "patch", "node", unknownNode, "--subresource=status",
                    "--type=strategic", "-p"}, Arrays.copyOf(patch, 7));
            JsonNode condition = JacksonConfig.jsonMapper().readTree(patch[7]).path("status").path("conditions").get(0);
            assertEquals("Ready True KubeletReady", condition.path("type").asString() + " "
                    + condition.path("status").asString() + " " + condition.path("reason").asString());
            assertTrue(condition.path("lastHeartbeatTime").isString());
        }

        /** A cluster whose node's API hasn't answered yet, or with no joined instance to renew, isn't asked. */
        @Test
        void nothingIsRenewedWithoutARunningRegisteredNode() {
            Cluster cluster = clusterNamed("idle-cluster", "idle-container");
            doReturn(new ContainerExec.Result(0L, "", "", false)).when(manager)
                    .execInContainerForResult(anyString(), any(), anyInt());
            Instance stopped = createInstance("i-stopped", "us-east-1a", "t3.medium", "x86_64", "10.0.1.65");
            stopped.setState(InstanceState.stopped());
            manager.joinInstance(cluster, stopped);
            Mockito.clearInvocations(manager);

            manager.renewRegisteredNodes(cluster);
            manager.renewRegisteredNodes(clusterNamed("empty-cluster", "empty-container"));

            verify(manager, never()).execInContainerForResult(anyString(), any(), anyInt());
        }

        private static String node(String name, String uid, String ready) {
            return "{\"metadata\":{\"name\":\"" + name + "\",\"uid\":\"" + uid + "\"},\"status\":{\"conditions\":["
                    + "{\"type\":\"MemoryPressure\",\"status\":\"False\"},{\"type\":\"Ready\",\"status\":\""
                    + ready + "\"}]}}";
        }

        private Instance createInstance(String id, String zone, String type, String arch, String ip) {
            Instance inst = new Instance();
            inst.setInstanceId(id);
            inst.setRegion(zone.substring(0, zone.length() - 1));
            inst.setPlacement(new Placement(zone));
            inst.setInstanceType(type);
            inst.setArchitecture(arch);
            inst.setPrivateIpAddress(ip);
            return inst;
        }
    }

    @Nested
    class VpcNodePrivateIp {

        /** Numbers the clusters {@link #survivorReplaced} restores, so each has its own name. */
        private int survivors;
        /** The id of a private cluster's OIDC issuer, which names its private endpoint. */
        private static final String PRIVATE_ID = "0123456789ABCDEF0123456789ABCDEF";

        private EmulatorConfig config;
        private ContainerLifecycleManager lifecycleManager;
        private ContainerBuilder containerBuilder;
        private ContainerBuilder.Builder builder;
        private PortAllocator portAllocator;
        private DockerClient dockerClient;
        private RegionResolver regionResolver;
        private Ec2Service ec2Service;
        private EksClusterManager manager;

        @BeforeEach
        void setUp() {
            config = Mockito.mock(EmulatorConfig.class);
            EmulatorConfig.ServicesConfig services = Mockito.mock(EmulatorConfig.ServicesConfig.class);
            EmulatorConfig.EksServiceConfig eks = Mockito.mock(EmulatorConfig.EksServiceConfig.class);
            EmulatorConfig.StorageConfig storage = Mockito.mock(EmulatorConfig.StorageConfig.class);
            when(config.services()).thenReturn(services);
            when(config.storage()).thenReturn(storage);
            when(config.defaultAccountId()).thenReturn("000000000000");
            when(services.eks()).thenReturn(eks);
            when(eks.defaultImage()).thenReturn("rancher/k3s:v1.30.0-k3s1");
            when(eks.apiServerBasePort()).thenReturn(6440);
            when(eks.apiServerMaxPort()).thenReturn(6499);
            when(eks.dockerNetwork()).thenReturn(Optional.empty());
            when(eks.endpointMode()).thenReturn("host");
            when(eks.disableCni()).thenReturn(false);
            when(eks.iamAuthWebhook()).thenReturn(false);
            when(eks.ecrRegistryMirror()).thenReturn(false);

            lifecycleManager = Mockito.mock(ContainerLifecycleManager.class);
            containerBuilder = Mockito.mock(ContainerBuilder.class);
            builder = Mockito.mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
            when(containerBuilder.newContainer(anyString())).thenReturn(builder);
            when(builder.build()).thenReturn(new ContainerSpec("test-image"));
            portAllocator = Mockito.mock(PortAllocator.class);
            dockerClient = Mockito.mock(DockerClient.class, Mockito.RETURNS_DEEP_STUBS);
            when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);

            regionResolver = Mockito.mock(RegionResolver.class);
            when(regionResolver.getAccountId()).thenReturn("000000000000");
            when(regionResolver.getDefaultRegion()).thenReturn("us-east-1");
            when(regionResolver.buildGlobalArn(anyString(), anyString(), anyString())).thenAnswer(invocation ->
                    "arn:aws:" + invocation.getArgument(0) + "::" + invocation.getArgument(1) + ":" + invocation.getArgument(2));

            ec2Service = Mockito.mock(Ec2Service.class);
            when(ec2Service.attachContainerToVpc(anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
                    .thenReturn(Optional.of("floci-vpc-1"));
            manager = EksClusterManagers.create(containerBuilder, lifecycleManager,
                    Mockito.mock(ContainerDetector.class), portAllocator,
                    Mockito.mock(DockerHostResolver.class), Mockito.mock(EcrRegistryManager.class),
                    config, regionResolver);
            manager.setEc2Service(ec2Service);
        }

        private Cluster vpcCluster(String name, String vpcId, List<String> subnetIds) {
            Cluster cluster = new Cluster();
            cluster.setName(name);
            cluster.setArn("arn:aws:eks:us-east-1:000000000000:cluster/" + name);
            ResourcesVpcConfig vpcConfig = new ResourcesVpcConfig();
            vpcConfig.setVpcId(vpcId);
            vpcConfig.setSubnetIds(subnetIds);
            cluster.setResourcesVpcConfig(vpcConfig);
            return cluster;
        }

        @Test
        void aNodeInASubnetHasAPrimaryInterfaceHoldingTheClusterSecurityGroup() {
            Cluster cluster = vpcCluster("eni-cluster", "vpc-1", List.of("subnet-1", "subnet-2"));
            cluster.getResourcesVpcConfig().setClusterSecurityGroupId("sg-cluster");
            cluster.setNodePrivateIp("10.0.1.25");
            when(ec2Service.securityGroupName("000000000000", "us-east-1", "sg-cluster"))
                    .thenReturn(Optional.of("eks-cluster-sg-eni-cluster-0123abcd"));

            Instance node = manager.synthesizeClusterNodeInstance(cluster, "172.17.0.2", "us-east-1", "000000000000");

            assertEquals(List.of("sg-cluster:eks-cluster-sg-eni-cluster-0123abcd"), groupsOf(node.getSecurityGroups()));
            assertEquals(1, node.getNetworkInterfaces().size());
            InstanceNetworkInterface eni = node.getNetworkInterfaces().getFirst();
            assertEquals(manager.deriveClusterNodeNetworkInterfaceId(cluster, "us-east-1", "000000000000"),
                    eni.getNetworkInterfaceId());
            assertTrue(eni.getNetworkInterfaceId().matches("eni-[0-9a-f]{17}"), eni.getNetworkInterfaceId());
            assertTrue(eni.getAttachmentId().matches("eni-attach-[0-9a-f]{17}"), eni.getAttachmentId());
            assertEquals(0, eni.getDeviceIndex());
            assertEquals("subnet-1", eni.getSubnetId());
            assertEquals("vpc-1", eni.getVpcId());
            assertEquals("000000000000", eni.getOwnerId());
            assertEquals("10.0.1.25", eni.getPrivateIpAddress());
            assertEquals(node.getPrivateDnsName(), eni.getPrivateDnsName());
            assertEquals(List.of("sg-cluster:eks-cluster-sg-eni-cluster-0123abcd"), groupsOf(eni.getGroups()));
            // The ids are the cluster's, so the node keeps them across a restart.
            InstanceNetworkInterface again = manager.synthesizeClusterNodeInstance(
                    cluster, "172.17.0.3", "us-east-1", "000000000000").getNetworkInterfaces().getFirst();
            assertEquals(eni.getNetworkInterfaceId(), again.getNetworkInterfaceId());
            assertEquals(eni.getAttachmentId(), again.getAttachmentId());
        }

        @Test
        void aNodeWithoutASubnetAddressHasNoInterfaceAndANodeWhoseGroupIsGoneHasNoGroup() {
            Cluster noSubnet = new Cluster();
            noSubnet.setName("no-subnet");
            Instance bare = manager.synthesizeClusterNodeInstance(noSubnet, "172.17.0.2", "us-east-1", "000000000000");
            assertTrue(bare.getNetworkInterfaces().isEmpty());
            assertTrue(bare.getSecurityGroups().isEmpty());

            // No address leased in the subnet: the node's own address is its container's, on another network.
            Cluster unleased = vpcCluster("unleased", "vpc-1", List.of("subnet-1"));
            unleased.getResourcesVpcConfig().setClusterSecurityGroupId("sg-cluster");
            Instance fallback = manager.synthesizeClusterNodeInstance(unleased, "172.17.0.2", "us-east-1", "000000000000");
            assertEquals("172.17.0.2", fallback.getPrivateIpAddress());
            assertTrue(fallback.getNetworkInterfaces().isEmpty());
            assertTrue(fallback.getSecurityGroups().isEmpty());

            Cluster groupGone = vpcCluster("group-gone", "vpc-1", List.of("subnet-1"));
            groupGone.setNodePrivateIp("10.0.1.26");
            groupGone.getResourcesVpcConfig().setClusterSecurityGroupId("sg-gone");
            when(ec2Service.securityGroupName("000000000000", "us-east-1", "sg-gone")).thenReturn(Optional.empty());
            Instance node = manager.synthesizeClusterNodeInstance(groupGone, "172.17.0.2", "us-east-1", "000000000000");
            assertEquals(1, node.getNetworkInterfaces().size());
            assertTrue(node.getNetworkInterfaces().getFirst().getGroups().isEmpty());
            assertTrue(node.getSecurityGroups().isEmpty());
        }

        private List<String> groupsOf(List<GroupIdentifier> groups) {
            return groups.stream().map(group -> group.getGroupId() + ":" + group.getGroupName()).toList();
        }

        @Test
        void buildServerArgsIncludesNodeIpWhenProvided() {
            List<String> args = EksClusterManager.buildServerArgs(
                    false, false, "10.100.0.0/16", "10.42.0.0/16", "10.0.1.25");

            assertTrue(args.contains("--node-ip=10.0.1.25"));
            assertTrue(args.contains("--service-cidr=10.100.0.0/16"));
            assertTrue(args.contains("--cluster-cidr=10.42.0.0/16"));
        }

        @ParameterizedTest
        @NullAndEmptySource
        @ValueSource(strings = {"   "})
        void buildServerArgsOmitsNodeIpWhenNullOrBlank(String nodeIp) {
            List<String> args = EksClusterManager.buildServerArgs(
                    false, false, "10.100.0.0/16", "10.42.0.0/16", nodeIp);

            assertTrue(args.stream().noneMatch(a -> a.startsWith("--node-ip")));
        }

        @Test
        void startClusterLeasesPrivateIpAttachesBeforeStartPassesNodeIpSynthesizesNodeAndReleasesOnStop() {
            when(portAllocator.allocate(6440, 6499)).thenReturn(6440);
            when(lifecycleManager.create(any())).thenReturn("cid-1");
            when(lifecycleManager.startCreated(eq("cid-1"), any()))
                    .thenReturn(new ContainerInfo("cid-1", Map.of()));
            when(ec2Service.allocateVpcPrivateIp("000000000000", "us-east-1", "subnet-1"))
                    .thenReturn(Optional.of("10.0.1.25"));
            when(ec2Service.attachContainerToVpc("000000000000", "us-east-1", "vpc-1", "subnet-1", "cid-1", "10.0.1.25"))
                    .thenReturn(Optional.of("floci-vpc-1"));

            Cluster cluster = vpcCluster("vpc-cluster", "vpc-1", List.of("subnet-1", "subnet-2"));
            manager.startCluster(cluster);

            assertEquals("10.0.1.25", cluster.getNodePrivateIp());

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<String>> cmdCaptor = ArgumentCaptor.forClass(List.class);
            verify(builder).withCmd(cmdCaptor.capture());
            assertTrue(cmdCaptor.getValue().contains("--node-ip=10.0.1.25"));

            InOrder order = Mockito.inOrder(ec2Service, lifecycleManager);
            order.verify(ec2Service).allocateVpcPrivateIp("000000000000", "us-east-1", "subnet-1");
            order.verify(lifecycleManager).create(any());
            order.verify(ec2Service).attachContainerToVpc("000000000000", "us-east-1", "vpc-1", "subnet-1", "cid-1", "10.0.1.25");
            order.verify(lifecycleManager).startCreated(eq("cid-1"), any());

            Instance nodeInstance = manager.synthesizeClusterNodeInstance(
                    cluster, "172.17.0.2", "us-east-1", "000000000000");
            assertEquals("10.0.1.25", nodeInstance.getPrivateIpAddress());

            manager.stopCluster(cluster);
            order.verify(lifecycleManager).stopAndRemoveStrict("cid-1", null, 5, true);
            order.verify(ec2Service).releaseVpcPrivateIp("000000000000", "us-east-1", "subnet-1", "10.0.1.25");
        }

        /**
         * A node in its VPC has a certificate for its private endpoint's host name, which Floci's DNS answers with the
         * node's address while the cluster's private access is on, for any client.
         */
        @Test
        void aNodeInItsVpcAnswersItsPrivateEndpointsHostName() {
            String host = PRIVATE_ID + ".gr7.us-east-1.eks.amazonaws.com";

            startPrivateNode("private-api");

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<String>> cmd = ArgumentCaptor.forClass(List.class);
            verify(builder).withCmd(cmd.capture());
            assertTrue(cmd.getValue().contains("--tls-san=" + host), cmd.getValue().toString());
            @SuppressWarnings("unchecked")
            ArgumentCaptor<Map<String, String>> labels = ArgumentCaptor.forClass(Map.class);
            verify(builder).withLabels(labels.capture());
            assertEquals(host, labels.getValue().get("io.floci.eks.private-endpoint-host"));

            assertEquals(Optional.of(List.of("10.0.1.25")),
                    manager.resolveAuthoritative(host.toLowerCase(Locale.ROOT) + ".", 1).map(DnsAnswer::addresses));
            assertEquals(Optional.of(List.of()), manager.resolveAuthoritative(host, 28).map(DnsAnswer::addresses));
            assertEquals(Optional.empty(), manager.resolveAuthoritative("other.gr7.us-east-1.eks.amazonaws.com", 1));
            // UpdateClusterConfig saves another copy of the cluster: its name stops resolving, and resolves again.
            Cluster updated = privateCluster("private-api");
            updated.getResourcesVpcConfig().setEndpointPrivateAccess(false);
            updated.getResourcesVpcConfig().setEndpointPublicAccess(true);
            manager.endpointAccessChanged(updated);
            assertEquals(Optional.empty(), manager.resolveAuthoritative(host, 1));
            updated.getResourcesVpcConfig().setEndpointPrivateAccess(true);
            manager.endpointAccessChanged(updated);
            assertEquals(Optional.of(List.of("10.0.1.25")), manager.resolveAuthoritative(host, 1).map(DnsAnswer::addresses));
        }

        /**
         * With {@code report-endpoint-name} on, every caller is given the endpoint's name while Floci's port 443 serves
         * the cluster's public endpoint; with the setting off, public access off, or port 443 not routing server names,
         * no name is given and each caller keeps the endpoint it is given today.
         */
        @Test
        void everyCallerIsGivenTheEndpointNameWhilePort443ServesThePublicEndpointAndTheSettingIsOn() {
            String endpoint = "https://" + PRIVATE_ID + ".gr7.us-east-1.eks.amazonaws.com";
            TlsProxyServer proxy = Mockito.mock(TlsProxyServer.class);
            when(proxy.routesServerNamesOn443()).thenReturn(true);
            manager.setTlsProxyServer(proxy);
            when(config.services().eks().embeddedDns()).thenReturn(true);
            when(containerBuilder.embeddedDnsServerIpReachableOn(Optional.empty())).thenReturn(Optional.of("172.18.0.2"));
            Cluster cluster = startPrivateNode("named-api");
            cluster.getResourcesVpcConfig().setEndpointPublicAccess(true);

            assertEquals(Optional.empty(), manager.endpointNameForEveryCaller(cluster), "the setting is off");
            when(config.services().eks().reportEndpointName()).thenReturn(true);
            assertEquals(Optional.of(endpoint), manager.endpointNameForEveryCaller(cluster));

            when(containerBuilder.embeddedDnsServerIpReachableOn(Optional.empty())).thenReturn(Optional.empty());
            assertEquals(Optional.empty(), manager.endpointNameForEveryCaller(cluster), "the nodes can't resolve it");
            when(containerBuilder.embeddedDnsServerIpReachableOn(Optional.empty())).thenReturn(Optional.of("172.18.0.2"));

            cluster.getResourcesVpcConfig().setEndpointPublicAccess(false);
            assertEquals(Optional.empty(), manager.endpointNameForEveryCaller(cluster), "public access is off");
            cluster.getResourcesVpcConfig().setEndpointPublicAccess(true);
            when(proxy.routesServerNamesOn443()).thenReturn(false);
            assertEquals(Optional.empty(), manager.endpointNameForEveryCaller(cluster), "port 443 isn't routing");
        }

        /**
         * With public and private access on and Floci's port 443 routing server names, the endpoint's name answers the
         * node's address in the cluster's VPC and the address the query reached Floci's DNS on anywhere else, as EKS
         * answers public clients with its public endpoint; without the route, or with public access off, every client
         * gets the node's address, as before.
         */
        @Test
        void theEndpointsNameAnswersFlocisAddressOutsideTheVpcWhilePort443ServesThePublicEndpoint() {
            String host = PRIVATE_ID + ".gr7.us-east-1.eks.amazonaws.com";
            TlsProxyServer proxy = Mockito.mock(TlsProxyServer.class);
            when(proxy.routesServerNamesOn443()).thenReturn(true);
            when(proxy.listensOn(anyString())).thenReturn(true);
            manager.setTlsProxyServer(proxy);
            Cluster cluster = startPrivateNode("public-api");
            cluster.getResourcesVpcConfig().setEndpointPublicAccess(true);
            ClientVpc inVpc = new ClientVpc("000000000000", "us-east-1", "vpc-1");
            ClientVpc otherVpc = new ClientVpc("000000000000", "us-east-1", "vpc-2");
            ClientVpc otherAccount = new ClientVpc("111111111111", "us-east-1", "vpc-1");

            assertEquals(Optional.of(List.of("10.0.1.25")),
                    manager.resolveAuthoritative(host, 1, "172.18.0.2", inVpc).map(DnsAnswer::addresses));
            assertEquals(Optional.of(List.of("172.18.0.2")),
                    manager.resolveAuthoritative(host, 1, "172.18.0.2", null).map(DnsAnswer::addresses));
            assertEquals(Optional.of(List.of("172.18.0.2")),
                    manager.resolveAuthoritative(host, 1, "172.18.0.2", otherVpc).map(DnsAnswer::addresses));
            assertEquals(Optional.of(List.of("172.18.0.2")),
                    manager.resolveAuthoritative(host, 1, "172.18.0.2", otherAccount).map(DnsAnswer::addresses));
            assertEquals(Optional.of(List.of()),
                    manager.resolveAuthoritative(host, 28, "172.18.0.2", null).map(DnsAnswer::addresses));

            // An endpoint host that is an IP address is where clients on other machines reach Floci: they get it.
            when(config.services().eks().endpointHost()).thenReturn(Optional.of("10.0.0.114"));
            assertEquals(Optional.of(List.of("10.0.0.114")),
                    manager.resolveAuthoritative(host, 1, "172.18.0.2", null).map(DnsAnswer::addresses));
            assertEquals(Optional.of(List.of("10.0.1.25")),
                    manager.resolveAuthoritative(host, 1, "172.18.0.2", inVpc).map(DnsAnswer::addresses));
            when(config.services().eks().endpointHost()).thenReturn(Optional.of("[FD00::114]"));
            assertEquals(Optional.of(List.of(new DnsRecord.Address(28, "fd00::114"))),
                    manager.resolveAuthoritative(host, 28, "172.18.0.2", null).map(DnsAnswer::records));
            assertEquals(Optional.of(List.of()),
                    manager.resolveAuthoritative(host, 1, "172.18.0.2", null).map(DnsAnswer::records));
            // A host name keeps the address the query reached Floci's DNS on.
            when(config.services().eks().endpointHost()).thenReturn(Optional.of("floci.example.test"));
            assertEquals(Optional.of(List.of("172.18.0.2")),
                    manager.resolveAuthoritative(host, 1, "172.18.0.2", otherVpc).map(DnsAnswer::addresses));

            // Public access only: the public side for every client, the cluster's VPC among them.
            cluster.getResourcesVpcConfig().setEndpointPrivateAccess(false);
            assertEquals(Optional.of(List.of("172.18.0.2")),
                    manager.resolveAuthoritative(host, 1, "172.18.0.2", inVpc).map(DnsAnswer::addresses));

            // Private access only: the node's address for every client, as public DNS answers a private endpoint.
            cluster.getResourcesVpcConfig().setEndpointPrivateAccess(true);
            cluster.getResourcesVpcConfig().setEndpointPublicAccess(false);
            assertEquals(Optional.of(List.of("10.0.1.25")),
                    manager.resolveAuthoritative(host, 1, "172.18.0.2", null).map(DnsAnswer::addresses));

            // No route on port 443: the node's address for every client, as before.
            cluster.getResourcesVpcConfig().setEndpointPublicAccess(true);
            when(proxy.routesServerNamesOn443()).thenReturn(false);
            assertEquals(Optional.of(List.of("10.0.1.25")),
                    manager.resolveAuthoritative(host, 1, "172.18.0.2", null).map(DnsAnswer::addresses));
            cluster.getResourcesVpcConfig().setEndpointPrivateAccess(false);
            assertEquals(Optional.empty(), manager.resolveAuthoritative(host, 1, "172.18.0.2", null));
        }

        /**
         * Floci's port 443 routes server names but doesn't listen on the address the answer would name, as a native
         * Floci on its loopback default asked on its Docker bridge: a client outside the cluster's VPC keeps the node's
         * address while private access is on, and a public-only endpoint's name gets no answer, as before.
         */
        @Test
        void theEndpointsNameKeepsTheNodesAddressWhenPort443DoesNotListenWhereTheAnswerPoints() {
            String host = PRIVATE_ID + ".gr7.us-east-1.eks.amazonaws.com";
            TlsProxyServer proxy = Mockito.mock(TlsProxyServer.class);
            when(proxy.routesServerNamesOn443()).thenReturn(true);
            when(proxy.listensOn("127.0.0.1")).thenReturn(true);
            manager.setTlsProxyServer(proxy);
            Cluster cluster = startPrivateNode("loopback-api");
            cluster.getResourcesVpcConfig().setEndpointPublicAccess(true);
            ClientVpc otherVpc = new ClientVpc("000000000000", "us-east-1", "vpc-2");

            assertEquals(Optional.of(List.of("10.0.1.25")),
                    manager.resolveAuthoritative(host, 1, "172.17.0.1", otherVpc).map(DnsAnswer::addresses));
            when(config.services().eks().endpointHost()).thenReturn(Optional.of("10.0.0.114"));
            assertEquals(Optional.of(List.of("10.0.1.25")),
                    manager.resolveAuthoritative(host, 1, "172.17.0.1", null).map(DnsAnswer::addresses));
            cluster.getResourcesVpcConfig().setEndpointPrivateAccess(false);
            assertEquals(Optional.empty(), manager.resolveAuthoritative(host, 1, "172.17.0.1", null));

            // Listening there: the public answer again.
            when(proxy.listensOn("10.0.0.114")).thenReturn(true);
            assertEquals(Optional.of(List.of("10.0.0.114")),
                    manager.resolveAuthoritative(host, 1, "172.17.0.1", null).map(DnsAnswer::addresses));
        }

        /**
         * Starting a cluster adds one route to Floci's port 443: a ClientHello naming the cluster's endpoint goes to its
         * API server, where Floci reaches it, while its public access is on; any other name, or port, stays Floci's.
         */
        @Test
        void port443SendsTheEndpointsNameToTheApiServerWhilePublicAccessIsOn() {
            String host = PRIVATE_ID + ".gr7.us-east-1.eks.amazonaws.com";
            TlsProxyServer proxy = Mockito.mock(TlsProxyServer.class);
            manager.setTlsProxyServer(proxy);
            Cluster cluster = startPrivateNode("routed-api");
            Cluster second = privateCluster("second-api");
            second.setIdentity(new ClusterIdentity(new OidcIdentity(
                    "https://oidc.eks.us-east-1.amazonaws.com/id/FEDCBA9876543210FEDCBA9876543210")));
            manager.startCluster(second);

            ArgumentCaptor<IntPredicate> claims = ArgumentCaptor.forClass(IntPredicate.class);
            ArgumentCaptor<TlsProxyServer.ServerNameRoute> route =
                    ArgumentCaptor.forClass(TlsProxyServer.ServerNameRoute.class);
            verify(proxy, times(1)).routeOwnedServerNames(claims.capture(), route.capture());
            assertTrue(claims.getValue().test(443));
            assertFalse(claims.getValue().test(4566));

            assertNull(route.getValue().resolve(443, host, false), "public access is off");
            cluster.getResourcesVpcConfig().setEndpointPublicAccess(true);
            assertEquals(new TlsProxyServer.ServerNameTarget("localhost", 6440, cluster.getArn()),
                    route.getValue().resolve(443, host.toLowerCase(Locale.ROOT), false));
            assertNull(route.getValue().resolve(443, "other.gr7.us-east-1.eks.amazonaws.com", true));
            assertNull(route.getValue().resolve(443, null, true));

            // An IPv4 cluster's default, as EKS stores it: every IPv4 client, and no IPv6 one.
            cluster.getResourcesVpcConfig().setPublicAccessCidrs(List.of("0.0.0.0/0"));
            assertEquals(new TlsProxyServer.ServerNameTarget("localhost", 6440, cluster.getArn()),
                    route.getValue().resolve(443, host, false, "198.51.100.7"));
            assertEquals(TlsProxyServer.ServerNameTarget.REFUSED,
                    route.getValue().resolve(443, host, false, "2001:db8::7"));
            assertEquals(new TlsProxyServer.ServerNameTarget("localhost", 6440, cluster.getArn()),
                    route.getValue().resolve(443, host, false), "a client unknown passes every address's list");
            // An IPv6 cluster's default adds ::/0, and one with none stored reads as it: IPv6 clients pass too.
            cluster.setKubernetesNetworkConfig(new KubernetesNetworkConfig());
            cluster.getKubernetesNetworkConfig().setIpFamily("ipv6");
            cluster.getResourcesVpcConfig().setPublicAccessCidrs(List.of("0.0.0.0/0", "::/0"));
            assertEquals(new TlsProxyServer.ServerNameTarget("localhost", 6440, cluster.getArn()),
                    route.getValue().resolve(443, host, false, "2001:db8::7"));
            cluster.getResourcesVpcConfig().setPublicAccessCidrs(null);
            assertEquals(new TlsProxyServer.ServerNameTarget("localhost", 6440, cluster.getArn()),
                    route.getValue().resolve(443, host, false, "2001:db8::7"));
            assertEquals(new TlsProxyServer.ServerNameTarget("localhost", 6440, cluster.getArn()),
                    route.getValue().resolve(443, host, false));
            // 0.0.0.0/0 alone on an IPv6 cluster admits no IPv6 client, nor a client unknown.
            cluster.getResourcesVpcConfig().setPublicAccessCidrs(List.of("0.0.0.0/0"));
            assertEquals(TlsProxyServer.ServerNameTarget.REFUSED,
                    route.getValue().resolve(443, host, false, "2001:db8::7"));
            assertEquals(TlsProxyServer.ServerNameTarget.REFUSED, route.getValue().resolve(443, host, false));
            cluster.setKubernetesNetworkConfig(null);
            // An update narrowing them reaches the running cluster: a client outside them is refused.
            Cluster narrowed = privateCluster("routed-api");
            narrowed.getResourcesVpcConfig().setEndpointPublicAccess(true);
            narrowed.getResourcesVpcConfig().setPublicAccessCidrs(List.of("203.0.113.0/24"));
            manager.endpointAccessChanged(narrowed);
            assertEquals(TlsProxyServer.ServerNameTarget.REFUSED,
                    route.getValue().resolve(443, host, false, "198.51.100.7"));
            assertEquals(TlsProxyServer.ServerNameTarget.REFUSED, route.getValue().resolve(443, host, false));
            assertEquals(new TlsProxyServer.ServerNameTarget("localhost", 6440, cluster.getArn()),
                    route.getValue().resolve(443, host, false, "203.0.113.9"));
            assertEquals(TlsProxyServer.ServerNameTarget.REFUSED,
                    route.getValue().resolve(443, host, false, "2001:db8::7"));
            // A mixed list checks each client against the blocks of its own family.
            narrowed.getResourcesVpcConfig().setPublicAccessCidrs(List.of("0.0.0.0/0", "2001:db8::/32"));
            manager.endpointAccessChanged(narrowed, false);
            assertEquals(TlsProxyServer.ServerNameTarget.REFUSED,
                    route.getValue().resolve(443, host, false, "2001:db9::7"));
            assertEquals(new TlsProxyServer.ServerNameTarget("localhost", 6440, cluster.getArn()),
                    route.getValue().resolve(443, host, false, "2001:db8::7"));
            assertEquals(new TlsProxyServer.ServerNameTarget("localhost", 6440, cluster.getArn()),
                    route.getValue().resolve(443, host, false, "198.51.100.7"));
            // The default however it is spelled.
            narrowed.getResourcesVpcConfig().setPublicAccessCidrs(List.of("0.0.0.1/0"));
            manager.endpointAccessChanged(narrowed, false);
            assertEquals(new TlsProxyServer.ServerNameTarget("localhost", 6440, cluster.getArn()),
                    route.getValue().resolve(443, host, false));
            assertEquals(new TlsProxyServer.ServerNameTarget("localhost", 6440, cluster.getArn()),
                    route.getValue().resolve(443, host, false, "198.51.100.7"));
            // Turning public access off reaches it too.
            narrowed.getResourcesVpcConfig().setEndpointPublicAccess(false);
            manager.endpointAccessChanged(narrowed);
            assertNull(route.getValue().resolve(443, host, false, "203.0.113.9"));
            // A node without an address in its VPC has no certificate for the name: it isn't served.
            narrowed.getResourcesVpcConfig().setEndpointPublicAccess(true);
            manager.endpointAccessChanged(narrowed);
            cluster.setNodePrivateIp(null);
            assertNull(route.getValue().resolve(443, host, false, "203.0.113.9"));
        }

        /**
         * A surviving node whose certificate doesn't name the private endpoint, started before it, is replaced while the
         * cluster's private access is on, so the endpoint's clients accept the certificate; one that names it is kept.
         */
        @Test
        void aSurvivorIsReplacedWhenItsCertificateDoesNotNameThePrivateEndpoint() {
            when(ec2Service.reserveVpcPrivateIp("000000000000", "us-east-1", "subnet-1", "10.0.1.25")).thenReturn(true);
            String host = PRIVATE_ID + ".gr7.us-east-1.eks.amazonaws.com";
            Consumer<Cluster> privateAccess = cluster -> {
                cluster.setIdentity(new ClusterIdentity(new OidcIdentity(
                        "https://oidc.eks.us-east-1.amazonaws.com/id/" + PRIVATE_ID)));
                cluster.getResourcesVpcConfig().setEndpointPrivateAccess(true);
            };

            assertTrue(survivorReplaced(Map.of(), null, privateAccess));
            assertFalse(survivorReplaced(Map.of("io.floci.eks.private-endpoint-host", host), null, privateAccess));
            Consumer<Cluster> publicOnly = privateAccess.andThen(
                    cluster -> cluster.getResourcesVpcConfig().setEndpointPrivateAccess(false));
            assertFalse(survivorReplaced(Map.of(), null, publicOnly));

            // With port 443 serving public endpoints, a public-only cluster's survivor needs the name too.
            TlsProxyServer proxy = Mockito.mock(TlsProxyServer.class);
            when(proxy.routesServerNamesOn443()).thenReturn(true);
            when(proxy.listensOn(anyString())).thenReturn(true);
            manager.setTlsProxyServer(proxy);
            // Not while the proxy's bind of port 443 is unresolved or failed, as for an unprivileged Floci.
            when(proxy.routesServerNamesOn443(anyLong())).thenReturn(false);
            assertFalse(survivorReplaced(Map.of(), null, publicOnly));
            when(proxy.routesServerNamesOn443(anyLong())).thenReturn(true);
            assertTrue(survivorReplaced(Map.of(), null, publicOnly));
            assertFalse(survivorReplaced(Map.of("io.floci.eks.private-endpoint-host", host), null, publicOnly));
            assertFalse(survivorReplaced(Map.of(), null, publicOnly.andThen(
                    cluster -> cluster.getResourcesVpcConfig().setEndpointPublicAccess(false))));
        }

        /**
         * A surviving node whose certificate doesn't name the endpoint, kept because port 443 isn't bound yet, isn't
         * served there nor answered by DNS: its clients would refuse the certificate. One that names it is.
         */
        @Test
        void aSurvivorWithoutTheNameInItsCertificateIsNotServedOnPort443() {
            when(ec2Service.reserveVpcPrivateIp("000000000000", "us-east-1", "subnet-1", "10.0.1.25")).thenReturn(true);
            String host = PRIVATE_ID + ".gr7.us-east-1.eks.amazonaws.com";
            TlsProxyServer proxy = Mockito.mock(TlsProxyServer.class);
            when(proxy.routesServerNamesOn443()).thenReturn(true);
            when(proxy.listensOn(anyString())).thenReturn(true);
            manager.setTlsProxyServer(proxy);
            Consumer<Cluster> publicOnly = cluster -> cluster.setIdentity(new ClusterIdentity(new OidcIdentity(
                    "https://oidc.eks.us-east-1.amazonaws.com/id/" + PRIVATE_ID)));

            assertFalse(survivorReplaced(Map.of(), null, publicOnly));
            ArgumentCaptor<TlsProxyServer.ServerNameRoute> route =
                    ArgumentCaptor.forClass(TlsProxyServer.ServerNameRoute.class);
            verify(proxy).routeOwnedServerNames(any(), route.capture());
            assertNull(route.getValue().resolve(443, host, false, "198.51.100.7"));
            assertEquals(Optional.empty(), manager.resolveAuthoritative(host, 1, "172.18.0.2", null));

            assertFalse(survivorReplaced(Map.of("io.floci.eks.private-endpoint-host", host), null, publicOnly));
            assertNotNull(route.getValue().resolve(443, host, false, "198.51.100.7"));
            assertEquals(Optional.of(List.of("172.18.0.2")),
                    manager.resolveAuthoritative(host, 1, "172.18.0.2", null).map(DnsAnswer::addresses));
        }

        /**
         * The node forwards port 443 as the active copy of the cluster says when it runs: a guest setup holding the copy
         * it started with reads the access a later update saved, and a change of access reaches the running node off
         * the caller's thread.
         */
        @Test
        void theNodeForwardsTheEndpointAsTheClusterIsWhenItRuns() {
            Cluster activeNode = startPrivateNode("private-api");
            EksClusterManager spyManager = Mockito.spy(manager);
            doReturn(new ContainerExec.Result(0L, "", "", false)).when(spyManager)
                    .execInContainerForResult(anyString(), any(), anyInt());
            String[] answer = EksPodNetworkRouting.buildPrivateEndpointCommand("10.0.1.25", 6443, true);
            String[] stop = EksPodNetworkRouting.buildPrivateEndpointCommand("10.0.1.25", 6443, false);
            Cluster started = privateCluster("private-api");
            started.setNodePrivateIp("10.0.1.25");
            started.setContainerId("cid-1");
            Cluster updated = privateCluster("private-api");
            updated.getResourcesVpcConfig().setEndpointPrivateAccess(false);
            updated.getResourcesVpcConfig().setEndpointPublicAccess(true);
            spyManager.endpointAccessChanged(updated);

            spyManager.setUpGuest(started);

            verify(spyManager).execInContainerForResult("cid-1", stop, 30);
            verify(spyManager, never()).execInContainerForResult("cid-1", answer, 30);
            updated.getResourcesVpcConfig().setEndpointPrivateAccess(true);
            spyManager.endpointAccessChanged(updated);
            verify(spyManager, timeout(5_000)).execInContainerForResult("cid-1", answer, 30);
            // A change that leaves private access as it was, on the active copy itself, leaves the node's rule alone.
            Cluster active = activeNode;
            active.getResourcesVpcConfig().setPublicAccessCidrs(List.of("203.0.113.0/24"));
            spyManager.endpointAccessChanged(active, false);
            verify(spyManager, after(500).times(1)).execInContainerForResult("cid-1", answer, 30);

            // A node replaced since is left alone: its successor sets its own rule.
            Cluster replaced = privateCluster("private-api");
            replaced.setNodePrivateIp("10.0.1.25");
            spyManager.configurePrivateEndpoint(replaced, "cid-old");
            verify(spyManager, never()).execInContainerForResult(eq("cid-old"), any(), anyInt());
        }

        /**
         * A change of access returns while the node's rule is being set, by the guest setup or an earlier change, so
         * UpdateClusterConfig, which holds EksService's monitor, never waits on an exec into the node.
         */
        @Test
        void aChangeOfAccessDoesNotWaitForTheNodesRule() throws Exception {
            Cluster cluster = startPrivateNode("private-api");
            EksClusterManager spyManager = Mockito.spy(manager);
            CountDownLatch execRunning = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            doAnswer(call -> {
                execRunning.countDown();
                release.await(10, TimeUnit.SECONDS);
                return new ContainerExec.Result(0L, "", "", false);
            }).when(spyManager).execInContainerForResult(anyString(), any(), anyInt());
            Thread setup = Thread.ofVirtual().start(() -> spyManager.configurePrivateEndpoint(cluster, "cid-1"));
            try {
                assertTrue(execRunning.await(5, TimeUnit.SECONDS));
                Cluster updated = privateCluster("private-api");
                updated.getResourcesVpcConfig().setEndpointPrivateAccess(false);

                assertTimeoutPreemptively(Duration.ofSeconds(2), () -> spyManager.endpointAccessChanged(updated));
                assertEquals(Optional.empty(), spyManager.resolveAuthoritative(
                        PRIVATE_ID + ".gr7.us-east-1.eks.amazonaws.com", 1));
            } finally {
                release.countDown();
                setup.join(10_000);
            }
        }

        /** {@link #privateCluster} started as a node at 10.0.1.25 in subnet-1 of vpc-1, in container cid-1. */
        private Cluster startPrivateNode(String name) {
            when(portAllocator.allocate(6440, 6499)).thenReturn(6440);
            when(lifecycleManager.create(any())).thenReturn("cid-1");
            when(lifecycleManager.startCreated(eq("cid-1"), any())).thenReturn(new ContainerInfo("cid-1", Map.of()));
            when(ec2Service.allocateVpcPrivateIp("000000000000", "us-east-1", "subnet-1"))
                    .thenReturn(Optional.of("10.0.1.25"));
            when(ec2Service.attachContainerToVpc("000000000000", "us-east-1", "vpc-1", "subnet-1", "cid-1", "10.0.1.25"))
                    .thenReturn(Optional.of("floci-vpc-1"));
            Cluster cluster = privateCluster(name);
            manager.startCluster(cluster);
            return cluster;
        }

        private Cluster privateCluster(String name) {
            Cluster cluster = vpcCluster(name, "vpc-1", List.of("subnet-1"));
            cluster.setIdentity(new ClusterIdentity(new OidcIdentity(
                    "https://oidc.eks.us-east-1.amazonaws.com/id/" + PRIVATE_ID)));
            cluster.getResourcesVpcConfig().setEndpointPrivateAccess(true);
            cluster.getResourcesVpcConfig().setEndpointPublicAccess(false);
            return cluster;
        }

        @Test
        void startClusterWithoutVpcOrWhenNoIpAllocatedOmitsNodeIpAndAttachment() {
            when(portAllocator.allocate(6440, 6499)).thenReturn(6440);
            when(lifecycleManager.create(any())).thenReturn("cid-no-ip");
            when(lifecycleManager.startCreated(eq("cid-no-ip"), any()))
                    .thenReturn(new ContainerInfo("cid-no-ip", Map.of()));
            when(ec2Service.allocateVpcPrivateIp("000000000000", "us-east-1", "subnet-1"))
                    .thenReturn(Optional.empty());

            Cluster cluster = vpcCluster("unbacked-cluster", "vpc-1", List.of("subnet-1"));
            manager.startCluster(cluster);

            assertNull(cluster.getNodePrivateIp());
            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<String>> cmdCaptor = ArgumentCaptor.forClass(List.class);
            verify(builder).withCmd(cmdCaptor.capture());
            assertTrue(cmdCaptor.getValue().stream().noneMatch(a -> a.startsWith("--node-ip")));
            verify(ec2Service, never()).attachContainerToVpc(anyString(), anyString(), anyString(), anyString(), anyString(), anyString());

            Instance fallbackNode = manager.synthesizeClusterNodeInstance(
                    cluster, "172.17.0.2", "us-east-1", "000000000000");
            assertEquals("172.17.0.2", fallbackNode.getPrivateIpAddress());
        }

        @Test
        void restoreClusterRecreatingMissingContainerReusesPersistedNodeIpAndReservesIt() {
            when(lifecycleManager.findByName("floci-eks-recreated")).thenReturn(Optional.empty());
            when(portAllocator.allocate(6440, 6499)).thenReturn(6440);
            when(lifecycleManager.create(any())).thenReturn("cid-recreated");
            when(lifecycleManager.startCreated(eq("cid-recreated"), any()))
                    .thenReturn(new ContainerInfo("cid-recreated", Map.of()));
            when(ec2Service.reserveVpcPrivateIp("000000000000", "us-east-1", "subnet-1", "10.0.1.25"))
                    .thenReturn(true);

            Cluster cluster = vpcCluster("recreated", "vpc-1", List.of("subnet-1"));
            cluster.setNodePrivateIp("10.0.1.25");

            manager.restoreCluster(cluster);

            assertEquals("10.0.1.25", cluster.getNodePrivateIp());
            verify(ec2Service, never()).allocateVpcPrivateIp(anyString(), anyString(), anyString());

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<String>> cmdCaptor = ArgumentCaptor.forClass(List.class);
            verify(builder).withCmd(cmdCaptor.capture());
            assertTrue(cmdCaptor.getValue().contains("--node-ip=10.0.1.25"));

            InOrder order = Mockito.inOrder(ec2Service, lifecycleManager);
            order.verify(ec2Service).reserveVpcPrivateIp("000000000000", "us-east-1", "subnet-1", "10.0.1.25");
            order.verify(lifecycleManager).create(any());
            order.verify(ec2Service).attachContainerToVpc(
                    "000000000000", "us-east-1", "vpc-1", "subnet-1", "cid-recreated", "10.0.1.25");
            order.verify(lifecycleManager).startCreated(eq("cid-recreated"), any());
        }

        @Test
        void aRestartReservesTheNodeAddressInTheSubnetItWasLeasedFromAfterTheSubnetListChanged() {
            when(lifecycleManager.findByName("floci-eks-moved")).thenReturn(Optional.empty());
            when(portAllocator.allocate(6440, 6499)).thenReturn(6440);
            when(lifecycleManager.create(any())).thenReturn("cid-moved");
            when(lifecycleManager.startCreated(eq("cid-moved"), any()))
                    .thenReturn(new ContainerInfo("cid-moved", Map.of()));
            when(ec2Service.reserveVpcPrivateIp("000000000000", "us-east-1", "subnet-1", "10.0.1.25"))
                    .thenReturn(true);

            Cluster cluster = vpcCluster("moved", "vpc-1", List.of("subnet-2", "subnet-1"));
            cluster.setNodePrivateIp("10.0.1.25");
            cluster.setNodeSubnetId("subnet-1");

            manager.restoreCluster(cluster);

            assertEquals("10.0.1.25", cluster.getNodePrivateIp());
            verify(ec2Service, never()).reserveVpcPrivateIp("000000000000", "us-east-1", "subnet-2", "10.0.1.25");
        }

        @Test
        void startClusterFallsBackToBridgeWithoutNodeIpWhenVpcAttachFailsOnFirstLaunch() {
            when(portAllocator.allocate(6440, 6499)).thenReturn(6440);
            when(lifecycleManager.create(any())).thenReturn("cid-vpc", "cid-bridge");
            when(lifecycleManager.startCreated(eq("cid-bridge"), any()))
                    .thenReturn(new ContainerInfo("cid-bridge", Map.of()));
            when(ec2Service.allocateVpcPrivateIp("000000000000", "us-east-1", "subnet-1"))
                    .thenReturn(Optional.of("10.0.1.25"));
            when(ec2Service.attachContainerToVpc("000000000000", "us-east-1", "vpc-1", "subnet-1", "cid-vpc", "10.0.1.25"))
                    .thenReturn(Optional.empty());

            Cluster cluster = vpcCluster("first-launch-fallback", "vpc-1", List.of("subnet-1"));
            manager.startCluster(cluster);

            assertNull(cluster.getNodePrivateIp());
            assertEquals("cid-bridge", cluster.getContainerId());
            verify(ec2Service).releaseVpcPrivateIp("000000000000", "us-east-1", "subnet-1", "10.0.1.25");
            verify(lifecycleManager).removeIfExistsStrict("floci-aws-eks-first-launch-fallback", true);
            verify(lifecycleManager, Mockito.times(2)).create(any());
            verify(lifecycleManager).startCreated(eq("cid-bridge"), any());
            verify(lifecycleManager, never()).startCreated(eq("cid-vpc"), any());

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<String>> cmdCaptor = ArgumentCaptor.forClass(List.class);
            verify(builder, Mockito.times(2)).withCmd(cmdCaptor.capture());
            List<String> firstLaunch = cmdCaptor.getAllValues().get(0);
            assertTrue(firstLaunch.contains("--node-ip=10.0.1.25"));
            // The bridge container keeps the shared-mounts entrypoint, so its command is wrapped the same way.
            assertEquals(firstLaunch.stream().filter(a -> !a.startsWith("--node-ip")).toList(), cmdCaptor.getValue());
        }

        @Test
        void aFirstLaunchThatFallsBackToTheBridgeGivesItsPrefixesBackWithItsAddress() {
            when(config.services().eks().vpcPodNetwork()).thenReturn(true);
            when(config.services().eks().vpcPodPrefixes()).thenReturn(1);
            when(portAllocator.allocate(6440, 6499)).thenReturn(6440);
            when(lifecycleManager.create(any())).thenReturn("cid-vpc", "cid-bridge");
            when(lifecycleManager.startCreated(eq("cid-bridge"), any()))
                    .thenReturn(new ContainerInfo("cid-bridge", Map.of()));
            when(ec2Service.allocateVpcPrivateIp("000000000000", "us-east-1", "subnet-1"))
                    .thenReturn(Optional.of("10.0.1.25"));
            when(ec2Service.allocateVpcPrefixes("000000000000", "us-east-1", "subnet-1", 1))
                    .thenReturn(List.of("10.0.1.224/28"));
            when(ec2Service.attachContainerToVpc("000000000000", "us-east-1", "vpc-1", "subnet-1", "cid-vpc", "10.0.1.25"))
                    .thenReturn(Optional.empty());
            Cluster cluster = vpcCluster("prefix-fallback", "vpc-1", List.of("subnet-1"));

            manager.startCluster(cluster);

            assertNull(cluster.getNodePrivateIp());
            assertNull(cluster.getNodePodPrefixes());
            verify(ec2Service).releaseVpcPrefix("000000000000", "us-east-1", "subnet-1", "10.0.1.224/28");
        }

        @Test
        void restoreClusterFailsStartAndRetainsNodeIpWhenVpcAttachFails() {
            when(lifecycleManager.findByName("floci-eks-restore-attach-fail")).thenReturn(Optional.empty());
            when(portAllocator.allocate(6440, 6499)).thenReturn(6440);
            when(lifecycleManager.create(any())).thenReturn("cid-recreated");
            when(ec2Service.reserveVpcPrivateIp("000000000000", "us-east-1", "subnet-1", "10.0.1.25"))
                    .thenReturn(true);
            when(ec2Service.attachContainerToVpc(
                    "000000000000", "us-east-1", "vpc-1", "subnet-1", "cid-recreated", "10.0.1.25"))
                    .thenReturn(Optional.empty());

            Cluster cluster = vpcCluster("restore-attach-fail", "vpc-1", List.of("subnet-1"));
            cluster.setNodePrivateIp("10.0.1.25");

            assertThrows(IllegalStateException.class, () -> manager.restoreCluster(cluster));

            assertEquals("10.0.1.25", cluster.getNodePrivateIp());
            verify(ec2Service, never()).releaseVpcPrivateIp(anyString(), anyString(), anyString(), anyString());
            verify(lifecycleManager).removeIfExistsStrict("floci-aws-eks-restore-attach-fail", true);
            verify(lifecycleManager, Mockito.times(1)).create(any());
            verify(lifecycleManager, never()).startCreated(anyString(), any());
        }

        @Test
        void withVpcPodNetworkANodeLeasesItsPrefixesListsThemOnItsInterfaceAndReleasesThemOnStop() {
            when(config.services().eks().vpcPodNetwork()).thenReturn(true);
            when(config.services().eks().vpcPodPrefixes()).thenReturn(2);
            when(portAllocator.allocate(6440, 6499)).thenReturn(6440);
            when(lifecycleManager.create(any())).thenReturn("cid-1");
            when(lifecycleManager.startCreated(eq("cid-1"), any())).thenReturn(new ContainerInfo("cid-1", Map.of()));
            when(ec2Service.allocateVpcPrivateIp("000000000000", "us-east-1", "subnet-1"))
                    .thenReturn(Optional.of("10.0.1.25"));
            when(ec2Service.allocateVpcPrefixes("000000000000", "us-east-1", "subnet-1", 2))
                    .thenReturn(List.of("10.0.1.224/28", "10.0.1.208/28"));
            Cluster cluster = vpcCluster("prefix-cluster", "vpc-1", List.of("subnet-1"));

            manager.startCluster(cluster);

            assertEquals(List.of("10.0.1.224/28", "10.0.1.208/28"), cluster.getNodePodPrefixes());
            Instance node = manager.synthesizeClusterNodeInstance(cluster, "172.17.0.2", "us-east-1", "000000000000");
            assertEquals(List.of("10.0.1.224/28", "10.0.1.208/28"),
                    node.getNetworkInterfaces().getFirst().getIpv4Prefixes());

            manager.stopCluster(cluster);
            verify(ec2Service).releaseVpcPrefix("000000000000", "us-east-1", "subnet-1", "10.0.1.224/28");
            verify(ec2Service).releaseVpcPrefix("000000000000", "us-east-1", "subnet-1", "10.0.1.208/28");
            // Kept with the cluster, as its address is, for the next start to reserve.
            assertEquals(List.of("10.0.1.224/28", "10.0.1.208/28"), cluster.getNodePodPrefixes());
        }

        @Test
        void aRestartReservesTheNodesPrefixesAndLeasesOnlyTheOnesItLost() {
            when(config.services().eks().vpcPodNetwork()).thenReturn(true);
            when(config.services().eks().vpcPodPrefixes()).thenReturn(2);
            when(lifecycleManager.findByName("floci-eks-recreated")).thenReturn(Optional.empty());
            when(portAllocator.allocate(6440, 6499)).thenReturn(6440);
            when(lifecycleManager.create(any())).thenReturn("cid-recreated");
            when(lifecycleManager.startCreated(eq("cid-recreated"), any()))
                    .thenReturn(new ContainerInfo("cid-recreated", Map.of()));
            when(ec2Service.reserveVpcPrivateIp("000000000000", "us-east-1", "subnet-1", "10.0.1.25")).thenReturn(true);
            when(ec2Service.reserveVpcPrefixes("000000000000", "us-east-1", "subnet-1",
                    List.of("10.0.1.224/28", "10.0.1.208/28"))).thenReturn(List.of("10.0.1.224/28"));
            when(ec2Service.allocateVpcPrefixes("000000000000", "us-east-1", "subnet-1", 1))
                    .thenReturn(List.of("10.0.1.192/28"));
            Cluster cluster = vpcCluster("recreated", "vpc-1", List.of("subnet-1"));
            cluster.setNodePrivateIp("10.0.1.25");
            cluster.setNodePodPrefixes(List.of("10.0.1.224/28", "10.0.1.208/28"));

            manager.restoreCluster(cluster);

            assertEquals(List.of("10.0.1.224/28", "10.0.1.192/28"), cluster.getNodePodPrefixes());
        }

        @Test
        void anAdoptedNodeKeepsThePrefixesItCanReserveAndLeasesNoOthers() {
            when(config.services().eks().vpcPodNetwork()).thenReturn(true);
            when(config.services().eks().vpcPodPrefixes()).thenReturn(2);
            when(ec2Service.effectiveVpcCidr("000000000000", "us-east-1", "vpc-1")).thenReturn(Optional.of("10.0.0.0/16"));
            when(lifecycleManager.findByName("floci-eks-survivor"))
                    .thenReturn(Optional.of(survivingVpcPodNode("cid-survivor", "10.0.1.224/28")));
            when(lifecycleManager.adopt(eq("cid-survivor"), eq(List.of(6443)), any()))
                    .thenReturn(new ContainerInfo("cid-survivor", Map.of(), Map.of(6443, 6440)));
            when(ec2Service.reserveVpcPrivateIp("000000000000", "us-east-1", "subnet-1", "10.0.1.25")).thenReturn(true);
            when(ec2Service.reserveVpcPrefixes("000000000000", "us-east-1", "subnet-1", List.of("10.0.1.224/28")))
                    .thenReturn(List.of("10.0.1.224/28"));
            Cluster cluster = vpcCluster("survivor", "vpc-1", List.of("subnet-1"));
            cluster.setNodePrivateIp("10.0.1.25");
            cluster.setNodePodPrefixes(List.of("10.0.1.224/28"));

            manager.restoreCluster(cluster);

            // Its pods keep the addresses it handed out; a prefix it did not start with would not be in its config.
            assertEquals(List.of("10.0.1.224/28"), cluster.getNodePodPrefixes());
            verify(ec2Service, never()).allocateVpcPrefixes(anyString(), anyString(), anyString(), anyInt());
        }

        @Test
        void aContainerReplacingAnAdoptedNodeLeasesThePrefixesTheNodeLacks() {
            when(config.services().eks().vpcPodNetwork()).thenReturn(true);
            when(config.services().eks().vpcPodPrefixes()).thenReturn(2);
            when(ec2Service.effectiveVpcCidr("000000000000", "us-east-1", "vpc-1")).thenReturn(Optional.of("10.0.0.0/16"));
            when(lifecycleManager.findByName("floci-eks-survivor"))
                    .thenReturn(Optional.of(survivingVpcPodNode("cid-survivor", "10.0.1.224/28")));
            when(lifecycleManager.adopt(eq("cid-survivor"), eq(List.of(6443)), any()))
                    .thenReturn(new ContainerInfo("cid-survivor", Map.of(), Map.of(6443, 6440)));
            when(ec2Service.reserveVpcPrivateIp("000000000000", "us-east-1", "subnet-1", "10.0.1.25")).thenReturn(true);
            when(ec2Service.reserveVpcPrefixes("000000000000", "us-east-1", "subnet-1", List.of("10.0.1.224/28")))
                    .thenReturn(List.of("10.0.1.224/28"));
            when(ec2Service.allocateVpcPrefixes("000000000000", "us-east-1", "subnet-1", 1))
                    .thenReturn(List.of("10.0.1.192/28"));
            when(lifecycleManager.create(any())).thenReturn("cid-new");
            when(lifecycleManager.startCreated(eq("cid-new"), any())).thenReturn(new ContainerInfo("cid-new", Map.of()));
            Cluster cluster = vpcCluster("survivor", "vpc-1", List.of("subnet-1"));
            cluster.setDockerName("floci-eks-survivor");
            cluster.setNodePrivateIp("10.0.1.25");
            cluster.setNodePodPrefixes(List.of("10.0.1.224/28"));
            manager.restoreCluster(cluster);
            assertEquals(List.of("10.0.1.224/28"), cluster.getNodePodPrefixes());

            assertTrue(manager.restartForNodeCapacity(cluster, "m5.large"));

            assertEquals(List.of("10.0.1.224/28", "10.0.1.192/28"), cluster.getNodePodPrefixes());
            verify(ec2Service, Mockito.times(1)).reserveVpcPrefixes(anyString(), anyString(), anyString(), anyList());
        }

        private void vpcPodNetworkOn() {
            when(config.services().eks().vpcPodNetwork()).thenReturn(true);
            when(config.services().eks().vpcPodPrefixes()).thenReturn(2);
            when(ec2Service.effectiveVpcCidr("000000000000", "us-east-1", "vpc-1")).thenReturn(Optional.of("10.0.0.0/16"));
        }

        @SuppressWarnings("unchecked")
        private Map<String, String> startedLabels() {
            ArgumentCaptor<Map<String, String>> labels = ArgumentCaptor.forClass(Map.class);
            verify(builder).withLabels(labels.capture());
            return labels.getValue();
        }

        @Test
        void onTheVpcPodNetworkANodeStartsWithoutFlannelAndHandsOutItsPrefixes() {
            vpcPodNetworkOn();
            when(portAllocator.allocate(6440, 6499)).thenReturn(6440);
            when(lifecycleManager.create(any())).thenReturn("cid-1");
            when(lifecycleManager.startCreated(eq("cid-1"), any())).thenReturn(new ContainerInfo("cid-1", Map.of()));
            when(ec2Service.allocateVpcPrivateIp("000000000000", "us-east-1", "subnet-1"))
                    .thenReturn(Optional.of("10.0.1.25"));
            when(ec2Service.allocateVpcPrefixes("000000000000", "us-east-1", "subnet-1", 2))
                    .thenReturn(List.of("10.0.1.224/28", "10.0.1.208/28"));

            manager.startCluster(vpcCluster("vpc-pods", "vpc-1", List.of("subnet-1")));

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<String>> cmd = ArgumentCaptor.forClass(List.class);
            verify(builder).withCmd(cmd.capture());
            assertTrue(cmd.getValue().containsAll(EksClusterManager.VPC_POD_NETWORK_SERVER_ARGS), cmd.getValue().toString());
            assertTrue(cmd.getValue().contains("--cluster-cidr=10.0.0.0/16"), cmd.getValue().toString());
            verify(builder).withEntrypoint(EksClusterManager.VPC_POD_NETWORK_ENTRYPOINT);
            verify(builder).withEnv("FLOCI_NODE_IP", "10.0.1.25");
            verify(builder).withEnv("FLOCI_VPC_CIDR", "10.0.0.0/16");
            verify(builder).withEnv("FLOCI_POD_PREFIXES", "10.0.1.224/28 10.0.1.208/28");
            verify(builder).withEnv("FLOCI_POD_GATEWAYS", "10.0.1.225/28 10.0.1.209/28");
            verify(builder).withEnv("FLOCI_POD_CNI_CONFIG",
                    EksClusterManager.podCniConfig(List.of("10.0.1.224/28", "10.0.1.208/28")));
            assertEquals("vpc:10.0.1.224/28,10.0.1.208/28", startedLabels().get("io.floci.eks.pod-network"));
        }

        @Test
        void disableCniKeepsANodeOnK3sOwnNetworkEvenWithTheVpcPodNetworkOn() {
            vpcPodNetworkOn();
            when(config.services().eks().disableCni()).thenReturn(true);
            when(portAllocator.allocate(6440, 6499)).thenReturn(6440);
            when(lifecycleManager.create(any())).thenReturn("cid-1");
            when(lifecycleManager.startCreated(eq("cid-1"), any())).thenReturn(new ContainerInfo("cid-1", Map.of()));
            when(ec2Service.allocateVpcPrivateIp("000000000000", "us-east-1", "subnet-1"))
                    .thenReturn(Optional.of("10.0.1.25"));
            when(ec2Service.allocateVpcPrefixes("000000000000", "us-east-1", "subnet-1", 2))
                    .thenReturn(List.of("10.0.1.224/28", "10.0.1.208/28"));

            manager.startCluster(vpcCluster("own-cni", "vpc-1", List.of("subnet-1")));

            verify(builder).withEntrypoint(EksClusterManager.RSHARE_ENTRYPOINT);
            verify(builder, never()).withEnv(eq("FLOCI_POD_PREFIXES"), anyString());
            assertEquals("flannel", startedLabels().get("io.floci.eks.pod-network"));
        }

        @Test
        void aNodeOnK3sOwnNetworkStartsAsBefore() {
            when(portAllocator.allocate(6440, 6499)).thenReturn(6440);
            when(lifecycleManager.create(any())).thenReturn("cid-1");
            when(lifecycleManager.startCreated(eq("cid-1"), any())).thenReturn(new ContainerInfo("cid-1", Map.of()));

            manager.startCluster(vpcCluster("flannel-pods", "vpc-1", List.of("subnet-1")));

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<String>> cmd = ArgumentCaptor.forClass(List.class);
            verify(builder).withCmd(cmd.capture());
            assertTrue(cmd.getValue().stream().noneMatch(EksClusterManager.VPC_POD_NETWORK_SERVER_ARGS::contains));
            assertTrue(cmd.getValue().contains("--cluster-cidr=10.42.0.0/16"), cmd.getValue().toString());
            verify(builder).withEntrypoint(EksClusterManager.RSHARE_ENTRYPOINT);
            assertEquals("flannel", startedLabels().get("io.floci.eks.pod-network"));
        }

        @Test
        void aSurvivorKeepsRunningOnlyWhenItRunsThePodNetworkItShould() {
            vpcPodNetworkOn();
            when(ec2Service.reserveVpcPrivateIp("000000000000", "us-east-1", "subnet-1", "10.0.1.25")).thenReturn(true);
            when(ec2Service.reserveVpcPrefixes(eq("000000000000"), eq("us-east-1"), eq("subnet-1"), anyList()))
                    .thenAnswer(call -> call.getArgument(3));

            // Started with the prefixes it still holds: kept.
            assertFalse(survivorReplaced("vpc:10.0.1.224/28,10.0.1.208/28",
                    List.of("10.0.1.224/28", "10.0.1.208/28")));
            // Started on k3s's own network while the VPC pod network is on: replaced.
            assertTrue(survivorReplaced("flannel", List.of("10.0.1.224/28", "10.0.1.208/28")));
            // Started with a prefix it no longer holds: replaced.
            assertTrue(survivorReplaced("vpc:10.0.1.192/28,10.0.1.208/28", List.of("10.0.1.224/28", "10.0.1.208/28")));
            when(config.services().eks().vpcPodNetwork()).thenReturn(false);
            // Started on the VPC while it is off: replaced.
            assertTrue(survivorReplaced("vpc:10.0.1.224/28,10.0.1.208/28", null));
            // A survivor from before the label runs k3s's network: kept.
            assertFalse(survivorReplaced(null, null));
        }

        @Test
        void aNodeOnK3sOwnNetworkIsReplacedOnlyWhenItsReplacementWouldRunTheVpcs() {
            vpcPodNetworkOn();
            when(ec2Service.reserveVpcPrivateIp("000000000000", "us-east-1", "subnet-1", "10.0.1.25")).thenReturn(true);
            when(ec2Service.reserveVpcPrefixes(eq("000000000000"), eq("us-east-1"), eq("subnet-1"), anyList()))
                    .thenAnswer(call -> call.getArgument(3));

            // The setting was turned on: replaced, on the prefixes leased for it.
            when(ec2Service.allocateVpcPrefixes("000000000000", "us-east-1", "subnet-1", 2))
                    .thenReturn(List.of("10.0.1.224/28", "10.0.1.208/28"));
            assertTrue(survivorReplaced("flannel", null));
            // The subnet has no free /28, so a replacement would fall back again: kept.
            when(ec2Service.allocateVpcPrefixes("000000000000", "us-east-1", "subnet-1", 2)).thenReturn(List.of());
            assertFalse(survivorReplaced("flannel", null));
            // The VPC has no Docker network range: kept, and it gives back the prefixes it holds.
            when(ec2Service.effectiveVpcCidr("000000000000", "us-east-1", "vpc-1")).thenReturn(Optional.empty());
            assertFalse(survivorReplaced("flannel", List.of("10.0.1.192/28", "10.0.1.176/28")));
            verify(ec2Service).releaseVpcPrefix("000000000000", "us-east-1", "subnet-1", "10.0.1.192/28");
            verify(ec2Service).releaseVpcPrefix("000000000000", "us-east-1", "subnet-1", "10.0.1.176/28");
        }

        @Test
        void aNodeThatFallsBackToTheBridgeStartsOnK3sOwnNetwork() {
            vpcPodNetworkOn();
            when(portAllocator.allocate(6440, 6499)).thenReturn(6440);
            when(lifecycleManager.create(any())).thenReturn("cid-vpc", "cid-bridge");
            when(lifecycleManager.startCreated(eq("cid-bridge"), any()))
                    .thenReturn(new ContainerInfo("cid-bridge", Map.of()));
            when(ec2Service.allocateVpcPrivateIp("000000000000", "us-east-1", "subnet-1"))
                    .thenReturn(Optional.of("10.0.1.25"));
            when(ec2Service.allocateVpcPrefixes("000000000000", "us-east-1", "subnet-1", 2))
                    .thenReturn(List.of("10.0.1.224/28", "10.0.1.208/28"));
            when(ec2Service.attachContainerToVpc("000000000000", "us-east-1", "vpc-1", "subnet-1", "cid-vpc", "10.0.1.25"))
                    .thenReturn(Optional.empty());

            manager.startCluster(vpcCluster("pods-fallback", "vpc-1", List.of("subnet-1")));

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<String>> cmd = ArgumentCaptor.forClass(List.class);
            verify(builder, Mockito.times(2)).withCmd(cmd.capture());
            assertTrue(cmd.getAllValues().getFirst().contains("--cluster-cidr=10.0.0.0/16"), cmd.getAllValues().toString());
            List<String> bridge = cmd.getValue();
            assertTrue(bridge.contains("--cluster-cidr=10.42.0.0/16"), bridge.toString());
            assertFalse(bridge.contains("--cluster-cidr=10.0.0.0/16"), bridge.toString());
            assertTrue(EksClusterManager.VPC_POD_NETWORK_SERVER_ARGS.stream().noneMatch(bridge::contains), bridge.toString());
            InOrder order = Mockito.inOrder(builder);
            order.verify(builder).withEntrypoint(EksClusterManager.VPC_POD_NETWORK_ENTRYPOINT);
            order.verify(builder).withEntrypoint(EksClusterManager.RSHARE_ENTRYPOINT);
            for (String variable : List.of("FLOCI_NODE_IP", "FLOCI_VPC_CIDR", "FLOCI_POD_PREFIXES", "FLOCI_POD_GATEWAYS",
                    "FLOCI_POD_CNI_CONFIG")) {
                verify(builder).withoutEnv(variable);
            }
            @SuppressWarnings("unchecked")
            ArgumentCaptor<Map<String, String>> labels = ArgumentCaptor.forClass(Map.class);
            verify(builder, Mockito.times(2)).withLabels(labels.capture());
            assertEquals("flannel", labels.getValue().get("io.floci.eks.pod-network"));
        }

        @Test
        void aFailedReplacementGivesBackThePrefixesLeasedForItAndTheSurvivorKeepsItsOwn() {
            vpcPodNetworkOn();
            when(lifecycleManager.findByName("floci-eks-survivor"))
                    .thenReturn(Optional.of(survivingVpcPodNode("cid-survivor", "10.0.1.224/28")));
            when(lifecycleManager.adopt(eq("cid-survivor"), eq(List.of(6443)), any()))
                    .thenReturn(new ContainerInfo("cid-survivor", Map.of(), Map.of(6443, 6440)));
            when(ec2Service.reserveVpcPrivateIp("000000000000", "us-east-1", "subnet-1", "10.0.1.25")).thenReturn(true);
            when(ec2Service.reserveVpcPrefixes("000000000000", "us-east-1", "subnet-1", List.of("10.0.1.224/28")))
                    .thenReturn(List.of("10.0.1.224/28"));
            when(ec2Service.allocateVpcPrefixes("000000000000", "us-east-1", "subnet-1", 1))
                    .thenReturn(List.of("10.0.1.192/28"));
            when(lifecycleManager.create(any())).thenReturn("cid-new");
            when(lifecycleManager.startCreated(eq("cid-new"), any())).thenThrow(new RuntimeException("replacement failed"));
            Cluster cluster = vpcCluster("survivor", "vpc-1", List.of("subnet-1"));
            cluster.setDockerName("floci-eks-survivor");
            cluster.setNodePrivateIp("10.0.1.25");
            cluster.setNodePodPrefixes(List.of("10.0.1.224/28"));
            manager.restoreCluster(cluster);

            assertFalse(manager.restartForNodeCapacity(cluster, "m5.large"));

            assertEquals("cid-survivor", cluster.getContainerId());
            assertEquals(List.of("10.0.1.224/28"), cluster.getNodePodPrefixes());
            verify(ec2Service).releaseVpcPrefix("000000000000", "us-east-1", "subnet-1", "10.0.1.192/28");
            verify(ec2Service, never()).releaseVpcPrefix("000000000000", "us-east-1", "subnet-1", "10.0.1.224/28");
        }

        /** Restores a cluster whose surviving node carries {@code podNetwork}; whether it was replaced. */
        private boolean survivorReplaced(String podNetwork, List<String> prefixes) {
            Map<String, String> labels = new HashMap<>();
            if (podNetwork != null) {
                labels.put("io.floci.eks.pod-network", podNetwork);
            }
            return survivorReplaced(labels, prefixes, cluster -> { });
        }

        /** Whether a surviving node with {@code labels} on top of its own is replaced, its cluster set up by {@code setUp}. */
        private boolean survivorReplaced(Map<String, String> extraLabels, List<String> prefixes,
                                         Consumer<Cluster> setUp) {
            Mockito.clearInvocations(lifecycleManager);
            String name = "survivor-" + (++survivors);
            Map<String, String> labels = new HashMap<>(survivingContainer("cid-" + name).getLabels());
            labels.putAll(extraLabels);
            Container survivor = Mockito.mock(Container.class);
            when(survivor.getId()).thenReturn("cid-" + name);
            when(survivor.getLabels()).thenReturn(labels);
            when(lifecycleManager.findByName("floci-eks-" + name)).thenReturn(Optional.of(survivor));
            when(lifecycleManager.adopt(eq("cid-" + name), eq(List.of(6443)), any()))
                    .thenReturn(new ContainerInfo("cid-" + name, Map.of(), Map.of(6443, 6440)));
            when(lifecycleManager.create(any())).thenReturn("cid-new-" + name);
            when(lifecycleManager.startCreated(eq("cid-new-" + name), any()))
                    .thenReturn(new ContainerInfo("cid-new-" + name, Map.of()));
            Cluster cluster = vpcCluster(name, "vpc-1", List.of("subnet-1"));
            cluster.setDockerName("floci-eks-" + name);
            cluster.setNodePrivateIp("10.0.1.25");
            cluster.setNodePodPrefixes(prefixes);
            setUp.accept(cluster);
            manager.restoreCluster(cluster);
            return Mockito.mockingDetails(lifecycleManager).getInvocations().stream()
                    .anyMatch(invocation -> invocation.getMethod().getName().equals("create"));
        }

        @Test
        void withoutVpcPodNetworkANodeHoldsNoPrefixes() {
            when(portAllocator.allocate(6440, 6499)).thenReturn(6440);
            when(lifecycleManager.create(any())).thenReturn("cid-1");
            when(lifecycleManager.startCreated(eq("cid-1"), any())).thenReturn(new ContainerInfo("cid-1", Map.of()));
            when(ec2Service.allocateVpcPrivateIp("000000000000", "us-east-1", "subnet-1"))
                    .thenReturn(Optional.of("10.0.1.25"));
            Cluster cluster = vpcCluster("plain-cluster", "vpc-1", List.of("subnet-1"));
            cluster.setNodePodPrefixes(List.of("10.0.1.224/28"));

            manager.startCluster(cluster);

            assertNull(cluster.getNodePodPrefixes());
            verify(ec2Service, never()).allocateVpcPrefixes(anyString(), anyString(), anyString(), anyInt());
            verify(ec2Service, never()).reserveVpcPrefixes(anyString(), anyString(), anyString(), anyList());
        }

        @Test
        void restoreClusterAdoptingSurvivingContainerReservesPersistedNodeIp() {
            when(lifecycleManager.findByName("floci-eks-survivor"))
                    .thenReturn(Optional.of(survivingContainer("cid-survivor")));
            when(lifecycleManager.adopt(eq("cid-survivor"), eq(List.of(6443)), any()))
                    .thenReturn(new ContainerInfo("cid-survivor", Map.of(), Map.of(6443, 6440)));

            Cluster cluster = vpcCluster("survivor", "vpc-1", List.of("subnet-1"));
            cluster.setNodePrivateIp("10.0.1.25");

            manager.restoreCluster(cluster);

            verify(ec2Service).reserveVpcPrivateIp("000000000000", "us-east-1", "subnet-1", "10.0.1.25");
            verify(lifecycleManager, never()).create(any());
        }

        @Test
        void replaceClusterContainerDetachesOldContainerReservesIpAndAttachesNewContainerBeforeStart() {
            when(lifecycleManager.create(any())).thenReturn("cid-new");
            when(lifecycleManager.startCreated(eq("cid-new"), any()))
                    .thenReturn(new ContainerInfo("cid-new", Map.of()));
            when(ec2Service.reserveVpcPrivateIp("000000000000", "us-east-1", "subnet-1", "10.0.1.25"))
                    .thenReturn(true);

            Cluster cluster = vpcCluster("replace-cluster", "vpc-1", List.of("subnet-1"));
            cluster.setDockerName("floci-eks-replace-cluster");
            cluster.setContainerId("cid-old");
            cluster.setHostPort(6441);
            cluster.setNodeInstanceType("t3.medium");
            cluster.setNodePrivateIp("10.0.1.25");

            assertTrue(manager.restartForNodeCapacity(cluster, "m5.large"));

            assertEquals("cid-new", cluster.getContainerId());
            assertEquals("10.0.1.25", cluster.getNodePrivateIp());
            verify(ec2Service, never()).allocateVpcPrivateIp(anyString(), anyString(), anyString());

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<String>> cmdCaptor = ArgumentCaptor.forClass(List.class);
            verify(builder).withCmd(cmdCaptor.capture());
            assertTrue(cmdCaptor.getValue().contains("--node-ip=10.0.1.25"));

            InOrder order = Mockito.inOrder(dockerClient, ec2Service, lifecycleManager);
            order.verify(dockerClient).stopContainerCmd("cid-old");
            order.verify(ec2Service).detachContainerFromVpc("000000000000", "us-east-1", "vpc-1", "cid-old");
            order.verify(ec2Service).reserveVpcPrivateIp("000000000000", "us-east-1", "subnet-1", "10.0.1.25");
            order.verify(lifecycleManager).create(any());
            order.verify(ec2Service).attachContainerToVpc("000000000000", "us-east-1", "vpc-1", "subnet-1", "cid-new", "10.0.1.25");
            order.verify(lifecycleManager).startCreated(eq("cid-new"), any());
        }

        @Test
        void replaceClusterContainerRollbackReattachesOldContainerWhenReplacementFails() {
            when(lifecycleManager.create(any())).thenReturn("cid-new");
            when(lifecycleManager.startCreated(eq("cid-new"), any()))
                    .thenThrow(new RuntimeException("replacement failed"));
            when(lifecycleManager.adopt(eq("cid-old"), eq(List.of(6443)), any()))
                    .thenReturn(new ContainerInfo("cid-old", Map.of(), Map.of(6443, 6441)));
            when(ec2Service.reserveVpcPrivateIp("000000000000", "us-east-1", "subnet-1", "10.0.1.25"))
                    .thenReturn(true);

            Cluster cluster = vpcCluster("rollback-cluster", "vpc-1", List.of("subnet-1"));
            cluster.setDockerName("floci-eks-rollback-cluster");
            cluster.setContainerId("cid-old");
            cluster.setHostPort(6441);
            cluster.setNodeInstanceType("t3.medium");
            cluster.setNodePrivateIp("10.0.1.25");

            assertFalse(manager.restartForNodeCapacity(cluster, "m5.large"));

            assertEquals("cid-old", cluster.getContainerId());
            assertEquals("10.0.1.25", cluster.getNodePrivateIp());
            verify(ec2Service).detachContainerFromVpc("000000000000", "us-east-1", "vpc-1", "cid-old");
            verify(ec2Service).attachContainerToVpc("000000000000", "us-east-1", "vpc-1", "subnet-1", "cid-old", "10.0.1.25");
        }

        /**
         * A replacement that fails before its node runs goes back to the old node, whose certificate doesn't name the
         * endpoint: the endpoint isn't served on port 443 nor answered with Floci's address, as before the attempt.
         */
        @Test
        void aFailedReplacementLeavesTheOldNodesCertificateNameInForce() {
            when(lifecycleManager.create(any())).thenReturn("cid-new");
            when(lifecycleManager.startCreated(eq("cid-new"), any()))
                    .thenThrow(new RuntimeException("replacement failed"));
            when(lifecycleManager.adopt(eq("cid-old"), eq(List.of(6443)), any()))
                    .thenReturn(new ContainerInfo("cid-old", Map.of(), Map.of(6443, 6441)));
            when(ec2Service.reserveVpcPrivateIp("000000000000", "us-east-1", "subnet-1", "10.0.1.25"))
                    .thenReturn(true);
            TlsProxyServer proxy = Mockito.mock(TlsProxyServer.class);
            when(proxy.routesServerNamesOn443()).thenReturn(true);
            when(proxy.listensOn(anyString())).thenReturn(true);
            manager.setTlsProxyServer(proxy);
            String id = "0123456789ABCDEF0123456789ABCDEF";
            String host = id + ".gr7.us-east-1.eks.amazonaws.com";

            Cluster cluster = vpcCluster("rollback-cluster", "vpc-1", List.of("subnet-1"));
            cluster.setIdentity(new ClusterIdentity(new OidcIdentity(
                    "https://oidc.eks.us-east-1.amazonaws.com/id/" + id)));
            cluster.setDockerName("floci-eks-rollback-cluster");
            cluster.setContainerId("cid-old");
            cluster.setHostPort(6441);
            cluster.setNodeInstanceType("t3.medium");
            cluster.setNodePrivateIp("10.0.1.25");

            assertFalse(manager.restartForNodeCapacity(cluster, "m5.large"));

            assertEquals("cid-old", cluster.getContainerId());
            assertEquals(Optional.of(host), EksService.privateEndpointHost(cluster));
            assertEquals(Optional.empty(), manager.resolveAuthoritative(host, 1, "172.18.0.2", null));
            ArgumentCaptor<TlsProxyServer.ServerNameRoute> route =
                    ArgumentCaptor.forClass(TlsProxyServer.ServerNameRoute.class);
            verify(proxy).routeOwnedServerNames(any(), route.capture());
            assertNull(route.getValue().resolve(443, host, false, "198.51.100.7"));
        }

        @Test
        void clusterCopyPreservesNodePrivateIpAndEksControllerStripsItFromWireResponses() throws Exception {
            Cluster cluster = vpcCluster("wire-cluster", "vpc-1", List.of("subnet-1"));
            cluster.setNodePrivateIp("10.0.1.25");
            cluster.setClientRequestToken("internal-retry-token");

            Cluster copy = cluster.copy();
            assertEquals("10.0.1.25", copy.getNodePrivateIp());

            ObjectMapper mapper = JacksonConfig.jsonMapperBuilder()
                    .findAndAddModules()
                    .build();
            String persistedJson = mapper.writeValueAsString(cluster);
            assertTrue(persistedJson.contains("\"nodePrivateIp\":\"10.0.1.25\""));
            Cluster deserialized = mapper.readValue(persistedJson, Cluster.class);
            assertEquals("10.0.1.25", deserialized.getNodePrivateIp());

            EksService eksService = Mockito.mock(EksService.class);
            when(eksService.createCluster(any(), any())).thenReturn(cluster);
            when(eksService.requireClusterInRequestRegion("wire-cluster")).thenReturn(cluster);
            when(eksService.deleteClusterInRequestRegion("wire-cluster")).thenReturn(cluster);

            EksController controller = new EksController(
                    eksService,
                    Mockito.mock(EksAccessEntryService.class),
                    Mockito.mock(EksPodIdentityAssociationService.class),
                    Mockito.mock(EksAddonService.class),
                    mapper,
                    Mockito.mock(EksClusterManager.class),
                    null);

            for (Response response : List.of(
                    controller.createCluster(mapper.createObjectNode()),
                    controller.describeCluster("wire-cluster"),
                    controller.deleteCluster("wire-cluster"))) {
                @SuppressWarnings("unchecked")
                Map<String, Object> body = (Map<String, Object>) response.getEntity();
                Cluster wireCluster = (Cluster) body.get("cluster");
                assertNull(wireCluster.getNodePrivateIp());
                assertNull(wireCluster.getClientRequestToken());
                String wireJson = mapper.writeValueAsString(wireCluster);
                assertFalse(wireJson.contains("nodePrivateIp"));
                assertFalse(wireJson.contains("clientRequestToken"));
            }
            assertEquals("10.0.1.25", cluster.getNodePrivateIp());
            assertEquals("internal-retry-token", cluster.getClientRequestToken());
        }

        /**
         * DescribeCluster gives a private-only cluster's private endpoint to a caller in its VPC while Floci's DNS
         * resolves its name, and the published endpoint to any other caller, or to every caller without that DNS,
         * leaving the stored cluster as it was.
         */
        @Test
        void eksControllerGivesThePrivateEndpointToACallerInTheClustersVpc() {
            ControllerOverCluster fixture = controllerOverCluster(true, false);
            EksClusterManager manager = fixture.manager();
            ClientVpcs clientVpcs = fixture.clientVpcs();
            EksController controller = fixture.controller();
            ClientVpc inItsVpc = new ClientVpc("000000000000", "us-east-1", "vpc-cluster");
            String privateEndpoint = CONTROLLER_ENDPOINT_NAME;

            when(manager.privateEndpointResolves()).thenReturn(true);
            when(clientVpcs.ofCurrentRequest()).thenReturn(Optional.of(inItsVpc));
            assertEquals(privateEndpoint, describedEndpoint(controller));
            when(clientVpcs.ofCurrentRequest()).thenReturn(Optional.of(new ClientVpc("000000000000", "us-east-1",
                    "vpc-other")));
            assertEquals("https://localhost:6440", describedEndpoint(controller));
            when(clientVpcs.ofCurrentRequest()).thenReturn(Optional.empty());
            assertEquals("https://localhost:6440", describedEndpoint(controller));

            when(manager.privateEndpointResolves()).thenReturn(false);
            when(clientVpcs.ofCurrentRequest()).thenReturn(Optional.of(inItsVpc));
            assertEquals("https://localhost:6440", describedEndpoint(controller), "without Floci's DNS");
            assertEquals("https://localhost:6440", fixture.cluster().getEndpoint(), "the stored cluster");
        }

        /**
         * While the manager gives every caller the endpoint's name, DescribeCluster returns it to a caller outside the
         * cluster's VPC too, and to one Floci can't place, leaving the stored cluster as it was.
         */
        @Test
        void eksControllerGivesEveryCallerTheEndpointNameWhileTheManagerReportsIt() {
            String name = CONTROLLER_ENDPOINT_NAME;
            ControllerOverCluster fixture = controllerOverCluster(false, true);
            Cluster cluster = fixture.cluster();
            EksService eksService = fixture.eksService();
            EksClusterManager manager = fixture.manager();
            ClientVpcs clientVpcs = fixture.clientVpcs();
            EksController controller = fixture.controller();

            when(clientVpcs.ofCurrentRequest()).thenReturn(Optional.empty());
            assertEquals("https://localhost:6440", describedEndpoint(controller), "the name isn't reported");
            when(manager.endpointNameForEveryCaller(any())).thenReturn(Optional.of(name));
            assertEquals(name, describedEndpoint(controller));
            when(clientVpcs.ofCurrentRequest()).thenReturn(Optional.of(new ClientVpc("000000000000", "us-east-1",
                    "vpc-other")));
            assertEquals(name, describedEndpoint(controller));
            assertEquals("https://localhost:6440", cluster.getEndpoint(), "the stored cluster");

            // DeleteCluster answers with the name read before the delete stopped the node, after which it isn't given.
            when(eksService.deleteClusterInRequestRegion("private-api")).thenAnswer(inv -> {
                when(manager.endpointNameForEveryCaller(any())).thenReturn(Optional.empty());
                return cluster;
            });
            @SuppressWarnings("unchecked")
            Map<String, Object> deleted = (Map<String, Object>) controller.deleteCluster("private-api").getEntity();
            assertEquals(name, ((Cluster) deleted.get("cluster")).getEndpoint());
        }

        /** The endpoint name of the cluster {@link #controllerOverCluster} serves. */
        private static final String CONTROLLER_ENDPOINT_NAME =
                "https://0123456789ABCDEF0123456789ABCDEF.gr7.us-east-1.eks.amazonaws.com";

        /** A controller over one stored cluster, {@code private-api}, with the mocks a test steers it by. */
        private record ControllerOverCluster(Cluster cluster, EksService eksService, EksClusterManager manager,
                                             ClientVpcs clientVpcs, EksController controller) {
        }

        /**
         * A controller over {@code private-api}, a cluster in {@code vpc-cluster} published at
         * {@code https://localhost:6440}, whose node has an address there, with the given endpoint access.
         */
        private static ControllerOverCluster controllerOverCluster(boolean privateAccess, boolean publicAccess) {
            Cluster cluster = new Cluster();
            cluster.setName("private-api");
            cluster.setArn("arn:aws:eks:us-east-1:000000000000:cluster/private-api");
            cluster.setEndpoint("https://localhost:6440");
            cluster.setNodePrivateIp("10.0.1.25");
            cluster.setIdentity(new ClusterIdentity(new OidcIdentity(
                    "https://oidc.eks.us-east-1.amazonaws.com/id/0123456789ABCDEF0123456789ABCDEF")));
            ResourcesVpcConfig vpc = new ResourcesVpcConfig();
            vpc.setVpcId("vpc-cluster");
            vpc.setEndpointPrivateAccess(privateAccess);
            vpc.setEndpointPublicAccess(publicAccess);
            cluster.setResourcesVpcConfig(vpc);
            EksService eksService = Mockito.mock(EksService.class);
            when(eksService.requireClusterInRequestRegion("private-api")).thenReturn(cluster);
            EksClusterManager manager = Mockito.mock(EksClusterManager.class);
            ClientVpcs clientVpcs = Mockito.mock(ClientVpcs.class);
            EksController controller = new EksController(eksService, Mockito.mock(EksAccessEntryService.class),
                    Mockito.mock(EksPodIdentityAssociationService.class), Mockito.mock(EksAddonService.class),
                    new ObjectMapper(), manager, clientVpcs);
            return new ControllerOverCluster(cluster, eksService, manager, clientVpcs, controller);
        }

        private static String describedEndpoint(EksController controller) {
            @SuppressWarnings("unchecked")
            Map<String, Object> body = (Map<String, Object>) controller.describeCluster("private-api").getEntity();
            return ((Cluster) body.get("cluster")).getEndpoint();
        }

        @Test
        void eksControllerStripsTokenFromAnOtherwiseBareCluster() throws Exception {
            Cluster cluster = new Cluster();
            cluster.setName("token-only");
            cluster.setClientRequestToken("internal-retry-token");

            EksService eksService = Mockito.mock(EksService.class);
            when(eksService.requireClusterInRequestRegion("token-only")).thenReturn(cluster);
            EksController controller = new EksController(
                    eksService,
                    Mockito.mock(EksAccessEntryService.class),
                    Mockito.mock(EksPodIdentityAssociationService.class),
                    Mockito.mock(EksAddonService.class),
                    JacksonConfig.jsonMapperBuilder()
                            .findAndAddModules()
                            .build(),
                    Mockito.mock(EksClusterManager.class),
                    null);

            @SuppressWarnings("unchecked")
            Map<String, Object> body = (Map<String, Object>) controller.describeCluster("token-only").getEntity();
            Cluster response = (Cluster) body.get("cluster");
            assertNull(response.getClientRequestToken());
            assertEquals("internal-retry-token", cluster.getClientRequestToken());
        }

        @Test
        void eksControllerReportsDefaultLoggingAndEgressModeForAStoredClusterWithNeither() {
            Cluster cluster = new Cluster();
            cluster.setName("legacy-wire");
            cluster.setResourcesVpcConfig(new ResourcesVpcConfig());

            EksService eksService = Mockito.mock(EksService.class);
            when(eksService.requireClusterInRequestRegion("legacy-wire")).thenReturn(cluster);
            EksController controller = new EksController(
                    eksService,
                    Mockito.mock(EksAccessEntryService.class),
                    Mockito.mock(EksPodIdentityAssociationService.class),
                    Mockito.mock(EksAddonService.class),
                    JacksonConfig.jsonMapperBuilder()
                            .findAndAddModules()
                            .build(),
                    Mockito.mock(EksClusterManager.class),
                    null);

            @SuppressWarnings("unchecked")
            Map<String, Object> body = (Map<String, Object>) controller.describeCluster("legacy-wire").getEntity();
            Cluster response = (Cluster) body.get("cluster");
            assertEquals("AWS_MANAGED", response.getResourcesVpcConfig().getControlPlaneEgressMode());
            assertNotNull(response.getLogging());
            assertNull(cluster.getLogging());
        }

        @Test
        void ec2ServiceReserveVpcPrivateIpAndDetachContainerFromVpcDelegateToVpcNetworkManager() {
            EmulatorConfig.Ec2ServiceConfig ec2Config = Mockito.mock(EmulatorConfig.Ec2ServiceConfig.class);
            when(config.services().ec2()).thenReturn(ec2Config);
            StorageFactory storageFactory = Mockito.mock(StorageFactory.class);
            when(storageFactory.create(anyString(), anyString(), any()))
                    .thenAnswer(inv -> AccountAwareStorageBackend.inMemory("000000000000"));
            VpcNetworkManager vpcNetworkManager = Mockito.mock(VpcNetworkManager.class);
            Ec2Service realEc2Service = new Ec2Service(
                    config,
                    Mockito.mock(Ec2ContainerManager.class),
                    Mockito.mock(Ec2PortForwardManager.class),
                    Mockito.mock(AmiImageResolver.class),
                    Mockito.mock(Ec2ImageCatalog.class),
                    new Ec2InstanceTypeCatalog(),
                    storageFactory,
                    null,
                    vpcNetworkManager,
                    null,
                    null,
                    null);

            when(vpcNetworkManager.reservePrivateIp("000000000000", "us-east-1", "subnet-1", "10.0.1.25"))
                    .thenReturn(true);
            when(vpcNetworkManager.reservePrivateIp("000000000000", "us-east-1", "subnet-1", "10.0.1.99"))
                    .thenReturn(false);

            assertTrue(realEc2Service.reserveVpcPrivateIp("000000000000", "us-east-1", "subnet-1", "10.0.1.25"));
            assertFalse(realEc2Service.reserveVpcPrivateIp("000000000000", "us-east-1", "subnet-1", "10.0.1.99"));
            verify(vpcNetworkManager).reservePrivateIp("000000000000", "us-east-1", "subnet-1", "10.0.1.25");
            verify(vpcNetworkManager).reservePrivateIp("000000000000", "us-east-1", "subnet-1", "10.0.1.99");

            // Reserved IP is recorded in containerPrivateIps so allocateVpcPrivateIp skips it until released.
            when(vpcNetworkManager.allocatePrivateIp("000000000000", "us-east-1", "subnet-1"))
                    .thenReturn(Optional.of("10.0.1.25"), Optional.of("10.0.1.26"));
            assertEquals(Optional.of("10.0.1.26"), realEc2Service.allocateVpcPrivateIp("000000000000", "us-east-1", "subnet-1"));
            verify(vpcNetworkManager).releasePrivateIp("000000000000", "us-east-1", "subnet-1", "10.0.1.25");

            realEc2Service.detachContainerFromVpc("000000000000", "us-east-1", "vpc-1", "cid-1");
            verify(vpcNetworkManager).detach("000000000000", "us-east-1", "vpc-1", "cid-1");
        }
    }

    /** One try of the Auto Mode block storage driver's reconcile, against a node whose commands all succeed. */
    @Nested
    class ReconcileBlockStorageDriver {

        private EksClusterManager manager;
        private Cluster cluster;

        @BeforeEach
        void setUp() {
            EmulatorConfig config = Mockito.mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS);
            manager = Mockito.spy(EksClusterManagers.create(
                    Mockito.mock(ContainerBuilder.class), Mockito.mock(ContainerLifecycleManager.class),
                    Mockito.mock(ContainerDetector.class), Mockito.mock(PortAllocator.class),
                    Mockito.mock(DockerHostResolver.class), Mockito.mock(EcrRegistryManager.class),
                    config, Mockito.mock(RegionResolver.class), null));
            Mockito.doReturn(new ContainerExec.Result(0, "", "", false))
                    .when(manager).execInContainerForResult(anyString(), any(String[].class), anyInt());
            cluster = new Cluster();
            cluster.setName("ebs");
            cluster.setContainerId("cid");
            cluster.setStorageConfig(new StorageConfig(new BlockStorage(true)));
            manager.markRunning(cluster);
        }

        /**
         * The local-path volumes the provisioner made under the driver's name are relabelled even when the driver's
         * image can't be built or pulled: the manifest has renamed the provisioner already, which would otherwise
         * stop serving and deleting them.
         */
        @Test
        void aDriverImageThatFailsStillHandsTheOldVolumesToTheirProvisioner() {
            Mockito.doThrow(new IllegalStateException("build failed")).when(manager).blockStorageDriverDockerImage();

            List<String> messages = LogCapture.formattedFromThisThread(EksClusterManager.class,
                    () -> assertFalse(manager.reconcileBlockStorageDriverOnce(cluster, "cid", null)));

            assertTrue(messages.stream().anyMatch(message -> message.contains("cluster ebs: build failed")),
                    messages::toString);
            Mockito.verify(manager).execInContainerForResult(eq("cid"),
                    eq(EksAutoModeBlockStorageDriver.relabelCommand()), anyInt());
        }

        /** Block storage turned off revokes the controller's token even when the node has restarted since. */
        @Test
        void blockStorageTurnedOffRevokesTheTokenWhateverTheNodesState() {
            EksBlockStorageCredentials credentials = new EksBlockStorageCredentials();
            EksClusterManager withCredentials = Mockito.spy(EksClusterManagers.create(
                    Mockito.mock(ContainerBuilder.class), Mockito.mock(ContainerLifecycleManager.class),
                    Mockito.mock(ContainerDetector.class), Mockito.mock(PortAllocator.class),
                    Mockito.mock(DockerHostResolver.class), Mockito.mock(EcrRegistryManager.class),
                    Mockito.mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS), Mockito.mock(RegionResolver.class),
                    null, credentials));
            withCredentials.markRunning(cluster);
            String token = credentials.mint(withCredentials.blockStorageClusterRef(cluster));
            withCredentials.deferGuestSetup("cid", false);
            Long before = withCredentials.containerStart("cid");
            withCredentials.deferGuestSetup("cid", false);
            cluster.setStorageConfig(new StorageConfig(new BlockStorage(false)));

            assertTrue(withCredentials.reconcileBlockStorageDriverOnce(cluster, "cid", before));

            assertTrue(credentials.clusterFor(token).isEmpty());
        }

        /** A task queued for one boot of the node does nothing on the next, though Docker keeps the container's ID. */
        @Test
        void aTaskQueuedBeforeTheNodeRestartedDoesNothing() {
            manager.deferGuestSetup("cid", false);
            manager.abandonGuestSetup("cid", "answered");
            Long before = manager.containerStart("cid");
            manager.deferGuestSetup("cid", false);
            manager.abandonGuestSetup("cid", "answered");

            assertTrue(manager.reconcileBlockStorageDriverOnce(cluster, "cid", before));

            Mockito.verify(manager, Mockito.never()).execInContainerForResult(anyString(), any(String[].class),
                    anyInt());
        }

        /** Nothing runs in a node whose API hasn't answered since it started: the try counts as failed, to retry. */
        @Test
        void aNodeWhoseApiHasNotAnsweredGetsNothingYet() {
            manager.deferGuestSetup("cid", false);

            assertFalse(manager.reconcileBlockStorageDriverOnce(cluster, "cid", manager.containerStart("cid")));

            Mockito.verify(manager, Mockito.never()).execInContainerForResult(anyString(), any(String[].class),
                    anyInt());
        }
    }

    /** The block storage driver's node part in Auto Mode's worker instances, whose kubelet registered a Ready node. */
    @Nested
    class ReconcileBlockStorageWorkers {

        private EksClusterManager manager;
        private Cluster cluster;
        private Instance worker;
        private Map<Instance, String> workers;

        @BeforeEach
        void setUp(@TempDir Path dataPath) {
            EmulatorConfig config = Mockito.mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS);
            // Where a cluster whose driver ran keeps its manifest; none here.
            when(config.services().eks().dataPath()).thenReturn(dataPath.toString());
            manager = Mockito.spy(EksClusterManagers.create(
                    Mockito.mock(ContainerBuilder.class), Mockito.mock(ContainerLifecycleManager.class),
                    Mockito.mock(ContainerDetector.class), Mockito.mock(PortAllocator.class),
                    Mockito.mock(DockerHostResolver.class), Mockito.mock(EcrRegistryManager.class),
                    config, Mockito.mock(RegionResolver.class), null));
            cluster = new Cluster();
            cluster.setName("ebs");
            cluster.setContainerId("cid");
            cluster.setStorageConfig(new StorageConfig(new BlockStorage(true)));
            worker = new Instance();
            worker.setInstanceId("i-0worker");
            worker.setOwnerId("000000000000");
            worker.setRegion("us-east-1");
            worker.setDockerContainerId("worker-cid");
            workers = Map.of(worker, "i-0worker.ec2.internal");
        }

        /** Reconciles the workers and waits for the task it queued, if any, to finish. */
        private void reconcile() {
            manager.reconcileBlockStorageWorkers(cluster, "us-east-1", workers);
            await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(20))
                    .until(() -> !manager.blockStorageWorkerTaskQueued(worker));
        }

        /** A worker gets the node part once in each boot: again after it starts again or reboots, not on every pass. */
        @Test
        void aWorkerGetsTheNodePartOnceInEachBoot() {
            doReturn(true).when(manager).reconcileBlockStorageWorker(any(), anyString(), any(), anyString(),
                    Mockito.anyBoolean());

            reconcile();
            reconcile();
            verify(manager, times(1)).reconcileBlockStorageWorker(cluster, "us-east-1", worker,
                    "i-0worker.ec2.internal", true);

            manager.instanceNetworkGone(worker);
            manager.instanceNetworkReady(worker, "10.0.0.1");
            reconcile();
            verify(manager, times(2)).reconcileBlockStorageWorker(cluster, "us-east-1", worker,
                    "i-0worker.ec2.internal", true);
        }

        /** A start that failed is tried again on the next pass. */
        @Test
        void aStartThatFailedIsTriedAgain() {
            doReturn(false).when(manager).reconcileBlockStorageWorker(any(), anyString(), any(), anyString(),
                    Mockito.anyBoolean());

            reconcile();
            reconcile();

            verify(manager, times(2)).reconcileBlockStorageWorker(cluster, "us-east-1", worker,
                    "i-0worker.ec2.internal", true);
        }

        /** Block storage turned off stops the node part in a worker that ran it, and only once. */
        @Test
        void blockStorageTurnedOffStopsTheNodePart() {
            doReturn(true).when(manager).reconcileBlockStorageWorker(any(), anyString(), any(), anyString(),
                    Mockito.anyBoolean());
            reconcile();
            cluster.setStorageConfig(new StorageConfig(new BlockStorage(false)));

            reconcile();
            reconcile();

            verify(manager, times(1)).reconcileBlockStorageWorker(cluster, "us-east-1", worker,
                    "i-0worker.ec2.internal", false);
        }

        /** A cluster whose driver never ran asks no worker anything while block storage is off. */
        @Test
        void aClusterWhoseDriverNeverRanAsksNoWorker() {
            cluster.setStorageConfig(new StorageConfig(new BlockStorage(false)));

            reconcile();

            verify(manager, never()).reconcileBlockStorageWorker(any(), anyString(), any(), anyString(),
                    Mockito.anyBoolean());
        }

        /** A worker's start imports the driver's image and starts the node part alone, named as its node. */
        @Test
        void aWorkersStartRunsTheNodePartAlone() throws Exception {
            doReturn("floci/ebs:local").when(manager).blockStorageDriverDockerImage();
            doReturn("docker.io/floci/ebs:local").when(manager).importBlockStorageDriverImage("worker-cid",
                    "floci/ebs:local");
            Mockito.doReturn(new ContainerExec.Result(0, "", "", false))
                    .when(manager).execInContainerForResult(anyString(), any(String[].class), anyInt());

            assertTrue(manager.reconcileBlockStorageWorker(cluster, "us-east-1", worker, "i-0worker.ec2.internal",
                    true));

            verify(manager).execInContainerForResult(eq("worker-cid"), eq(EksAutoModeBlockStorageDriver
                    .workerStartCommand("docker.io/floci/ebs:local", "us-east-1", "i-0worker.ec2.internal")), anyInt());
        }

        /** A stop asks the worker first, and stops nothing in one that runs none of the driver's containers. */
        @Test
        void aStopInAWorkerRunningNoneOfTheDriverStopsNothing() {
            Mockito.doReturn(new ContainerExec.Result(1, "", "", false)).when(manager).execInContainerForResult(
                    eq("worker-cid"), eq(EksAutoModeBlockStorageDriver.presentCommand()), anyInt());

            assertTrue(manager.reconcileBlockStorageWorker(cluster, "us-east-1", worker, "i-0worker.ec2.internal",
                    false));

            verify(manager, never()).execInContainerForResult(eq("worker-cid"),
                    eq(EksAutoModeBlockStorageDriver.stopCommand()), anyInt());
        }
    }
}
