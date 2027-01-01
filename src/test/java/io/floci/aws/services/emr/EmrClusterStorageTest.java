package io.floci.aws.services.emr;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CopyArchiveFromContainerCmd;
import com.github.dockerjava.api.command.CopyArchiveToContainerCmd;
import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.command.CreateContainerResponse;
import com.github.dockerjava.api.command.ExecCreateCmd;
import com.github.dockerjava.api.command.InfoCmd;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.InspectImageCmd;
import com.github.dockerjava.api.command.InspectNetworkCmd;
import com.github.dockerjava.api.command.InspectVolumeCmd;
import com.github.dockerjava.api.command.InspectVolumeResponse;
import com.github.dockerjava.api.command.ListContainersCmd;
import com.github.dockerjava.api.command.ListNetworksCmd;
import com.github.dockerjava.api.command.ListVolumesCmd;
import com.github.dockerjava.api.command.ListVolumesResponse;
import com.github.dockerjava.api.command.RemoveContainerCmd;
import com.github.dockerjava.api.exception.ConflictException;
import com.github.dockerjava.api.exception.DockerException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerConfig;
import com.github.dockerjava.api.model.ContainerHostConfig;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.ContainerNetworkSettings;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Info;
import com.github.dockerjava.api.model.Network;
import com.github.dockerjava.api.model.NetworkSettings;
import com.github.dockerjava.api.model.Statistics;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.Sleeper;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExecStubs;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLiveness;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.core.common.docker.ImagePullPolicy;
import io.floci.aws.core.common.docker.LaunchImage;
import io.floci.aws.services.common.container.LaunchedContainerAwsEnv;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.emrserverless.EmrServerlessSparkRunner;
import io.floci.aws.services.emrserverless.SparkJobRunner;
import io.floci.aws.services.iam.model.SessionCreds;
import io.floci.aws.services.lambda.launcher.BootstrapProcess;
import io.floci.aws.services.lambda.launcher.LambdaExecutionRoleCredentials;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testutil.LogCapture;
import io.floci.core.docker.ContainerTeardown;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.invocation.Invocation;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.lang.reflect.RecordComponent;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

import static java.nio.charset.StandardCharsets.UTF_8;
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
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A cluster's storage: Docker volumes, and its HDFS in a container of its own, on its primary node. */
// It names Trino's port, localhost:8889, and opens no socket.
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EmrClusterStorageTest {

    private static final String IMAGE = "public.ecr.aws/emr-serverless/hive/emr-7.5.0:latest";
    private static final String HOST = "ip-10-0-0-1.ec2.internal";
    // Where a node's key store is in the certificate files copied into its container.
    private static final String KEY_STORE_ENTRY = "usr/share/aws/emr/security/conf/keystore.jks";
    private static final String TRUST_STORE_ENTRY = "usr/share/aws/emr/security/conf/truststore.jks";
    @Test
    void aHueServingHttpsHoldsThePemFilesOfItsPrimaryNodeAloneBeforeItStarts() throws Exception {
        ContainerBuilder.Builder hueSpec = hueBesidePrimary();
        List<byte[]> archives = certificatesCopiedBeforeStart("c-6");

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null,
                () -> new ClusterStorage.Yarn(4096, 4).withTls(CERTIFICATES).withSidecars(List.of(hue(true))),
                NOT_STOPPED);

        // The primary node, then Hue, which takes the node's own PEM files, from the zip file read once, and no more.
        verify(lifecycle, never()).createAndStart(any());
        assertEquals(2, archives.size());
        Map<String, byte[]> node = untar(archives.get(0));
        Map<String, byte[]> hue = untar(archives.get(1));
        assertEquals(List.of("emr/", "emr/instance-controller/", "emr/instance-controller/emr-encryption/",
                PEM_KEY_ENTRY, PEM_CHAIN_ENTRY), new ArrayList<>(hue.keySet()));
        assertArrayEquals(node.get(PEM_KEY_ENTRY), hue.get(PEM_KEY_ENTRY));
        assertArrayEquals(node.get(PEM_CHAIN_ENTRY), hue.get(PEM_CHAIN_ENTRY));
        verify(s3).getObject("certificates", "artifacts/certs.zip");
        verify(hueSpec).withEntrypoint(List.of("/bin/sh", "-c", EmrHue.ENTRYPOINT));
    }

    @Test
    void aHueServingPlainHttpOnAClusterWithCertificatesHoldsNoneOfThem() {
        hueBesidePrimary();
        List<byte[]> archives = certificatesCopiedBeforeStart("c-6");
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("h-1", Map.of()));

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null,
                () -> new ClusterStorage.Yarn(4096, 4).withTls(CERTIFICATES).withSidecars(List.of(hue(false))),
                NOT_STOPPED);

        // The primary node's alone.
        assertEquals(1, archives.size());
        verify(lifecycle).createAndStart(any());
    }

    // HUE, serving HTTPS with its primary node's PEM files or not.
    private static ClusterStorage.Hue hue(boolean tls) {
        return new ClusterStorage.Hue(HUE.image(), HUE.memoryMb(), HUE.port(), tls, HUE.clusterIni(), HUE.livyPort(),
                HUE.livyTls(), HUE.ooziePort(), HUE.oozieTls(), HUE.hiveServerPort(), HUE.hiveServerTls(),
                HUE.hiveConf(), HUE.role());
    }

    // The certificates of certificatesCopiedBeforeStart, as a cluster's security configuration names them.
    private static final ClusterStorage.Tls CERTIFICATES = new ClusterStorage.Tls(
            "s3://certificates/artifacts/certs.zip", Map.of(), Map.of());
    // The private key and certificate chain of a node's PEM files, by their paths in an archive.
    private static final String PEM_KEY_ENTRY = EmrTlsCertificates.PEM_PRIVATE_KEY.substring(1);
    private static final String PEM_CHAIN_ENTRY = EmrTlsCertificates.PEM_CERTIFICATE_CHAIN.substring(1);
    // Looks at a starting HDFS or engine again at once: the clock of each storage here moves on its own.
    private static final Sleeper NO_PAUSE = interval -> { };

    // A cluster's Hue, its hue-ini setting its time zone, the cluster's Livy and Oozie servers and HiveServer2 at their
    // ports, and the role of its instance profile.
    private static final ClusterStorage.Hue HUE = new ClusterStorage.Hue("gethue/hue:4.11.0", 1024, 8888, false,
            "[desktop]\ntime_zone=UTC\n", 8998, false, 11000, false, 10000, false, EmrHue.HIVE_CONF,
            "arn:aws:iam::123456789012:role/EMR_EC2_DefaultRole");
    private static final ClusterStorage.JupyterHub JUPYTERHUB = new ClusterStorage.JupyterHub(
            "jupyter/scipy-notebook:hub-1.5.0", 2048, "{\"kernel_python_credentials\":{}}", null, null,
            EmrJupyterHub.INSTALL);
    // The tag of the image Floci makes of the Jupyter project's, sha256:scipy, for JupyterHub.
    private static final String JUPYTERHUB_TAG = Digests.sha256Hex("sha256:scipy\n" + EmrJupyterHub.INSTALL)
            .substring(0, 12);
    // The account's credentials, which a Hue whose role IAM does not hold signs with.
    private static final SessionCreds ACCOUNT_CREDENTIALS = new SessionCreds("123456789012", "test", "test");
    private static final Supplier<ClusterStorage.Yarn> WITH_HUE = () -> new ClusterStorage.Yarn(4096, 4)
            .withSidecars(List.of(HUE));
    private static final String READY = "test -f /tmp/floci-hdfs-ready";
    // Where a node's daemons listen, as its script reads it once written.
    private static final String BIND = "$(cat /tmp/floci-hdfs-bind)";
    // The variable through which each Hadoop daemon has the java.base packages it reaches into opened.
    private static final String HADOOP_OPENS = "JDK_JAVA_OPTIONS=\"" + EmrServerlessSparkRunner.yarnJavaOptions()
            + "\"";
    private static final BooleanSupplier NOT_STOPPED = () -> false;
    private static final String CORE_HOST = "ip-10-1-0-1.ec2.internal";
    private static final String TASK_HOST = "ip-10-2-0-1.ec2.internal";
    private static final ClusterStorage.Node CORE_NODE = new ClusterStorage.Node("1-1", CORE_HOST, true);
    private static final ClusterStorage.Node TASK_NODE = new ClusterStorage.Node("2-1", TASK_HOST, false);
    private static final ClusterStorage.Yarn TWO_NODES = new ClusterStorage.Yarn(4096, 4)
            .onNodes(List.of(CORE_NODE, TASK_NODE), 1, "s3://logs/j-1/containers/");
    private static final ClusterStorage.Yarn CORE_ONLY = new ClusterStorage.Yarn(4096, 4)
            .onNodes(List.of(CORE_NODE), 1, "s3://logs/j-1/containers/");
    // A core node whose group gives its HDFS a key length of its own, beside the primary node's.
    private static final ClusterStorage.Yarn OWN_KEY_LENGTH = new ClusterStorage.Yarn(4096, 4)
            .onNodes(List.of(new ClusterStorage.Node("1-1", CORE_HOST, true, null, null, null,
                    Map.of("dfs.encrypt.data.transfer.cipher.key.bitlength", "128"), null, null, null), TASK_NODE), 1,
                    "s3://logs/j-1/containers/")
            .withHdfsSite(Map.of("dfs.encrypt.data.transfer.cipher.key.bitlength", "256"));
    // A cluster with Hive, whose EC2 instance profile's role is r, with no core-site or hive-site.
    private static final ClusterStorage.HiveMetastore METASTORE =
            new ClusterStorage.HiveMetastore("arn:aws:iam::123456789012:role/r", Map.of());
    // The same with Trino beside it, from the image of emr-7.5.0's Trino.
    private static final ClusterStorage.HiveMetastore TRINO_METASTORE =
            new ClusterStorage.HiveMetastore("arn:aws:iam::123456789012:role/r", Map.of(),
                    new ClusterStorage.QueryEngine(EmrTrino.ENGINE, "trinodb/trino:446", 2048, Map.of(), Map.of(),
                            Map.of(), Map.of(), Map.of(), null, Map.of(), null, 0, 1024, null));

    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final DockerClient docker = mock(DockerClient.class);
    private final ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
    private final ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
    private final ContainerBuilder.Builder spec = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
    private final LaunchedContainerAwsEnv awsEnv = mock(LaunchedContainerAwsEnv.class);
    private final LambdaExecutionRoleCredentials roleCredentials = mock(LambdaExecutionRoleCredentials.class);
    private final CurrentContainerNetworkResolver currentContainer = mock(CurrentContainerNetworkResolver.class);
    private final S3Service s3 = mock(S3Service.class);
    private final EmrClusterStorage storage = new EmrClusterStorage(lifecycle, containerBuilder, awsEnv,
            roleCredentials, currentContainer, config, s3, Duration.ofSeconds(120), System::nanoTime,
            Runnable::run, Duration.ZERO, null, NO_PAUSE);
    // A storage whose clock moves on five seconds each time it is read, so Trino's ten seconds of answering pass
    // at once.
    private final AtomicLong fiveSecondTicks = new AtomicLong();
    private final EmrClusterStorage ticking = new EmrClusterStorage(lifecycle, containerBuilder, awsEnv,
            roleCredentials, currentContainer, config, s3, Duration.ofSeconds(120),
            () -> fiveSecondTicks.addAndGet(TimeUnit.SECONDS.toNanos(5)), Runnable::run, Duration.ZERO, null, NO_PAUSE);
    private final String hdfsName = ContainerStorageHelper.dockerName(config, "emr-j-1-hdfs");
    // The repository of the images Floci makes for JupyterHub.
    private final String jupyterHubRepository = ContainerStorageHelper.dockerName(config, "emr-jupyterhub");
    private final String historyName = ContainerStorageHelper.dockerName(config, "emr-j-1-history");
    private final String coreName = ContainerStorageHelper.dockerName(config, "emr-j-1-node-1-1");
    private final String taskName = ContainerStorageHelper.dockerName(config, "emr-j-1-node-2-1");
    private final String coreWorker = coreName + "-trino";
    private final String taskWorker = taskName + "-trino";

    @BeforeEach
    void docker() {
        when(lifecycle.getDockerClient()).thenReturn(docker);
        when(containerBuilder.resolveDockerNetwork(Optional.of("floci-network")))
                .thenReturn(Optional.of("floci-network"));
        when(containerBuilder.newContainer(IMAGE)).thenReturn(spec);
        when(containerBuilder.resolveImage(IMAGE)).thenReturn(IMAGE);
        when(lifecycle.resolveImageForLaunch(IMAGE, ImagePullPolicy.PREFER_CACHED, null))
                .thenReturn(new LaunchImage(IMAGE, null));
        when(spec.build()).thenReturn(new ContainerSpec(IMAGE));
        // The cluster's network's subnet, which lets its nodes join the steps' network too.
        clusterSubnet("172.20.0.0/16");
        // No other cluster's HDFS runs.
        ListContainersCmd running = mock(ListContainersCmd.class, RETURNS_SELF);
        when(docker.listContainersCmd()).thenReturn(running);
        when(running.exec()).thenReturn(List.of());
        // No node's volume is there without its container, and Docker removes the volumes it is asked to.
        nodeVolumes();
        when(lifecycle.removeVolume(anyString())).thenReturn(true);
    }

    @Test
    void aClusterWithCoreAndTaskNodesRunsEachInAContainerOfItsOwn() {
        nodesStart(coreName, taskName);

        SparkJobRunner.Storage started = storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network",
                null, () -> TWO_NODES, NOT_STOPPED);

        assertEquals(1, started.replication());
        verify(spec).withName(coreName);
        verify(spec).withName(taskName);
        verify(lifecycle).ensureVolume(eq(coreName), any());
        verify(spec).withNamedVolume(coreName, "/mnt");
        verify(spec).withNamedVolume(taskName, "/mnt");
        // Each under the name ListInstances gives it, on the cluster's network.
        verify(spec).withDnsName(CORE_HOST);
        verify(spec).withDnsName(TASK_HOST);
        verify(spec).withDnsName(HOST);
        // Each on the steps' network too, from before it starts, with Floci's DNS, so what runs on it reaches the
        // containers Floci starts there by the endpoints Floci gives.
        verify(spec, times(3)).withJoinedNetwork("floci-network");
        verify(spec, times(3)).withEmbeddedDns();
        verify(spec).withEnv("FLOCI_NODE_HOST", CORE_HOST);
        verify(spec).withEnv("FLOCI_NODE_HOST", TASK_HOST);
        // Only a core node holds a DataNode, and with one the primary node holds neither.
        verify(spec).withEnv("FLOCI_NODE_CORE", "1");
        verify(spec).withEnv("FLOCI_NODE_WORKERS", "1");
        // Each node's files say which it is, before its daemons start.
        verify(spec).withEnv("FLOCI_INSTANCE_ROLE", "MASTER");
        verify(spec).withEnv("FLOCI_INSTANCE_ROLE", "CORE");
        verify(spec).withEnv("FLOCI_INSTANCE_ROLE", "TASK");
        verify(spec, times(3)).withEntrypoint(argThat(entrypoint -> entrypoint.get(2).contains(
                "chown hadoop:hadoop /mnt || exit\n" + EmrServerlessSparkRunner.NODE_INFO + "\n")));
        // What the primary node has of YARN too, and Floci in reach.
        verify(spec, times(3)).withEnv("FLOCI_YARN_MEMORY_MB", "4096");
        verify(spec, times(3)).withEnv("FLOCI_YARN_VCORES", "4");
        verify(spec, times(3)).withHostDockerInternalOnLinux();
        verify(spec, times(3)).withJavaTrustStore();
        verify(spec, times(2)).withEntrypoint(argThat(entrypoint -> entrypoint.get(2).contains(
                "n=1; if [ -n \"$FLOCI_NODE_CORE\" ]; then " + HADOOP_OPENS + " hdfs datanode & n=2; fi;")));
        // It is ready once the ResourceManager knows it, not when it starts, asked over HTTPS where it serves it.
        verify(spec, times(2)).withEntrypoint(argThat(entrypoint -> entrypoint.get(2).contains(
                "until curl -sfk -m 5 \"http${FLOCI_YARN_HTTPS:+s}://$FLOCI_HDFS_HOST:8088/ws/v1/cluster/nodes"
                        + "?states=RUNNING\""
                        + " | grep -q \"\\\"nodeHostName\\\":\\\"$FLOCI_NODE_HOST\\\"\"")));
        verify(spec, times(2)).withEntrypoint(argThat(entrypoint -> entrypoint.get(2).contains(
                "grep -q \"$FLOCI_NODE_HOST:9866\"")));
        verify(spec, times(3)).withEntrypoint(argThat(entrypoint -> entrypoint.get(2).contains(
                "<name>dfs.hosts.exclude</name><value>/tmp/floci-hdfs-conf/dfs.exclude</value>")));
        // A node that stops is dead to the NameNode after 40s, which a core node that has gone waits for.
        verify(spec, times(3)).withEntrypoint(argThat(entrypoint -> entrypoint.get(2).contains(
                "<name>dfs.namenode.heartbeat.recheck-interval</name><value>5000</value>")));
        verify(spec, times(3)).withEntrypoint(argThat(entrypoint -> entrypoint.get(2).contains(
                "<name>yarn.resourcemanager.nodes.exclude-path</name><value>/tmp/floci-hdfs-conf/yarn.exclude</value>")));
        // The primary node runs its own DataNode and NodeManager only without core nodes, but a DataNode on a volume
        // holding one's data, so the blocks on it stay in reach.
        verify(spec).withEntrypoint(argThat(entrypoint -> entrypoint.get(2).contains(
                HADOOP_OPENS + " hdfs namenode & n=1; if [ -z \"$FLOCI_NODE_WORKERS\" ]"
                        + " || [ -d /mnt/datanode/current ]; then " + HADOOP_OPENS + " hdfs datanode & n=2; fi;")));
        // The primary node's readiness needs a DataNode of theirs, so they start before it is awaited.
        InOrder order = inOrder(lifecycle, docker);
        order.verify(lifecycle, times(3)).createAndStart(any());
        order.verify(docker).execCreateCmd("c-1");
        order.verify(docker).execCreateCmd(coreName);
    }

    @Test
    void aCoreNodesDataNodeRegistersUnderItsNameAndACopyCountComesFromTheCluster() {
        nodesStart(coreName, taskName);

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null,
                () -> new ClusterStorage.Yarn(4096, 4).onNodes(List.of(CORE_NODE, TASK_NODE), 2, null), NOT_STOPPED);

        verify(spec, times(3)).withEnv("FLOCI_HDFS_REPLICATION", "2");
        verify(spec, never()).withEnv(eq("FLOCI_HDFS_SITE"), any());
        verify(spec, times(3)).withEntrypoint(argThat(entrypoint -> entrypoint.get(2).contains(
                "<name>dfs.replication</name><value>${FLOCI_HDFS_REPLICATION:-1}</value>")
                && entrypoint.get(2).contains("datanode_name=; [ -z \"$FLOCI_NODE_HOST\" ] || datanode_name=\"<property>"
                        + "<name>dfs.datanode.hostname</name><value>$FLOCI_NODE_HOST</value></property>\"")));
    }

    @Test
    void everyNodesHdfsSiteEndsWithTheSettingsItsSecurityConfigurationGaveTheCluster() {
        nodesStart(coreName, taskName);

        SparkJobRunner.Storage started = storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE,
                "floci-network", null, () -> TWO_NODES.withHdfsSite(Map.of("dfs.encrypt.data.transfer", "true")),
                NOT_STOPPED);

        verify(spec, times(3)).withEnv("FLOCI_HDFS_SITE",
                "<property><name>dfs.encrypt.data.transfer</name><value>true</value></property>");
        verify(spec, times(3)).withEntrypoint(argThat(entrypoint -> entrypoint.get(2).contains(
                "<value>$FLOCI_HDFS_BIND:9867</value></property>\" \"$FLOCI_HDFS_SITE\" '</configuration>'"
                        + " > /tmp/floci-hdfs-conf/hdfs-site.xml")));
        // The steps, clients of its HDFS on the primary node, as its daemons there.
        assertEquals(Map.of("dfs.encrypt.data.transfer", "true"), started.hdfsSite());
    }

    @Test
    void aNodeWhoseGroupGivesItsHdfsOtherSettingsThanThePrimaryNodesRunsItsDaemonsWithThem() {
        nodesStart(coreName, taskName);

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null,
                () -> OWN_KEY_LENGTH, NOT_STOPPED);

        verify(spec).withEnv("FLOCI_HDFS_SITE", "<property><name>dfs.encrypt.data.transfer.cipher.key.bitlength"
                + "</name><value>128</value></property>");
        // The primary node and the task node, whose group has none of its own.
        verify(spec, times(2)).withEnv("FLOCI_HDFS_SITE", "<property><name>"
                + "dfs.encrypt.data.transfer.cipher.key.bitlength</name><value>256</value></property>");
    }

    @Test
    void aPrimaryNodeWhoseYarnServesHttpsPublishesItsHttpsPortsAndIsReadOverHttps() {
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-7", Map.of()));
        when(lifecycle.probeContainer("c-7")).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.resolveContainerNetworkIp("c-7", hdfsName)).thenReturn("172.18.0.8");
        ContainerExecStubs.completeEveryExec(docker, "c-7", 0L, "", "");
        Map<String, String> https = Map.of(EmrService.YARN_HTTP_POLICY, EmrService.HTTPS_ONLY);

        SparkJobRunner.Storage started = storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE,
                "floci-network", null, () -> new ClusterStorage.Yarn(4096, 4).withYarnSite(https)
                        .withMapredSite(Map.of(EmrService.JOB_HISTORY_HTTP_POLICY, EmrService.HTTPS_ONLY)),
                NOT_STOPPED);

        // Its daemons take the policies, and what reads them reads them over HTTPS.
        verify(spec).withEnv("FLOCI_HDFS_YARN_SITE",
                "<property><name>yarn.http.policy</name><value>HTTPS_ONLY</value></property>");
        verify(spec).withEnv("FLOCI_YARN_HTTPS", "1");
        verify(spec).withEnv("FLOCI_JOB_HISTORY_HTTPS_PORT", "19890");
        verify(spec).withEntrypoint(argThat(entrypoint -> entrypoint.get(2).contains(
                "\"<property><name>mapreduce.jobhistory.webapp.https.address</name>"
                        + "<value>$FLOCI_HDFS_HOST:19890</value></property>\"")
                && entrypoint.get(2).contains("until curl -sfk -m 5 http${FLOCI_JOB_HISTORY_HTTPS_PORT:+s}://"
                        + "$(cat /tmp/floci-hdfs-bind):${FLOCI_JOB_HISTORY_HTTPS_PORT:-19888}/ws/v1/history/info")));
        // Its interfaces on their HTTPS ports: the ResourceManager's is its HTTP one's.
        verify(spec).withLoopbackPortBinding(EmrClusterStorage.RESOURCE_MANAGER_WEB_PORT, 0);
        verify(spec).withLoopbackPortBinding(EmrServerlessSparkRunner.JOB_HISTORY_HTTPS_PORT, 0);
        verify(spec).withLoopbackPortBinding(EmrClusterStorage.NODE_MANAGER_HTTPS_PORT, 0);
        verify(spec, never()).withLoopbackPortBinding(EmrServerlessSparkRunner.JOB_HISTORY_WEB_PORT, 0);
        verify(spec, never()).withLoopbackPortBinding(EmrClusterStorage.NODE_MANAGER_WEB_PORT, 0);
        // The steps' jobs, clients of its YARN, take the policy too.
        assertEquals(https, started.yarnSite());
    }

    @Test
    void eachNodeReadsThePrimaryNodesYarnOverHttpsWhereItServesItWhateverItsOwnNodeManagerServes() {
        nodesStart(coreName, taskName);
        ClusterStorage.Yarn yarn = new ClusterStorage.Yarn(4096, 4)
                .onNodes(List.of(new ClusterStorage.Node("1-1", CORE_HOST, true, null, null, null, null, null,
                        Map.of(EmrService.YARN_HTTP_POLICY, "HTTP_ONLY"), null), TASK_NODE), 1,
                        "s3://logs/j-1/containers/")
                .withYarnSite(Map.of(EmrService.YARN_HTTP_POLICY, EmrService.HTTPS_ONLY));

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, () -> yarn,
                NOT_STOPPED);

        verify(spec, times(3)).withEnv("FLOCI_YARN_HTTPS", "1");
        verify(spec, never()).withEnv(eq("FLOCI_JOB_HISTORY_HTTPS_PORT"), anyString());
        // The core node's NodeManager serves HTTP, as its group says.
        verify(spec).withEnv("FLOCI_HDFS_YARN_SITE",
                "<property><name>yarn.http.policy</name><value>HTTP_ONLY</value></property>");
        verify(spec, times(2)).withEnv("FLOCI_HDFS_YARN_SITE",
                "<property><name>yarn.http.policy</name><value>HTTPS_ONLY</value></property>");
    }

    @Test
    void eachNodeManagerOfAClusterWhoseHiveShufflesThroughTezsOwnHandlerRunsItBesideMapReducesAndItsStepsAreTold() {
        nodesStart(coreName, taskName);

        SparkJobRunner.Storage started = storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE,
                "floci-network", null, () -> TWO_NODES.withTezShuffle(true), NOT_STOPPED);

        // The primary node, which works, and the core and task nodes.
        verify(spec, times(3)).withEnv("FLOCI_TEZ_SHUFFLE", "1");
        assertEquals(EmrClusterStorage.TEZ_SHUFFLE_SERVICE, started.tezShuffle());
        verify(spec, atLeastOnce()).withEntrypoint(argThat(entrypoint -> {
            String script = entrypoint.get(2);
            return script.contains("<property><name>yarn.nodemanager.aux-services</name>"
                    + "<value>mapreduce_shuffle${FLOCI_TEZ_SHUFFLE:+,tez_shuffle}</value></property>")
                    && script.contains("tez_shuffle=; [ -z \"$FLOCI_TEZ_SHUFFLE\" ] || tez_shuffle=\""
                            + "<property><name>yarn.nodemanager.aux-services.tez_shuffle.class</name>"
                            + "<value>org.apache.tez.auxservices.ShuffleHandler</value></property>"
                            + "<property><name>yarn.nodemanager.aux-services.tez_shuffle.classpath</name>"
                            + "<value>/usr/lib/tez/tez-aux-services.jar</value></property>\"")
                    && script.contains(" \"$tez_shuffle\" \"$timeline\" \"$FLOCI_HDFS_YARN_SITE\" '</configuration>'"
                            + " > /tmp/floci-hdfs-conf/yarn-site.xml");
        }));
        // A node made before it runs is made anew.
        assertNotEquals(EmrClusterStorage.nodeSpec(TWO_NODES, true, null),
                EmrClusterStorage.nodeSpec(TWO_NODES.withTezShuffle(true), true, null));
    }

    @Test
    void aClusterWhoseNodeManagersServeMapReducesShuffleAloneLeavesItsStepsTezOnIt() {
        nodesStart(coreName, taskName);

        SparkJobRunner.Storage started = storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE,
                "floci-network", null, () -> TWO_NODES, NOT_STOPPED);

        verify(spec, never()).withEnv(eq("FLOCI_TEZ_SHUFFLE"), anyString());
        assertNull(started.tezShuffle());
    }

    @Test
    void aClusterWhoseYarnServesHttpReadsItOverHttp() {
        nodesStart(coreName, taskName);

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, () -> TWO_NODES,
                NOT_STOPPED);

        verify(spec, never()).withEnv(eq("FLOCI_YARN_HTTPS"), anyString());
        verify(spec, never()).withEnv(eq("FLOCI_JOB_HISTORY_HTTPS_PORT"), anyString());
        verify(spec, never()).withEnv(eq("FLOCI_HDFS_YARN_SITE"), anyString());
        verify(spec).withLoopbackPortBinding(EmrServerlessSparkRunner.JOB_HISTORY_WEB_PORT, 0);
    }

    @Test
    void eachNodeOfAClusterWithCertificatesHoldsItsKeyStoresBeforeItsDaemonsStartAndServesTheShuffleOverTls()
            throws Exception {
        nodesStart(coreName, taskName);
        List<byte[]> archives = certificatesCopiedBeforeStart();
        ClusterStorage.Yarn yarn = TWO_NODES.withMapredSite(Map.of(EmrService.SHUFFLE_SSL, "true"))
                .withTls(new ClusterStorage.Tls("arn:aws:s3:::certificates/artifacts/certs.zip",
                        Map.of("ssl.server.exclude.cipher.list", "TLS_RSA_WITH_AES_128_CBC_SHA"), Map.of()));

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, () -> yarn,
                NOT_STOPPED);

        // The primary node and each of the others, at the root of their containers.
        verify(lifecycle, never()).createAndStart(any());
        assertEquals(3, archives.size());
        verify(docker.copyArchiveToContainerCmd("c-1"), times(3)).withRemotePath("/");
        Map<String, byte[]> entries = untar(archives.get(0));
        assertTrue(entries.keySet().containsAll(List.of("usr/share/aws/emr/security/conf/keystore.jks",
                "usr/share/aws/emr/security/conf/ssl-server.xml", "usr/share/aws/emr/security/conf/ssl-client.xml")),
                entries.keySet()::toString);
        assertTrue(new String(entries.get("usr/share/aws/emr/security/conf/ssl-server.xml"), UTF_8).contains(
                "<name>ssl.server.exclude.cipher.list</name>\n  <value>TLS_RSA_WITH_AES_128_CBC_SHA</value>"));
        // Its Hadoop configuration takes the files that name them, and MapReduce's settings.
        verify(spec, times(3)).withEntrypoint(argThat(entrypoint -> entrypoint.get(2).contains(
                "[ ! -f /usr/share/aws/emr/security/conf/ssl-server.xml ] || cp"
                        + " /usr/share/aws/emr/security/conf/ssl-server.xml"
                        + " /usr/share/aws/emr/security/conf/ssl-client.xml /tmp/floci-hdfs-conf || exit")));
        verify(spec, times(3)).withEnv("FLOCI_HDFS_MAPRED_SITE",
                "<property><name>mapreduce.shuffle.ssl.enabled</name><value>true</value></property>");
    }

    @Test
    void aRunOnAClusterWithCertificatesHoldsItsPrimaryNodesFilesWithTheSslFilesInItsHadoopConfiguration()
            throws Exception {
        nodesStart(coreName, taskName);
        List<byte[]> archives = certificatesCopiedBeforeStart();
        ClusterStorage.Yarn yarn = TWO_NODES.withTls(new ClusterStorage.Tls(
                "arn:aws:s3:::certificates/artifacts/certs.zip",
                Map.of("ssl.server.exclude.cipher.list", "TLS_RSA_WITH_AES_128_CBC_SHA"), Map.of()));

        SparkJobRunner.Storage onCluster = storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE,
                "floci-network", null, () -> yarn, NOT_STOPPED);

        ByteArrayOutputStream files = new ByteArrayOutputStream();
        onCluster.certificates().write(files);
        Map<String, byte[]> entries = untar(files.toByteArray());
        assertTrue(entries.keySet().containsAll(List.of("usr/share/aws/emr/security/conf/keystore.jks",
                "usr/share/aws/emr/security/conf/truststore.jks", "etc/hadoop/conf/ssl-server.xml",
                "etc/hadoop/conf/ssl-client.xml")), entries.keySet()::toString);
        assertTrue(new String(entries.get("etc/hadoop/conf/ssl-server.xml"), UTF_8).contains(
                "<value>TLS_RSA_WITH_AES_128_CBC_SHA</value>"));
        // The key stores the primary node, started first, holds, the zip file read once for each node and no more.
        assertArrayEquals(untar(archives.get(0)).get(KEY_STORE_ENTRY), entries.get(KEY_STORE_ENTRY));
        verify(s3, times(3)).getObject("certificates", "artifacts/certs.zip");
    }

    @Test
    void aRunInANamespaceTheStepsShareHoldsTheClustersCertificateFilesToo() throws Exception {
        when(containerBuilder.resolveDockerNetwork(Optional.of("host"))).thenReturn(Optional.of("host"));
        nodesStart();
        certificatesCopiedBeforeStart();
        ClusterStorage.Yarn yarn = new ClusterStorage.Yarn(4096, 4).withTls(new ClusterStorage.Tls(
                "arn:aws:s3:::certificates/artifacts/certs.zip", Map.of(), Map.of()));

        SparkJobRunner.Storage onCluster = storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "host", null,
                () -> yarn, NOT_STOPPED);

        // Its primary node there runs HDFS alone, without them, so they are made from the zip file for its runs.
        assertEquals("127.0.0.1", onCluster.hdfsAddress());
        assertNotNull(keyStoreOf(onCluster));
        verify(s3).getObject("certificates", "artifacts/certs.zip");
    }

    @Test
    void aRunOnAClusterWhosePrimaryNodeFlociFoundRunningHoldsCertificateFilesMadeOnceForItsRuns() throws Exception {
        when(containerBuilder.resolveDockerNetwork(Optional.of("host"))).thenReturn(Optional.of("host"));
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.RUNNING);
        ClusterStorage.Yarn yarn = new ClusterStorage.Yarn(4096, 4).withTls(new ClusterStorage.Tls(
                "arn:aws:s3:::certificates/artifacts/certs.zip", Map.of(), Map.of()));
        runningOn(hdfsName, "host", EmrClusterStorage.primarySpec(true, null, yarn));
        ContainerExecStubs.completeEveryExec(docker, hdfsName, 0L, "", "");
        certificatesCopiedBeforeStart();

        SparkJobRunner.Storage first = storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "host", null,
                () -> yarn, NOT_STOPPED);
        SparkJobRunner.Storage second = storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "host", null,
                () -> yarn, NOT_STOPPED);

        verify(lifecycle, never()).createAndStart(any(), any(Consumer.class));
        verify(s3).getObject("certificates", "artifacts/certs.zip");
        assertArrayEquals(keyStoreOf(first), keyStoreOf(second));
    }

    @Test
    void aRunOnAClusterWithoutCertificatesHoldsNone() {
        nodesStart(coreName, taskName);

        SparkJobRunner.Storage onCluster = storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE,
                "floci-network", null, () -> TWO_NODES, NOT_STOPPED);

        assertNull(onCluster.certificates());
    }

    @Test
    void aNodeWhoseGroupGivesItsCertificatesFilesOtherPropertiesHoldsThemAndTheOthersTheClusters() throws Exception {
        nodesStart(coreName, taskName);
        List<byte[]> archives = certificatesCopiedBeforeStart();
        ClusterStorage.Tls tls = new ClusterStorage.Tls("arn:aws:s3:::certificates/artifacts/certs.zip", Map.of(),
                Map.of());
        ClusterStorage.Yarn yarn = new ClusterStorage.Yarn(4096, 4)
                .onNodes(List.of(new ClusterStorage.Node("1-1", CORE_HOST, true, null, null, null, null, null, null,
                        new ClusterStorage.Tls(tls.location(), Map.of("ssl.server.exclude.cipher.list",
                                "TLS_RSA_WITH_AES_256_CBC_SHA"), Map.of())), TASK_NODE), 1, "s3://logs/j-1/containers/")
                .withTls(tls);

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, () -> yarn,
                NOT_STOPPED);

        assertEquals(3, archives.size());
        int excluding = 0;
        for (byte[] archive : archives) {
            String server = new String(untar(archive).get("usr/share/aws/emr/security/conf/ssl-server.xml"), UTF_8);
            excluding += server.contains("<value>TLS_RSA_WITH_AES_256_CBC_SHA</value>") ? 1 : 0;
        }
        assertEquals(1, excluding);
    }

    @Test
    void aPrimaryNodeWhoseSparkHistoryServerServesHttpsRunsItWithItsCertificatesOnItsHttpsPortAlone() {
        nodesStart();
        certificatesCopiedBeforeStart();
        ClusterStorage.Yarn yarn = new ClusterStorage.Yarn(4096, 4).withSparkHistory(true)
                .withTls(new ClusterStorage.Tls("arn:aws:s3:::certificates/artifacts/certs.zip", Map.of(), Map.of()))
                .withSparkHistoryHttps(true);

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, () -> yarn,
                NOT_STOPPED);

        verify(spec).withEnv("FLOCI_SPARK_HISTORY_HTTPS_PORT", "18480");
        verify(spec).withLoopbackPortBinding(EmrServerlessSparkRunner.SPARK_HISTORY_HTTPS_PORT, 0);
        verify(spec, never()).withLoopbackPortBinding(EmrServerlessSparkRunner.SPARK_HISTORY_WEB_PORT, 0);
        // It reads the image's Spark defaults, then its certificates' settings, from a file only hadoop reads, and
        // Floci waits for it on its HTTPS port.
        String defaults = "${SPARK_CONF_DIR:-/usr/lib/spark/conf}/spark-defaults.conf";
        verify(spec, atLeastOnce()).withEntrypoint(argThat(entrypoint -> {
            String script = entrypoint.get(2);
            return script.contains("if [ -n \"$FLOCI_SPARK_HISTORY_HTTPS_PORT\" ]; then (umask 077; { [ ! -f \""
                    + defaults + "\" ] || cat \"" + defaults + "\"; echo; cat "
                    + "/usr/share/aws/emr/security/conf/spark-history-ssl.conf; } > /tmp/floci-spark-history.conf)"
                    + " || exit 1; history=\"--properties-file /tmp/floci-spark-history.conf\"; fi; ")
                    && script.contains("org.apache.spark.deploy.history.HistoryServer $history & n=$((n + 1)); ")
                    && script.contains("until curl -sfk -m 5 http${FLOCI_SPARK_HISTORY_HTTPS_PORT:+s}://"
                            + "$(cat /tmp/floci-hdfs-bind):${FLOCI_SPARK_HISTORY_HTTPS_PORT:-18080}/api/v1/version");
        }));
        // A primary node made before it serves HTTPS is made anew.
        assertNotEquals(EmrClusterStorage.primarySpec(false, null, yarn.withSparkHistoryHttps(false)),
                EmrClusterStorage.primarySpec(false, null, yarn));
    }

    @Test
    void aPrimaryNodeWhoseSparkHistoryServerServesHttpRunsItOnItsHttpPort() {
        nodesStart();
        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null,
                () -> new ClusterStorage.Yarn(4096, 4).withSparkHistory(true), NOT_STOPPED);

        verify(spec, never()).withEnv(eq("FLOCI_SPARK_HISTORY_HTTPS_PORT"), anyString());
        verify(spec).withLoopbackPortBinding(EmrServerlessSparkRunner.SPARK_HISTORY_WEB_PORT, 0);
        verify(spec, never()).withLoopbackPortBinding(EmrServerlessSparkRunner.SPARK_HISTORY_HTTPS_PORT, 0);
    }

    @Test
    void aPrimaryNodeWhoseTezUiServesHttpsServesItsFilesOverTlsWithItsPemFilesAsTheDaemonsUser() {
        nodesStart();
        certificatesCopiedBeforeStart();
        ClusterStorage.Yarn yarn = new ClusterStorage.Yarn(4096, 4).withHistories(true, true)
                .withTls(new ClusterStorage.Tls("arn:aws:s3:::certificates/artifacts/certs.zip", Map.of(), Map.of()))
                .withTezUiHttps(true);

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, () -> yarn,
                NOT_STOPPED);

        verify(spec).withEnv("FLOCI_TEZ_UI_HTTPS", "1");
        verify(spec).withLoopbackPortBinding(EmrClusterStorage.TEZ_UI_PORT, 0);
        // Root makes the key the daemons' user's and writes the server, which that user runs with the PEM files on the
        // Tez UI's port, and Floci waits for it over HTTPS.
        verify(spec, atLeastOnce()).withEntrypoint(argThat(entrypoint -> {
            String script = entrypoint.get(2);
            int root = script.indexOf("  if [ -n \"$FLOCI_TEZ_UI_HTTPS\" ]; then\n"
                    + "    chown hadoop:hadoop /emr/instance-controller/emr-encryption/privateKey.pem || exit\n"
                    + "    printf '%s\\n' 'import functools, http.server, ssl, sys'");
            return root >= 0 && root < script.indexOf("exec setpriv --reuid=hadoop")
                    && script.contains("'server.serve_forever()' > /tmp/floci-tez-ui.py || exit\n  fi\n")
                    && script.contains("if [ -n \"$FLOCI_TEZ_UI_HTTPS\" ]; then python3 /tmp/floci-tez-ui.py"
                            + " $FLOCI_HDFS_BIND 8080 /emr/instance-controller/emr-encryption/certificateChain.pem"
                            + " /emr/instance-controller/emr-encryption/privateKey.pem /usr/lib/tez > /dev/null 2>&1 &"
                            + " else python3 -m http.server 8080")
                    && script.contains("until curl -sfk -m 5 http${FLOCI_TEZ_UI_HTTPS:+s}://"
                            + "$(cat /tmp/floci-hdfs-bind):8080/tez-ui/ > /dev/null;");
        }));
        // A primary node made before it serves HTTPS is made anew.
        assertNotEquals(EmrClusterStorage.primarySpec(false, null, yarn.withTezUiHttps(false)),
                EmrClusterStorage.primarySpec(false, null, yarn));
    }

    @Test
    void aPrimaryNodeWhoseTezUiServesHttpLeavesItsServerAsItWas() {
        nodesStart();
        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null,
                () -> new ClusterStorage.Yarn(4096, 4).withHistories(true, true), NOT_STOPPED);

        verify(spec, never()).withEnv(eq("FLOCI_TEZ_UI_HTTPS"), anyString());
    }

    // The key store a run on the cluster holds (SparkJobRunner.Storage#certificates).
    private static byte[] keyStoreOf(SparkJobRunner.Storage onCluster) throws Exception {
        ByteArrayOutputStream files = new ByteArrayOutputStream();
        onCluster.certificates().write(files);
        return untar(files.toByteArray()).get(KEY_STORE_ENTRY);
    }

    // The archives copied into each node's container before it starts, its certificates being the zip file of
    // EmrCertificateFixtures at s3://certificates/artifacts/certs.zip, all its containers c-1.
    private List<byte[]> certificatesCopiedBeforeStart() {
        return certificatesCopiedBeforeStart("c-1");
    }

    // The same, each node's container started as container.
    private List<byte[]> certificatesCopiedBeforeStart(String container) {
        S3Object certificates = new S3Object("certificates", "artifacts/certs.zip",
                EmrCertificateFixtures.certificatesZip(), "application/zip");
        when(s3.headObject("certificates", "artifacts/certs.zip")).thenReturn(certificates);
        when(s3.getObject("certificates", "artifacts/certs.zip")).thenReturn(certificates);
        when(lifecycle.createAndStart(any(), any(Consumer.class))).thenAnswer(starting -> {
            starting.<Consumer<String>>getArgument(1).accept(container);
            return new ContainerLifecycleManager.ContainerInfo(container, Map.of());
        });
        CopyArchiveToContainerCmd copy = mock(CopyArchiveToContainerCmd.class, RETURNS_SELF);
        List<byte[]> archives = new ArrayList<>();
        when(copy.withTarInputStream(any())).thenAnswer(streaming -> {
            archives.add(streaming.<InputStream>getArgument(0).readAllBytes());
            return copy;
        });
        when(docker.copyArchiveToContainerCmd(container)).thenReturn(copy);
        return archives;
    }

    @Test
    void aNodeWhoseCertificatesCannotBeReadDoesNotStart() {
        nodesStart(coreName, taskName);
        when(s3.headObject("certificates", "certs.zip")).thenThrow(new AwsException("NoSuchKey",
                "The specified key does not exist.", 404));
        ClusterStorage.Yarn yarn = TWO_NODES.withTls(new ClusterStorage.Tls("s3://certificates/certs.zip", Map.of(),
                Map.of()));

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> storage.hdfs("j-1",
                "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, () -> yarn, NOT_STOPPED));

        assertEquals("Could not read the certificates s3://certificates/certs.zip: The specified key does not exist.",
                refused.getMessage());
        verify(lifecycle, never()).createAndStart(any());
        verify(lifecycle, never()).createAndStart(any(), any(Consumer.class));
    }

    @Test
    void certificatesTooLargeToBeCertificatesAreNotReadAndTheNodeDoesNotStart() {
        nodesStart(coreName, taskName);
        when(s3.headObject("certificates", "certs.zip")).thenReturn(new S3Object("certificates", "certs.zip",
                EmrTlsCertificates.MAX_BYTES + 1L, "application/zip", "\"etag\""));
        ClusterStorage.Yarn yarn = TWO_NODES.withTls(new ClusterStorage.Tls("s3://certificates/certs.zip", Map.of(),
                Map.of()));

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> storage.hdfs("j-1",
                "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, () -> yarn, NOT_STOPPED));

        assertEquals("The certificates s3://certificates/certs.zip are larger than 1048576 bytes",
                refused.getMessage());
        verify(s3, never()).getObject(anyString(), anyString());
        verify(lifecycle, never()).createAndStart(any(), any(Consumer.class));
    }

    @Test
    void aNodeWhoseGroupGivesItsMapReduceOtherSettingsThanThePrimaryNodesRunsItsNodeManagerWithThem() {
        nodesStart(coreName, taskName);
        ClusterStorage.Yarn yarn = new ClusterStorage.Yarn(4096, 4)
                .onNodes(List.of(new ClusterStorage.Node("1-1", CORE_HOST, true, null, null, null, null,
                        Map.of(EmrService.SHUFFLE_SSL, "false"), null, null), TASK_NODE), 1,
                        "s3://logs/j-1/containers/")
                .withMapredSite(Map.of(EmrService.SHUFFLE_SSL, "true"));

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, () -> yarn,
                NOT_STOPPED);

        verify(spec).withEnv("FLOCI_HDFS_MAPRED_SITE",
                "<property><name>mapreduce.shuffle.ssl.enabled</name><value>false</value></property>");
        verify(spec, times(2)).withEnv("FLOCI_HDFS_MAPRED_SITE",
                "<property><name>mapreduce.shuffle.ssl.enabled</name><value>true</value></property>");
    }

    @Test
    void aNodeFoundRunningWithItsGroupsHdfsSettingsStays() {
        nodesStart(coreName, taskName);
        runningNodes(node(coreName, "running", IMAGE, CORE_HOST, true, EmrClusterStorage.nodeSpec(
                        OWN_KEY_LENGTH.withHdfsSite(Map.of("dfs.encrypt.data.transfer.cipher.key.bitlength", "128")),
                        true, null)),
                node(taskName, "running", IMAGE, TASK_HOST, false, EmrClusterStorage.nodeSpec(OWN_KEY_LENGTH, false,
                        null)));

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null,
                () -> OWN_KEY_LENGTH, NOT_STOPPED);

        verify(spec, never()).withName(coreName);
        verify(spec, never()).withName(taskName);
    }

    @Test
    void everyNodeRunsItsDaemonsFromTheHadoopItsImageKeepsApart() {
        nodesStart(coreName, taskName);

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null,
                () -> TWO_NODES.withHadoopFolder("/opt"), NOT_STOPPED);

        verify(spec, times(3)).withEnv("FLOCI_HADOOP_FOLDER", "/opt");
    }

    @Test
    void aNodeRunningInTheImageIsLeftRunning() {
        nodesStart(coreName, taskName);
        runningNodes(node(coreName, "running", IMAGE, CORE_HOST, true), node(taskName, "running", IMAGE, TASK_HOST, false));

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, () -> TWO_NODES,
                NOT_STOPPED);

        verify(spec, never()).withName(coreName);
        verify(spec, never()).withName(taskName);
        verify(lifecycle, never()).removeIfExistsStrict(coreName);
    }

    @Test
    void aNodeWithAnImageOfItsOwnRunsFromItAndStartsAgainWhereItRunsAnother() {
        nodesStart(coreName, taskName);
        runningNodes(node(coreName, "running", "sha256:core-node", CORE_HOST, true),
                node(taskName, "running", IMAGE, TASK_HOST, false));
        // Each from the image its own bootstrap left: the task node's is new, as a resize added it again.
        ClusterStorage.Yarn ownImages = new ClusterStorage.Yarn(4096, 4).onNodes(List.of(
                new ClusterStorage.Node("1-1", CORE_HOST, true, "sha256:core-node"),
                new ClusterStorage.Node("2-1", TASK_HOST, false, "sha256:task-node")), 1, "s3://logs/j-1/containers/");
        when(containerBuilder.newContainer("sha256:task-node")).thenReturn(spec);

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, () -> ownImages,
                NOT_STOPPED);

        verify(spec, never()).withName(coreName);
        verify(spec).withName(taskName);
        verify(containerBuilder).newContainer("sha256:task-node");
        verify(containerBuilder, never()).newContainer("sha256:core-node");
    }

    @Test
    void aNodeInAnotherImageOrStoppedStartsAgainOnItsData() {
        nodesStart(coreName, taskName);
        runningNodes(node(coreName, "running", "sha256:older", CORE_HOST, true),
                node(taskName, "exited", IMAGE, TASK_HOST, false));

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, () -> TWO_NODES,
                NOT_STOPPED);

        verify(lifecycle).removeIfExistsStrict(coreName);
        verify(spec).withName(coreName);
        verify(spec).withName(taskName);
        verify(lifecycle, never()).removeVolume(coreName);
    }

    @Test
    void nodesOnTheStepsNetworkListenOnTheirClustersNetworkAlone() {
        nodesStart(coreName, taskName);
        clusterSubnet("172.20.0.0/16");

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, () -> TWO_NODES,
                NOT_STOPPED);

        // The primary and each node: their HDFS and YARN on the cluster's network alone, out of the steps' network's
        // reach, while what runs on them reaches that network.
        verify(spec, times(3)).withEnv("FLOCI_HDFS_SUBNET", "172.20.0.0/16");
    }

    @Test
    void nodesWhoseNetworksSubnetDockerDoesNotSayStayOnItAlone() {
        nodesStart(coreName, taskName);
        clusterSubnet(null);

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, () -> TWO_NODES,
                NOT_STOPPED);

        // Their daemons could not be kept to the cluster's network, so they do not join another.
        verify(spec, never()).withJoinedNetwork(any());
        verify(spec, never()).withEnv(eq("FLOCI_HDFS_SUBNET"), anyString());
    }

    @Test
    void aClusterWithHivesPrimaryNodeStaysOffTheStepsNetworkAsItsMetastoreListensEverywhere() {
        nodesStart(coreName, taskName);
        when(awsEnv.flociEndpoint()).thenReturn("http://floci:4566");
        when(awsEnv.flociEndpoint(false)).thenReturn("http://host.docker.internal:4566");

        SparkJobRunner.Storage started = storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE,
                "floci-network", METASTORE, () -> TWO_NODES, NOT_STOPPED);

        // Its core and task nodes join, the primary does not; the executors run on the core and task nodes alone, so
        // they reach Floci as the steps do.
        verify(spec, times(2)).withJoinedNetwork("floci-network");
        assertEquals("http://floci:4566", started.flociEndpoint());
    }

    @Test
    void aClusterWithHiveAndNoCoreNodeHasItsExecutorsReachFlociOnItsOwnNetwork() {
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-7", Map.of()));
        when(lifecycle.probeContainer("c-7")).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.resolveContainerNetworkIp("c-7", hdfsName)).thenReturn("172.18.0.8");
        ContainerExecStubs.completeEveryExec(docker, "c-7", 0L, "", "");
        when(awsEnv.flociEndpoint(false)).thenReturn("http://host.docker.internal:4566");

        SparkJobRunner.Storage started = storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE,
                "floci-network", METASTORE, () -> new ClusterStorage.Yarn(4096, 4), NOT_STOPPED);

        // The executors run on the primary node, which stays off the steps' network.
        verify(spec, never()).withJoinedNetwork(any());
        assertEquals("http://host.docker.internal:4566", started.flociEndpoint());
    }

    @Test
    void aNodeListensOnItsAddressInItsClustersSubnet(@TempDir Path folder) throws Exception {
        nodesStart(coreName, taskName);
        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, () -> TWO_NODES,
                NOT_STOPPED);
        ArgumentCaptor<List<String>> entrypoints = ArgumentCaptor.captor();
        verify(spec, times(3)).withEntrypoint(entrypoints.capture());
        String script = entrypoints.getAllValues().getFirst().get(2);
        int start = script.indexOf("if [ -n \"${FLOCI_HDFS_SUBNET:-}\" ]; then");
        assertTrue(start >= 0, script);
        String end = "> /tmp/floci-hdfs-bind || exit";
        Path bind = folder.resolve("bind");
        String setup = script.substring(start, script.indexOf(end, start) + end.length())
                .replace("/tmp/floci-hdfs-bind", bind.toString());
        // A node on the cluster's network and the steps' one, as hostname -I lists its addresses.
        String addresses = "hostname() { echo '172.30.0.5 172.20.3.7 fd00::7'; }\n";

        assertEquals(0, BootstrapProcess.run(shell(addresses + setup, "172.20.0.0/16")).exit());
        assertEquals("172.20.3.7", Files.readString(bind).strip());

        BootstrapProcess.Result outside = BootstrapProcess.run(shell(addresses + setup, "10.9.0.0/16"));
        assertEquals(1, outside.exit());
        assertTrue(outside.output().contains("no address of this node is in 10.9.0.0/16"), outside.output());

        assertEquals(0, BootstrapProcess.run(shell(addresses + setup, null)).exit());
        assertEquals("0.0.0.0", Files.readString(bind).strip());
    }

    @Test
    void thePrimaryNodesHostNameKeepsOnlyTheAddressItsDaemonsListenOn(@TempDir Path folder) throws Exception {
        Path hosts = folder.resolve("hosts");
        Files.writeString(hosts, """
                127.0.0.1\tlocalhost
                172.17.0.4\tprimary.internal primary
                172.17.0.5\tprimary.internal.example
                """);
        String setup = EmrClusterStorage.HOSTS_SETUP.replace("/etc/hosts", hosts.toString())
                .replace("/tmp/floci-hosts", folder.resolve("rewritten").toString());

        ProcessBuilder builder = new ProcessBuilder("bash", "-c", setup);
        builder.environment().put("FLOCI_HDFS_HOST", "primary.internal");
        builder.environment().put("address", "172.20.3.7");
        BootstrapProcess.Result result = BootstrapProcess.run(builder);

        assertEquals(0, result.exit(), result.output());
        assertEquals("""
                127.0.0.1\tlocalhost
                172.17.0.5\tprimary.internal.example
                172.20.3.7 primary.internal
                """, Files.readString(hosts));
        assertFalse(Files.exists(folder.resolve("rewritten")));
    }

    // A node script's wait until condition holds, which ends the node if one of its daemons exits meanwhile.
    private static String waitUntil(String condition) {
        return "until " + condition + "; do [ \"$(jobs -rp | wc -l)\" = $n ] || exit 1; sleep 0.2; done; ";
    }

    // bash running script with FLOCI_HDFS_BIND at 0.0.0.0, and FLOCI_HDFS_SUBNET at subnet unless it is null.
    private static ProcessBuilder shell(String script, String subnet) {
        ProcessBuilder shell = new ProcessBuilder("bash", "-c", script);
        shell.environment().put("FLOCI_HDFS_BIND", "0.0.0.0");
        if (subnet != null) {
            shell.environment().put("FLOCI_HDFS_SUBNET", subnet);
        } else {
            shell.environment().remove("FLOCI_HDFS_SUBNET");
        }
        return shell;
    }

    // Docker says the cluster's network's subnet is subnet.
    private void clusterSubnet(String subnet) {
        InspectNetworkCmd inspect = mock(InspectNetworkCmd.class, RETURNS_SELF);
        when(docker.inspectNetworkCmd()).thenReturn(inspect);
        Network network = mock(Network.class, RETURNS_DEEP_STUBS);
        Network.Ipam.Config config = mock(Network.Ipam.Config.class);
        when(config.getSubnet()).thenReturn(subnet);
        when(network.getIpam().getConfig()).thenReturn(List.of(config));
        when(inspect.exec()).thenReturn(network);
    }

    @Test
    void aNodeOnItsClustersNetworkAloneStartsAgainOnItsData() {
        nodesStart(coreName, taskName);
        // An earlier Floci's, which it started on its cluster's network alone.
        Container alone = node(coreName, "running", IMAGE, CORE_HOST, true);
        ContainerNetworkSettings networks = mock(ContainerNetworkSettings.class);
        when(networks.getNetworks()).thenReturn(Map.of(hdfsName, new ContainerNetwork()));
        when(alone.getNetworkSettings()).thenReturn(networks);
        runningNodes(alone, node(taskName, "running", IMAGE, TASK_HOST, false));

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, () -> TWO_NODES,
                NOT_STOPPED);

        verify(lifecycle).removeIfExistsStrict(coreName);
        verify(spec).withName(coreName);
        verify(spec, never()).withName(taskName);
        verify(lifecycle, never()).removeVolume(coreName);
    }

    @Test
    void aNodeThatStopsBeforeItIsReadyStartsAgainOnceThenFailsTheStep() {
        nodesStart(coreName);
        when(lifecycle.probeContainer(coreName)).thenReturn(ContainerLiveness.NOT_RUNNING);

        IllegalStateException failed = assertThrows(IllegalStateException.class,
                () -> storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null,
                        () -> CORE_ONLY, NOT_STOPPED));

        assertEquals("A node of EMR cluster j-1 stopped before it was ready", failed.getMessage());
        verify(spec, times(2)).withName(coreName);
    }

    @Test
    void aClusterWithOnlyTaskNodesKeepsItsDataNodeAndNodeManagerOnThePrimaryNode() {
        nodesStart(taskName);

        SparkJobRunner.Storage started = storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network",
                null, () -> new ClusterStorage.Yarn(4096, 4).onNodes(List.of(TASK_NODE), 1, null), NOT_STOPPED);

        verify(spec, never()).withEnv(eq("FLOCI_NODE_WORKERS"), any());
        verify(spec, never()).withEnv(eq("FLOCI_NODE_CORE"), any());
        assertEquals(0, started.replication());
    }

    @Test
    void aPrimaryNodeThatWorksKeepsItsDataNodeAndNodeManagerBesideItsCoreNodes() {
        nodesStart(coreName, taskName);

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null,
                () -> TWO_NODES.withPrimaryWorking(true), NOT_STOPPED);

        verify(spec).withEnv("FLOCI_NODE_CORE", "1");
        verify(spec, never()).withEnv(eq("FLOCI_NODE_WORKERS"), any());
    }

    @Test
    void aResizeBeforeAStepHasStartedTheNodesStartsNone() {
        storage.resize("j-1", () -> TWO_NODES);

        verify(lifecycle, never()).createAndStart(any());
    }

    @Test
    void aNewNodeStartsOnAResizeFromWhatItsClusterSaysThen() {
        nodesStart(coreName, taskName);
        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, () -> CORE_ONLY,
                NOT_STOPPED);
        runningNodes(node(coreName, "running", IMAGE, CORE_HOST, true));

        storage.resize("j-1", () -> TWO_NODES);

        verify(spec).withName(taskName);
        verify(spec, times(1)).withName(coreName);
    }

    @Test
    void aFailedResizeIsLoggedAndLeavesTheClusterAsItIs() {
        nodesStart(coreName);
        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, () -> CORE_ONLY,
                NOT_STOPPED);
        when(docker.listContainersCmd()).thenThrow(new IllegalStateException("Docker went away"));

        assertDoesNotThrow(() -> storage.resize("j-1", () -> TWO_NODES));
    }

    @Test
    void aTaskNodeNoLongerWantedIsDecommissionedAndGoesWithItsData() throws IOException {
        nodesStart(coreName, taskName);
        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, () -> TWO_NODES,
                NOT_STOPPED);
        runningNodes(node(coreName, "running", IMAGE, CORE_HOST, true), node(taskName, "running", IMAGE, TASK_HOST, false));
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(docker, hdfsName, 0L, "", "");
        String taskLog = "application_1_0001/container_1_0001_01_000002/stdout";
        nodeLogs(taskName, Map.of(taskLog, "from task"));
        clearInvocations(lifecycle);

        storage.resize("j-1", () -> CORE_ONLY);

        // Told first: YARN lets a task node go alone, as it holds no HDFS.
        String told = commands.get(0).get(2);
        assertTrue(told.contains("printf '" + TASK_HOST + "\\n' > /tmp/floci-hdfs-conf/yarn.exclude.new"), told);
        assertTrue(told.contains("printf '' > /tmp/floci-hdfs-conf/dfs.exclude.new"), told);
        assertTrue(told.contains("yarn rmadmin -refreshNodes -g 3600 -server"), told);
        assertTrue(told.contains("hdfs dfsadmin -refreshNodes"), told);
        // A refresh that fails takes its list away, so the next round's differs and is read again.
        assertTrue(told.contains("-server || { rm -f /tmp/floci-hdfs-conf/yarn.exclude; exit 1; }"), told);
        assertTrue(told.contains("hdfs dfsadmin -refreshNodes || { rm -f /tmp/floci-hdfs-conf/dfs.exclude; exit 1; }"),
                told);
        String asked = commands.get(2).get(2);
        assertTrue(asked.contains("cluster/nodes?states=DECOMMISSIONED\" | grep -q '\"nodeHostName\":\"" + TASK_HOST), asked);
        assertFalse(asked.contains("Decommissioned"), asked);
        verify(docker).copyArchiveFromContainerCmd(taskName, "/mnt/yarn/logs/" + taskLog);
        verify(lifecycle).removeIfExistsStrict(taskName);
        verify(lifecycle).removeVolume(taskName);
        verify(lifecycle, never()).removeIfExistsStrict(coreName);
    }

    @Test
    void aCoreNodeGoesOnlyOnceHdfsHasMovedItsBlocksAndYarnHasLetItGo() {
        // Ten seconds on each reading, so the thread sees the NameNode's dead-node interval pass.
        AtomicLong clock = new AtomicLong();
        EmrClusterStorage ticking = new EmrClusterStorage(lifecycle, containerBuilder, awsEnv, roleCredentials,
                currentContainer, config, s3, Duration.ofSeconds(120),
                () -> clock.getAndAdd(Duration.ofSeconds(10).toNanos()), Runnable::run, Duration.ZERO);
        nodesStart(coreName, taskName);
        ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, () -> TWO_NODES,
                NOT_STOPPED);
        runningNodes(node(coreName, "running", IMAGE, CORE_HOST, true), node(taskName, "running", IMAGE, TASK_HOST, false));
        // HDFS told; told again and asked, not yet done; told again and asked, done; YARN told and asked, done; told
        // while the NameNode has the node live, then not.
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(docker, hdfsName,
                List.of(0L, 0L, 1L, 0L, 0L, 0L, 0L), "", "");
        clearInvocations(lifecycle);

        ticking.resize("j-1", () -> new ClusterStorage.Yarn(4096, 4).onNodes(List.of(TASK_NODE), 1, null));

        String excluded = "printf '" + CORE_HOST + "\\n' > /tmp/floci-hdfs-conf/dfs.exclude.new";
        String told = commands.get(0).get(2);
        assertTrue(told.contains(excluded), told);
        assertTrue(told.contains("printf '' > /tmp/floci-hdfs-conf/yarn.exclude.new"), told);
        String hdfsAsked = commands.get(2).get(2);
        assertTrue(hdfsAsked.contains("grep -Eq '" + CORE_HOST + ":9866[^}]*Decommissioned'"), hdfsAsked);
        String yarnTold = commands.get(5).get(2);
        assertTrue(yarnTold.contains("printf '" + CORE_HOST + "\\n' > /tmp/floci-hdfs-conf/yarn.exclude.new"),
                yarnTold);
        String yarnAsked = commands.get(6).get(2);
        assertTrue(yarnAsked.contains("DECOMMISSIONED\" | grep -q '\"nodeHostName\":\"" + CORE_HOST), yarnAsked);
        assertEquals(2, commands.stream().filter(command -> command.get(2).contains("Decommissioned'")).count());
        assertEquals(1, commands.stream().filter(command -> command.get(2).contains("DECOMMISSIONED\"")).count());
        String gone = commands.get(7).get(2);
        assertTrue(gone.contains(excluded), gone);
        String dead = commands.get(commands.size() - 1).get(2);
        assertTrue(dead.contains("printf '' > /tmp/floci-hdfs-conf/dfs.exclude.new"), dead);
        verify(lifecycle).removeIfExistsStrict(coreName);
        verify(lifecycle).removeVolume(coreName);
    }

    @Test
    void aNodeThatStoppedWhileItLeftGoesWithoutWaiting() {
        nodesStart(coreName, taskName);
        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, () -> TWO_NODES,
                NOT_STOPPED);
        runningNodes(node(coreName, "running", IMAGE, CORE_HOST, true), node(taskName, "running", IMAGE, TASK_HOST, false));
        ContainerExecStubs.completeEveryExec(docker, hdfsName, 1L, "", "");
        when(lifecycle.probeContainer(taskName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        clearInvocations(lifecycle);

        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> storage.resize("j-1", () -> CORE_ONLY));

        verify(lifecycle).removeIfExistsStrict(taskName);
    }

    @Test
    void aNodeNotDecommissionedInTimeGoesAnyway() {
        AtomicLong clock = new AtomicLong();
        EmrClusterStorage ticking = new EmrClusterStorage(lifecycle, containerBuilder, awsEnv, roleCredentials,
                currentContainer, config, s3, Duration.ofSeconds(120),
                () -> clock.getAndAdd(Duration.ofHours(2).toNanos()), Runnable::run, Duration.ZERO);
        nodesStart(coreName, taskName);
        ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, () -> TWO_NODES,
                NOT_STOPPED);
        runningNodes(node(coreName, "running", IMAGE, CORE_HOST, true), node(taskName, "running", IMAGE, TASK_HOST, false));
        ContainerExecStubs.completeEveryExec(docker, hdfsName, 1L, "", "");
        clearInvocations(lifecycle);

        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> ticking.resize("j-1", () -> CORE_ONLY));

        verify(lifecycle).removeIfExistsStrict(taskName);
    }

    @Test
    void aNodeALaterResizeLetsGoHasTheWholeTimeToo() {
        // A minute on each reading, so the rounds go by.
        AtomicLong clock = new AtomicLong();
        EmrClusterStorage ticking = new EmrClusterStorage(lifecycle, containerBuilder, awsEnv, roleCredentials,
                currentContainer, config, s3, Duration.ofSeconds(120),
                () -> clock.getAndAdd(Duration.ofMinutes(1).toNanos()), Runnable::run, Duration.ZERO);
        nodesStart(coreName, taskName);
        ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, () -> TWO_NODES,
                NOT_STOPPED);
        runningNodes(node(coreName, "running", IMAGE, CORE_HOST, true), node(taskName, "running", IMAGE, TASK_HOST, false));
        // Neither HDFS nor YARN lets a node go, so each goes when its time is up.
        ContainerExecStubs.completeEveryExec(docker, hdfsName, 1L, "", "");
        AtomicLong coreLetGo = new AtomicLong();
        AtomicBoolean shrunk = new AtomicBoolean();
        when(lifecycle.probeContainer(taskName)).thenAnswer(asked -> {
            // Fifty-nine minutes into the task node's decommissioning, a resize lets the core node go too.
            if (shrunk.compareAndSet(false, true)) {
                clock.addAndGet(Duration.ofMinutes(59).toNanos());
                coreLetGo.set(clock.get());
                ticking.resize("j-1", () -> new ClusterStorage.Yarn(4096, 4).onNodes(List.of(), 1, null));
            }
            return ContainerLiveness.RUNNING;
        });
        AtomicLong coreGone = new AtomicLong();
        doAnswer(removing -> {
            coreGone.set(clock.get());
            return null;
        }).when(lifecycle).removeIfExistsStrict(coreName);

        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> ticking.resize("j-1", () -> CORE_ONLY));

        assertTrue(coreGone.get() - coreLetGo.get() >= Duration.ofHours(1).toNanos(),
                "gone " + Duration.ofNanos(coreGone.get() - coreLetGo.get()) + " after it was let go");
    }

    @Test
    void aNodeDockerCannotTellTheStateOfIsAskedAgainRatherThanTakenAsGone() {
        AtomicLong clock = new AtomicLong();
        EmrClusterStorage ticking = new EmrClusterStorage(lifecycle, containerBuilder, awsEnv, roleCredentials,
                currentContainer, config, s3, Duration.ofSeconds(120),
                () -> clock.getAndAdd(Duration.ofMinutes(30).toNanos()), Runnable::run, Duration.ZERO);
        nodesStart(coreName, taskName);
        ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, () -> TWO_NODES,
                NOT_STOPPED);
        runningNodes(node(coreName, "running", IMAGE, CORE_HOST, true), node(taskName, "running", IMAGE, TASK_HOST, false));
        ContainerExecStubs.completeEveryExec(docker, hdfsName, 1L, "", "");
        when(lifecycle.probeContainer(taskName)).thenReturn(ContainerLiveness.UNKNOWN);
        AtomicLong taskGone = new AtomicLong();
        doAnswer(removing -> {
            taskGone.set(clock.get());
            return null;
        }).when(lifecycle).removeIfExistsStrict(taskName);
        long letGo = clock.get();

        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> ticking.resize("j-1", () -> CORE_ONLY));

        // Not on the first round, as a stopped node would: only once its time was up.
        assertTrue(taskGone.get() - letGo > Duration.ofHours(1).toNanos(),
                "gone " + Duration.ofNanos(taskGone.get() - letGo) + " after it was let go");
    }

    @Test
    void aCoreNodeThatStopsBeforeHdfsMovedItsBlocksStartsAgainOnItsData() {
        AtomicLong clock = new AtomicLong();
        EmrClusterStorage ticking = new EmrClusterStorage(lifecycle, containerBuilder, awsEnv, roleCredentials,
                currentContainer, config, s3, Duration.ofSeconds(120),
                () -> clock.getAndAdd(Duration.ofMinutes(30).toNanos()), Runnable::run, Duration.ZERO);
        nodesStart(coreName, taskName);
        ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, () -> TWO_NODES,
                NOT_STOPPED);
        runningNodes(node(coreName, "running", IMAGE, CORE_HOST, true), node(taskName, "running", IMAGE, TASK_HOST, false));
        ContainerExecStubs.completeEveryExec(docker, hdfsName, 1L, "", "");
        // It stops before HDFS has moved its blocks, and runs once started again.
        when(lifecycle.probeContainer(coreName)).thenReturn(ContainerLiveness.NOT_RUNNING, ContainerLiveness.RUNNING);
        clearInvocations(spec, lifecycle);

        assertTimeoutPreemptively(Duration.ofSeconds(20),
                () -> ticking.resize("j-1", () -> new ClusterStorage.Yarn(4096, 4).onNodes(List.of(TASK_NODE), 1, null)));

        verify(spec).withName(coreName);
        verify(spec).withNamedVolume(coreName, "/mnt");
        // Its data goes only after that, here once its time was up.
        InOrder order = inOrder(lifecycle);
        order.verify(lifecycle).createAndStart(any());
        order.verify(lifecycle).removeVolume(coreName);
    }

    @Test
    void aCoreNodeThatStopsWhileItLeavesStartsAgainWithTheRegionServerItRan() {
        AtomicLong clock = new AtomicLong();
        EmrClusterStorage ticking = new EmrClusterStorage(lifecycle, containerBuilder, awsEnv, roleCredentials,
                currentContainer, config, s3, Duration.ofSeconds(120),
                () -> clock.getAndAdd(Duration.ofMinutes(30).toNanos()), Runnable::run, Duration.ZERO);
        nodesStart(coreName, taskName);
        ClusterStorage.Hbase own = new ClusterStorage.Hbase(Map.of("hbase.regionserver.handler.count", "90"),
                Map.of(), Map.of(), Map.of());
        ClusterStorage.Yarn withHbase = TWO_NODES.withHbase(new ClusterStorage.Hbase(
                Map.of("hbase.regionserver.handler.count", "60"), Map.of(), Map.of(), Map.of()));
        ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null,
                () -> withHbase.onNodes(List.of(new ClusterStorage.Node("1-1", CORE_HOST, true, null, own, null),
                        TASK_NODE), 1, null), NOT_STOPPED);
        runningNodes(node(coreName, "running", IMAGE, CORE_HOST, true),
                node(taskName, "running", IMAGE, TASK_HOST, false));
        ContainerExecStubs.completeEveryExec(docker, hdfsName, 1L, "", "");
        when(lifecycle.probeContainer(coreName)).thenReturn(ContainerLiveness.NOT_RUNNING, ContainerLiveness.RUNNING);
        clearInvocations(spec, lifecycle);

        assertTimeoutPreemptively(Duration.ofSeconds(20),
                () -> ticking.resize("j-1", () -> withHbase.onNodes(List.of(TASK_NODE), 1, null)));

        // With what its group gave it, as it ran before it left.
        verify(spec).withName(coreName);
        verify(spec).withEnv(EmrHbase.SITE_VARIABLE, EmrHbase.siteLines(EmrHbase.daemonSite(EmrHbase.site(own.site(),
                HOST, EmrHbase.ZOOKEEPER_PORT, 1, null, false), CORE_HOST)));
    }

    @Test
    void aCoreNodeThatStopsWhileItLeavesStartsAgainFromTheImageItRan() {
        AtomicLong clock = new AtomicLong();
        EmrClusterStorage ticking = new EmrClusterStorage(lifecycle, containerBuilder, awsEnv, roleCredentials,
                currentContainer, config, s3, Duration.ofSeconds(120),
                () -> clock.getAndAdd(Duration.ofMinutes(30).toNanos()), Runnable::run, Duration.ZERO);
        nodesStart(coreName, taskName);
        ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, () -> TWO_NODES,
                NOT_STOPPED);
        // It ran from the image its own bootstrap left.
        runningNodes(node(coreName, "running", "sha256:core-node", CORE_HOST, true),
                node(taskName, "running", IMAGE, TASK_HOST, false));
        when(containerBuilder.newContainer("sha256:core-node")).thenReturn(spec);
        ContainerExecStubs.completeEveryExec(docker, hdfsName, 1L, "", "");
        when(lifecycle.probeContainer(coreName)).thenReturn(ContainerLiveness.NOT_RUNNING, ContainerLiveness.RUNNING);
        clearInvocations(spec, lifecycle, containerBuilder);
        ClusterStorage.Yarn taskOnly = new ClusterStorage.Yarn(4096, 4).onNodes(List.of(TASK_NODE), 1, null);

        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> ticking.resize("j-1", () -> taskOnly));

        verify(containerBuilder).newContainer("sha256:core-node");
        verify(spec).withName(coreName);
    }

    @Test
    void aRoundThatFailsIsTriedAgainOnTheNext() {
        nodesStart(coreName, taskName);
        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, () -> TWO_NODES,
                NOT_STOPPED);
        runningNodes(node(coreName, "running", IMAGE, CORE_HOST, true), node(taskName, "running", IMAGE, TASK_HOST, false));
        ContainerExecStubs.completeEveryExec(docker, hdfsName, 0L, "", "");
        when(lifecycle.probeContainer(taskName)).thenThrow(new IllegalStateException("Docker went away"))
                .thenReturn(ContainerLiveness.NOT_RUNNING);
        clearInvocations(lifecycle);

        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> storage.resize("j-1", () -> CORE_ONLY));

        verify(lifecycle).removeIfExistsStrict(taskName);
        verify(lifecycle).removeVolume(taskName);
    }

    @Test
    void aNodeWhoseDataDockerKeepsStaysToBeRemovedOnTheNextRound() {
        nodesStart(coreName, taskName);
        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, () -> TWO_NODES,
                NOT_STOPPED);
        runningNodes(node(coreName, "running", IMAGE, CORE_HOST, true), node(taskName, "running", IMAGE, TASK_HOST, false));
        ContainerExecStubs.completeEveryExec(docker, hdfsName, 0L, "", "");
        when(lifecycle.probeContainer(taskName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        when(lifecycle.removeVolume(taskName)).thenReturn(false, true);
        clearInvocations(lifecycle);

        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> storage.resize("j-1", () -> CORE_ONLY));

        verify(lifecycle, times(2)).removeVolume(taskName);
        // Its logs are read once, while its container is there.
        verify(docker, times(1)).copyArchiveFromContainerCmd(taskName, "/mnt/yarn/logs");
    }

    @Test
    void aCoreNodeAShutdownCutOffWhileItLeftStartsAgainOnItsDataToBeDecommissioned() {
        List<Runnable> queued = new ArrayList<>();
        EmrClusterStorage queuing = queuingDecommissions(queued);
        nodesStart(coreName, taskName);
        // Its container went with the shutdown, and only its volume says it was a core node.
        nodeVolumes(nodeVolume(coreName, CORE_HOST, true));
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(docker, hdfsName, 0L, "", "");

        queuing.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null,
                () -> new ClusterStorage.Yarn(4096, 4).onNodes(List.of(TASK_NODE), 1, null), NOT_STOPPED);

        verify(spec).withName(coreName);
        verify(spec).withNamedVolume(coreName, "/mnt");
        verify(lifecycle, never()).removeVolume(coreName);
        String told = commands.get(0).get(2);
        assertTrue(told.contains("printf '" + CORE_HOST + "\\n' > /tmp/floci-hdfs-conf/dfs.exclude.new"), told);
        assertEquals(1, queued.size());
    }

    @Test
    void aTaskNodesDataAShutdownLeftGoesAsItHoldsNoBlocks() {
        nodesStart(coreName);
        nodeVolumes(nodeVolume(taskName, TASK_HOST, false));

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, () -> CORE_ONLY,
                NOT_STOPPED);

        verify(lifecycle).removeVolume(taskName);
        verify(spec, never()).withName(taskName);
    }

    @Test
    void aNodeWhoseStartATeardownPassedGoes() {
        nodesStart(coreName);
        AtomicLong starts = new AtomicLong();
        when(lifecycle.createAndStart(any())).thenAnswer(starting -> {
            // The second is the core node's, and a shutdown sweeps while Docker creates it.
            if (starts.incrementAndGet() == 2) {
                storage.stopManagedContainers();
            }
            return new ContainerLifecycleManager.ContainerInfo("c-1", Map.of());
        });

        assertThrows(ClusterStorage.Stopped.class, () -> storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE,
                "floci-network", null, () -> CORE_ONLY, NOT_STOPPED));

        // Before it was created, by the sweep, and once it was.
        verify(lifecycle, times(3)).removeIfExistsStrict(coreName);
    }

    @Test
    void aNodeWantedAgainWhileItLeavesCarriesOn() {
        List<Runnable> queued = new ArrayList<>();
        EmrClusterStorage queuing = queuingDecommissions(queued);
        nodesStart(coreName, taskName);
        queuing.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, () -> TWO_NODES,
                NOT_STOPPED);
        runningNodes(node(coreName, "running", IMAGE, CORE_HOST, true), node(taskName, "running", IMAGE, TASK_HOST, false));
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(docker, hdfsName, 0L, "", "");
        queuing.resize("j-1", () -> CORE_ONLY);
        assertEquals(1, queued.size());
        clearInvocations(lifecycle);

        queuing.resize("j-1", () -> TWO_NODES);
        queued.get(0).run();

        assertTrue(commands.get(1).get(2).contains("printf '' > /tmp/floci-hdfs-conf/yarn.exclude.new"),
                commands.get(1).get(2));
        verify(lifecycle, never()).removeIfExistsStrict(taskName);
        verify(lifecycle, never()).removeVolume(taskName);
    }

    @Test
    void aWaitForTheNodesGoneEndsOnceTheNodesAResizeNoLongerWantsHaveGone() throws InterruptedException {
        List<Runnable> queued = new ArrayList<>();
        EmrClusterStorage queuing = queuingDecommissions(queued, Duration.ofMillis(10));
        nodesStart(coreName, taskName);
        queuing.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, () -> TWO_NODES,
                NOT_STOPPED);
        runningNodes(node(coreName, "running", IMAGE, CORE_HOST, true),
                node(taskName, "running", IMAGE, TASK_HOST, false));
        ContainerExecStubs.completeEveryExec(docker, hdfsName, 0L, "", "");
        clearInvocations(lifecycle);
        queuing.resize("j-1", () -> CORE_ONLY);
        Thread waiting = Thread.ofPlatform().daemon().start(() -> queuing.awaitNodesGone("j-1"));
        // Still waiting while the task node is decommissioned.
        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
            while (waiting.getState() != Thread.State.TIMED_WAITING) {
                Thread.onSpinWait();
            }
        });

        queued.get(0).run();

        assertTrue(waiting.join(Duration.ofSeconds(20)));
        verify(lifecycle).removeIfExistsStrict(taskName);
    }

    @Test
    void aWaitForTheNodesGoneEndsAtOnceForANodeWantedAgainOrAClusterThatHasEnded() {
        List<Runnable> queued = new ArrayList<>();
        EmrClusterStorage queuing = queuingDecommissions(queued);
        nodesStart(coreName, taskName);
        queuing.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, () -> TWO_NODES,
                NOT_STOPPED);
        runningNodes(node(coreName, "running", IMAGE, CORE_HOST, true),
                node(taskName, "running", IMAGE, TASK_HOST, false));
        ContainerExecStubs.completeEveryExec(docker, hdfsName, 0L, "", "");
        queuing.resize("j-1", () -> CORE_ONLY);
        queuing.resize("j-1", () -> TWO_NODES);

        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> queuing.awaitNodesGone("j-1"));

        queuing.resize("j-1", () -> CORE_ONLY);
        queuing.remove("j-1");

        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> queuing.awaitNodesGone("j-1"));
        assertEquals(1, queued.size());
    }

    @Test
    void aResizeSaysWhetherTheNodesFollowedIt() {
        // No step of this process has started the cluster's nodes, as after a restart: there are none to bring.
        assertTrue(storage.resize("j-1", () -> TWO_NODES));
        verify(lifecycle, never()).createAndStart(any());

        nodesStart(coreName, taskName);
        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, () -> CORE_ONLY,
                NOT_STOPPED);
        runningNodes(node(coreName, "running", IMAGE, CORE_HOST, true));
        when(lifecycle.createAndStart(any())).thenThrow(new RuntimeException("refused"));

        assertFalse(storage.resize("j-1", () -> TWO_NODES));
    }

    /**
     * What the nodes running the NodeManagers use is what Docker counts of each, as docker stats shows it, added up:
     * its memory less its inactive page cache, under cgroup v2 and v1, and its CPU time over the machine's, times the
     * machine's CPUs. A node that stopped since it was listed, refused or with an empty sample, is not counted.
     */
    @Test
    void theNodesInUseAddUpWhatDockerCountsOfEachNodeStillRunning() {
        Map<String, List<Statistics>> samples = Map.of(
                // 3 GB in use with 1 GB inactive under cgroup v2, and two of the machine's 16 CPUs busy.
                "node-1", List.of(stats(1_000_000_000L, 100_000_000_000L, "inactive_file", 3, 1),
                        stats(3_000_000_000L, 116_000_000_000L, "inactive_file", 3, 1)),
                // 1.5 GB in use with 0.5 GB inactive under cgroup v1, and half a CPU busy.
                "node-2", List.of(stats(0, 100_000_000_000L, "total_inactive_file", 1.5, 0.5),
                        stats(500_000_000L, 116_000_000_000L, "total_inactive_file", 1.5, 0.5)),
                "node-stopped", List.of(stopped()));

        ClusterStorage.NodesInUse inUse = EmrClusterStorage.nodesInUse(
                List.of("node-1", "node-2", "node-stopped", "node-removed"), samples,
                Set.of("node-1", "node-2")::contains);

        assertEquals(new ClusterStorage.NodesInUse(2, 3072, 2.5), inUse);
    }

    /**
     * A node still running whose second sample, or any, did not come in time leaves what they use unknown rather than
     * left out of it, and so does a cluster none of whose nodes runs.
     */
    @Test
    void aNodeStillRunningWithTooFewSamplesOrNoNodeLeavesWhatTheyUseUnknown() {
        Map<String, List<Statistics>> samples = Map.of(
                "node-1", List.of(stats(1_000_000_000L, 100_000_000_000L, "inactive_file", 3, 1),
                        stats(3_000_000_000L, 116_000_000_000L, "inactive_file", 3, 1)),
                "node-2", List.of(stats(0, 100_000_000_000L, "inactive_file", 1, 0)));

        assertNull(EmrClusterStorage.nodesInUse(List.of("node-1", "node-2"), samples, node -> true));
        assertNull(EmrClusterStorage.nodesInUse(List.of("node-1", "node-silent"), samples, node -> true));
        assertNull(EmrClusterStorage.nodesInUse(List.of("node-stopped"), Map.of("node-stopped", List.of(stopped())),
                node -> false));
    }

    /** The nodes running NodeManagers are the core and task nodes running, and the primary node too where it works. */
    @Test
    void theNodesRunningNodeManagersAreTheRunningNodesAndAWorkingPrimary() {
        runningNodes(node(coreName, "running", IMAGE, CORE_HOST, true),
                node(taskName, "exited", IMAGE, TASK_HOST, false));
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.RUNNING);

        assertEquals(List.of(coreName, hdfsName), storage.nodeManagerNames("j-1", true));
        assertEquals(List.of(coreName), storage.nodeManagerNames("j-1", false));
    }

    // A running container's stats sample, its memory in GB, with what is inactive under the key cgroup counts it as.
    private static Statistics stats(long cpu, long machine, String inactiveKey, double memoryGb, double inactiveGb) {
        return statistics(("{\"cpu_stats\":{\"cpu_usage\":{\"total_usage\":%d},\"system_cpu_usage\":%d,"
                + "\"online_cpus\":16},\"memory_stats\":{\"usage\":%d,\"stats\":{\"%s\":%d}}}")
                .formatted(cpu, machine, gigabytes(memoryGb), inactiveKey, gigabytes(inactiveGb)));
    }

    // A stopped container's stats sample, which Docker sends with no CPU or memory.
    private static Statistics stopped() {
        return statistics("{\"cpu_stats\":{\"cpu_usage\":{\"total_usage\":0}},\"memory_stats\":{}}");
    }

    private static long gigabytes(double gigabytes) {
        return (long) (gigabytes * 1024 * 1024 * 1024);
    }

    private static Statistics statistics(String json) {
        return JacksonConfig.jsonMapperBuilder().build().readValue(json, Statistics.class);
    }

    @Test
    void oneThreadDecommissionsACluster() {
        List<Runnable> queued = new ArrayList<>();
        EmrClusterStorage queuing = queuingDecommissions(queued);
        nodesStart(coreName, taskName);
        queuing.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, () -> TWO_NODES,
                NOT_STOPPED);
        runningNodes(node(coreName, "running", IMAGE, CORE_HOST, true), node(taskName, "running", IMAGE, TASK_HOST, false));
        ContainerExecStubs.completeEveryExec(docker, hdfsName, 0L, "", "");

        queuing.resize("j-1", () -> CORE_ONLY);
        queuing.resize("j-1", () -> new ClusterStorage.Yarn(4096, 4).onNodes(List.of(), 1, null));

        assertEquals(1, queued.size());
    }

    @Test
    void aClusterThatEndsWhileANodeLeavesEndsItsDecommissioning() {
        List<Runnable> queued = new ArrayList<>();
        EmrClusterStorage queuing = queuingDecommissions(queued);
        nodesStart(coreName, taskName);
        queuing.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, () -> TWO_NODES,
                NOT_STOPPED);
        runningNodes(node(coreName, "running", IMAGE, CORE_HOST, true), node(taskName, "running", IMAGE, TASK_HOST, false));
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(docker, hdfsName, 0L, "", "");
        queuing.resize("j-1", () -> CORE_ONLY);
        int told = commands.size();

        queuing.remove("j-1");
        queued.get(0).run();

        assertEquals(told, commands.size());
    }

    @Test
    void aClustersEndRemovesItsNodesAndTheirDataBeforeItsNetwork() {
        when(lifecycle.removeNetwork(any())).thenReturn(true);
        when(lifecycle.removeVolume(any())).thenReturn(true);
        runningNodes(node(coreName, "running", IMAGE, CORE_HOST, true), node(taskName, "running", IMAGE, TASK_HOST, false));

        assertTrue(storage.remove("j-1"));

        InOrder order = inOrder(lifecycle);
        order.verify(lifecycle).removeIfExistsStrict(coreName);
        order.verify(lifecycle).removeVolume(coreName);
        order.verify(lifecycle).removeIfExistsStrict(taskName);
        order.verify(lifecycle).removeVolume(taskName);
        order.verify(lifecycle).removeIfExistsStrict(hdfsName);
        order.verify(lifecycle).removeNetwork(hdfsName);
        verify(lifecycle).removeVolume(storage.volumes("j-1").metricsCollector());
    }

    @Test
    void whatKeepsAClusterBusyIsReadOnItsReadyPrimaryNode() {
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.RUNNING);
        List<List<String>> looks = ContainerExecStubs.completeEveryExec(docker, hdfsName, 0L, String.join("\n",
                "yarn={\"clusterMetrics\":{\"appsSubmitted\":5,\"appsPending\":1,\"appsRunning\":2}}",
                "hdfs={\"beans\":[{\"name\":\"Hadoop:service=NameNode,name=FSNamesystem\","
                        + "\"CapacityTotal\":1000,\"CapacityUsed\":150}]}",
                "now=1767225630", "isbusy=1767225600", ""), "");

        assertEquals(new ClusterStorage.OnClusterWork(3, 0.15, Duration.ofSeconds(30)), storage.onClusterWork("j-1"));
        String script = looks.getFirst().get(2);
        assertTrue(script.startsWith("test -f /tmp/floci-hdfs-ready || exit 3; "), script);
        // Each daemon the node runs, asked where it runs it, YARN's over HTTPS where it serves it; one that does not
        // answer fails the look.
        assertTrue(script.contains("if [ -n \"$FLOCI_YARN_MEMORY_MB\" ]; then yarn=$(curl -sfk -m 5"
                + " \"http${FLOCI_YARN_HTTPS:+s}://"), script);
        assertTrue(script.contains(":8088/ws/v1/cluster/metrics\") || exit 4; fi"), script);
        assertTrue(script.contains("if [ -z \"$FLOCI_NO_HDFS\" ]; then hdfs=$(curl -sf -m 5 \"http://"), script);
        assertTrue(script.contains(":9870/jmx?qry=Hadoop:service=NameNode,name=FSNamesystem\") || exit 5; fi"),
                script);
        // The isbusy file's time by the node's own clock.
        assertTrue(script.contains("\"$(date +%s)\" \"$(stat -c %Y /emr/metricscollector/isbusy 2>/dev/null)\""),
                script);
    }

    @Test
    void aPrimaryNodeNotRunningOrNotReadyHasNothingKeepingItsClusterBusy() {
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        assertEquals(ClusterStorage.OnClusterWork.NONE, storage.onClusterWork("j-1"));
        verify(docker, never()).execCreateCmd(anyString());

        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.RUNNING);
        ContainerExecStubs.completeEveryExec(docker, hdfsName, 3L, "", "");
        assertEquals(ClusterStorage.OnClusterWork.NONE, storage.onClusterWork("j-1"));
    }

    /**
     * What runs on a primary node whose daemons do not answer, or that Docker cannot tell the state of, is not known,
     * rather than nothing; unless the node stopped while it was asked.
     */
    @Test
    void whatRunsOnANodeThatCannotSayIsNotKnownUnlessTheNodeStopped() {
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.RUNNING);
        ContainerExecStubs.completeEveryExec(docker, hdfsName, 4L, "", "curl: (7) Failed to connect");
        IllegalStateException unanswered = assertThrows(IllegalStateException.class,
                () -> storage.onClusterWork("j-1"));
        assertTrue(unanswered.getMessage().contains("Failed to connect"), unanswered.getMessage());

        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.RUNNING, ContainerLiveness.NOT_RUNNING);
        assertEquals(ClusterStorage.OnClusterWork.NONE, storage.onClusterWork("j-1"));

        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.UNKNOWN);
        assertThrows(IllegalStateException.class, () -> storage.onClusterWork("j-1"));
    }

    @Test
    void whatYarnAsksOfAClusterIsReadOnItsReadyPrimaryNode() {
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.RUNNING);
        List<List<String>> reads = ContainerExecStubs.completeEveryExec(docker, hdfsName, 0L, String.join("\n",
                "yarn={\"clusterMetrics\":{\"appsPending\":1,\"appsRunning\":2,\"containersPending\":3,"
                        + "\"pendingMB\":6144,\"totalMB\":8192,\"activeNodes\":2}}", ""), "");

        assertEquals(new ClusterStorage.YarnDemand(1, 2, 3, 6144, 8192, 2), storage.yarnDemand("j-1"));
        String script = reads.getFirst().get(2);
        assertTrue(script.startsWith("test -f /tmp/floci-hdfs-ready || exit 3; "), script);
        assertTrue(script.contains(":8088/ws/v1/cluster/metrics\") || exit 4; fi"), script);
        // Only YARN is asked.
        assertFalse(script.contains("hdfs="), script);

        ContainerExecStubs.completeEveryExec(docker, hdfsName, 3L, "", "");
        assertNull(storage.yarnDemand("j-1"));
        ContainerExecStubs.completeEveryExec(docker, hdfsName, 4L, "", "curl: (7) Failed to connect");
        assertThrows(IllegalStateException.class, () -> storage.yarnDemand("j-1"));
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        assertNull(storage.yarnDemand("j-1"));
    }

    @Test
    void aNodeWithoutYarnAsksForNothingAndCannotSayWhenItsResourceManagerDoesNot() {
        assertEquals(ClusterStorage.YarnDemand.NONE, EmrClusterStorage.readYarnDemand("yarn=\n"));
        assertEquals(new ClusterStorage.YarnDemand(0, 1, 0, 0, 0, 0),
                EmrClusterStorage.readYarnDemand("yarn={\"clusterMetrics\":{\"appsRunning\":1}}\n"));
        assertThrows(IllegalStateException.class,
                () -> EmrClusterStorage.readYarnDemand("yarn={\"RemoteException\":{}}\n"));
    }

    @Test
    void whatThePrimaryNodeLeavesOutCountsAsNoneAndWhatItCannotSayThrows() {
        assertEquals(ClusterStorage.OnClusterWork.NONE,
                EmrClusterStorage.readOnClusterWork("yarn=\nhdfs=\nnow=1767225630\nisbusy=\n"));
        assertEquals(new ClusterStorage.OnClusterWork(1, 0, null),
                EmrClusterStorage.readOnClusterWork("yarn={\"clusterMetrics\":{\"appsRunning\":1}}\n"));
        // A touch the node's clock puts ahead of it is a touch just now.
        assertEquals(new ClusterStorage.OnClusterWork(0, 0, Duration.ZERO),
                EmrClusterStorage.readOnClusterWork("now=1767225600\nisbusy=1767225605\n"));
        assertThrows(RuntimeException.class, () -> EmrClusterStorage.readOnClusterWork("yarn=<html>\n"));
        assertThrows(IllegalStateException.class,
                () -> EmrClusterStorage.readOnClusterWork("yarn={\"RemoteException\":{}}\n"));
        assertThrows(IllegalStateException.class,
                () -> EmrClusterStorage.readOnClusterWork("hdfs={\"beans\":[]}\n"));
    }

    @Test
    void thePrimaryNodesMetricsAreReadAsItsRestApisGiveThem() {
        ClusterStorage.OnClusterMetrics read = EmrClusterStorage.readOnClusterMetrics(String.join("\n",
                "yarn={\"clusterMetrics\":{\"appsRunning\":1,\"totalMB\":4096}}",
                "submitted={\"apps\":{\"app\":[{\"id\":\"application_1_0002\",\"state\":\"RUNNING\"}]}}",
                "ended={\"apps\":{\"app\":[{\"id\":\"application_1_0001\",\"state\":\"FINISHED\"},"
                        + "{\"id\":\"application_1_0000\",\"state\":\"KILLED\"}]}}",
                "jobs={\"jobs\":{\"job\":[{\"id\":\"job_1_0001\",\"finishTime\":1796568485541}]}}",
                "hdfs={  \"beans\" : [ {    \"name\" : \"Hadoop:service=NameNode,name=FSNamesystem\","
                        + "    \"MissingBlocks\" : 0  } ]}",
                "counters={\"jobCounters\":{\"id\":\"job_1_0001\",\"counterGroup\":[]}}", ""));

        assertEquals(4096, read.yarn().path("totalMB").asInt());
        assertEquals(List.of("application_1_0002"), read.submitted().stream().map(app -> app.path("id").asString())
                .toList());
        assertEquals(List.of("FINISHED", "KILLED"), read.ended().stream().map(app -> app.path("state").asString())
                .toList());
        assertEquals(List.of("job_1_0001"), read.jobCounters().stream().map(job -> job.path("id").asString())
                .toList());
        assertEquals(0, read.hdfs().path("MissingBlocks").asInt());
    }

    @Test
    void aNodeWithoutYarnOrHdfsSaysNoneOfThemAndWhatCannotBeReadThrows() {
        ClusterStorage.OnClusterMetrics hdfsOnly = EmrClusterStorage.readOnClusterMetrics(
                "yarn=\nsubmitted=\nended=\njobs=\nhdfs={\"beans\":[{\"MissingBlocks\":0}]}\n");
        assertNull(hdfsOnly.yarn());
        assertEquals(List.of(), hdfsOnly.submitted());
        assertEquals(List.of(), hdfsOnly.jobCounters());
        // An empty window lists no applications: {"apps":{}}.
        ClusterStorage.OnClusterMetrics none = EmrClusterStorage.readOnClusterMetrics(
                "yarn={\"clusterMetrics\":{}}\nsubmitted={\"apps\":{}}\nended={\"apps\":{}}\njobs={\"jobs\":{}}\n");
        assertEquals(List.of(), none.ended());
        assertNull(none.hdfs());
        assertThrows(IllegalStateException.class, () -> EmrClusterStorage.readOnClusterMetrics(
                "yarn={\"clusterMetrics\":{}}\nended={\"RemoteException\":{}}\n"));
        assertThrows(IllegalStateException.class, () -> EmrClusterStorage.readOnClusterMetrics(
                "yarn={\"clusterMetrics\":{}}\ncounters={\"RemoteException\":{}}\n"));
        assertThrows(IllegalStateException.class,
                () -> EmrClusterStorage.readOnClusterMetrics("hdfs={\"beans\":[]}\n"));
    }

    /** Counters the node could not all read leave the jobs' counters unknown, and the rest read as given. */
    @Test
    void jobCountersTheNodeMissedAreNotKnown() {
        ClusterStorage.OnClusterMetrics read = EmrClusterStorage.readOnClusterMetrics(String.join("\n",
                "yarn={\"clusterMetrics\":{\"totalMB\":4096}}", "submitted={\"apps\":{}}", "ended={\"apps\":{}}",
                "jobs={\"jobs\":{\"job\":[{\"id\":\"job_1_0001\"},{\"id\":\"job_1_0002\"}]}}",
                "hdfs={\"beans\":[{\"MissingBlocks\":0}]}",
                "counters={\"jobCounters\":{\"id\":\"job_1_0001\",\"counterGroup\":[]}}", "missed=counters", ""));

        assertNull(read.jobCounters());
        assertEquals(4096, read.yarn().path("totalMB").asInt());
        assertEquals(0, read.hdfs().path("MissingBlocks").asInt());
    }

    /**
     * A node not running, or not ready, gives no metrics, as EMR reports none of a cluster it cannot reach; one whose
     * daemons do not answer throws.
     */
    @Test
    void aPrimaryNodeNotUpGivesNoMetricsAndOneNotAnsweringThrows() {
        Instant from = Instant.parse("2026-12-06T15:00:00Z");
        Instant to = Instant.parse("2026-12-06T15:05:00Z");
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        assertNull(storage.onClusterMetrics("j-1", from, to, true));
        verify(docker, never()).execCreateCmd(anyString());

        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.RUNNING);
        ContainerExecStubs.completeEveryExec(docker, hdfsName, 3L, "", "");
        assertNull(storage.onClusterMetrics("j-1", from, to, true));

        ContainerExecStubs.completeEveryExec(docker, hdfsName, 4L, "", "");
        assertThrows(IllegalStateException.class, () -> storage.onClusterMetrics("j-1", from, to, true));
    }

    /**
     * The window's bounds go to the ResourceManager and the JobHistory server as inclusive milliseconds, the last a
     * millisecond before the next window's first, and the NameNode is asked for its FSNamesystem, as the look at the
     * cluster's work asks it too.
     */
    @Test
    void theMetricsCommandAsksForTheWindowsApplicationsAndJobs() {
        String command = EmrClusterStorage.onClusterMetricsCommand(Instant.parse("2026-12-06T15:00:00Z"),
                Instant.parse("2026-12-06T15:05:00Z"), true);

        assertTrue(command.contains("/ws/v1/cluster/apps?deSelects=resourceRequests"
                + "&startedTimeBegin=1796569200000&startedTimeEnd=1796569499999\""), command);
        assertTrue(command.contains("/ws/v1/cluster/apps?deSelects=resourceRequests"
                + "&finishedTimeBegin=1796569200000&finishedTimeEnd=1796569499999\""), command);
        // The JobHistory server's over HTTPS on its HTTPS port where it serves it.
        assertTrue(command.contains("jobs=$(curl -sfk -m 5 \"http${FLOCI_JOB_HISTORY_HTTPS_PORT:+s}://"), command);
        assertTrue(command.contains(":${FLOCI_JOB_HISTORY_HTTPS_PORT:-19888}/ws/v1/history/mapreduce/jobs"
                + "?finishedTimeBegin=1796569200000&finishedTimeEnd=1796569499999\""), command);
        assertTrue(command.contains("name=FSNamesystem\")"), command);
        // Each job's counters until one fails or the read has taken 40 seconds, then a line saying some were missed.
        assertTrue(command.contains("if [ \"$SECONDS\" -ge 40 ] || ! counters=$(curl -sfk -m 5"
                + " \"http${FLOCI_JOB_HISTORY_HTTPS_PORT:+s}://"), command);
        assertTrue(command.contains("/ws/v1/history/mapreduce/jobs/$job/counters\"); then printf 'missed=counters\\n';"
                + " break; fi; "), command);
    }

    /**
     * Without the job counters, the command asks the ResourceManager and the NameNode as before, but not the JobHistory
     * server, and says the counters were missed, so the metrics leave out what MapReduce jobs read and wrote.
     */
    @Test
    void theMetricsCommandWithoutJobCountersAsksNoJobHistoryServerAndSaysTheyWereMissed() {
        String command = EmrClusterStorage.onClusterMetricsCommand(Instant.parse("2026-12-06T15:04:00Z"),
                Instant.parse("2026-12-06T15:05:00Z"), false);

        assertTrue(command.contains("/ws/v1/cluster/apps?deSelects=resourceRequests"
                + "&finishedTimeBegin=1796569440000&finishedTimeEnd=1796569499999\""), command);
        assertTrue(command.contains("name=FSNamesystem\")"), command);
        assertFalse(command.contains(":19888"), command);
        assertTrue(command.endsWith("printf 'missed=counters\\n'"), command);
        assertNull(EmrClusterStorage.readOnClusterMetrics(
                "yarn={\"clusterMetrics\":{\"totalMB\":4096}}\nmissed=counters\n").jobCounters());
    }

    @Test
    void aNodeDockerWillNotRemoveKeepsItsClustersEndGoing() {
        when(lifecycle.removeNetwork(any())).thenReturn(true);
        when(lifecycle.removeVolume(any())).thenReturn(true);
        runningNodes(node(coreName, "running", IMAGE, CORE_HOST, true));
        doThrow(new IllegalStateException("busy")).when(lifecycle).removeIfExistsStrict(coreName);

        assertFalse(storage.remove("j-1"));
    }

    @Test
    void aClustersInstanceSessionIsMadeOnceAndGoesWithItsStorage() {
        when(lifecycle.removeNetwork(any())).thenReturn(true);
        String role = "arn:aws:iam::123456789012:role/EMR_EC2_DefaultRole";
        Optional<SessionCreds> session = Optional.of(new SessionCreds("ASIAINSTANCE", "secret", "token"));
        when(roleCredentials.forRole(role, "123456789012", hdfsName)).thenReturn(session);

        // Each step on the cluster gets the same one, a session started by one step outliving it.
        assertEquals(session, storage.instanceSession("j-1", role, "123456789012"));
        assertEquals(session, storage.instanceSession("j-1", role, "123456789012"));
        verify(roleCredentials, times(1)).forRole(role, "123456789012", hdfsName);
        verify(roleCredentials, never()).unregister(anyString(), anyString());

        assertTrue(storage.remove("j-1"));

        verify(roleCredentials).unregister("123456789012", "ASIAINSTANCE");
    }

    @Test
    void aClustersInstanceSessionGoesWhenFlocisContainersStop() {
        String role = "arn:aws:iam::123456789012:role/EMR_EC2_DefaultRole";
        when(roleCredentials.forRole(role, "123456789012", hdfsName))
                .thenReturn(Optional.of(new SessionCreds("ASIAINSTANCE", "secret", "token")));
        storage.instanceSession("j-1", role, "123456789012");

        storage.stopManagedContainers();

        verify(roleCredentials).unregister("123456789012", "ASIAINSTANCE");
        // A cluster whose instance profile IAM does not hold has none.
        assertEquals(Optional.empty(), storage.instanceSession("j-2", null, "123456789012"));
    }

    @Test
    void aClustersEndRemovesTheDataOfANodeAShutdownLeftWithoutItsContainer() {
        when(lifecycle.removeNetwork(any())).thenReturn(true);
        nodeVolumes(nodeVolume(coreName, CORE_HOST, true));

        assertTrue(storage.remove("j-1"));

        verify(lifecycle).removeVolume(coreName);
    }

    @Test
    void aClustersEndThatCannotFindItsNodesRemovesTheRestAndIsAskedForAgain() {
        when(lifecycle.removeNetwork(any())).thenReturn(true);
        when(docker.listContainersCmd()).thenThrow(new IllegalStateException("Docker went away"));

        assertFalse(storage.remove("j-1"));

        verify(lifecycle).removeIfExistsStrict(hdfsName);
        verify(lifecycle).removeNetwork(hdfsName);
        verify(lifecycle).removeVolume(hdfsName);
    }

    @Test
    void aResetRemovesTheNodesAndLeavesTheirDataForTheNextStep() {
        nodesStart(coreName);
        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, () -> CORE_ONLY,
                NOT_STOPPED);
        clearInvocations(lifecycle);

        storage.stopManagedContainers();

        verify(lifecycle).removeIfExistsStrict(coreName);
        verify(lifecycle, never()).removeVolume(coreName);
    }

    @Test
    void theNodesOfAClusterThatHasEndedGoAtStartAndThoseOfOneUpStay() {
        Map<String, Container> byCluster = new LinkedHashMap<>();
        String otherName = ContainerStorageHelper.dockerName(config, "emr-j-2-node-1-1");
        Container gone = nodeOf("j-1", coreName);
        Container up = nodeOf("j-2", otherName);
        byCluster.put(coreName, gone);
        byCluster.put(otherName, up);
        AtomicReference<Map<String, String>> filter = new AtomicReference<>();
        ListContainersCmd list = mock(ListContainersCmd.class, RETURNS_SELF);
        when(docker.listContainersCmd()).thenReturn(list);
        when(list.withLabelFilter(any(Map.class))).thenAnswer(asked -> {
            filter.set(asked.getArgument(0));
            return list;
        });
        when(list.exec()).thenAnswer(reading -> "emr-node".equals(filter.get().get(ContainerStorageHelper.COMPONENT_LABEL))
                ? List.copyOf(byCluster.values()) : List.of());
        ListNetworksCmd networks = mock(ListNetworksCmd.class, RETURNS_SELF);
        when(docker.listNetworksCmd()).thenReturn(networks);
        when(networks.exec()).thenReturn(List.of());
        ListVolumesCmd volumes = mock(ListVolumesCmd.class, RETURNS_SELF);
        when(docker.listVolumesCmd()).thenReturn(volumes);
        when(volumes.exec()).thenReturn(mock(ListVolumesResponse.class));

        storage.removeAllBut(Set.of("j-2"));

        verify(lifecycle).removeIfExistsStrict(coreName);
        verify(lifecycle, never()).removeIfExistsStrict(otherName);
    }

    // Catches: a start on the same port that removes the data of the clusters another data directory keeps.
    @Test
    void whatAnotherDataDirectoryKeepsStaysWhenThisOneSweepsItsClusters() {
        Map<String, String> others = Map.of(ContainerStorageHelper.RESOURCE_ID_LABEL, "j-other",
                ContainerStorageHelper.STATE_LABEL, "0".repeat(32));
        Container node = nodeOf("j-other", "node-other");
        when(node.getLabels()).thenReturn(others);
        ListContainersCmd containers = mock(ListContainersCmd.class, RETURNS_SELF);
        when(docker.listContainersCmd()).thenReturn(containers);
        AtomicReference<String> component = new AtomicReference<>("");
        when(containers.withLabelFilter(any(Map.class))).thenAnswer(asked -> {
            component.set(asked.<Map<String, String>>getArgument(0).get(ContainerStorageHelper.COMPONENT_LABEL));
            return containers;
        });
        when(containers.withLabelFilter(any(List.class))).thenAnswer(asked -> {
            component.set("");
            return containers;
        });
        when(containers.exec()).thenAnswer(reading ->
                Set.of("emr-node", "emr-hdfs").contains(component.get()) ? List.of(node) : List.of());
        Network network = mock(Network.class);
        when(network.getName()).thenReturn("network-other");
        when(network.getLabels()).thenReturn(others);
        ListNetworksCmd networks = mock(ListNetworksCmd.class, RETURNS_SELF);
        when(docker.listNetworksCmd()).thenReturn(networks);
        when(networks.exec()).thenReturn(List.of(network));
        InspectVolumeResponse kept = mock(InspectVolumeResponse.class);
        when(kept.getName()).thenReturn("volume-other");
        when(kept.getLabels()).thenReturn(others);
        InspectVolumeResponse left = nodeVolume("volume-left", HOST, true);
        nodeVolumes(kept, left);

        storage.removeAllBut(Set.of());
        storage.removeHistoriesBut(Set.of());
        storage.stopManagedContainers();

        verify(lifecycle, never()).removeIfExistsStrict("node-other");
        verify(lifecycle, never()).removeIfExistsStrict(ContainerStorageHelper.dockerName(config, "emr-j-other-hdfs"));
        verify(lifecycle, never()).removeNetwork("network-other");
        verify(lifecycle, never()).removeVolume("volume-other");
        verify(lifecycle, times(2)).removeVolume("volume-left");
    }

    @Test
    void aClustersMetadataNetworkIsItsOwnWithItsRelayReachingFlociOnTheHost() {
        EmrMetadataRelays relays = mock(EmrMetadataRelays.class);
        when(awsEnv.flociEndpoint(false)).thenReturn("http://host.docker.internal:4566");

        String network = withRelays(relays).metadataNetwork("j-1", "123456789012", "us-east-1", "sha256:image",
                "floci-network");

        assertEquals(hdfsName, network);
        verify(lifecycle).ensureNetwork(eq(hdfsName), any());
        verify(relays).start("j-1", "123456789012", "us-east-1", hdfsName, "sha256:image", "host.docker.internal");
    }

    @Test
    void aClusterWhoseStepsShareANamespaceHasNoMetadataRelay() {
        EmrMetadataRelays relays = mock(EmrMetadataRelays.class);
        when(containerBuilder.resolveDockerNetwork(Optional.of("host"))).thenReturn(Optional.of("host"));

        assertNull(withRelays(relays).metadataNetwork("j-1", "123456789012", "us-east-1", "sha256:image", "host"));

        verify(relays, never()).start(anyString(), anyString(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void aClusterWithHbaseRunsZookeeperAndItsMasterOnThePrimaryNodeAndARegionServerOnEachCoreNode() {
        nodesStart(coreName, taskName);
        ClusterStorage.Hbase hbase = new ClusterStorage.Hbase(Map.of("hbase.regionserver.handler.count", "60"),
                Map.of("logger.zk.level", "WARN"), Map.of("HBASE_HEAPSIZE", "1g"), Map.of("maxClientCnxns", "100"));

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null,
                () -> TWO_NODES.withHbase(hbase), NOT_STOPPED);

        // The primary node's daemons, its own region server among them only where it works, named after the node.
        Map<String, String> site = EmrHbase.site(hbase.site(), HOST, EmrHbase.ZOOKEEPER_PORT, TWO_NODES.replication(),
                null, false);
        verify(spec).withEnv(EmrHbase.SITE_VARIABLE, EmrHbase.siteLines(EmrHbase.daemonSite(site, HOST)));
        verify(spec).withEnv(EmrHbase.ZOOKEEPER_CONFIG_VARIABLE, EmrHbase.zookeeperConfigLines(
                EmrHbase.zookeeperConfig(hbase.zookeeperConfig())));
        verify(spec).withLoopbackPortBinding(EmrHbase.MASTER_UI_PORT, 0);
        verify(spec, times(2)).withEnv(EmrHbase.ZOOKEEPER_PORT_VARIABLE, "2181");
        verify(spec, times(2)).withEnv(EmrHbase.MASTER_UI_PORT_VARIABLE, "16010");
        // The core node's region server, named after its host; the task node runs none, as it holds no HDFS.
        verify(spec).withEnv(EmrHbase.SITE_VARIABLE, EmrHbase.siteLines(EmrHbase.daemonSite(site, CORE_HOST)));
        verify(spec, never()).withEnv(EmrHbase.SITE_VARIABLE, EmrHbase.siteLines(EmrHbase.daemonSite(site,
                TASK_HOST)));
        verify(spec, times(2)).withEnv(EmrHbase.DAEMONS_VARIABLE, "1");
        verify(spec, times(2)).withEnv(EmrHbase.LOG4J2_VARIABLE, "logger.zk.level = WARN");
        verify(spec, times(2)).withEnv(List.of("HBASE_HEAPSIZE=1g"));
        // ZooKeeper, the master and the primary node's region server start once its HDFS is up, and the node is
        // ready once the master has finished initializing; a core node once the master lists its region server.
        // ZooKeeper listens where the node's HDFS does, unless the cluster's zookeeper-config, after it, says
        // otherwise.
        verify(spec).withEntrypoint(argThat(entrypoint -> entrypoint.get(2).contains(
                "printf \"%s\\n\" \"clientPortAddress=$FLOCI_HDFS_BIND\" \"$FLOCI_ZOOKEEPER_CONFIG\""
                        + " > /tmp/floci-zookeeper-conf/zoo.cfg || exit 1; ")
                && entrypoint.get(2).contains("/usr/lib/zookeeper/bin/zkServer.sh start-foreground & n=$((n + 1)); "
                        + waitUntil(EmrHbase.zookeeperReady(BIND)) + "hbase master start & n=$((n + 1)); "
                        + "if [ -z \"$FLOCI_NODE_WORKERS\" ]; then hbase regionserver start & n=$((n + 1)); fi; ")
                && entrypoint.get(2).contains(waitUntil(EmrHbase.masterReady(BIND)))));
        // Each node runs the one node script, a task node not given FLOCI_HBASE; a core node's region server starts once
        // its DataNode is known and the primary node's ZooKeeper takes connections.
        verify(spec, times(2)).withEntrypoint(argThat(entrypoint -> entrypoint.get(2).contains(
                ":9866\"; do [ \"$(jobs -rp | wc -l)\" = $n ] || exit 1; sleep 0.2; done; fi; "
                        + "if [ -n \"$FLOCI_HBASE\" ]; then " + waitUntil(EmrHbase.zookeeperReady("$FLOCI_HDFS_HOST"))
                        + "hbase regionserver start & n=$((n + 1)); "
                        + waitUntil(EmrHbase.regionServerReady("$FLOCI_HDFS_HOST", "$FLOCI_NODE_HOST")) + "fi; "
                        + "touch /tmp/floci-hdfs-ready; ")));
    }

    @Test
    void aCoreNodeWhoseGroupGivesItsRegionServerOtherSettingsRunsWithThemReachingThePrimaryNodesZookeeper() {
        nodesStart(coreName, taskName);
        ClusterStorage.Hbase primary = new ClusterStorage.Hbase(Map.of("hbase.regionserver.handler.count", "60"),
                Map.of(), Map.of(), Map.of("clientPort", "2182"));
        ClusterStorage.Hbase own = new ClusterStorage.Hbase(Map.of("hbase.regionserver.handler.count", "90"),
                Map.of("logger.rs.level", "DEBUG"), Map.of(), Map.of());
        ClusterStorage.Yarn yarn = TWO_NODES.withHbase(primary).onNodes(List.of(new ClusterStorage.Node("1-1",
                CORE_HOST, true, null, own, null), TASK_NODE), 1, "s3://logs/j-1/containers/");

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, () -> yarn,
                NOT_STOPPED);

        // The primary node's daemons run with its own; the core node's region server with what its group gives it,
        // reaching ZooKeeper at the port the primary node's settings give it.
        verify(spec).withEnv(EmrHbase.SITE_VARIABLE, EmrHbase.siteLines(EmrHbase.daemonSite(EmrHbase.site(
                primary.site(), HOST, 2182, TWO_NODES.replication(), null, false), HOST)));
        verify(spec).withEnv(EmrHbase.SITE_VARIABLE, EmrHbase.siteLines(EmrHbase.daemonSite(EmrHbase.site(
                own.site(), HOST, 2182, TWO_NODES.replication(), null, false), CORE_HOST)));
        verify(spec, times(2)).withEnv(EmrHbase.ZOOKEEPER_PORT_VARIABLE, "2182");
        verify(spec).withEnv(EmrHbase.LOG4J2_VARIABLE, "logger.rs.level = DEBUG");
        assertEquals(EmrClusterStorage.nodeSpec(yarn, true, own), createdLabels(coreName)
                .get(EmrClusterStorage.NODE_SPEC_LABEL));
    }

    @Test
    void aClusterWithPhoenixRunsItsQueryServerOnThePrimaryNodeWhichStaysOffTheStepsNetwork() {
        nodesStart(coreName, taskName);
        when(awsEnv.flociEndpoint()).thenReturn("http://floci:4566");
        ClusterStorage.Hbase hbase = new ClusterStorage.Hbase(Map.of("hbase.regionserver.handler.count", "60"),
                Map.of(), Map.of(), Map.of()).withPhoenix(new ClusterStorage.Phoenix(
                Map.of(EmrPhoenix.PORT_PROPERTY, "8770"), Map.of("logger.pqs.level", "DEBUG")));

        SparkJobRunner.Storage started = storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE,
                "floci-network", null, () -> TWO_NODES.withHbase(hbase), NOT_STOPPED);

        // HBase's daemons with the WAL codec Phoenix's mutable indexes need, on the primary and the core node alike.
        Map<String, String> site = EmrHbase.site(hbase.site(), HOST, EmrHbase.ZOOKEEPER_PORT, TWO_NODES.replication(),
                null, true);
        assertEquals(EmrPhoenix.WAL_CODEC.get("hbase.regionserver.wal.codec"),
                site.get("hbase.regionserver.wal.codec"));
        verify(spec).withEnv(EmrHbase.SITE_VARIABLE, EmrHbase.siteLines(EmrHbase.daemonSite(site, HOST)));
        verify(spec).withEnv(EmrHbase.SITE_VARIABLE, EmrHbase.siteLines(EmrHbase.daemonSite(site, CORE_HOST)));
        // The Query Server on the primary node alone, with the cluster's site as a client reads it, its
        // phoenix-hbase-site after it, at the port that names, published on the loopback.
        verify(spec).withEnv(EmrPhoenix.QUERY_SERVER_VARIABLE, "1");
        verify(spec).withEnv(EmrPhoenix.SITE_VARIABLE, EmrHbase.siteLines(EmrPhoenix.queryServerSite(site,
                Map.of(EmrPhoenix.PORT_PROPERTY, "8770"))));
        verify(spec).withEnv(EmrPhoenix.PORT_VARIABLE, "8770");
        verify(spec).withEnv(EmrPhoenix.LOG4J2_VARIABLE, "logger.pqs.level = DEBUG");
        verify(spec).withLoopbackPortBinding(8770, 0);
        // It listens on every address, so the primary node does not join the steps' network; its core and task nodes
        // do, and the executors on them reach Floci as the steps do.
        verify(spec, times(2)).withJoinedNetwork("floci-network");
        assertEquals("http://floci:4566", started.flociEndpoint());
        // Started with HBase's daemons, and the node ready once it takes connections.
        verify(spec).withEntrypoint(argThat(entrypoint -> entrypoint.get(2).contains(
                "if [ -n \"$FLOCI_PHOENIX_QUERY_SERVER\" ]; then /usr/lib/phoenix/bin/floci-queryserver &"
                        + " n=$((n + 1)); fi; ")));
    }

    @Test
    void aClustersHbaseIsReachedAndCheckedAtThePortsItsClassificationsName() {
        nodesStart(coreName, taskName);
        ClusterStorage.Hbase hbase = new ClusterStorage.Hbase(Map.of("hbase.master.info.port", "16011"), Map.of(),
                Map.of(), Map.of("clientPort", "2182"));

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null,
                () -> TWO_NODES.withHbase(hbase), NOT_STOPPED);

        // HBase reaches ZooKeeper at its zoo.cfg's port, and each node's checks ask there and at the master's web
        // port, which Docker publishes.
        Map<String, String> site = EmrHbase.site(hbase.site(), HOST, 2182, TWO_NODES.replication(), null, false);
        verify(spec).withEnv(EmrHbase.SITE_VARIABLE, EmrHbase.siteLines(EmrHbase.daemonSite(site, HOST)));
        verify(spec).withEnv(EmrHbase.SITE_VARIABLE, EmrHbase.siteLines(EmrHbase.daemonSite(site, CORE_HOST)));
        verify(spec, times(2)).withEnv(EmrHbase.ZOOKEEPER_PORT_VARIABLE, "2182");
        verify(spec, times(2)).withEnv(EmrHbase.MASTER_UI_PORT_VARIABLE, "16011");
        verify(spec).withLoopbackPortBinding(16011, 0);
        verify(spec, never()).withLoopbackPortBinding(EmrHbase.MASTER_UI_PORT, 0);
    }

    @Test
    void hbaseOnS3sDaemonsReachFlocisS3AtItsAddressOnTheClustersNetwork() {
        nodesStart(coreName, taskName);
        String endpoint = "http://host.docker.internal:4566";
        when(awsEnv.flociEndpoint(false)).thenReturn(endpoint);
        String role = "arn:aws:iam::123456789012:role/EMR_EC2_DefaultRole";
        ClusterStorage.Hbase hbase = new ClusterStorage.Hbase(Map.of("hbase.rootdir", "s3://tables/hbase/"), Map.of(),
                Map.of(), Map.of(), true, role);
        // A session of the instance profile's role for each node that runs a daemon of HBase's.
        Optional<SessionCreds> primary = Optional.of(new SessionCreds("ASIAPRIMARY", "secret", "token"));
        Optional<SessionCreds> core = Optional.of(new SessionCreds("ASIACORE", "secret", "token"));
        when(roleCredentials.forRole(role, "123456789012", hdfsName)).thenReturn(primary);
        when(roleCredentials.forRole(role, "123456789012", coreName)).thenReturn(core);
        when(awsEnv.sdkBaselineEnv("us-east-1", Optional.empty(), endpoint, primary, "123456789012"))
                .thenReturn(List.of("AWS_ACCESS_KEY_ID=ASIAPRIMARY"));
        when(awsEnv.sdkBaselineEnv("us-east-1", Optional.empty(), endpoint, core, "123456789012"))
                .thenReturn(List.of("AWS_ACCESS_KEY_ID=ASIACORE"));

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null,
                () -> TWO_NODES.withHbase(hbase), NOT_STOPPED);

        // The master and the core node's region server alike, each with its node's session.
        Map<String, String> site = EmrHbase.site(hbase.site(), HOST, EmrHbase.ZOOKEEPER_PORT, TWO_NODES.replication(),
                EmrServerlessSparkRunner.s3Settings("us-east-1", endpoint), false);
        verify(spec).withEnv(EmrHbase.SITE_VARIABLE, EmrHbase.siteLines(EmrHbase.daemonSite(site, HOST)));
        verify(spec).withEnv(EmrHbase.SITE_VARIABLE, EmrHbase.siteLines(EmrHbase.daemonSite(site, CORE_HOST)));
        assertEquals("s3://tables/hbase/", site.get("hbase.rootdir"));
        assertEquals("hdfs://" + HOST + ":8020/user/hbase/WAL", site.get("hbase.wal.dir"));
        verify(spec).withEnv(List.of("AWS_ACCESS_KEY_ID=ASIAPRIMARY"));
        verify(spec).withEnv(List.of("AWS_ACCESS_KEY_ID=ASIACORE"));
        // A task node runs none of HBase's daemons, so it has no session.
        verify(roleCredentials, never()).forRole(anyString(), anyString(), eq(taskName));

        // The sessions go with the containers.
        storage.stopManagedContainers();
        verify(roleCredentials).unregister("123456789012", "ASIAPRIMARY");
        verify(roleCredentials).unregister("123456789012", "ASIACORE");
    }

    @Test
    void aCoreNodeFoundRunningForHbaseOnS3WithoutASessionOfThisProcessStartsAgainAndATaskNodeStays() {
        nodesStart(coreName, taskName);
        when(awsEnv.flociEndpoint(false)).thenReturn("http://host.docker.internal:4566");
        ClusterStorage.Hbase hbase = new ClusterStorage.Hbase(Map.of("hbase.rootdir", "s3://tables/hbase/"), Map.of(),
                Map.of(), Map.of(), true, null);
        ClusterStorage.Yarn withHbase = TWO_NODES.withHbase(hbase);
        runningNodes(node(coreName, "running", IMAGE, CORE_HOST, true,
                        EmrClusterStorage.nodeSpec(withHbase, true, hbase)),
                node(taskName, "running", IMAGE, TASK_HOST, false, EmrClusterStorage.nodeSpec(withHbase, false, null)));

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, () -> withHbase,
                NOT_STOPPED);

        // The core node's region server reached S3 with a session an earlier process held; the task node runs none.
        verify(spec).withName(coreName);
        verify(spec, never()).withName(taskName);
    }

    @Test
    void aCoreNodeFoundRunningWithoutTheHbaseItsClusterNowRunsStartsAgainAndATaskNodeStays() {
        nodesStart(coreName, taskName);
        // Both from before the cluster ran HBase.
        runningNodes(node(coreName, "running", IMAGE, CORE_HOST, true),
                node(taskName, "running", IMAGE, TASK_HOST, false));
        ClusterStorage.Hbase hbase = new ClusterStorage.Hbase(Map.of(), Map.of(), Map.of(), Map.of(), false, null);

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null,
                () -> TWO_NODES.withHbase(hbase), NOT_STOPPED);

        // The core node starts again with a region server, on its data; the task node runs no HBase daemon.
        verify(lifecycle).removeIfExistsStrict(coreName);
        verify(spec).withName(coreName);
        verify(spec, never()).withName(taskName);
    }

    @Test
    void aNodesSpecIsTheSameForEqualSettingsInAnotherOrderAndThroughAResize() {
        Map<String, String> site = new LinkedHashMap<>();
        site.put("hbase.a", "1");
        site.put("hbase.b", "2");
        Map<String, String> reversed = new LinkedHashMap<>();
        reversed.put("hbase.b", "2");
        reversed.put("hbase.a", "1");
        ClusterStorage.Yarn one = TWO_NODES.withCoreSite(site)
                .withHbase(new ClusterStorage.Hbase(site, Map.of(), Map.of(), Map.of(), false, null));
        ClusterStorage.Yarn other = CORE_ONLY.withCoreSite(reversed)
                .withHbase(new ClusterStorage.Hbase(reversed, Map.of(), Map.of(), Map.of(), false, null))
                .onNodes(List.of(CORE_NODE), 3, null).withPrimaryWorking(true);

        assertEquals(EmrClusterStorage.primarySpec(false, METASTORE, one),
                EmrClusterStorage.primarySpec(false, METASTORE, other));
        assertEquals(EmrClusterStorage.nodeSpec(one, true, one.hbase()),
                EmrClusterStorage.nodeSpec(other, true, other.hbase()));
        assertEquals(EmrClusterStorage.nodeSpec(one, false, null), EmrClusterStorage.nodeSpec(other, false, null));
    }

    @Test
    void aNodesSpecTellsTwoSettingsFromOneWhoseValueReadsAsBoth() {
        Map<String, String> two = new LinkedHashMap<>();
        two.put("a", "1");
        two.put("b", "2");
        ClusterStorage.Yarn yarn = new ClusterStorage.Yarn(4096, 4);

        assertNotEquals(EmrClusterStorage.nodeSpec(yarn.withCoreSite(two), true, null),
                EmrClusterStorage.nodeSpec(yarn.withCoreSite(Map.of("a", "1, b=2")), true, null));
        assertNotEquals(EmrClusterStorage.primarySpec(false, null, yarn.withHadoopFolder("null")),
                EmrClusterStorage.primarySpec(false, null, yarn));
    }

    @Test
    void aNodesSpecChangesWithEachDaemonAndSettingItsClusterAsksFor() {
        ClusterStorage.Yarn yarn = new ClusterStorage.Yarn(4096, 4);
        ClusterStorage.Hbase hbase = new ClusterStorage.Hbase(Map.of(), Map.of(), Map.of(), Map.of(), false, null);
        String primary = EmrClusterStorage.primarySpec(false, null, yarn);
        for (ClusterStorage.Yarn changed : List.of(yarn.withSparkHistory(true), yarn.withHistories(true, false),
                yarn.withHistories(false, true), yarn.withHbase(hbase),
                yarn.withFlinkHistory(new ClusterStorage.FlinkHistory(8082, Map.of())),
                yarn.withServerPorts(List.of(8998)), yarn.withCoreSite(Map.of("hadoop.proxyuser.hue.hosts", "*")),
                yarn.withHdfsSite(Map.of("dfs.encrypt.data.transfer", "true")),
                yarn.withMapredSite(Map.of(EmrService.SHUFFLE_SSL, "true")),
                yarn.withTls(new ClusterStorage.Tls("s3://certificates/certs.zip", Map.of(), Map.of())),
                yarn.withHadoopFolder("/opt/hadoop"), new ClusterStorage.Yarn(8192, 4))) {
            assertNotEquals(primary, EmrClusterStorage.primarySpec(false, null, changed), changed::toString);
        }
        assertNotEquals(primary, EmrClusterStorage.primarySpec(false, METASTORE, yarn));
        assertNotEquals(primary, EmrClusterStorage.primarySpec(false, null, null));
        // Other certificates, or other properties in the files that name them.
        ClusterStorage.Tls tls = new ClusterStorage.Tls("s3://certificates/certs.zip", Map.of(), Map.of());
        for (ClusterStorage.Tls other : List.of(new ClusterStorage.Tls("s3://certificates/other.zip", Map.of(),
                        Map.of()),
                new ClusterStorage.Tls(tls.location(), Map.of("ssl.server.exclude.cipher.list", "a"), Map.of()),
                new ClusterStorage.Tls(tls.location(), Map.of(), Map.of("ssl.client.truststore.type", "pkcs12")))) {
            assertNotEquals(EmrClusterStorage.nodeSpec(yarn.withTls(tls), true, null),
                    EmrClusterStorage.nodeSpec(yarn.withTls(other), true, null), other::toString);
        }
        // Those a primary node that runs no YARN holds with its metastore.
        ClusterStorage.HiveMetastore alone = trinoAlone(0, List::of);
        ClusterStorage.HiveMetastore holding = new ClusterStorage.HiveMetastore(alone.role(), alone.settings(),
                alone.queryEngine(), false, tls);
        assertNotEquals(EmrClusterStorage.primarySpec(false, alone, null),
                EmrClusterStorage.primarySpec(false, holding, null));
        // A core node runs HBase's region server, a task node none.
        ClusterStorage.Yarn withHbase = yarn.withHbase(hbase);
        assertNotEquals(EmrClusterStorage.nodeSpec(yarn, true, null),
                EmrClusterStorage.nodeSpec(withHbase, true, hbase));
        assertEquals(EmrClusterStorage.nodeSpec(yarn, false, null), EmrClusterStorage.nodeSpec(withHbase, false, null));
        assertNotEquals(EmrClusterStorage.nodeSpec(yarn, true, null), EmrClusterStorage.nodeSpec(yarn, false, null));
        // What its own group's configurations give its region server, and the port of the primary node's ZooKeeper,
        // which it reaches.
        ClusterStorage.Hbase own = new ClusterStorage.Hbase(Map.of("hbase.regionserver.handler.count", "60"), Map.of(),
                Map.of(), Map.of(), false, null);
        assertNotEquals(EmrClusterStorage.nodeSpec(withHbase, true, hbase),
                EmrClusterStorage.nodeSpec(withHbase, true, own));
        assertNotEquals(EmrClusterStorage.nodeSpec(withHbase, true, own), EmrClusterStorage.nodeSpec(
                yarn.withHbase(new ClusterStorage.Hbase(Map.of(), Map.of(), Map.of(), Map.of("clientPort", "2182"))),
                true, own));
        // In a namespace the steps share, no daemon of the cluster's settings runs.
        assertEquals(EmrClusterStorage.primarySpec(true, null, null),
                EmrClusterStorage.primarySpec(true, METASTORE, yarn.withSparkHistory(true)));
    }

    @Test
    void eachSettingOfAClustersYarnIsInItsNodesSpecsOrIsOneAResizeChangesOrNoneOfTheirsReads() {
        // A new setting goes in EmrClusterStorage.primarySpec or nodeSpec, or here, saying why it is no part of them.
        Set<String> resized = Set.of("nodes", "replication", "primaryWorks");
        Set<String> readByNoNode = Set.of("logFolder");
        Set<String> inSpec = Set.of("memoryMb", "vcores", "hadoopFolder", "sparkHistory", "timelineServer", "tezUi",
                "hbase", "flinkHistory", "sidecars", "coreSite", "hdfsSite", "mapredSite", "yarnSite", "tls",
                "serverPorts", "tezShuffle", "sparkHistoryHttps", "tezUiHttps");
        Set<String> all = new HashSet<>(resized);
        all.addAll(readByNoNode);
        all.addAll(inSpec);
        assertEquals(all, components(ClusterStorage.Yarn.class));
        assertEquals(Set.of("site", "log4j2", "environment", "zookeeperConfig", "s3", "role", "phoenix"),
                components(ClusterStorage.Hbase.class));
        assertEquals(Set.of("site", "log4j2"), components(ClusterStorage.Phoenix.class));
        assertEquals(Set.of("webPort", "environment"), components(ClusterStorage.FlinkHistory.class));
        assertEquals(Set.of("location", "sslServer", "sslClient"), components(ClusterStorage.Tls.class));
        assertEquals(Set.of("role", "settings", "queryEngine", "hdfs", "tls"),
                components(ClusterStorage.HiveMetastore.class));
    }

    private static Set<String> components(Class<? extends Record> type) {
        Set<String> names = new HashSet<>();
        for (RecordComponent component : type.getRecordComponents()) {
            names.add(component.getName());
        }
        return names;
    }

    @Test
    void aClusterWithoutHbaseRunsNone() {
        nodesStart(coreName, taskName);

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, () -> TWO_NODES,
                NOT_STOPPED);

        verify(spec, never()).withEnv(eq(EmrHbase.DAEMONS_VARIABLE), anyString());
        verify(spec, never()).withLoopbackPortBinding(EmrHbase.MASTER_UI_PORT, 0);
        verify(spec, never()).withEnv(eq(EmrPhoenix.QUERY_SERVER_VARIABLE), anyString());
    }

    @Test
    void eachNodeIsGivenAnAddressItsRelayAnswersAsThatNodeAndItGoesWithIt() {
        nodesStart(coreName, taskName);
        EmrMetadataRelays relays = mock(EmrMetadataRelays.class);
        Map<String, Instance> instances = Map.of("0-1", nodeInstance("i-00000000000000001"),
                "1-1", nodeInstance("i-00000000000000002"), "2-1", nodeInstance("i-00000000000000003"));
        when(relays.give("j-1", instances.get("0-1"))).thenReturn("169.254.0.1");
        when(relays.give("j-1", instances.get("1-1"))).thenReturn("169.254.0.2");
        when(relays.give("j-1", instances.get("2-1"))).thenReturn("169.254.0.3");
        when(relays.serves("j-1")).thenReturn(true);
        EmrClusterStorage storage = withRelays(relays);
        storage.identify("j-1", instances::get);

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, () -> TWO_NODES,
                NOT_STOPPED);

        verify(spec).withLinkLocalIp("169.254.0.1");
        verify(spec).withLinkLocalIp("169.254.0.2");
        verify(spec).withLinkLocalIp("169.254.0.3");

        storage.remove("j-1");

        // The primary's with its container; the rest with the relay, which releases every address on its network.
        verify(relays).release("169.254.0.1");
        verify(relays).stop("j-1");
    }

    @Test
    void aNodeAnEarlierFlociGaveAnAddressStartsAgainSoNoAddressIsGivenTwice() {
        nodesStart(coreName, taskName);
        runningNodes(node(coreName, "running", IMAGE, CORE_HOST, true), node(taskName, "running", IMAGE, TASK_HOST, false));
        EmrMetadataRelays relays = mock(EmrMetadataRelays.class);
        when(relays.give(eq("j-1"), any())).thenReturn("169.254.0.9");
        when(relays.serves("j-1")).thenReturn(true);
        EmrClusterStorage storage = withRelays(relays);
        storage.identify("j-1", node -> nodeInstance("i-" + node));

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, () -> TWO_NODES,
                NOT_STOPPED);

        verify(lifecycle).removeIfExistsStrict(coreName);
        verify(lifecycle).removeIfExistsStrict(taskName);
        verify(spec).withName(coreName);
        verify(spec).withName(taskName);
    }

    @Test
    void theMetadataRelaysAnEarlierFlociLeftGoAtStart() {
        Container relay = mock(Container.class);
        when(relay.getId()).thenReturn("relay-old");
        when(relay.getNames()).thenReturn(new String[] {"/floci-emr-j-1-metadata"});
        when(relay.getLabels()).thenReturn(Map.of(ContainerStorageHelper.COMPONENT_LABEL, "emr-metadata",
                ContainerStorageHelper.RESOURCE_ID_LABEL, "j-1"));
        AtomicReference<Map<String, String>> filter = new AtomicReference<>();
        ListContainersCmd list = mock(ListContainersCmd.class, RETURNS_SELF);
        when(docker.listContainersCmd()).thenReturn(list);
        when(list.withLabelFilter(any(Map.class))).thenAnswer(asked -> {
            filter.set(asked.getArgument(0));
            return list;
        });
        when(list.exec()).thenAnswer(reading -> "emr-metadata".equals(filter.get()
                .get(ContainerStorageHelper.COMPONENT_LABEL)) ? List.of(relay) : List.of());
        ListNetworksCmd networks = mock(ListNetworksCmd.class, RETURNS_SELF);
        when(docker.listNetworksCmd()).thenReturn(networks);
        when(networks.exec()).thenReturn(List.of());
        ListVolumesCmd volumes = mock(ListVolumesCmd.class, RETURNS_SELF);
        when(docker.listVolumesCmd()).thenReturn(volumes);
        when(volumes.exec()).thenReturn(mock(ListVolumesResponse.class));

        storage.removeAllBut(Set.of("j-1"));

        verify(lifecycle).stopAndRemove("relay-old", null, 0);
    }

    @Test
    void aNodeDockerKeepsKeepsItsAddressSoNoOtherContainerIsGivenIt() {
        nodesStart(coreName, taskName);
        EmrMetadataRelays relays = mock(EmrMetadataRelays.class);
        Map<String, Instance> instances = Map.of("0-1", nodeInstance("i-00000000000000001"),
                "1-1", nodeInstance("i-00000000000000002"), "2-1", nodeInstance("i-00000000000000003"));
        when(relays.give("j-1", instances.get("0-1"))).thenReturn("169.254.0.1");
        when(relays.give("j-1", instances.get("1-1"))).thenReturn("169.254.0.2");
        when(relays.give("j-1", instances.get("2-1"))).thenReturn("169.254.0.3");
        when(relays.serves("j-1")).thenReturn(true);
        EmrClusterStorage storage = withRelays(relays);
        storage.identify("j-1", instances::get);
        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, () -> TWO_NODES,
                NOT_STOPPED);
        doThrow(new IllegalStateException("Docker kept it")).doNothing().when(lifecycle).removeIfExistsStrict(coreName);

        storage.stopManagedContainers();

        // Its container may still be there, at that address, which the relay would answer as another's.
        verify(relays, never()).release("169.254.0.2");
        verify(relays).release("169.254.0.3");

        storage.stopManagedContainers();

        verify(relays).release("169.254.0.2");
    }

    @Test
    void anHdfsInTheHostsNamespaceFoundRunningServesEachStepAsNoRelayServesItsCluster() {
        when(containerBuilder.resolveDockerNetwork(Optional.of("host"))).thenReturn(Optional.of("host"));
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.RUNNING);
        runningOn(hdfsName, "host", EmrClusterStorage.primarySpec(true, null, null));
        ContainerExecStubs.completeEveryExec(docker, hdfsName, 0L, "", "");
        EmrMetadataRelays relays = mock(EmrMetadataRelays.class);
        EmrClusterStorage storage = withRelays(relays);
        storage.identify("j-1", node -> nodeInstance("i-" + node));

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "host", null, null, NOT_STOPPED);
        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "host", null, null, NOT_STOPPED);

        // The other steps of its cluster use it.
        verify(lifecycle, never()).removeIfExistsStrict(hdfsName);
        verify(lifecycle, never()).createAndStart(any());
        verify(relays, never()).give(anyString(), any());
    }

    @Test
    void aRelayDockerKeepsLeavesItsClustersStorageToBeRemovedAgain() {
        when(lifecycle.removeNetwork(any())).thenReturn(true);
        when(lifecycle.removeVolume(any())).thenReturn(true);
        runningNodes();
        EmrMetadataRelays relays = mock(EmrMetadataRelays.class);
        when(relays.stop("j-1")).thenReturn(false, true);
        EmrClusterStorage storage = withRelays(relays);

        assertFalse(storage.remove("j-1"));
        assertTrue(storage.remove("j-1"));
    }

    private EmrClusterStorage withRelays(EmrMetadataRelays relays) {
        return new EmrClusterStorage(lifecycle, containerBuilder, awsEnv, roleCredentials, currentContainer, config,
                s3, Duration.ofSeconds(120), System::nanoTime, Runnable::run, Duration.ZERO, relays);
    }

    private static Instance nodeInstance(String id) {
        Instance instance = new Instance();
        instance.setInstanceId(id);
        return instance;
    }

    @Test
    void aStoppedNodesLogsComeFromTheWholeFolderOnceAndNeverItsLaunchScript() throws IOException {
        runningNodes(node(taskName, "exited", IMAGE, TASK_HOST, false));
        ContainerExecStubs.completeEveryExec(docker, hdfsName, 0L, "", "");
        // A decommissioned node's NodeManager exits, which ends its container, and Docker refuses a command there.
        when(lifecycle.probeContainer(taskName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        String container = "logs/application_1_0001/container_1_0001_01_000002/";
        byte[] logs = tar(Map.of(container + "stdout", "from task", container + "launch_container.sh", "secret"));
        CopyArchiveFromContainerCmd copy = mock(CopyArchiveFromContainerCmd.class);
        when(copy.exec()).thenAnswer(reading -> new ByteArrayInputStream(logs));
        when(docker.copyArchiveFromContainerCmd(taskName, "/mnt/yarn/logs")).thenReturn(copy);

        storage.archiveContainerLogs("j-1", "123456789012", "us-east-1", "s3://logs/j-1/containers/");
        storage.archiveContainerLogs("j-1", "123456789012", "us-east-1", "s3://logs/j-1/containers/");

        verify(s3, times(1)).putObjectFromStream(eq("logs"),
                eq("j-1/containers/application_1_0001/container_1_0001_01_000002/stdout.gz"), any(), anyString(), any());
        verify(s3, times(1)).putObjectFromStream(anyString(), anyString(), any(), anyString(), any());
        verify(docker, never()).execCreateCmd(taskName);
    }

    @Test
    void aStoppedPrimaryNodeWithNoNodeManagerHasNoLogsAndNoFailure() {
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        when(docker.copyArchiveFromContainerCmd(hdfsName, "/mnt/yarn/logs")).thenThrow(new NotFoundException("none"));

        assertDoesNotThrow(() -> storage.archiveContainerLogs("j-1", "123456789012", "us-east-1",
                "s3://logs/j-1/containers/"));
    }

    @Test
    void nodesThatCannotBeFoundLeaveTheStepAsItEnded() {
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        when(docker.copyArchiveFromContainerCmd(hdfsName, "/mnt/yarn/logs")).thenThrow(new NotFoundException("none"));
        when(docker.listContainersCmd()).thenThrow(new IllegalStateException("Docker went away"));

        assertDoesNotThrow(() -> storage.archiveContainerLogs("j-1", "123456789012", "us-east-1",
                "s3://logs/j-1/containers/"));
    }

    @Test
    void containerLogsComeFromEveryNode() throws IOException {
        runningNodes(node(coreName, "running", IMAGE, CORE_HOST, true), node(taskName, "running", IMAGE, TASK_HOST, false));
        // The primary node runs no NodeManager, so it lists none.
        ContainerExecStubs.completeEveryExec(docker, hdfsName, 0L, "", "");
        nodeLogs(coreName, Map.of("application_1_0001/container_1_0001_01_000001/stdout", "from core"));
        nodeLogs(taskName, Map.of("application_1_0001/container_1_0001_01_000002/stdout", "from task"));

        storage.archiveContainerLogs("j-1", "123456789012", "us-east-1", "s3://logs/j-1/containers/");

        verify(s3, times(2)).putObjectFromStream(anyString(), anyString(), any(), anyString(), any());
    }

    @Test
    void aClustersHdfsStartsAsRootFromTheReleasesImageOnAVolumeOfItsOwnAndAnswersAtItsAddressOnceReady() {
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-1", Map.of()));
        when(lifecycle.probeContainer("c-1")).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.resolveContainerNetworkIp("c-1", hdfsName)).thenReturn("172.18.0.5");
        // Not ready the first time it is looked at, then ready.
        List<List<String>> looks = ContainerExecStubs.completeEveryExec(docker, "c-1", List.of(1L, 0L), "", "");

        SparkJobRunner.Storage started = storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE,
                "floci-network", null, null, NOT_STOPPED);

        SparkJobRunner.Storage volumes = storage.volumes("j-1");
        assertEquals(volumes.withHdfs(HOST, "172.18.0.5", hdfsName), started);
        verify(spec).withName(hdfsName);
        verify(spec).withUser("root");
        verify(spec).withEnv("FLOCI_HDFS_HOST", HOST);
        verify(spec).withEnv("FLOCI_HDFS_BIND", "0.0.0.0");
        // Not the cluster's /mnt volume, which Docker fills from the image of the first container to mount it: a
        // step's, so what the bootstrap left there comes with it.
        verify(spec).withNamedVolume(hdfsName, "/mnt");
        verify(lifecycle).ensureVolume(eq(hdfsName), argThat(labels ->
                "emr-storage".equals(labels.get(ContainerStorageHelper.COMPONENT_LABEL))
                        && "j-1".equals(labels.get(ContainerStorageHelper.RESOURCE_ID_LABEL))));
        // Its isbusy file's folder is on the volume its steps mount there too, the hadoop user's to write.
        verify(spec).withNamedVolume(volumes.metricsCollector(), "/emr/metricscollector");
        verify(lifecycle).ensureVolume(eq(volumes.metricsCollector()), argThat(labels ->
                "emr-storage".equals(labels.get(ContainerStorageHelper.COMPONENT_LABEL))
                        && "j-1".equals(labels.get(ContainerStorageHelper.RESOURCE_ID_LABEL))));
        verify(spec).withEntrypoint(argThat(entrypoint -> entrypoint.get(2).contains(
                "/etc/hosts && rm /tmp/floci-hosts || exit\nchown hadoop:hadoop /emr/metricscollector || exit\n")));
        // On a network of the cluster's own, which only its steps join, not the one they run on, where other
        // clusters' steps would reach it.
        verify(lifecycle).ensureNetwork(eq(hdfsName), argThat(labels ->
                "emr-hdfs".equals(labels.get(ContainerStorageHelper.COMPONENT_LABEL))
                        && "j-1".equals(labels.get(ContainerStorageHelper.RESOURCE_ID_LABEL))));
        verify(spec).withDockerNetwork(Optional.of(hdfsName));
        verify(spec).withLabels(argThat(labels -> "emr-hdfs".equals(labels.get(ContainerStorageHelper.COMPONENT_LABEL))
                && "j-1".equals(labels.get(ContainerStorageHelper.RESOURCE_ID_LABEL))));
        // Its host name leads to the container's own address, where the DataNode registers, unless it listens on one
        // address only, which its name then leads to: its address on the cluster's network where it joins another (see
        // aNodeListensOnItsAddressInItsClustersSubnet), which is found first.
        verify(spec).withEntrypoint(argThat(entrypoint -> entrypoint.get(2).startsWith(
                "if [ -n \"${FLOCI_HDFS_SUBNET:-}\" ]; then\n")
                && entrypoint.get(2).contains(String.join("\n",
                "echo \"$FLOCI_HDFS_BIND\" > /tmp/floci-hdfs-bind || exit",
                "address=$FLOCI_HDFS_BIND; [ \"$address\" != 0.0.0.0 ] || address=$(hostname -i | awk '{print $1}')",
                "awk -v h=\"$FLOCI_HDFS_HOST\" '{ for (i = 2; i <= NF; i++) if ($i == h) next; print }' /etc/hosts"
                        + " > /tmp/floci-hosts || exit",
                "echo \"$address $FLOCI_HDFS_HOST\" >> /tmp/floci-hosts || exit",
                "cat /tmp/floci-hosts > /etc/hosts && rm /tmp/floci-hosts || exit\n"))));
        // Every one of its daemons' listeners is on that address.
        verify(spec).withEntrypoint(argThat(entrypoint -> entrypoint.get(2).contains(String.join(" ",
                "\"<property><name>dfs.namenode.rpc-bind-host</name><value>$FLOCI_HDFS_BIND</value></property>\"",
                "\"<property><name>dfs.namenode.http-address</name><value>$FLOCI_HDFS_BIND:9870</value></property>\"",
                "\"<property><name>dfs.namenode.https-address</name><value>$FLOCI_HDFS_BIND:9871</value></property>\"",
                "\"<property><name>dfs.datanode.address</name><value>$FLOCI_HDFS_BIND:9866</value></property>\"",
                "\"<property><name>dfs.datanode.http.address</name><value>$FLOCI_HDFS_BIND:9864</value></property>\"",
                "\"<property><name>dfs.datanode.https.address</name><value>$FLOCI_HDFS_BIND:9865</value></property>\"",
                "\"<property><name>dfs.datanode.ipc.address</name>"
                        + "<value>$FLOCI_HDFS_BIND:9867</value></property>\""))));
        assertEquals(List.of(List.of(READY.split(" ")), List.of(READY.split(" "))), looks);
        // Its daemons' warnings and errors in the container's output.
        verify(spec).withEntrypoint(argThat(entrypoint -> entrypoint.get(2).contains(
                "printf '%s\\n' 'log4j.rootLogger=WARN,console'"
                        + " 'log4j.appender.console=org.apache.log4j.ConsoleAppender'")));
        // The NameNode answering on its port is its own, the one its format gave the ClusterId, not another
        // cluster's sharing its namespace. Each HDFS daemon has the java.base packages Hadoop reaches into opened, as
        // YARN's have, or WebHDFS answers with a 500 on Java 17.
        verify(spec).withEntrypoint(argThat(entrypoint -> entrypoint.get(2).contains(
                "cid=$(sed -n \"s/^clusterID=//p\" /mnt/namenode/current/VERSION); " + HADOOP_OPENS
                        + " hdfs namenode & n=1; if [ -z \"$FLOCI_NODE_WORKERS\" ] || [ -d /mnt/datanode/current ];"
                        + " then " + HADOOP_OPENS + " hdfs datanode & n=2; fi; fi; dirs=\"/tmp /user/hadoop\";")
                && entrypoint.get(2).contains(String.join(" ",
                "until curl -sf -m 5 \"http://$(cat /tmp/floci-hdfs-bind):9870/jmx?qry=Hadoop:service=NameNode,name=NameNodeInfo\"",
                "| grep -q \"\\\"ClusterId\\\" : \\\"$cid\\\"\"; do",
                "[ \"$(jobs -rp | wc -l)\" = $n ] || exit 1; sleep 0.2; done;"))));
        // The image is there before the start's deadline.
        verify(lifecycle).resolveImageForLaunch(IMAGE, ImagePullPolicy.PREFER_CACHED, null);
        // Ready once the DataNode has joined and the NameNode has left safe mode, as its JMX says; a daemon that
        // exits ends it.
        verify(spec).withEntrypoint(argThat(entrypoint -> entrypoint.get(2).contains(String.join(" ",
                "until curl -sf -m 5 \"http://$(cat /tmp/floci-hdfs-bind):9870/jmx?qry=Hadoop:service=NameNode,name=FSNamesystemState\"",
                "| grep -q \"\\\"NumLiveDataNodes\\\" : [1-9]\"; do",
                "[ \"$(jobs -rp | wc -l)\" = $n ] || exit 1; sleep 0.2; done;",
                "until curl -sf -m 5 \"http://$(cat /tmp/floci-hdfs-bind):9870/jmx?qry=Hadoop:service=NameNode,name=NameNodeInfo\"",
                "| grep -q \"\\\"Safemode\\\" : \\\"\\\"\"; do",
                "[ \"$(jobs -rp | wc -l)\" = $n ] || exit 1; sleep 0.2; done;",
                "hdfs dfs -mkdir -p $dirs || exit 1;"))
                && entrypoint.get(2).contains(String.join(" ", "fi;", "touch /tmp/floci-hdfs-ready;",
                // Not wait -n, which an emr-6.x image's bash, 4.2, does not have.
                "while [ \"$(jobs -rp | wc -l)\" = $n ]; do sleep 1; done;",
                "rm -f /tmp/floci-hdfs-ready; kill $(jobs -rp) 2>/dev/null; exit 1'"))));
        // A cluster without Hive runs no metastore service, and its primary node does not talk to Floci.
        verify(spec, never()).withEnv(eq("FLOCI_HIVE_METASTORE"), anyString());
        verify(spec, never()).withJavaTrustStore();
        assertNull(started.hiveMetastore());
        // One left stopped by a restart goes first.
        InOrder order = inOrder(lifecycle);
        order.verify(lifecycle).removeIfExistsStrict(hdfsName);
        order.verify(lifecycle).ensureVolume(eq(hdfsName), any());
        order.verify(lifecycle).ensureNetwork(eq(hdfsName), any());
        order.verify(lifecycle).createAndStart(any());
    }

    @Test
    void onTheHostsNetworkAStepReachesItsClustersHdfsAtTheHostsLoopback() {
        when(containerBuilder.resolveDockerNetwork(Optional.of("host"))).thenReturn(Optional.of("host"));
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.RUNNING);
        runningOn(hdfsName, "host", EmrClusterStorage.primarySpec(true, null, null));
        ContainerExecStubs.completeEveryExec(docker, hdfsName, 0L, "", "");

        SparkJobRunner.Storage started = storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE,
                "host", null, null, NOT_STOPPED);

        assertEquals("127.0.0.1", started.hdfsAddress());
        // Steps share the host's network with it, so they join no other.
        assertNull(started.hdfsNetwork());
        verify(lifecycle, never()).createAndStart(any());
    }

    @Test
    void onTheHostsNetworkAClustersHdfsListensOnlyOnTheHostsLoopback() {
        when(containerBuilder.resolveDockerNetwork(Optional.of("host"))).thenReturn(Optional.of("host"));
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-1", Map.of()));
        when(lifecycle.probeContainer("c-1")).thenReturn(ContainerLiveness.RUNNING);
        ContainerExecStubs.completeEveryExec(docker, "c-1", 0L, "", "");

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "host", null, null, NOT_STOPPED);

        // The host's other interfaces would otherwise serve its files, without permissions, to anyone reaching them.
        verify(spec).withEnv("FLOCI_HDFS_BIND", "127.0.0.1");
        verify(spec).withDockerNetwork(Optional.of("host"));
        verify(lifecycle, never()).ensureNetwork(anyString(), any());
    }

    @Test
    void inAContainersNamespaceItsClustersHdfsSharesItAndListensOnItsLoopback() {
        when(containerBuilder.resolveDockerNetwork(Optional.empty())).thenReturn(Optional.of("container:floci"));
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-2", Map.of()));
        when(lifecycle.probeContainer("c-2")).thenReturn(ContainerLiveness.RUNNING);
        ContainerExecStubs.completeEveryExec(docker, "c-2", 0L, "", "");

        SparkJobRunner.Storage started = storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, null, null, null,
                NOT_STOPPED);

        // Docker joins a container placed in another's namespace to no other network, so its steps reach it there.
        assertEquals("127.0.0.1", started.hdfsAddress());
        assertNull(started.hdfsNetwork());
        verify(spec).withDockerNetwork(Optional.of("container:floci"));
        verify(spec).withEnv("FLOCI_HDFS_BIND", "127.0.0.1");
        verify(lifecycle, never()).ensureNetwork(anyString(), any());
    }

    @Test
    void aClusterThatRunsYarnHasItsPrimaryNodeRunAResourceManagerAndANodeManagerWithItsHdfs() {
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-7", Map.of()));
        when(lifecycle.probeContainer("c-7")).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.resolveContainerNetworkIp("c-7", hdfsName)).thenReturn("172.18.0.8");
        ContainerExecStubs.completeEveryExec(docker, "c-7", 0L, "", "");
        when(awsEnv.flociEndpoint()).thenReturn("http://floci:4566");

        SparkJobRunner.Storage started = storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE,
                "floci-network", null, () -> new ClusterStorage.Yarn(4096, 4), NOT_STOPPED);

        // The steps' Spark submits to the ResourceManager on the primary node, its executors reaching Floci there as
        // the steps do, the node being on their network, with Floci's DNS.
        assertEquals(HOST, started.resourceManager());
        assertEquals("http://floci:4566", started.flociEndpoint());
        verify(spec).withEnv("FLOCI_YARN_MEMORY_MB", "4096");
        verify(spec).withEnv("FLOCI_YARN_VCORES", "4");
        verify(spec, never()).withEnv(eq("FLOCI_HADOOP_FOLDER"), any());
        verify(spec).withHostDockerInternalOnLinux();
        verify(spec).withJavaTrustStore();
        verify(spec).withEmbeddedDns();
        verify(spec).withJoinedNetwork("floci-network");
        // Its web interfaces, which Floci's application UI links reach, on the host's loopback interface alone.
        verify(spec).withLoopbackPortBinding(EmrClusterStorage.RESOURCE_MANAGER_WEB_PORT, 0);
        verify(spec).withLoopbackPortBinding(EmrServerlessSparkRunner.JOB_HISTORY_WEB_PORT, 0);
        verify(spec).withLoopbackPortBinding(EmrClusterStorage.NODE_MANAGER_WEB_PORT, 0);
        // Its configuration names the primary node, listens where HDFS does and offers what it was given.
        verify(spec).withEntrypoint(argThat(entrypoint -> entrypoint.get(2).contains(String.join(" ",
                "\"<property><name>yarn.resourcemanager.hostname</name><value>$FLOCI_HDFS_HOST</value></property>\"",
                "\"<property><name>yarn.resourcemanager.bind-host</name><value>$FLOCI_HDFS_BIND</value></property>\"",
                // Its HTTPS address, where it serves HTTPS, on its HTTP one's port, as EMR's guide gives it.
                "\"<property><name>yarn.resourcemanager.webapp.https.address</name>"
                        + "<value>$FLOCI_HDFS_HOST:8088</value></property>\"",
                "\"<property><name>yarn.nodemanager.bind-host</name><value>$FLOCI_HDFS_BIND</value></property>\"",
                "\"<property><name>yarn.nodemanager.resource.memory-mb</name>"
                        + "<value>$FLOCI_YARN_MEMORY_MB</value></property>\"",
                "\"<property><name>yarn.nodemanager.resource.cpu-vcores</name>"
                        + "<value>$FLOCI_YARN_VCORES</value></property>\""))
                // Each daemon through a variable Java 8, which refuses these options, ignores.
                && Pattern.compile("JDK_JAVA_OPTIONS=\"--add-opens=java\\.base/java\\.lang=ALL-UNNAMED[^\"]*\""
                        + " yarn resourcemanager & n=\\$\\(\\(n \\+ 1\\)\\); if \\[ -z \"\\$FLOCI_NODE_WORKERS\" \\]; then "
                        + "JDK_JAVA_OPTIONS=\"--add-opens=java\\.base/java\\.lang=ALL-UNNAMED[^\"]*\""
                        + " yarn nodemanager &").matcher(entrypoint.get(2)).find()));
        // The MapReduce JobHistory server EMR's primary node runs too, a client asking it about a job whose application
        // master has ended, on Hadoop's own ports and listening where HDFS does.
        verify(spec).withEntrypoint(argThat(entrypoint -> entrypoint.get(2).contains(String.join(" ",
                "\"<property><name>mapreduce.jobhistory.address</name><value>$FLOCI_HDFS_HOST:10020</value></property>\"",
                "\"<property><name>mapreduce.jobhistory.webapp.address</name>"
                        + "<value>$FLOCI_HDFS_HOST:19888</value></property>\"",
                "\"<property><name>mapreduce.jobhistory.webapp.https.address</name>"
                        + "<value>$FLOCI_HDFS_HOST:19890</value></property>\"",
                "\"<property><name>mapreduce.jobhistory.admin.address</name>"
                        + "<value>$FLOCI_HDFS_HOST:10033</value></property>\"",
                "\"<property><name>mapreduce.jobhistory.bind-host</name><value>$FLOCI_HDFS_BIND</value></property>\"",
                "\"$FLOCI_HDFS_MAPRED_SITE\" '</configuration>' > /tmp/floci-hdfs-conf/mapred-site.xml || exit"))));
        // Started with the NameNode, as none needs the HDFS to start; ready once the NodeManager has registered and the
        // JobHistory server answers, and the node gone if any daemon exits while starting.
        verify(spec).withEntrypoint(argThat(entrypoint -> Pattern.compile("yarn nodemanager & n=\\$\\(\\(n \\+ 1\\)\\); fi; "
                        + "JDK_JAVA_OPTIONS=\"--add-opens=java\\.base/java\\.lang=ALL-UNNAMED[^\"]*\" mapred historyserver & "
                        + "n=\\$\\(\\(n \\+ 1\\)\\); fi; if \\[ -z \"\\$FLOCI_NO_HDFS\" \\]; then "
                        + "until curl -sf -m 5 \"http://\\$\\(cat /tmp/floci-hdfs-bind\\):9870/jmx")
                        .matcher(entrypoint.get(2)).find()
                && entrypoint.get(2).contains("if [ -n \"$FLOCI_YARN_MEMORY_MB\" ]; then "
                        + waitUntil("curl -sfk -m 5 http${FLOCI_YARN_HTTPS:+s}://$(cat /tmp/floci-hdfs-bind):8088"
                                + "/ws/v1/cluster/metrics | grep -q \"\\\"activeNodes\\\":[1-9]\"")
                        + waitUntil("curl -sfk -m 5 http${FLOCI_JOB_HISTORY_HTTPS_PORT:+s}://"
                                + "$(cat /tmp/floci-hdfs-bind):${FLOCI_JOB_HISTORY_HTTPS_PORT:-19888}"
                                + "/ws/v1/history/info | grep -q historyInfo")
                        + "fi; if [ -n \"$FLOCI_SPARK_HISTORY\" ]; then ")
                && entrypoint.get(2).contains("> /dev/null; do [ \"$(jobs -rp | wc -l)\" = $n ] || exit 1; sleep 0.2;"
                        + " done; fi; if [ -n \"$FLOCI_HBASE\" ]; then ")
                && entrypoint.get(2).contains(waitUntil(EmrHbase.masterReady(BIND))
                        + "fi; if [ -n \"$FLOCI_PHOENIX_QUERY_SERVER\" ]; then "
                        + waitUntil(EmrPhoenix.queryServerReady()) + "fi; touch /tmp/floci-hdfs-ready")));
        // A cluster without Spark runs no Spark History Server, and one without Hadoop no timeline server.
        assertNull(started.sparkHistoryServer());
        assertNull(started.timelineServer());
        verify(spec, never()).withEnv(eq("FLOCI_YARN_TIMELINE"), anyString());
        verify(spec, never()).withEnv(eq("FLOCI_SPARK_HISTORY"), anyString());
        verify(spec, never()).withLoopbackPortBinding(EmrServerlessSparkRunner.SPARK_HISTORY_WEB_PORT, 0);
    }

    @Test
    void thePrimaryNodePublishesThePortsOfTheServersOfTheClustersApplicationsWhichRunInItsNamespace() {
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-7", Map.of()));
        when(lifecycle.probeContainer("c-7")).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.resolveContainerNetworkIp("c-7", hdfsName)).thenReturn("172.18.0.8");
        ContainerExecStubs.completeEveryExec(docker, "c-7", 0L, "", "");
        when(awsEnv.flociEndpoint()).thenReturn("http://floci:4566");

        SparkJobRunner.Storage started = storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE,
                "floci-network", null,
                () -> new ClusterStorage.Yarn(4096, 4).withServerPorts(List.of(EmrLivy.PORT, 8890, 11000)),
                NOT_STOPPED);

        // Livy's, Zeppelin's and Oozie's, on the host's loopback interface alone, as Floci reaches them there.
        verify(spec).withLoopbackPortBinding(EmrLivy.PORT, 0);
        verify(spec).withLoopbackPortBinding(8890, 0);
        verify(spec).withLoopbackPortBinding(11000, 0);
        // The node is on the steps' network, with their resolver, so the servers reach Floci as the steps do.
        assertEquals(new SparkJobRunner.PrimaryNode("c-7", "http://floci:4566"), started.primaryNode());
    }

    @Test
    void theServersOnAPrimaryNodeOffTheStepsNetworkReachFlociAtItsAddressOnTheClustersNetwork() {
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-7", Map.of()));
        when(lifecycle.probeContainer("c-7")).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.resolveContainerNetworkIp("c-7", hdfsName)).thenReturn("172.18.0.8");
        ContainerExecStubs.completeEveryExec(docker, "c-7", 0L, "", "");
        when(awsEnv.flociEndpoint()).thenReturn("http://floci:4566");
        when(awsEnv.flociEndpoint(false)).thenReturn("http://host.docker.internal:4566");

        SparkJobRunner.Storage started = storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE,
                "floci-network", METASTORE,
                () -> new ClusterStorage.Yarn(4096, 4).withServerPorts(List.of(EmrLivy.PORT)), NOT_STOPPED);

        // Its metastore keeps it off the steps' network, so they reach Floci as the metastore does.
        verify(spec, never()).withJoinedNetwork(any());
        assertEquals(new SparkJobRunner.PrimaryNode("c-7", "http://host.docker.internal:4566"),
                started.primaryNode());
    }

    @Test
    void aClusterWithHadoopAndTezHasItsPrimaryNodeRunTheTimelineServerAndTheTezUi() {
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-7", Map.of()));
        when(lifecycle.probeContainer("c-7")).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.resolveContainerNetworkIp("c-7", hdfsName)).thenReturn("172.18.0.8");
        ContainerExecStubs.completeEveryExec(docker, "c-7", 0L, "", "");

        SparkJobRunner.Storage started = storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE,
                "floci-network", null, () -> new ClusterStorage.Yarn(4096, 4).withHistories(true, true), NOT_STOPPED);

        // Tez's application masters log their DAGs to it.
        assertEquals(HOST, started.timelineServer());
        verify(spec).withEnv("FLOCI_YARN_TIMELINE", "1");
        verify(spec).withEnv("FLOCI_TEZ_UI", "1");
        verify(spec).withLoopbackPortBinding(EmrClusterStorage.TIMELINE_WEB_PORT, 0);
        verify(spec).withLoopbackPortBinding(EmrClusterStorage.TEZ_UI_PORT, 0);
        verify(spec).withEntrypoint(argThat(entrypoint -> {
            String script = entrypoint.get(2);
            // The timeline server's settings in the node's yarn-site, its store on the node's volume, its REST
            // interface and the ResourceManager's open to the Tez UI's page on its own host.
            return script.contains("timeline=; [ -z \"$FLOCI_YARN_TIMELINE\" ] || timeline=\"<property><name>"
                    + "yarn.timeline-service.enabled</name><value>true</value></property>")
                    && script.contains("timeline_store=/mnt/yarn/timeline\n")
                    && script.contains("<property><name>yarn.timeline-service.leveldb-timeline-store.path</name>"
                            + "<value>$timeline_store</value></property>")
                    && script.contains("<property><name>yarn.timeline-service.http-cross-origin.enabled</name>"
                            + "<value>true</value></property>")
                    // Its HTTPS address, where it serves HTTPS, on its HTTP one's port.
                    && script.contains("<property><name>yarn.timeline-service.webapp.https.address</name>"
                            + "<value>$FLOCI_HDFS_HOST:8188</value></property>")
                    && script.contains(" \"$timeline\" \"$FLOCI_HDFS_YARN_SITE\" '</configuration>'"
                            + " > /tmp/floci-hdfs-conf/yarn-site.xml")
                    // The Tez UI's configuration names both by the node's name, over HTTPS where they serve it.
                    && script.contains("printf '%s\\n' 'ENV = {' '  hosts: {'"
                            + " \"    timeline: 'http${FLOCI_YARN_HTTPS:+s}://$FLOCI_HDFS_HOST:8188',\""
                            + " \"    rm: 'http${FLOCI_YARN_HTTPS:+s}://$FLOCI_HDFS_HOST:8088',\" '  },' '};'"
                            + " > /etc/tez-ui/conf/configs.js")
                    // Started before the ResourceManager, which publishes its applications to the timeline server;
                    // the Tez UI's files served where HDFS listens; both waited for before the node is ready.
                    && script.indexOf("yarn timelineserver & n=$((n + 1)); fi; ")
                            < script.indexOf("yarn resourcemanager & n=$((n + 1)); ")
                    && script.contains("python3 -m http.server 8080 --bind $FLOCI_HDFS_BIND --directory /usr/lib/tez")
                    // An image without the Tez UI's files serves none, and is ready without it.
                    && script.contains("tez_ui=; if [ -n \"$FLOCI_TEZ_UI\" ]; then if [ -d /usr/lib/tez/tez-ui ];"
                            + " then tez_ui=1; else echo")
                    && script.contains("<property><name>yarn.resourcemanager.system-metrics-publisher.enabled</name>"
                            + "<value>true</value></property>")
                    && script.indexOf("http${FLOCI_YARN_HTTPS:+s}://$(cat /tmp/floci-hdfs-bind):8188/ws/v1/timeline")
                            < script.indexOf("touch /tmp/floci-hdfs-ready")
                    && script.indexOf("curl -sfk -m 5 http${FLOCI_TEZ_UI_HTTPS:+s}://$(cat /tmp/floci-hdfs-bind)"
                            + ":8080/tez-ui/") < script.indexOf("touch /tmp/floci-hdfs-ready");
        }));
    }

    @Test
    void aPrimaryNodeThatRunsAHistoryInterfaceKeepsItsTimelineStoreInAVolumeThatOutlivesTheCluster() {
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-7", Map.of()));
        when(lifecycle.probeContainer("c-7")).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.resolveContainerNetworkIp("c-7", hdfsName)).thenReturn("172.18.0.8");
        ContainerExecStubs.completeEveryExec(docker, "c-7", 0L, "", "");

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null,
                () -> new ClusterStorage.Yarn(4096, 4).withSparkHistory(true).withHistories(true, false),
                NOT_STOPPED);

        verify(lifecycle).ensureVolume(eq(historyName), argThat(labels -> "emr-history".equals(
                labels.get(ContainerStorageHelper.COMPONENT_LABEL))
                && "j-1".equals(labels.get(ContainerStorageHelper.RESOURCE_ID_LABEL))));
        verify(spec).withNamedVolume(historyName, EmrClusterStorage.HISTORY_PATH);
        verify(spec).withEnv("FLOCI_HISTORY", "1");
        // Made the image's user's as root, the timeline server's store in it, kept as long as the history is.
        verify(spec).withEntrypoint(argThat(entrypoint -> entrypoint.get(2).contains(
                "if [ -n \"$FLOCI_HISTORY\" ]; then\n"
                + "  mkdir -p /var/lib/floci-history/spark-events /var/lib/floci-history/timeline"
                + " && chown -R hadoop:hadoop /var/lib/floci-history || exit\n"
                + "  timeline_store=/var/lib/floci-history/timeline\nfi")
                && entrypoint.get(2).contains("<property><name>yarn.timeline-service.ttl-ms</name>"
                        + "<value>2592000000</value></property>")));
        // Removing the cluster's storage leaves it.
        storage.remove("j-1");
        verify(lifecycle, never()).removeVolume(historyName);
    }

    @Test
    void aClustersSparkEventLogsAreCopiedIntoItsKeptHistoryWhileItsPrimaryNodeStillRuns() {
        InspectVolumeCmd inspect = mock(InspectVolumeCmd.class);
        when(docker.inspectVolumeCmd(historyName)).thenReturn(inspect);
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.RUNNING);
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(docker, hdfsName, 0L, "", "");

        assertTrue(storage.keepHistory("j-1"));

        assertEquals(1, commands.size(), commands.toString());
        assertEquals(List.of("setpriv", "--reuid=hadoop", "--regid=hadoop", "--clear-groups", "bash", "-c"),
                commands.get(0).subList(0, 6));
        assertTrue(commands.get(0).get(6).endsWith("exec hdfs dfs -get -f '/var/log/spark/apps/*'"
                + " /var/lib/floci-history/spark-events/"), commands.get(0).get(6));
        // A cluster that keeps no history has nothing copied.
        when(inspect.exec()).thenThrow(new NotFoundException("no such volume"));
        assertTrue(storage.keepHistory("j-1"));
        assertEquals(1, commands.size());
    }

    @Test
    void aFailedCopyOfTheSparkEventLogsIsReportedSoTheStorageStays() {
        when(docker.inspectVolumeCmd(historyName)).thenReturn(mock(InspectVolumeCmd.class));
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.RUNNING);
        ContainerExecStubs.completeEveryExec(docker, hdfsName, 1L, "", "get: Connection refused");

        assertFalse(storage.keepHistory("j-1"));
    }

    @Test
    void aKeptHistoryIsServedByAContainerOfItsOwnStartedOnItsFirstLink() {
        String historyUi = ContainerStorageHelper.dockerName(config, "emr-j-1-history-ui");
        when(lifecycle.probeContainer(historyUi)).thenReturn(ContainerLiveness.NOT_RUNNING);
        when(docker.inspectVolumeCmd(historyName)).thenReturn(mock(InspectVolumeCmd.class));
        List<String> released = new ArrayList<>();
        ClusterStorage.Yarn yarn = new ClusterStorage.Yarn(4096, 4).withSparkHistory(true).withHistories(true, true);

        Optional<ContainerLifecycleManager.EndpointInfo> starting = storage.historyInterface("j-1", "123456789012",
                "us-east-1", () -> IMAGE, released::add, HOST, yarn, EmrServerlessSparkRunner.SPARK_HISTORY_WEB_PORT);

        assertTrue(starting.isEmpty());
        verify(spec).withName(historyUi);
        verify(spec).withNamedVolume(historyName, EmrClusterStorage.HISTORY_PATH);
        // On a network of its own, so no step's container reaches it.
        verify(lifecycle).ensureNetwork(eq(historyName), argThat(labels -> "emr-history".equals(
                labels.get(ContainerStorageHelper.COMPONENT_LABEL))));
        verify(spec).withDockerNetwork(Optional.of(historyName));
        verify(spec).withEnv("FLOCI_HDFS_HOST", HOST);
        verify(spec).withEnv("FLOCI_SPARK_HISTORY", "1");
        verify(spec).withEnv("FLOCI_YARN_TIMELINE", "1");
        verify(spec).withEnv("FLOCI_TEZ_UI", "1");
        verify(spec).withLoopbackPortBinding(EmrServerlessSparkRunner.SPARK_HISTORY_WEB_PORT, 0);
        verify(spec).withLoopbackPortBinding(EmrClusterStorage.TIMELINE_WEB_PORT, 0);
        verify(spec).withLoopbackPortBinding(EmrClusterStorage.TEZ_UI_PORT, 0);
        verify(spec).withLabels(argThat(labels -> "emr-history".equals(
                labels.get(ContainerStorageHelper.COMPONENT_LABEL))));
        // The event logs from the history, the timeline server on its store, as the cluster's ran them.
        verify(spec).withEntrypoint(argThat(entrypoint -> entrypoint.get(2).contains(
                "-Dspark.history.fs.logDirectory=file:///var/lib/floci-history/spark-events")
                && entrypoint.get(2).contains("<property><name>yarn.timeline-service.leveldb-timeline-store.path"
                        + "</name><value>/var/lib/floci-history/timeline</value></property>")
                // With no ResourceManager there, the Tez UI asks the timeline server in its place.
                && entrypoint.get(2).contains("\"    rm: 'http://$FLOCI_HDFS_HOST:8188',\"")));
        verify(lifecycle).createAndStart(any());
        assertEquals(List.of(IMAGE), released);

        ContainerLifecycleManager.EndpointInfo published = new ContainerLifecycleManager.EndpointInfo("localhost",
                32804);
        when(lifecycle.probeContainer(historyUi)).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.resolveEndpoint(historyUi, EmrServerlessSparkRunner.SPARK_HISTORY_WEB_PORT, historyName))
                .thenReturn(published);
        ContainerExecStubs.completeEveryExec(docker, historyUi, 0L, "", "");
        assertEquals(Optional.of(published), storage.historyInterface("j-1", "123456789012", "us-east-1",
                () -> IMAGE, released::add, HOST, yarn, EmrServerlessSparkRunner.SPARK_HISTORY_WEB_PORT));
    }

    @Test
    void aHistoryContainerStartedThroughATeardownIsRemovedAndNoneStartsOnceTheHistoryHasGone() {
        String historyUi = ContainerStorageHelper.dockerName(config, "emr-j-1-history-ui");
        when(lifecycle.probeContainer(historyUi)).thenReturn(ContainerLiveness.NOT_RUNNING);
        InspectVolumeCmd inspect = mock(InspectVolumeCmd.class);
        when(docker.inspectVolumeCmd(historyName)).thenReturn(inspect);
        ClusterStorage.Yarn yarn = new ClusterStorage.Yarn(4096, 4).withSparkHistory(true);
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("h-1", Map.of()));
        // A teardown runs as it starts, before its name is known, so the teardown misses it.
        doAnswer(network -> {
            storage.stopManagedContainers();
            return null;
        }).when(lifecycle).ensureNetwork(eq(historyName), any());

        storage.historyInterface("j-1", "123456789012", "us-east-1", () -> IMAGE, image -> { }, HOST, yarn,
                EmrServerlessSparkRunner.SPARK_HISTORY_WEB_PORT);

        // Once in place of any left before it, and once as it started through the teardown.
        verify(lifecycle, times(2)).removeIfExistsStrict(historyUi);
        // Its history gone, as its 30 days passed: no container makes its volume again, empty.
        when(inspect.exec()).thenThrow(new NotFoundException("no such volume"));
        storage.historyInterface("j-1", "123456789012", "us-east-1", () -> IMAGE, image -> { }, HOST, yarn,
                EmrServerlessSparkRunner.SPARK_HISTORY_WEB_PORT);
        verify(lifecycle, times(1)).createAndStart(any());
    }

    @Test
    void aFailureToTellWhetherAHistoryIsKeptIsNotTakenForNone() {
        InspectVolumeCmd inspect = mock(InspectVolumeCmd.class);
        when(docker.inspectVolumeCmd(historyName)).thenReturn(inspect);
        when(inspect.exec()).thenThrow(new IllegalStateException("Docker went away"));

        assertThrows(IllegalStateException.class, () -> storage.historyKept("j-1"));
    }

    @Test
    void aRunningPrimaryNodesEventLogsAreKeptBeforeATeardownRemovesIt() {
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING, ContainerLiveness.RUNNING);
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-7", Map.of()));
        when(lifecycle.probeContainer("c-7")).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.resolveContainerNetworkIp("c-7", hdfsName)).thenReturn("172.18.0.8");
        ContainerExecStubs.completeEveryExec(docker, "c-7", 0L, "", "");
        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null,
                () -> new ClusterStorage.Yarn(4096, 4).withSparkHistory(true), NOT_STOPPED);
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(docker, hdfsName, 0L, "", "");

        storage.stopManagedContainers();

        assertTrue(commands.stream().anyMatch(command -> command.get(command.size() - 1)
                .contains("hdfs dfs -get -f '/var/log/spark/apps/*'")), commands.toString());
        // Once as it was created, in place of any left before it, and once by the teardown.
        verify(lifecycle, times(2)).removeIfExistsStrict(hdfsName);
    }

    @Test
    void theKeptHistoriesOfClustersNotKeptGoTheirContainersFirst() {
        Container gone = historyContainer("c-gone", "j-1");
        Container kept = historyContainer("c-kept", "j-2");
        ListContainersCmd containers = mock(ListContainersCmd.class, RETURNS_SELF);
        when(docker.listContainersCmd()).thenReturn(containers);
        when(containers.exec()).thenReturn(List.of(gone, kept));
        InspectVolumeResponse goneVolume = mock(InspectVolumeResponse.class);
        when(goneVolume.getName()).thenReturn(historyName);
        when(goneVolume.getLabels()).thenReturn(Map.of(ContainerStorageHelper.RESOURCE_ID_LABEL, "j-1"));
        InspectVolumeResponse keptVolume = mock(InspectVolumeResponse.class);
        when(keptVolume.getName()).thenReturn("floci-aws-emr-j-2-history");
        when(keptVolume.getLabels()).thenReturn(Map.of(ContainerStorageHelper.RESOURCE_ID_LABEL, "j-2"));
        nodeVolumes(goneVolume, keptVolume);

        storage.removeHistoriesBut(Set.of("j-2"));

        verify(lifecycle).removeIfExistsStrict("c-gone");
        verify(lifecycle, never()).removeIfExistsStrict("c-kept");
        verify(lifecycle).removeVolume(historyName);
        verify(lifecycle).removeNetwork(historyName);
        verify(lifecycle, never()).removeVolume("floci-aws-emr-j-2-history");
    }

    @Test
    void historyCleanupWarningIncludesTheDockerFailure() {
        when(docker.listContainersCmd()).thenThrow(new IllegalStateException("Docker went away"));
        nodeVolumes();

        List<String> warnings = LogCapture.warnings(LogCapture.captureFromThisThread(
                EmrClusterStorage.class, () -> storage.removeHistoriesBut(Set.of())));

        assertEquals(List.of("Could not remove the containers of EMR clusters' kept histories: Docker went away"),
                warnings);
    }

    private static Container historyContainer(String id, String clusterId) {
        Container container = mock(Container.class);
        when(container.getId()).thenReturn(id);
        when(container.getLabels()).thenReturn(Map.of(ContainerStorageHelper.RESOURCE_ID_LABEL, clusterId,
                ContainerStorageHelper.COMPONENT_LABEL, "emr-history"));
        return container;
    }

    @Test
    void aClusterWithSparkHasItsPrimaryNodeRunASparkHistoryServerOnItsApplicationsEventLogs() {
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-7", Map.of()));
        when(lifecycle.probeContainer("c-7")).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.resolveContainerNetworkIp("c-7", hdfsName)).thenReturn("172.18.0.8");
        ContainerExecStubs.completeEveryExec(docker, "c-7", 0L, "", "");

        SparkJobRunner.Storage started = storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE,
                "floci-network", null, () -> new ClusterStorage.Yarn(4096, 4).withSparkHistory(true), NOT_STOPPED);

        // The cluster's Spark applications keep their event logs where it reads them.
        assertEquals(HOST, started.sparkHistoryServer());
        verify(spec).withEnv("FLOCI_SPARK_HISTORY", "1");
        verify(spec).withLoopbackPortBinding(EmrServerlessSparkRunner.SPARK_HISTORY_WEB_PORT, 0);
        // The event logs' folder, "/var/log/spark/apps", made in the HDFS with the others; the server started once it
        // is there, reading it, listening where HDFS does, one of the node's daemons, and waited for before the node is
        // ready.
        verify(spec).withEntrypoint(argThat(entrypoint -> {
            String script = entrypoint.get(2);
            int folders = script.indexOf("[ -z \"$FLOCI_YARN_MEMORY_MB\" ] || dirs=\"$dirs /var/log/spark/apps\"; ");
            int made = script.indexOf("hdfs dfs -mkdir -p $dirs || exit 1; ");
            int launched = script.indexOf("; fi; SPARK_LOCAL_IP=$FLOCI_HDFS_BIND"
                    + " SPARK_HISTORY_OPTS=\"-Dspark.history.fs.logDirectory=hdfs://$FLOCI_HDFS_HOST:8020"
                    + "/var/log/spark/apps -Dspark.history.ui.port=18080\" /usr/lib/spark/bin/spark-class"
                    + " org.apache.spark.deploy.history.HistoryServer $history & n=$((n + 1)); fi; ");
            int answered = script.indexOf("until curl -sfk -m 5 http${FLOCI_SPARK_HISTORY_HTTPS_PORT:+s}://"
                    + "$(cat /tmp/floci-hdfs-bind):${FLOCI_SPARK_HISTORY_HTTPS_PORT:-18080}/api/v1/version");
            int ready = script.indexOf("touch /tmp/floci-hdfs-ready");
            return folders >= 0 && folders < made && made < launched && launched < answered && answered < ready;
        }));
    }

    @Test
    void aClusterWithFlocisFlinkHasItsPrimaryNodeRunFlinksHistoryServerOnItsCompletedJobs() {
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-7", Map.of()));
        when(lifecycle.probeContainer("c-7")).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.resolveContainerNetworkIp("c-7", hdfsName)).thenReturn("172.18.0.8");
        ContainerExecStubs.completeEveryExec(docker, "c-7", 0L, "", "");

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null,
                () -> new ClusterStorage.Yarn(4096, 4).withFlinkHistory(new ClusterStorage.FlinkHistory(18082,
                        Map.of("FLOCI_FLINK_LOG4J", "rootLogger.level = WARN"))), NOT_STOPPED);

        // With the cluster's lines, on the port it takes, published on the host's loopback interface alone.
        verify(spec).withEnv("FLOCI_FLINK_HISTORY", "18082");
        verify(spec).withEnv("FLOCI_FLINK_LOG4J", "rootLogger.level = WARN");
        verify(spec).withLoopbackPortBinding(18082, 0);
        // The folder the JobManagers archive to, made in the HDFS with the others; the server started once it is
        // there, on a copy of Flink's configuration that reads it, with the address and port it is published at after
        // the cluster's lines, its console logging as its log4j.properties says, and waited for before the node is
        // ready.
        verify(spec).withEntrypoint(argThat(entrypoint -> {
            String script = entrypoint.get(2);
            int folders = script.indexOf("[ -z \"$FLOCI_FLINK_HISTORY\" ] || dirs=\"$dirs /completed-jobs/\"; ");
            int made = script.indexOf("hdfs dfs -mkdir -p $dirs || exit 1; ");
            // No single quote, which would end the one the node's daemons run in.
            int copied = script.indexOf("if [ -n \"$FLOCI_FLINK_HISTORY\" ]; then"
                    + " mkdir -p /tmp/floci-flink-history-conf;"
                    + " cp -rL \"${FLINK_CONF_DIR:-/etc/flink/conf}/.\" /tmp/floci-flink-history-conf 2>/dev/null; "
                    + "printf \"\\n%s\\n\""
                    + " \"historyserver.archive.fs.dir: hdfs://$FLOCI_HDFS_HOST:8020/completed-jobs/\""
                    + " >> /tmp/floci-flink-history-conf/flink-conf.yaml; ");
            int lines = script.indexOf("flink_lines log4j-cli.properties \"${FLOCI_FLINK_LOG4J_CLI:-}\"; ");
            int published = script.indexOf("printf \"\\n%s\\n\" \"historyserver.web.address: $FLOCI_HDFS_BIND\""
                    + " \"historyserver.web.port: $FLOCI_FLINK_HISTORY\""
                    + " >> /tmp/floci-flink-history-conf/flink-conf.yaml; ");
            // What it logs, and its output, on the node's, which a node that ends shows.
            int launched = script.indexOf("cp /tmp/floci-flink-history-conf/log4j.properties"
                    + " /tmp/floci-flink-history-conf/log4j-console.properties; "
                    + "printf \"\\n%s\\n\" \"rootLogger.appenderRef.floci.ref = FlociConsoleAppender\""
                    + " \"appender.floci.name = FlociConsoleAppender\" \"appender.floci.type = Console\""
                    + " \"appender.floci.layout.type = PatternLayout\""
                    + " \"appender.floci.layout.pattern = %d{yyyy-MM-dd HH:mm:ss,SSS} %-5p %-60c %x - %m%n\""
                    + " >> /tmp/floci-flink-history-conf/log4j-console.properties; "
                    + "FLINK_CONF_DIR=/tmp/floci-flink-history-conf HADOOP_CLASSPATH=\"$(hadoop classpath)\""
                    + " /usr/lib/flink/bin/historyserver.sh start-foreground & n=$((n + 1)); fi; ");
            int answered = script.indexOf(
                    "until curl -sf -m 5 http://$(cat /tmp/floci-hdfs-bind):$FLOCI_FLINK_HISTORY/config");
            int ready = script.indexOf("touch /tmp/floci-hdfs-ready");
            return folders >= 0 && folders < made && made < copied && copied < lines && lines < published
                    && published < launched && launched < answered && answered < ready;
        }));
    }

    @Test
    void aNodeWhoseImageKeepsItsHadoopApartRunsEveryDaemonFromIt() {
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-9", Map.of()));
        when(lifecycle.probeContainer("c-9")).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.resolveContainerNetworkIp("c-9", hdfsName)).thenReturn("172.18.0.9");
        ContainerExecStubs.completeEveryExec(docker, "c-9", 0L, "", "");
        when(awsEnv.flociEndpoint(false)).thenReturn("http://host.docker.internal:4566");

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null,
                () -> new ClusterStorage.Yarn(4096, 4).withHadoopFolder("/opt"), NOT_STOPPED);

        verify(spec).withEnv("FLOCI_HADOOP_FOLDER", "/opt");
        // Its homes and commands, before the daemons start as the image's user, who keeps the environment.
        verify(spec).withEntrypoint(argThat(entrypoint -> {
            String script = entrypoint.get(2);
            int export = script.indexOf("export HADOOP_HOME=$h/hadoop HADOOP_COMMON_HOME=$h/hadoop"
                    + " HADOOP_LIBEXEC_DIR=$h/hadoop/libexec HADOOP_HDFS_HOME=$h/hadoop-hdfs"
                    + " HADOOP_MAPRED_HOME=$h/hadoop-mapreduce HADOOP_YARN_HOME=$h/hadoop-yarn"
                    + " PATH=$h/hadoop-hdfs/bin:$h/hadoop-yarn/bin:$h/hadoop-mapreduce/bin:$h/hadoop/bin:$PATH");
            return script.contains("  h=$FLOCI_HADOOP_FOLDER") && export > 0 && export < script.indexOf("exec setpriv");
        }));
    }

    @Test
    void aClusterThatDoesNotRunYarnHasNoResourceManager() {
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-8", Map.of()));
        when(lifecycle.probeContainer("c-8")).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.resolveContainerNetworkIp("c-8", hdfsName)).thenReturn("172.18.0.9");
        ContainerExecStubs.completeEveryExec(docker, "c-8", 0L, "", "");

        SparkJobRunner.Storage started = storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE,
                "floci-network", null, null, NOT_STOPPED);

        assertNull(started.resourceManager());
        assertNull(started.flociEndpoint());
        verify(spec, never()).withEnv(eq("FLOCI_YARN_MEMORY_MB"), anyString());
        verify(spec, never()).withHostDockerInternalOnLinux();
        verify(spec, never()).withLoopbackPortBinding(anyInt(), anyInt());
    }

    @Test
    void aPrimaryNodesWebInterfaceIsReachedOnceTheNodeIsReady() {
        ContainerLifecycleManager.EndpointInfo published = new ContainerLifecycleManager.EndpointInfo("localhost",
                32801);
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.resolveEndpoint(hdfsName, EmrClusterStorage.RESOURCE_MANAGER_WEB_PORT, hdfsName))
                .thenReturn(published);
        when(currentContainer.resolveContainerId()).thenReturn(Optional.empty());
        ContainerExecStubs.completeEveryExec(docker, hdfsName, 1L, "", "");

        // Starting: its HDFS_READY is not there yet.
        assertTrue(storage.webInterface("j-1", EmrClusterStorage.RESOURCE_MANAGER_WEB_PORT).isEmpty());
        ContainerExecStubs.completeEveryExec(docker, hdfsName, 0L, "", "");

        assertEquals(Optional.of(published),
                storage.webInterface("j-1", EmrClusterStorage.RESOURCE_MANAGER_WEB_PORT));
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        assertTrue(storage.webInterface("j-1", EmrClusterStorage.RESOURCE_MANAGER_WEB_PORT).isEmpty());
    }

    @Test
    void aPrimaryNodeHasANetworkOfItsOwnUnlessItsStepsHaveNoneOrShareANamespace() {
        when(containerBuilder.resolveDockerNetwork(Optional.of("host"))).thenReturn(Optional.of("host"));
        when(containerBuilder.resolveDockerNetwork(Optional.of("container:floci")))
                .thenReturn(Optional.of("container:floci"));
        when(containerBuilder.resolveDockerNetwork(Optional.of("none"))).thenReturn(Optional.of("none"));

        assertTrue(storage.ownNetwork("floci-network"));
        assertFalse(storage.ownNetwork("host"));
        assertFalse(storage.ownNetwork("container:floci"));
        assertFalse(storage.ownNetwork("none"));
    }

    @Test
    void aPrimaryNodeFoundRunningInAnotherImageThanItsStepsStartsAgain() {
        // An earlier Floci's, from the Hive image, before the node ran in the steps' image.
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.RUNNING);
        runningOn(hdfsName, hdfsName);
        when(docker.inspectContainerCmd(hdfsName).exec().getImageId()).thenReturn("sha256:hive-image");
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-9", Map.of()));
        when(lifecycle.probeContainer("c-9")).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.resolveContainerNetworkIp("c-9", hdfsName)).thenReturn("172.18.0.10");
        ContainerExecStubs.completeEveryExec(docker, "c-9", 0L, "", "");

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, null, NOT_STOPPED);

        verify(lifecycle).removeIfExistsStrict(hdfsName);
        verify(lifecycle).createAndStart(any());
    }

    @Test
    void aPrimaryNodeFoundRunningOffItsStepsNetworkStartsAgain() {
        // An earlier Floci's, on its cluster's network alone.
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.RUNNING);
        runningOn(hdfsName, hdfsName);
        NetworkSettings alone = mock(NetworkSettings.class);
        when(alone.getNetworks()).thenReturn(Map.of(hdfsName, new ContainerNetwork()));
        when(docker.inspectContainerCmd(hdfsName).exec().getNetworkSettings()).thenReturn(alone);
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-9", Map.of()));
        when(lifecycle.probeContainer("c-9")).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.resolveContainerNetworkIp("c-9", hdfsName)).thenReturn("172.18.0.10");
        ContainerExecStubs.completeEveryExec(docker, "c-9", 0L, "", "");

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, null, NOT_STOPPED);

        verify(lifecycle).removeIfExistsStrict(hdfsName);
        verify(spec).withJoinedNetwork("floci-network");
    }

    @Test
    void aPrimaryNodeFoundRunningWithOtherDaemonsThanItsClusterNowAsksForStartsAgainOnItsData() {
        // An earlier Floci's, from before the cluster's Spark History Server was turned on.
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.RUNNING);
        ClusterStorage.Yarn before = new ClusterStorage.Yarn(4096, 4);
        runningOn(hdfsName, hdfsName, EmrClusterStorage.primarySpec(false, null, before));
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-9", Map.of()));
        when(lifecycle.probeContainer("c-9")).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.resolveContainerNetworkIp("c-9", hdfsName)).thenReturn("172.18.0.10");
        ContainerExecStubs.completeEveryExec(docker, "c-9", 0L, "", "");
        ClusterStorage.Yarn now = before.withSparkHistory(true);

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, () -> now, NOT_STOPPED);

        verify(lifecycle).removeIfExistsStrict(hdfsName);
        verify(lifecycle).createAndStart(any());
        verify(spec).withNamedVolume(hdfsName, "/mnt");
        verify(spec).withLabel(EmrClusterStorage.NODE_SPEC_LABEL, EmrClusterStorage.primarySpec(false, null, now));
    }

    @Test
    void aPrimaryNodeAnEarlierFlociLeftWithNoSpecStartsAgainOnItsData() {
        // From a Floci before node specs, whose daemons may be any.
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.RUNNING);
        runningOn(hdfsName, hdfsName, Map::of);
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-9", Map.of()));
        when(lifecycle.probeContainer("c-9")).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.resolveContainerNetworkIp("c-9", hdfsName)).thenReturn("172.18.0.10");
        ContainerExecStubs.completeEveryExec(docker, "c-9", 0L, "", "");

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, null, NOT_STOPPED);

        verify(lifecycle).removeIfExistsStrict(hdfsName);
        verify(lifecycle).createAndStart(any());
    }

    @Test
    void aClusterWhoseStepsHaveNoNetworkOfFlocisReachesFlociAtItsAddressOnTheClustersNetwork() {
        when(containerBuilder.resolveDockerNetwork(Optional.empty())).thenReturn(Optional.empty());
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-7", Map.of()));
        when(lifecycle.probeContainer("c-7")).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.resolveContainerNetworkIp("c-7", hdfsName)).thenReturn("172.18.0.8");
        ContainerExecStubs.completeEveryExec(docker, "c-7", 0L, "", "");
        // Floci on the host, reached at the host's address.
        when(awsEnv.flociEndpoint(false)).thenReturn("http://host.docker.internal:4566");

        SparkJobRunner.Storage started = storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, null, null,
                () -> new ClusterStorage.Yarn(4096, 4), NOT_STOPPED);

        assertEquals("http://host.docker.internal:4566", started.flociEndpoint());
        verify(spec, never()).withJoinedNetwork(any());
        verify(spec, never()).withEmbeddedDns();
    }

    @Test
    void aNodesContainerLogsGoToTheirS3FolderGzippedOnceEachAndNeverALaunchScript() throws IOException {
        String container = "application_1_0001/container_1_0001_01_000001/";
        nodeLogs(Map.of(container + "stdout", "Pi is roughly 3.14",
                container + "launch_container.sh", "export AWS_SECRET_ACCESS_KEY=secret"));
        List<String> put = new ArrayList<>();
        when(s3.putObjectFromStream(eq("logs"), anyString(), any(), eq("application/x-gzip"), any()))
                .thenAnswer(putting -> {
                    try (InputStream gzipped = new GZIPInputStream(putting.<InputStream>getArgument(2))) {
                        put.add(putting.getArgument(1) + "=" + new String(gzipped.readAllBytes(), UTF_8));
                    }
                    return null;
                });

        storage.archiveContainerLogs("j-1", "123456789012", "us-east-1", "s3://logs/emr/j-1/containers/");
        storage.archiveContainerLogs("j-1", "123456789012", "us-east-1", "s3://logs/emr/j-1/containers/");

        String key = "emr/j-1/containers/application_1_0001/container_1_0001_01_000001/stdout.gz=";
        assertEquals(List.of(key + "Pi is roughly 3.14"), put);
        verify(docker, never()).copyArchiveFromContainerCmd(hdfsName, "/mnt/yarn/logs/" + container + "launch_container.sh");

        // A log that has grown goes again.
        nodeLogs(Map.of(container + "stdout", "Pi is roughly 3.1415"));
        storage.archiveContainerLogs("j-1", "123456789012", "us-east-1", "s3://logs/emr/j-1/containers/");

        assertEquals(List.of(key + "Pi is roughly 3.14", key + "Pi is roughly 3.1415"), put);
    }

    @Test
    void aStepsEndReadsOnlyTheLogsThatChangedAndListsThemWithTheirSizes() throws IOException {
        String earlier = "application_1_0001/container_1_0001_01_000001/stdout";
        String later = "application_1_0002/container_1_0002_01_000001/stdout";
        List<List<String>> listings = nodeLogs(Map.of(earlier, "one"));
        storage.archiveContainerLogs("j-1", "123456789012", "us-east-1", "s3://logs/j-1/containers/");
        // A primary node whose core nodes run the NodeManagers has no such folder, which is none to list and no
        // failure.
        assertEquals(List.of(List.of("bash", "-c", "[ ! -d /mnt/yarn/logs ] || exec find /mnt/yarn/logs -mindepth 3"
                + " -maxdepth 3 -type f -printf '%s %P\\n'")), listings);

        nodeLogs(Map.of(earlier, "one", later, "two"));
        storage.archiveContainerLogs("j-1", "123456789012", "us-east-1", "s3://logs/j-1/containers/");

        verify(docker).copyArchiveFromContainerCmd(hdfsName, "/mnt/yarn/logs/" + earlier);
        verify(docker).copyArchiveFromContainerCmd(hdfsName, "/mnt/yarn/logs/" + later);
        verify(s3, times(2)).putObjectFromStream(anyString(), anyString(), any(), anyString(), any());
    }

    @Test
    void twoStepsEndingAtOnceArchiveANodesLogsOneAfterTheOther() throws Exception {
        nodeLogs(Map.of("application_1_0001/container_1_0001_01_000001/stdout", "older"));
        CountDownLatch uploading = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        when(s3.putObjectFromStream(anyString(), anyString(), any(), anyString(), any())).thenAnswer(putting -> {
            uploading.countDown();
            assertTrue(finish.await(10, TimeUnit.SECONDS));
            return null;
        });
        AtomicReference<Thread> second = new AtomicReference<>();
        ExecutorService steps = Executors.newFixedThreadPool(2);
        try {
            Future<?> first = steps.submit(() -> storage.archiveContainerLogs("j-1", "123456789012", "us-east-1",
                    "s3://logs/j-1/containers/"));
            assertTrue(uploading.await(10, TimeUnit.SECONDS));
            Future<?> later = steps.submit(() -> {
                second.set(Thread.currentThread());
                storage.archiveContainerLogs("j-1", "123456789012", "us-east-1", "s3://logs/j-1/containers/");
            });

            awaitBlocked(second);
            finish.countDown();

            first.get(10, TimeUnit.SECONDS);
            later.get(10, TimeUnit.SECONDS);
        } finally {
            finish.countDown();
            steps.shutdownNow();
        }
    }

    @Test
    void aRemovedNodesContainerLogsAreForgotten() throws IOException {
        nodeLogs(Map.of("application_1_0001/container_1_0001_01_000001/stdout", "out"));

        storage.archiveContainerLogs("j-1", "123456789012", "us-east-1", "s3://logs/j-1/containers/");
        storage.remove("j-1");
        storage.archiveContainerLogs("j-1", "123456789012", "us-east-1", "s3://logs/j-1/containers/");

        verify(s3, times(2)).putObjectFromStream(anyString(), anyString(), any(), anyString(), any());
    }

    @Test
    void containerLogsThatCannotBeListedLeaveTheStepAsItEnded() {
        // What it listed before it failed is not to be trusted to be all there is, or to be there at all.
        String log = "application_1_0001/container_1_0001_01_000001/stdout";
        ContainerExecStubs.completeEveryExec(docker, hdfsName, 1L, "3 " + log + "\n", "find: no such folder");

        assertDoesNotThrow(() -> storage.archiveContainerLogs("j-1", "123456789012", "us-east-1",
                "s3://logs/emr/j-1/containers/"));

        verify(docker, never()).copyArchiveFromContainerCmd(hdfsName, "/mnt/yarn/logs/" + log);
    }

    @Test
    void containerLogsThatCannotBeReadLeaveTheStepAsItEnded() {
        String log = "application_1_0001/container_1_0001_01_000001/stdout";
        ContainerExecStubs.completeEveryExec(docker, hdfsName, 0L, "3 " + log + "\n", "");
        when(docker.copyArchiveFromContainerCmd(hdfsName, "/mnt/yarn/logs/" + log)).thenThrow(new NotFoundException("gone"));

        assertDoesNotThrow(() -> storage.archiveContainerLogs("j-1", "123456789012", "us-east-1",
                "s3://logs/emr/j-1/containers/"));

        verify(s3, never()).putObjectFromStream(anyString(), anyString(), any(), anyString(), any());
    }

    @Test
    void aClusterWithHivesPrimaryNodeRunsItsMetastoreServiceToo() {
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-6", Map.of()));
        when(lifecycle.probeContainer("c-6")).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.resolveContainerNetworkIp("c-6", hdfsName)).thenReturn("172.18.0.7");
        ContainerExecStubs.completeEveryExec(docker, "c-6", 0L, "", "");
        // A session for the cluster's instance profile's role, as its steps' S3 would have.
        Optional<SessionCreds> session = Optional.of(new SessionCreds("ASIAMETASTORE", "secret", "token"));
        when(roleCredentials.forRole("arn:aws:iam::123456789012:role/EMR_EC2_DefaultRole", "123456789012",
                hdfsName)).thenReturn(session);
        // Floci on the host, reached at the host's address.
        when(awsEnv.flociEndpoint(false)).thenReturn("http://host.docker.internal:4566");
        when(awsEnv.sdkBaselineEnv("us-east-1", Optional.empty(), "http://host.docker.internal:4566", session,
                "123456789012")).thenReturn(List.of("AWS_ACCESS_KEY_ID=ASIAMETASTORE"));

        SparkJobRunner.Storage started = storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE,
                "floci-network",
                new ClusterStorage.HiveMetastore("arn:aws:iam::123456789012:role/EMR_EC2_DefaultRole", Map.of()), null,
                NOT_STOPPED);

        assertEquals("thrift://ip-10-0-0-1.ec2.internal:9083", started.hiveMetastore());
        verify(spec).withEnv(List.of("AWS_ACCESS_KEY_ID=ASIAMETASTORE"));
        verify(spec).withHostDockerInternalOnLinux();
        verify(spec).withJavaTrustStore();
        // Off the steps' network, as its metastore would listen there too.
        verify(spec, never()).withJoinedNetwork(any());
        verify(spec, never()).withEmbeddedDns();
        verify(lifecycle, never()).ensureConnected(anyString(), anyString(), anyString());
        // No Trino, so no port for one.
        verify(spec, never()).withLoopbackPortBinding(anyInt(), anyInt());
        // Floci's S3 through S3A, as for the cluster's steps.
        verify(spec).withEnv(eq("FLOCI_HIVE_METASTORE"), argThat(settings -> settings.startsWith(
                "--hiveconf fs.s3a.endpoint=http://host.docker.internal:4566"
                        + " --hiveconf fs.s3a.endpoint.region=us-east-1 ")
                && settings.contains(" --hiveconf fs.s3.impl=org.apache.hadoop.fs.s3a.S3AFileSystem ")));
        // Hive's exec jar where a Hive session would upload it, so two at once do not race to, its folder made with
        // the others in one go.
        verify(spec).withEntrypoint(argThat(entrypoint -> entrypoint.get(2).contains(
                "if [ -n \"$FLOCI_HIVE_METASTORE\" ]; then dirs=\"$dirs /user/hive/warehouse /tmp/hadoop/.hiveJars\";")
                && entrypoint.get(2).indexOf("hdfs dfs -mkdir -p $dirs || exit 1; ") < entrypoint.get(2).indexOf(
                        "fi; if [ -n \"$FLOCI_HIVE_METASTORE\" ]; then if [ -z \"$FLOCI_NO_HDFS\" ]; then "
                        + "jar=$(ls /usr/lib/hive/lib/hive-exec-[0-9]*.jar | head -1); hdfs dfs -put -f \"$jar\" "
                        + "/tmp/hadoop/.hiveJars/$(basename \"$jar\" .jar)"
                        + "-$(sha256sum \"$jar\" | cut -d\" \" -f1).jar || exit 1; fi; until (exec 3<>/dev/tcp")));
        // Started with the NameNode, as it needs no HDFS to start, and waited for once the HDFS is ready.
        verify(spec).withEntrypoint(argThat(entrypoint -> entrypoint.get(2).indexOf("hive --service metastore")
                < entrypoint.get(2).indexOf("until curl -sf -m 5 \"http://$(cat /tmp/floci-hdfs-bind):9870/jmx")));
        // With the Hive image's Hadoop configuration, as Hive steps run, its core-site.xml with the properties the
        // node's daemons get after the image's, which Hadoop takes its proxy users from, and an hdfs-site.xml with
        // those the node's daemons get from the cluster's security configuration, where it has any; in a folder Derby
        // can write its log in; its database on the primary node's own volume, its warehouse in the HDFS, ready only
        // once it listens, and the node gone if it exits while starting.
        verify(spec).withEntrypoint(argThat(entrypoint -> entrypoint.get(2).contains(String.join("\n",
                "if [ -n \"$FLOCI_HIVE_METASTORE\" ]; then",
                "  mkdir -p /tmp/floci-metastore-conf && cp -rL /etc/hadoop/conf.hive/. /tmp/floci-metastore-conf/"
                        + " || exit",
                "  printf '%s\\n' '<configuration xmlns:xi=\"http://www.w3.org/2001/XInclude\">'"
                        + " '<xi:include href=\"file:///etc/hadoop/conf.hive/core-site.xml\"/>'"
                        + " \"$FLOCI_HDFS_CORE_SITE\" '</configuration>' > /tmp/floci-metastore-conf/core-site.xml"
                        + " || exit",
                "  [ -z \"$FLOCI_HDFS_SITE\" ] || printf '%s\\n'"
                        + " '<configuration xmlns:xi=\"http://www.w3.org/2001/XInclude\">'  \"$FLOCI_HDFS_SITE\""
                        + " '</configuration>' > /tmp/floci-metastore-conf/hdfs-site.xml || exit",
                "  if [ -f /usr/share/aws/emr/security/conf/hive-ssl.xml ]; then"))
                && entrypoint.get(2).contains(
                "cd /tmp; LOGS_DIR=/tmp/floci-hive-logs HADOOP_CONF_DIR=/tmp/floci-metastore-conf"
                        + " hive --service metastore -p 9083"
                        + " --hiveconf fs.defaultFS=hdfs://$FLOCI_HDFS_HOST:8020 $FLOCI_HIVE_METASTORE"
                        + " --hiveconf \"javax.jdo.option.ConnectionURL=jdbc:derby:;"
                        + "databaseName=/mnt/var/lib/hive/metastore_db;create=true\"")
                && entrypoint.get(2).contains(
                        "hive.metastore.warehouse.dir=hdfs://$FLOCI_HDFS_HOST:8020/user/hive/warehouse"
                                + " \"${site[@]}\" & n=$((n + 1));")
                && entrypoint.get(2).contains("until (exec 3<>/dev/tcp/127.0.0.1/9083) 2>/dev/null; do "
                        + "[ \"$(jobs -rp | wc -l)\" = $n ] || exit 1; sleep 0.2; done; "
                        + "fi; if [ -n \"$FLOCI_YARN_MEMORY_MB\" ]; then")));
        // Where the node holds the TLS settings of the cluster's Hive, it reads them, after the image's hive-site.xml,
        // from a copy of Hive's configuration of its own, as Hive's runs do, its hive-site still winning as --hiveconf
        // settings.
        verify(spec).withEntrypoint(argThat(entrypoint -> entrypoint.get(2).contains(String.join("\n",
                "  if [ -f /usr/share/aws/emr/security/conf/hive-ssl.xml ]; then",
                EmrServerlessSparkRunner.hiveConfCopy("    ", "/tmp/floci-metastore-hive-conf", ""),
                "  fi",
                "fi",
                "exec setpriv "))));

        // A table's location in S3 is the metastore's to look at, with S3A, so it too leaves Hive one SDK first, as
        // root, which owns Hive's lib folder.
        verify(spec).withEntrypoint(argThat(entrypoint -> entrypoint.get(2).contains(
                "chown hadoop:hadoop /mnt || exit\n" + EmrServerlessSparkRunner.NODE_INFO + "\n"
                        + EmrServerlessSparkRunner.HIVE_ONE_SDK + "\n")));

        // The session goes with the container.
        storage.remove("j-1");
        verify(roleCredentials).unregister("123456789012", "ASIAMETASTORE");
    }

    @Test
    void trinoRunsBesideTheMetastoreOnThePrimaryNodesNetworkAndGoesBeforeIt() {
        String trinoName = ContainerStorageHelper.dockerName(config, "emr-j-1-trino");
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-6", Map.of()),
                new ContainerLifecycleManager.ContainerInfo("t-1", Map.of()));
        TrinoStubs trino = trinoStarts(trinoName);
        ContainerBuilder.Builder trinoSpec = trino.spec();
        List<List<String>> asked = trino.asked();
        List<String> removed = trino.removed();

        ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", TRINO_METASTORE, null,
                NOT_STOPPED);

        verify(trinoSpec).withName(trinoName);
        // On the primary node's network, as a daemon of it, with its memory, its configuration and its hive catalog.
        verify(trinoSpec).withNetworkMode("container:c6c6c6");
        verify(trinoSpec).withMemoryMb(2048);
        verify(trinoSpec).withEnv(List.of("AWS_ACCESS_KEY_ID=ASIATRINO"));
        // A coordinator that runs the queries too, as the cluster has no workers, with a shared secret of its own.
        verify(trinoSpec).withEnv(eq(EmrTrino.CONFIG_VARIABLE), argThat(config -> coordinatorConfig(true, config)));
        verify(trinoSpec).withEnv(EmrTrino.NODE_VARIABLE, "");
        verify(trinoSpec).withEnv(EmrTrino.LOG_VARIABLE, "");
        // No trino-exchange-manager, so no exchange manager, as on EMR.
        verify(trinoSpec, never()).withEnv(eq(EmrTrino.EXCHANGE_VARIABLE), anyString());
        verify(trinoSpec).withEnv(EmrTrino.CATALOG_PREFIX + "hive", EmrQueryEngine.properties(EmrTrino.catalog("hive",
                Map.of(), "localhost", false, "http://host.docker.internal:4566", "us-east-1")));
        verify(trinoSpec).withEntrypoint(List.of("/bin/bash", "-c", EmrTrino.ENTRYPOINT));
        verify(trinoSpec).withJavaTrustStore();
        verify(trinoSpec).withLabels(argThat(labels ->
                EmrTrino.COMPONENT.equals(labels.get(ContainerStorageHelper.COMPONENT_LABEL))));
        // Waited for, until its image's health check has passed for ten seconds: the first fails, the next three
        // pass.
        assertEquals(List.of(EmrTrino.READY_CHECK, EmrTrino.READY_CHECK, EmrTrino.READY_CHECK, EmrTrino.READY_CHECK),
                asked);

        ticking.remove("j-1");

        // It goes before the primary node, whose network it shares, and its session with it.
        assertEquals(List.of(trinoName, hdfsName), removed.subList(removed.size() - 2, removed.size()));
        verify(roleCredentials).unregister("123456789012", "ASIATRINO");
    }

    @Test
    void trinosPortIsPublishedOnThePrimaryNodeAndReachedOnceTrinoIsReadyUntilItGoes() {
        String trinoName = ContainerStorageHelper.dockerName(config, "emr-j-1-trino");
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-6", Map.of()),
                new ContainerLifecycleManager.ContainerInfo("t-1", Map.of()));
        trinoStarts(trinoName);
        ContainerLifecycleManager.EndpointInfo published = new ContainerLifecycleManager.EndpointInfo("localhost",
                32802);
        when(lifecycle.resolveEndpoint(hdfsName, 8889, hdfsName)).thenReturn(published);
        when(currentContainer.resolveContainerId()).thenReturn(Optional.empty());

        // Not started yet.
        assertTrue(ticking.queryEngineInterface("j-1", 8889).isEmpty());
        ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", TRINO_METASTORE, null,
                NOT_STOPPED);

        // Its port, on the node's container, whose network Trino's shares, as the node's web interfaces' are.
        verify(spec).withLoopbackPortBinding(8889, 0);
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.RUNNING);
        ContainerExecStubs.completeEveryExec(docker, hdfsName, 0L, "", "");
        assertEquals(Optional.of(published), ticking.queryEngineInterface("j-1", 8889));
        // A Trino that has stopped is not reached.
        when(lifecycle.probeContainer(trinoName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        assertTrue(ticking.queryEngineInterface("j-1", 8889).isEmpty());
        when(lifecycle.probeContainer(trinoName)).thenReturn(ContainerLiveness.RUNNING);

        ticking.remove("j-1");

        assertTrue(ticking.queryEngineInterface("j-1", 8889).isEmpty());
    }

    @Test
    void trinosEnvironmentIsTheClustersTrinoEnvExportsAfterFlocisAwsSettingsAndBeforeItsOwnFiles() {
        String trinoName = ContainerStorageHelper.dockerName(config, "emr-j-1-trino");
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-6", Map.of()),
                new ContainerLifecycleManager.ContainerInfo("t-1", Map.of()));
        ContainerBuilder.Builder trinoSpec = trinoStarts(trinoName).spec();
        Map<String, String> authenticator = new LinkedHashMap<>();
        authenticator.put("password-authenticator.name", "file");
        authenticator.put("file.password-file", "/etc/trino/password.db");
        ClusterStorage.HiveMetastore metastore = new ClusterStorage.HiveMetastore("arn:aws:iam::123456789012:role/r",
                Map.of(), new ClusterStorage.QueryEngine(EmrTrino.ENGINE, "trinodb/trino:446", 2048, Map.of(),
                        Map.of(), Map.of("node.environment", "production"), Map.of("io.trino", "DEBUG"),
                        Map.of("DB_PASSWORD", "s3cret"), Map.of("exchange.base-directories", "s3://spool/exchange"),
                        authenticator, null, 0, 1024, null));

        ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", metastore, null, NOT_STOPPED);

        // Docker keeps the last of a variable given twice: an export may change Floci's AWS settings, as its
        // trino-env.sh would, but not the files Floci writes.
        InOrder order = inOrder(trinoSpec);
        order.verify(trinoSpec).withEnv(List.of("AWS_ACCESS_KEY_ID=ASIATRINO"));
        order.verify(trinoSpec).withEnv(List.of("DB_PASSWORD=s3cret"));
        order.verify(trinoSpec).withEnv(EmrTrino.LOG_VARIABLE, "io.trino=DEBUG");
        order.verify(trinoSpec).withEnv(EmrTrino.PASSWORD_AUTHENTICATOR_VARIABLE,
                "password-authenticator.name=file\nfile.password-file=/etc/trino/password.db");
        order.verify(trinoSpec).withEnv(eq(EmrTrino.CONFIG_VARIABLE),
                argThat(config -> coordinatorConfig(true, config)));
        order.verify(trinoSpec).withEnv(EmrTrino.NODE_VARIABLE, "node.environment=production");
        // With no image the cluster's bootstrap actions left, nothing to copy its password file from: Trino's own
        // image may hold it.
        verify(lifecycle, never()).createAndStart(any(), any(Consumer.class));
        // Its exchange manager's spool in Floci's S3.
        verify(trinoSpec).withEnv(EmrTrino.EXCHANGE_VARIABLE, "exchange-manager.name=filesystem\n"
                + "exchange.base-directories=s3://spool/exchange\n"
                + "exchange.s3.endpoint=http://host.docker.internal:4566\n"
                + "exchange.s3.region=us-east-1\nexchange.s3.path-style-access=true");
    }

    @Test
    void trinosWorkersRunOnTheCoreAndTaskNodesNetworksFindingTheCoordinatorWithItsSecret() {
        WorkerStubs stubs = trinoAndWorkersStart(coreName, taskName);
        ContainerBuilder.Builder trinoSpec = stubs.trino().spec();
        Optional<SessionCreds> coreSession = Optional.of(new SessionCreds("ASIACOREWORKER", "s", "t"));
        when(roleCredentials.forRole("arn:aws:iam::123456789012:role/r", "123456789012", coreWorker))
                .thenReturn(coreSession);
        when(awsEnv.sdkBaselineEnv("us-east-1", Optional.empty(), "http://host.docker.internal:4566", coreSession,
                "123456789012")).thenReturn(List.of("AWS_ACCESS_KEY_ID=ASIACOREWORKER"));

        ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", trinoWithWorkers(4),
                () -> TWO_NODES, NOT_STOPPED);

        // A worker on each node, in its own container on the node's network, as a daemon of the node, with the memory
        // a worker gets.
        verify(trinoSpec).withName(coreWorker);
        verify(trinoSpec).withName(taskWorker);
        verify(trinoSpec).withNetworkMode("container:" + coreName + "-id");
        verify(trinoSpec).withNetworkMode("container:" + taskName + "-id");
        verify(trinoSpec, times(2)).withMemoryMb(1024);
        // The coordinator leaves the queries to them, and they find it on the primary node, all with its secret.
        ArgumentCaptor<String> configs = ArgumentCaptor.forClass(String.class);
        verify(trinoSpec, times(3)).withEnv(eq(EmrTrino.CONFIG_VARIABLE), configs.capture());
        String coordinator = configs.getAllValues().get(0);
        assertTrue(coordinatorConfig(false, coordinator), coordinator);
        String worker = EmrQueryEngine.properties(EmrTrino.ENGINE.workerConfig(Map.of(), HOST, 8889,
                secretIn(coordinator)));
        assertEquals(List.of(worker, worker), configs.getAllValues().subList(1, 3));
        // Each reached at its node's host, its catalogs' metastore on the primary node.
        verify(trinoSpec).withEnv(EmrTrino.NODE_VARIABLE, "node.internal-address=" + CORE_HOST);
        verify(trinoSpec).withEnv(EmrTrino.NODE_VARIABLE, "node.internal-address=" + TASK_HOST);
        verify(trinoSpec, times(2)).withEnv(EmrTrino.CATALOG_PREFIX + "hive", EmrQueryEngine.properties(
                EmrTrino.catalog("hive", Map.of(), HOST, false, "http://host.docker.internal:4566", "us-east-1")));
        // Each with a session of its own for the cluster's role, and waited for as the coordinator is.
        verify(trinoSpec).withEnv(List.of("AWS_ACCESS_KEY_ID=ASIACOREWORKER"));
        assertFalse(stubs.asked().get(coreWorker).isEmpty());
        assertFalse(stubs.asked().get(taskWorker).isEmpty());
        runningNodes(node(coreName, "running", IMAGE, CORE_HOST, true),
                node(taskName, "running", IMAGE, TASK_HOST, false));

        ticking.remove("j-1");

        // Each goes before its node, whose network it shares, and its session with it.
        List<String> removed = stubs.trino().removed();
        assertTrue(removed.lastIndexOf(coreWorker) < removed.lastIndexOf(coreName), removed.toString());
        assertTrue(removed.lastIndexOf(taskWorker) < removed.lastIndexOf(taskName), removed.toString());
        verify(roleCredentials).unregister("123456789012", "ASIACOREWORKER");
    }

    @Test
    void aClusterRunsNoMoreTrinoWorkersThanTrinoMaxWorkersCoreNodesFirst() {
        ContainerBuilder.Builder trinoSpec = trinoAndWorkersStart(coreName, taskName).trino().spec();

        ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", trinoWithWorkers(1),
                () -> TWO_NODES, NOT_STOPPED);

        verify(trinoSpec).withName(coreWorker);
        verify(trinoSpec, never()).withName(taskWorker);
        verify(trinoSpec).withEnv(eq(EmrTrino.CONFIG_VARIABLE), argThat(config -> coordinatorConfig(false, config)));
    }

    @Test
    void aClusterWithNoTrinoWorkersHasItsCoordinatorRunTheQueries() {
        ContainerBuilder.Builder trinoSpec = trinoAndWorkersStart(coreName, taskName).trino().spec();

        // trino.max-workers 0.
        ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", trinoWithWorkers(0),
                () -> TWO_NODES, NOT_STOPPED);

        verify(trinoSpec, never()).withName(coreWorker);
        verify(trinoSpec, never()).withName(taskWorker);
        verify(trinoSpec).withEnv(eq(EmrTrino.CONFIG_VARIABLE), argThat(config -> coordinatorConfig(true, config)));
    }

    @Test
    void aResizeStartsATrinoWorkerOnANewNodeAndRemovesTheOneOnANodeThatLeaves() {
        WorkerStubs stubs = trinoAndWorkersStart(coreName, taskName);
        ContainerBuilder.Builder trinoSpec = stubs.trino().spec();
        ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", trinoWithWorkers(4),
                () -> CORE_ONLY, NOT_STOPPED);
        verify(trinoSpec).withName(coreWorker);
        runningNodes(node(coreName, "running", IMAGE, CORE_HOST, true));
        List<String> removed = stubs.trino().removed();
        int before = removed.size();

        ticking.resize("j-1", () -> new ClusterStorage.Yarn(4096, 4).onNodes(List.of(TASK_NODE), 1, null));

        // The new node's worker joins the coordinator as it becomes ready; the leaving node's goes, as Floci shuts
        // no worker down gracefully.
        verify(trinoSpec).withName(taskWorker);
        verify(trinoSpec).withNetworkMode("container:" + taskName + "-id");
        assertTrue(removed.subList(before, removed.size()).contains(coreWorker), removed.toString());
    }

    @Test
    void aTrinoWorkerThatStopsBeforeItIsReadyFailsTheStepWithItsNode() {
        trinoAndWorkersStart(coreName);
        when(lifecycle.probeContainer(coreWorker)).thenReturn(ContainerLiveness.NOT_RUNNING);
        when(lifecycle.lastLogLines(eq(coreWorker), anyInt(), any())).thenReturn("Configuration is invalid");

        IllegalStateException failed = assertThrows(IllegalStateException.class, () -> ticking.hdfs("j-1",
                "123456789012", "us-east-1", HOST, IMAGE, "floci-network", trinoWithWorkers(4), () -> CORE_ONLY,
                NOT_STOPPED));

        assertEquals("The Trino worker on node " + CORE_HOST + " of EMR cluster j-1 stopped before it was ready",
                failed.getMessage());
    }

    @Test
    void aTrinoWorkerThatHasNotBecomeReadyIsWaitedForByTheNextStep() {
        WorkerStubs stubs = trinoAndWorkersStart(coreName);
        String trinoName = ContainerStorageHelper.dockerName(config, "emr-j-1-trino");
        // Its health check fails past the three minutes the first step waits, the worker running on.
        ContainerExecStubs.completeEveryExec(docker, coreWorker, 1L, "", "");
        IllegalStateException first = assertThrows(IllegalStateException.class, () -> ticking.hdfs("j-1",
                "123456789012", "us-east-1", HOST, IMAGE, "floci-network", trinoWithWorkers(4), () -> CORE_ONLY,
                NOT_STOPPED));
        assertEquals("The Trino worker on node " + CORE_HOST + " of EMR cluster j-1 did not start within 180 seconds",
                first.getMessage());
        // The next step finds the primary node, its coordinator and the worker running as they were.
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.resolveContainerNetworkIp(anyString(), eq(hdfsName))).thenReturn("172.18.0.7");
        runningOn(hdfsName, hdfsName);
        when(docker.inspectContainerCmd(hdfsName).exec().getId()).thenReturn("c6c6c6");
        ContainerExecStubs.completeEveryExec(docker, hdfsName, 0L, "", "");
        runningOn(trinoName, "container:c6c6c6");
        runningOn(coreWorker, "container:" + coreName + "-id");
        List<List<String>> asked = ContainerExecStubs.completeEveryExec(docker, coreWorker, 0L, "", "");

        ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", trinoWithWorkers(4),
                () -> CORE_ONLY, NOT_STOPPED);

        // Kept, and waited for until it has passed, as the first step never saw it pass.
        verify(stubs.trino().spec(), times(1)).withName(coreWorker);
        verify(stubs.trino().spec(), times(1)).withName(trinoName);
        assertFalse(asked.isEmpty());
    }

    @Test
    void aTrinoWithNodesOfItsOwnRunsAWorkerOnEachOnTheClustersNetworkAtItsNodesHostName() {
        WorkerStubs stubs = trinoAndWorkersStart(coreName, taskName);
        ContainerBuilder.Builder trinoSpec = stubs.trino().spec();

        ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network",
                trinoAlone(4, () -> List.of(CORE_NODE, TASK_NODE)), null, NOT_STOPPED);

        // All its node runs, on the network its primary node is on, where the coordinator reaches it by its node's
        // host, with the memory a worker gets: no container of the node's own starts.
        verify(trinoSpec).withName(coreWorker);
        verify(trinoSpec).withName(taskWorker);
        verify(trinoSpec, times(2)).withNetworkMode(hdfsName);
        verify(trinoSpec).withDnsName(CORE_HOST);
        verify(trinoSpec).withDnsName(TASK_HOST);
        verify(trinoSpec, times(2)).withMemoryMb(1024);
        verify(spec, never()).withName(coreName);
        verify(spec, never()).withName(taskName);
        // The coordinator leaves the queries to them, and they find it on the primary node with its secret.
        ArgumentCaptor<String> configs = ArgumentCaptor.forClass(String.class);
        verify(trinoSpec, times(3)).withEnv(eq(EmrTrino.CONFIG_VARIABLE), configs.capture());
        String coordinator = configs.getAllValues().get(0);
        assertTrue(coordinatorConfig(false, coordinator), coordinator);
        String worker = EmrQueryEngine.properties(EmrTrino.ENGINE.workerConfig(Map.of(), HOST, 8889,
                secretIn(coordinator)));
        assertEquals(List.of(worker, worker), configs.getAllValues().subList(1, 3));
        verify(trinoSpec).withEnv(EmrTrino.NODE_VARIABLE, "node.internal-address=" + CORE_HOST);
        assertFalse(stubs.asked().get(coreWorker).isEmpty());
        assertFalse(stubs.asked().get(taskWorker).isEmpty());
        runningNodes();
        nodeVolumes();

        ticking.remove("j-1");

        // Each goes before the primary node's network, which it is on.
        InOrder order = inOrder(lifecycle);
        order.verify(lifecycle).removeIfExistsStrict(coreWorker);
        order.verify(lifecycle).removeNetwork(hdfsName);
        assertTrue(stubs.trino().removed().contains(taskWorker), stubs.trino().removed().toString());
    }

    @Test
    void aWorkerOnANodeOfItsOwnIsThatNodeToItsInstanceMetadataUntilItGoes() {
        ContainerBuilder.Builder trinoSpec = trinoAndWorkersStart(coreName).trino().spec();
        EmrMetadataRelays relays = mock(EmrMetadataRelays.class);
        Instance core = nodeInstance("i-00000000000000002");
        when(relays.give("j-1", core)).thenReturn("169.254.0.2");
        when(relays.serves("j-1")).thenReturn(true);
        EmrClusterStorage storage = new EmrClusterStorage(lifecycle, containerBuilder, awsEnv, roleCredentials,
                currentContainer, config, s3, Duration.ofSeconds(120),
                () -> fiveSecondTicks.addAndGet(TimeUnit.SECONDS.toNanos(5)), Runnable::run, Duration.ZERO, relays,
                NO_PAUSE);
        storage.identify("j-1", Map.of("1-1", core)::get);
        AtomicReference<List<ClusterStorage.Node>> nodes = new AtomicReference<>(List.of(CORE_NODE));
        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", trinoAlone(4, nodes::get), null,
                NOT_STOPPED);
        verify(trinoSpec).withLinkLocalIp("169.254.0.2");
        nodes.set(List.of());

        storage.resizeQueryEngine("j-1");

        verify(relays).release("169.254.0.2");
    }

    @Test
    void aTrinoWithNodesOfItsOwnRunsNoMoreWorkersThanTrinoMaxWorkers() {
        ContainerBuilder.Builder trinoSpec = trinoAndWorkersStart(coreName, taskName).trino().spec();

        ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network",
                trinoAlone(1, () -> List.of(CORE_NODE, TASK_NODE)), null, NOT_STOPPED);

        verify(trinoSpec).withName(coreWorker);
        verify(trinoSpec, never()).withName(taskWorker);
    }

    @Test
    void aResizeBringsTheWorkersOfATrinoWithNodesOfItsOwnToItsNodesAsTheyAreThen() {
        WorkerStubs stubs = trinoAndWorkersStart(coreName, taskName);
        ContainerBuilder.Builder trinoSpec = stubs.trino().spec();
        AtomicReference<List<ClusterStorage.Node>> nodes = new AtomicReference<>(List.of(CORE_NODE));
        ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", trinoAlone(4, nodes::get), null,
                NOT_STOPPED);
        verify(trinoSpec).withName(coreWorker);
        List<String> removed = stubs.trino().removed();
        int before = removed.size();
        nodes.set(List.of(TASK_NODE));

        ticking.resizeQueryEngine("j-1");

        // The new node's worker joins the coordinator as it becomes ready; the leaving node's goes.
        verify(trinoSpec).withName(taskWorker);
        verify(trinoSpec).withDnsName(TASK_HOST);
        assertTrue(removed.subList(before, removed.size()).contains(coreWorker), removed.toString());
    }

    @Test
    void aWorkerStartedBeforeItsNodesOwnBootstrapEndedStartsAgainFromTheImageItLeft() {
        WorkerStubs stubs = trinoAndWorkersStart(coreName);
        ContainerBuilder.Builder trinoSpec = stubs.trino().spec();
        // A node a resize added, whose bootstrap has not ended yet.
        AtomicReference<List<ClusterStorage.Node>> nodes = new AtomicReference<>(List.of(CORE_NODE));
        ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", trinoAlone(4, nodes::get), null,
                NOT_STOPPED);
        runningOn(coreWorker, hdfsName);
        ticking.resizeQueryEngine("j-1");
        verify(trinoSpec, times(1)).withName(coreWorker);
        List<String> removed = stubs.trino().removed();
        int before = removed.size();

        nodes.set(List.of(new ClusterStorage.Node("1-1", CORE_HOST, true, "sha256:node")));
        ticking.resizeQueryEngine("j-1");

        // Kept while its node has the same image; started again once the node's own bootstrap has left one, so its
        // password authenticator's files are the node's.
        verify(trinoSpec, times(2)).withName(coreWorker);
        assertTrue(removed.subList(before, removed.size()).contains(coreWorker), removed.toString());
    }

    @Test
    void aWorkerRunsWithWhatItsNodesGroupGivesItAndStartsAgainOnceThatChanges() {
        WorkerStubs stubs = trinoAndWorkersStart(coreName);
        ContainerBuilder.Builder trinoSpec = stubs.trino().spec();
        ClusterStorage.QueryEngine own = new ClusterStorage.QueryEngine(EmrTrino.ENGINE, "trinodb/trino:446", 2048,
                Map.of(), Map.of("query.max-memory-per-node", "2GB", "http-server.http.port", "8890"), Map.of(),
                Map.of(), Map.of(), null, Map.of(), null, 4, 1024, null);
        AtomicReference<List<ClusterStorage.Node>> nodes = new AtomicReference<>(List.of(new ClusterStorage.Node(
                "1-1", CORE_HOST, true, null, null, own)));
        ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", trinoAlone(4, nodes::get), null,
                NOT_STOPPED);
        runningOn(coreWorker, hdfsName);
        ticking.resizeQueryEngine("j-1");

        // Kept while its node runs it with the same; on a port of its own, finding the coordinator at the port the
        // coordinator's settings give it.
        verify(trinoSpec, times(1)).withName(coreWorker);
        ArgumentCaptor<String> configs = ArgumentCaptor.forClass(String.class);
        verify(trinoSpec, times(2)).withEnv(eq(EmrTrino.CONFIG_VARIABLE), configs.capture());
        String secret = secretIn(configs.getAllValues().get(0));
        assertEquals(EmrQueryEngine.properties(EmrTrino.ENGINE.workerConfig(own.config(), HOST, 8889, secret)),
                configs.getAllValues().get(1));

        nodes.set(List.of(CORE_NODE));
        ticking.resizeQueryEngine("j-1");

        // Started again once its node runs it as the coordinator does.
        verify(trinoSpec, times(2)).withName(coreWorker);
        verify(trinoSpec).withEnv(EmrTrino.CONFIG_VARIABLE, EmrQueryEngine.properties(EmrTrino.ENGINE.workerConfig(
                Map.of(), HOST, 8889, secret)));
    }

    @Test
    void aTrinoCoordinatorStartsAgainWithItsWorkersOnceWhatItRunsWithChangesAndIsKeptOtherwise() {
        WorkerStubs stubs = trinoAndWorkersStart(coreName);
        ContainerBuilder.Builder trinoSpec = stubs.trino().spec();
        String trinoName = ContainerStorageHelper.dockerName(config, "emr-j-1-trino");
        ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", trinoWithWorkers(4),
                () -> CORE_ONLY, NOT_STOPPED);
        // The next step finds the primary node, its coordinator and the worker running as they were.
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.resolveContainerNetworkIp(anyString(), eq(hdfsName))).thenReturn("172.18.0.7");
        runningOn(hdfsName, hdfsName);
        when(docker.inspectContainerCmd(hdfsName).exec().getId()).thenReturn("c6c6c6");
        ContainerExecStubs.completeEveryExec(docker, hdfsName, 0L, "", "");
        runningOn(trinoName, "container:c6c6c6");
        runningOn(coreWorker, "container:" + coreName + "-id");
        ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", trinoWithWorkers(4),
                () -> CORE_ONLY, NOT_STOPPED);
        verify(trinoSpec, times(1)).withName(trinoName);
        verify(trinoSpec, times(1)).withName(coreWorker);

        ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network",
                new ClusterStorage.HiveMetastore("arn:aws:iam::123456789012:role/r", Map.of(),
                        new ClusterStorage.QueryEngine(EmrTrino.ENGINE, "trinodb/trino:446", 2048, Map.of(),
                                Map.of("query.max-memory", "4GB"), Map.of(), Map.of(), Map.of(), null, Map.of(), null,
                                4, 1024, null)), () -> CORE_ONLY, NOT_STOPPED);

        // A coordinator of another secret, which its worker then shares.
        verify(trinoSpec, times(2)).withName(trinoName);
        verify(trinoSpec, times(2)).withName(coreWorker);
    }

    @Test
    void aTrinoItsClusterRunsNoMoreGoesWithItsWorkers() {
        WorkerStubs stubs = trinoAndWorkersStart(coreName);
        String trinoName = ContainerStorageHelper.dockerName(config, "emr-j-1-trino");
        ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", trinoWithWorkers(4),
                () -> CORE_ONLY, NOT_STOPPED);
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.resolveContainerNetworkIp(anyString(), eq(hdfsName))).thenReturn("172.18.0.7");
        runningOn(hdfsName, hdfsName);
        when(docker.inspectContainerCmd(hdfsName).exec().getId()).thenReturn("c6c6c6");
        ContainerExecStubs.completeEveryExec(docker, hdfsName, 0L, "", "");
        runningOn(trinoName, "container:c6c6c6");
        runningOn(coreWorker, "container:" + coreName + "-id");
        List<String> removed = stubs.trino().removed();
        int before = removed.size();

        // Its coordinator's settings now refuse it, so the cluster asks for none.
        ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", METASTORE, () -> CORE_ONLY,
                NOT_STOPPED);

        // Its worker, then its coordinator, go.
        List<String> now = removed.subList(before, removed.size());
        assertTrue(now.contains(coreWorker), now.toString());
        assertTrue(now.indexOf(coreWorker) < now.lastIndexOf(trinoName), now.toString());
        assertTrue(ticking.queryEngineInterface("j-1", 8889).isEmpty());
    }

    @Test
    void aResizeBeforeAStepHasStartedTheClustersTrinoStartsNoWorker() {
        storage.resizeQueryEngine("j-1");

        verify(lifecycle, never()).createAndStart(any());
    }

    @Test
    void prestoRunsBesideTheMetastoreUnderItsOwnNameWithItsOwnEntrypointAndReadiness() {
        String prestoName = ContainerStorageHelper.dockerName(config, "emr-j-1-presto");
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-6", Map.of()));
        TrinoStubs presto = engineStarts(prestoName, "prestodb/presto:0.287");
        ClusterStorage.HiveMetastore metastore = new ClusterStorage.HiveMetastore("arn:aws:iam::123456789012:role/r",
                Map.of(), new ClusterStorage.QueryEngine(EmrPresto.ENGINE, "prestodb/presto:0.287", 2048, Map.of(),
                        Map.of(), Map.of(), Map.of(), Map.of(), null, Map.of(), null, 0, 1024, null));

        ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", metastore, null, NOT_STOPPED);

        ContainerBuilder.Builder spec = presto.spec();
        verify(spec).withName(prestoName);
        verify(spec).withEntrypoint(List.of("/bin/bash", "-c", EmrPresto.ENTRYPOINT));
        verify(spec).withLabels(argThat(labels -> EmrPresto.COMPONENT.equals(
                labels.get(ContainerStorageHelper.COMPONENT_LABEL))));
        // PrestoDB's discovery server on the coordinator, which runs the queries, as the cluster has no workers.
        verify(spec).withEnv(EmrQueryEngine.CONFIG_VARIABLE, EmrQueryEngine.properties(
                EmrPresto.ENGINE.config(Map.of(), false, "unused")));
        verify(spec).withEnv(EmrQueryEngine.CATALOG_PREFIX + "hive", EmrQueryEngine.properties(
                EmrPresto.catalog("hive", Map.of(), "localhost", "http://host.docker.internal:4566", "us-east-1")));
        assertEquals(EmrPresto.READY_CHECK, presto.asked().get(0));

        ticking.remove("j-1");

        // It goes before the primary node, whose network it shares, and no Trino is looked for.
        List<String> removed = presto.removed();
        assertEquals(List.of(prestoName, hdfsName), removed.subList(removed.size() - 2, removed.size()));
        assertFalse(removed.contains(ContainerStorageHelper.dockerName(config, "emr-j-1-trino")));
    }

    @Test
    void prestoDoesNotStartWhereTheClusterAsksItToAuthenticateAndTheClusterCarriesOn() {
        String prestoName = ContainerStorageHelper.dockerName(config, "emr-j-1-presto");
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-6", Map.of()));
        TrinoStubs presto = engineStarts(prestoName, "prestodb/presto:0.287");
        ClusterStorage.HiveMetastore metastore = new ClusterStorage.HiveMetastore("arn:aws:iam::123456789012:role/r",
                Map.of(), new ClusterStorage.QueryEngine(EmrPresto.ENGINE, "prestodb/presto:0.287", 2048, Map.of(),
                        Map.of("http-server.authentication.type", "PASSWORD"), Map.of(), Map.of(), Map.of(), null,
                        Map.of("password-authenticator.name", "file"), null, 0, 1024, null));

        SparkJobRunner.Storage started = ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE,
                "floci-network", metastore, null, NOT_STOPPED);

        // It would let in every client, with no password or a wrong one; the metastore serves the cluster's steps.
        verify(presto.spec(), never()).withName(prestoName);
        assertEquals("thrift://" + HOST + ":9083", started.hiveMetastore());
        assertTrue(ticking.queryEngineInterface("j-1", 8889).isEmpty());
    }

    // A cluster with Trino alone from emr-7.14.0, its primary node without HDFS, whose Trino runs up to maxWorkers
    // workers on nodes of its own, as they are when read, each container getting 1024 MB.
    private static ClusterStorage.HiveMetastore trinoAlone(int maxWorkers, Supplier<List<ClusterStorage.Node>> nodes) {
        return new ClusterStorage.HiveMetastore("arn:aws:iam::123456789012:role/r", Map.of(),
                new ClusterStorage.QueryEngine(EmrTrino.ENGINE, "trinodb/trino:446", 2048, Map.of(), Map.of(),
                        Map.of(), Map.of(), Map.of(), null, Map.of(), null, maxWorkers, 1024, nodes), false);
    }

    // A cluster whose Trino runs up to maxWorkers workers, each container getting 1024 MB.
    @Test
    void trinosCoordinatorAndWorkersReachAMetastoreServingTlsTrustingThePrimaryNodesCertificateChain() {
        WorkerStubs stubs = trinoAndWorkersStart(coreName, taskName);
        certificatesCopiedBeforeStart("c-6");
        ContainerBuilder.Builder trinoSpec = stubs.trino().spec();
        ClusterStorage.Yarn yarn = TWO_NODES.withTls(new ClusterStorage.Tls(
                "arn:aws:s3:::certificates/artifacts/certs.zip", Map.of(), Map.of()));
        ClusterStorage.HiveMetastore metastore = new ClusterStorage.HiveMetastore("arn:aws:iam::123456789012:role/r",
                Map.of(), new ClusterStorage.QueryEngine(EmrTrino.ENGINE, "trinodb/trino:446", 2048, Map.of(), true,
                        false, Map.of(), Map.of(), Map.of(), Map.of(), null, Map.of(), null, 4, 1024, null));

        ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", metastore, () -> yarn,
                NOT_STOPPED);

        // The coordinator and each worker hold the chain of the cluster's certificates, the zip file's own, which the
        // catalogs on the metastore trust, the coordinator's at localhost, each worker's at the primary node.
        String chain = EmrCertificateFixtures.certificateFiles().get(EmrTlsCertificates.CERTIFICATE_CHAIN);
        verify(trinoSpec, times(3)).withEnv(EmrQueryEngine.METASTORE_CA_VARIABLE, chain);
        verify(trinoSpec).withEnv(EmrTrino.CATALOG_PREFIX + "hive", EmrQueryEngine.properties(EmrTrino.catalog("hive",
                Map.of(), "localhost", true, "http://host.docker.internal:4566", "us-east-1")));
        verify(trinoSpec, times(2)).withEnv(EmrTrino.CATALOG_PREFIX + "hive", EmrQueryEngine.properties(
                EmrTrino.catalog("hive", Map.of(), HOST, true, "http://host.docker.internal:4566", "us-east-1")));
    }

    @Test
    void trinoOnAClusterWithoutCertificatesReachesItsMetastoreWithoutTlsAndNamesNoChainItHasNot() {
        TrinoStubs trino = trinoStarts(ContainerStorageHelper.dockerName(config, "emr-j-1-trino"));
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-6", Map.of()),
                new ContainerLifecycleManager.ContainerInfo("t-1", Map.of()));
        ClusterStorage.HiveMetastore metastore = new ClusterStorage.HiveMetastore("arn:aws:iam::123456789012:role/r",
                Map.of(), new ClusterStorage.QueryEngine(EmrTrino.ENGINE, "trinodb/trino:446", 2048, Map.of(), true,
                        false, Map.of(), Map.of(), Map.of(), Map.of(), null, Map.of(), null, 0, 1024, null));

        ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", metastore, null, NOT_STOPPED);

        // Its catalogs name no certificate file the container would not hold, which Trino would not start without.
        verify(trino.spec(), never()).withEnv(eq(EmrQueryEngine.METASTORE_CA_VARIABLE), anyString());
        verify(trino.spec()).withEnv(EmrTrino.CATALOG_PREFIX + "hive", EmrQueryEngine.properties(
                EmrTrino.catalog("hive", Map.of(), "localhost", false, "http://host.docker.internal:4566",
                        "us-east-1")));
    }

    @Test
    void trinosNodesServeHttpsAloneOnEmrsPortWithThePrimaryNodesKeyStoresCopiedInBeforeEachStarts() throws Exception {
        WorkerStubs stubs = trinoAndWorkersStart(coreName, taskName);
        List<byte[]> archives = certificatesCopiedBeforeStart("c-6");
        ContainerBuilder.Builder trinoSpec = stubs.trino().spec();
        ClusterStorage.Yarn yarn = TWO_NODES.withTls(new ClusterStorage.Tls(
                "arn:aws:s3:::certificates/artifacts/certs.zip", Map.of(), Map.of()));
        ClusterStorage.HiveMetastore metastore = new ClusterStorage.HiveMetastore("arn:aws:iam::123456789012:role/r",
                Map.of(), new ClusterStorage.QueryEngine(EmrTrino.ENGINE, "trinodb/trino:446", 2048, Map.of(), false,
                        true, Map.of(), Map.of(), Map.of(), Map.of(), null, Map.of(), null, 4, 1024, null));

        ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", metastore, () -> yarn,
                NOT_STOPPED);

        // Its port, EMR's for HTTPS, on the primary node's container, whose network the coordinator shares.
        verify(spec).withLoopbackPortBinding(8446, 0);
        verify(spec, never()).withLoopbackPortBinding(8889, 0);
        // The primary node's files, then each core and task node's, and the coordinator's and each worker's: the
        // primary node's key store and trust store alone, in EMR's folder.
        Map<String, byte[]> primary = untar(archives.get(0));
        List<Map<String, byte[]>> engines = new ArrayList<>();
        for (byte[] archive : archives) {
            Map<String, byte[]> files = untar(archive);
            if (!files.containsKey("emr/")) {
                engines.add(files);
            }
        }
        assertEquals(List.of(3, 6), List.of(engines.size(), archives.size()));
        for (Map<String, byte[]> engine : engines) {
            assertEquals(List.of("usr/share/aws/emr/security/", "usr/share/aws/emr/security/conf/", KEY_STORE_ENTRY,
                    TRUST_STORE_ENTRY), new ArrayList<>(engine.keySet()));
            assertArrayEquals(primary.get(KEY_STORE_ENTRY), engine.get(KEY_STORE_ENTRY));
            assertArrayEquals(primary.get(TRUST_STORE_ENTRY), engine.get(TRUST_STORE_ENTRY));
        }
        // Every node serves HTTPS alone with them and reaches the others so, finding the coordinator at the primary
        // node's name, under the stores' own passwords.
        ArgumentCaptor<String> configs = ArgumentCaptor.forClass(String.class);
        verify(trinoSpec, times(3)).withEnv(eq(EmrTrino.CONFIG_VARIABLE), configs.capture());
        String coordinator = configs.getAllValues().get(0);
        Properties settings = new Properties();
        settings.load(new StringReader(coordinator));
        String keyPassword = settings.getProperty("http-server.https.keystore.key");
        String trustPassword = settings.getProperty("internal-communication.https.truststore.key");
        KeyStore keys = KeyStore.getInstance("JKS");
        keys.load(new ByteArrayInputStream(primary.get(KEY_STORE_ENTRY)), keyPassword.toCharArray());
        assertNotNull(keys.getKey("emr", keyPassword.toCharArray()));
        KeyStore.getInstance("JKS").load(new ByteArrayInputStream(primary.get(TRUST_STORE_ENTRY)),
                trustPassword.toCharArray());
        Map<String, String> tls = EmrTrino.ENGINE.tls(HOST, 8446, new EmrTlsCertificates.Stores(new byte[0],
                new byte[0], Map.of(), Map.of(), "", "", keyPassword, trustPassword));
        assertTrue(withSecret(EmrQueryEngine.properties(EmrTrino.ENGINE.config(tls, true, "SECRET")), coordinator),
                coordinator);
        String worker = EmrQueryEngine.properties(EmrTrino.ENGINE.workerConfig(tls, HOST, 8446,
                secretIn(coordinator)));
        assertEquals(List.of(worker, worker), configs.getAllValues().subList(1, 3));
        // The coordinator reached at the primary node's name too, which the certificates are for.
        verify(trinoSpec).withEnv(EmrTrino.NODE_VARIABLE, "node.internal-address=" + HOST);
    }

    @Test
    void withTrinoAloneThePrimaryNodeHoldsTheCertificatesWithItsMetastoreForItsMetastoreItsTrinoAndItsRuns()
            throws Exception {
        WorkerStubs stubs = trinoAndWorkersStart(coreName, taskName);
        List<byte[]> archives = certificatesCopiedBeforeStart("c-6");
        ContainerBuilder.Builder trinoSpec = stubs.trino().spec();
        ClusterStorage.HiveMetastore metastore = new ClusterStorage.HiveMetastore("arn:aws:iam::123456789012:role/r",
                Map.of(), new ClusterStorage.QueryEngine(EmrTrino.ENGINE, "trinodb/trino:446", 2048, Map.of(), true,
                        true, Map.of(), Map.of(), Map.of(), Map.of(), null, Map.of(), null, 4, 1024,
                        () -> List.of(CORE_NODE, TASK_NODE)), false,
                new ClusterStorage.Tls("arn:aws:s3:::certificates/artifacts/certs.zip", Map.of(), Map.of()));

        SparkJobRunner.Storage onCluster = ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE,
                "floci-network", metastore, null, NOT_STOPPED);

        // The primary node's files, the metastore's key store and the hive-site naming it among them, then the
        // coordinator's and each worker's key stores, the primary node's.
        Map<String, byte[]> primary = untar(archives.get(0));
        assertTrue(primary.keySet().containsAll(List.of(KEY_STORE_ENTRY,
                EmrTlsCertificates.THRIFT_KEY_STORE.substring(1), EmrTlsCertificates.HIVE.substring(1))),
                primary.keySet()::toString);
        assertEquals(4, archives.size());
        for (byte[] archive : archives.subList(1, archives.size())) {
            assertArrayEquals(primary.get(KEY_STORE_ENTRY), untar(archive).get(KEY_STORE_ENTRY));
        }
        // Its Trino serves HTTPS alone on EMR's port, its catalogs trusting the chain of the metastore's certificate.
        verify(spec).withLoopbackPortBinding(8446, 0);
        verify(trinoSpec, times(3)).withEnv(EmrQueryEngine.METASTORE_CA_VARIABLE,
                EmrCertificateFixtures.certificateFiles().get(EmrTlsCertificates.CERTIFICATE_CHAIN));
        // Its runs hold the primary node's files, the zip file read once.
        assertArrayEquals(primary.get(KEY_STORE_ENTRY), keyStoreOf(onCluster));
        verify(s3).getObject("certificates", "artifacts/certs.zip");
    }

    @Test
    void prestosCoordinatorServesHttpsAloneWithThePrimaryNodesStoresUnderPrestosOwnSettings() throws Exception {
        String prestoName = ContainerStorageHelper.dockerName(config, "emr-j-1-presto");
        TrinoStubs presto = engineStarts(prestoName, "prestodb/presto:0.287");
        List<byte[]> archives = certificatesCopiedBeforeStart("c-6");
        ClusterStorage.Yarn yarn = new ClusterStorage.Yarn(4096, 4).withTls(new ClusterStorage.Tls(
                "arn:aws:s3:::certificates/artifacts/certs.zip", Map.of(), Map.of()));
        ClusterStorage.HiveMetastore metastore = new ClusterStorage.HiveMetastore("arn:aws:iam::123456789012:role/r",
                Map.of(), new ClusterStorage.QueryEngine(EmrPresto.ENGINE, "prestodb/presto:0.287", 2048, Map.of(),
                        false, true, Map.of(), Map.of(), Map.of(), Map.of(), null, Map.of(), null, 0, 1024, null));

        ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", metastore, () -> yarn,
                NOT_STOPPED);

        verify(spec).withLoopbackPortBinding(8446, 0);
        verify(spec, never()).withLoopbackPortBinding(8889, 0);
        // The primary node's files, then the coordinator's: the primary node's key store and trust store alone.
        assertEquals(2, archives.size());
        Map<String, byte[]> primary = untar(archives.get(0));
        Map<String, byte[]> coordinator = untar(archives.get(1));
        assertEquals(List.of("usr/share/aws/emr/security/", "usr/share/aws/emr/security/conf/", KEY_STORE_ENTRY,
                TRUST_STORE_ENTRY), new ArrayList<>(coordinator.keySet()));
        assertArrayEquals(primary.get(TRUST_STORE_ENTRY), coordinator.get(TRUST_STORE_ENTRY));
        // PrestoDB's own names for the trust store, which it would not start with Trino's, opening the stores.
        ArgumentCaptor<String> configs = ArgumentCaptor.forClass(String.class);
        verify(presto.spec()).withEnv(eq(EmrQueryEngine.CONFIG_VARIABLE), configs.capture());
        Properties settings = new Properties();
        settings.load(new StringReader(configs.getValue()));
        String keyPassword = settings.getProperty("http-server.https.keystore.key");
        String trustPassword = settings.getProperty("internal-communication.https.trust-store-password");
        KeyStore.getInstance("JKS").load(new ByteArrayInputStream(primary.get(TRUST_STORE_ENTRY)),
                trustPassword.toCharArray());
        assertEquals(EmrQueryEngine.properties(EmrPresto.ENGINE.config(EmrPresto.ENGINE.tls(HOST, 8446,
                new EmrTlsCertificates.Stores(new byte[0], new byte[0], Map.of(), Map.of(), "", "", keyPassword,
                        trustPassword)), false, "unused")), configs.getValue());
        verify(presto.spec()).withEnv(EmrQueryEngine.NODE_VARIABLE, "node.internal-address=" + HOST);
    }

    @Test
    void theClustersOwnTrinoConfigComesAfterTheSettingsThatServeHttps() throws Exception {
        WorkerStubs stubs = trinoAndWorkersStart();
        certificatesCopiedBeforeStart("c-6");
        ClusterStorage.Yarn yarn = new ClusterStorage.Yarn(4096, 4).withTls(new ClusterStorage.Tls(
                "arn:aws:s3:::certificates/artifacts/certs.zip", Map.of(), Map.of()));
        ClusterStorage.HiveMetastore metastore = new ClusterStorage.HiveMetastore("arn:aws:iam::123456789012:role/r",
                Map.of(), new ClusterStorage.QueryEngine(EmrTrino.ENGINE, "trinodb/trino:446", 2048, Map.of(), false,
                        true, Map.of("http-server.https.port", "9443", "query.max-memory", "1GB"), Map.of(),
                        Map.of(), Map.of(), null, Map.of(), null, 4, 1024, null));

        ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", metastore, () -> yarn,
                NOT_STOPPED);

        // Its HTTPS port of its own, the one published, the coordinator found at it, and its settings after Floci's.
        verify(spec).withLoopbackPortBinding(9443, 0);
        ArgumentCaptor<String> config = ArgumentCaptor.forClass(String.class);
        verify(stubs.trino().spec()).withEnv(eq(EmrTrino.CONFIG_VARIABLE), config.capture());
        Properties settings = new Properties();
        settings.load(new StringReader(config.getValue()));
        assertEquals("9443", settings.getProperty("http-server.https.port"));
        assertEquals("https://" + HOST + ":9443", settings.getProperty("discovery.uri"));
        List<String> lines = List.of(config.getValue().split("\n"));
        assertEquals("query.max-memory=1GB", lines.get(lines.size() - 1));
    }

    private static ClusterStorage.HiveMetastore trinoWithWorkers(int maxWorkers) {
        return new ClusterStorage.HiveMetastore("arn:aws:iam::123456789012:role/r", Map.of(),
                new ClusterStorage.QueryEngine(EmrTrino.ENGINE, "trinodb/trino:446", 2048, Map.of(), Map.of(),
                        Map.of(), Map.of(), Map.of(), null, Map.of(), null, maxWorkers, 1024, null));
    }

    // Trino's coordinator as trinoStarts has it, and each node named so running in a container whose id is its name's
    // with -id, ready at once, its worker's health check passing each time it is asked: what each worker is asked.
    private WorkerStubs trinoAndWorkersStart(String... nodes) {
        String trinoName = ContainerStorageHelper.dockerName(config, "emr-j-1-trino");
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-6", Map.of()));
        TrinoStubs trino = trinoStarts(trinoName);
        Map<String, List<List<String>>> asked = new HashMap<>();
        for (String node : nodes) {
            when(lifecycle.probeContainer(node)).thenReturn(ContainerLiveness.RUNNING);
            ContainerExecStubs.completeEveryExec(docker, node, 0L, "", "");
            InspectContainerCmd inspect = mock(InspectContainerCmd.class, RETURNS_DEEP_STUBS);
            when(inspect.exec().getId()).thenReturn(node + "-id");
            when(docker.inspectContainerCmd(node)).thenReturn(inspect);
            String worker = node + "-trino";
            when(lifecycle.probeContainer(worker)).thenReturn(ContainerLiveness.RUNNING);
            asked.put(worker, ContainerExecStubs.completeEveryExec(docker, worker, 0L, "", ""));
        }
        return new WorkerStubs(trino, asked);
    }

    private record WorkerStubs(TrinoStubs trino, Map<String, List<List<String>>> asked) {
    }

    @Test
    void theFilesTrinosPasswordAuthenticatorNamesComeFromTheBootstrapImageBeforeItStarts() throws IOException {
        BootstrapImageStubs image = trinoCopiesFromTheBootstrapImage();
        // It holds the trust store the cluster's bootstrap actions wrote, and no key store.
        CopyArchiveFromContainerCmd truststore = mock(CopyArchiveFromContainerCmd.class);
        when(truststore.exec()).thenAnswer(reading -> new ByteArrayInputStream(tar(Map.of("truststore.pem",
                "-----BEGIN CERTIFICATE-----"))));
        when(docker.copyArchiveFromContainerCmd("source-1", "/home/hadoop/ldap/truststore.pem")).thenReturn(truststore);
        when(docker.copyArchiveFromContainerCmd("source-1", "/home/hadoop/ldap/keystore.pem"))
                .thenThrow(new NotFoundException("none"));
        CopyArchiveToContainerCmd copy = mock(CopyArchiveToContainerCmd.class, RETURNS_SELF);
        // Each archive as Docker would read it, while it streams.
        List<byte[]> archives = new ArrayList<>();
        when(copy.withTarInputStream(any())).thenAnswer(streaming -> {
            archives.add(streaming.<InputStream>getArgument(0).readAllBytes());
            return copy;
        });
        when(docker.copyArchiveToContainerCmd("t-1")).thenReturn(copy);

        ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", ldapMetastore(2048), null,
                NOT_STOPPED);

        assertEquals(List.of("t-1"), image.copiedBeforeStart());
        // The cluster's Trino's labels, so that a sweep finds it with that Trino.
        verify(image.create()).withLabels(argThat(labels -> EmrTrino.COMPONENT.equals(
                labels.get(ContainerStorageHelper.COMPONENT_LABEL))));
        // At its path, readable by the user Trino runs as; the key store the image does not hold is left to Trino's
        // image, nothing copied for it.
        verify(copy).withRemotePath("/");
        assertEquals(1, archives.size());
        try (TarArchiveInputStream entries = new TarArchiveInputStream(new ByteArrayInputStream(archives.get(0)))) {
            TarArchiveEntry entry = entries.getNextEntry();
            assertEquals("home/hadoop/ldap/truststore.pem", entry.getName());
            assertEquals(0644, entry.getMode() & 0777);
            assertEquals("-----BEGIN CERTIFICATE-----", new String(entries.readAllBytes(), UTF_8));
            assertNull(entries.getNextEntry());
        }
        verify(docker, times(1)).copyArchiveToContainerCmd("t-1");
        verify(image.remove()).exec();
    }

    @Test
    void anAuthenticatorFileLargerThanTrinosMemoryFailsItsStartWithNoneOfItRead() {
        BootstrapImageStubs image = trinoCopiesFromTheBootstrapImage();
        // A trust store of 3 GB, as its archive's header says before any of it comes, where Trino's container gets
        // 2048 MB, which Trino would read it into.
        CopyArchiveFromContainerCmd truststore = mock(CopyArchiveFromContainerCmd.class);
        when(truststore.exec()).thenAnswer(reading -> new ByteArrayInputStream(headerOnly("truststore.pem", 3L << 30)));
        when(docker.copyArchiveFromContainerCmd("source-1", "/home/hadoop/ldap/truststore.pem")).thenReturn(truststore);
        when(docker.copyArchiveFromContainerCmd("source-1", "/home/hadoop/ldap/keystore.pem"))
                .thenThrow(new NotFoundException("none"));

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> ticking.hdfs("j-1",
                "123456789012", "us-east-1", HOST, IMAGE, "floci-network", ldapMetastore(2048), null, NOT_STOPPED));

        assertEquals("The Trino of EMR cluster j-1 cannot read /home/hadoop/ldap/truststore.pem into the memory its"
                + " container gets (trino.memory-mb): /home/hadoop/ldap/truststore.pem in container source-1 is"
                + " 3221225472 bytes, more than the 2147483648 it may be", refused.getMessage());
        verify(docker, never()).copyArchiveToContainerCmd("t-1");
        verify(image.remove()).exec();
    }

    @Test
    void whereTrinosContainerHasNoMemoryLimitItsFilesAreBoundByTheDockerHostsMemory() {
        BootstrapImageStubs image = trinoCopiesFromTheBootstrapImage();
        CopyArchiveFromContainerCmd truststore = mock(CopyArchiveFromContainerCmd.class);
        when(truststore.exec()).thenAnswer(reading -> new ByteArrayInputStream(headerOnly("truststore.pem", 64)));
        when(docker.copyArchiveFromContainerCmd("source-1", "/home/hadoop/ldap/truststore.pem")).thenReturn(truststore);
        when(docker.copyArchiveFromContainerCmd("source-1", "/home/hadoop/ldap/keystore.pem"))
                .thenThrow(new NotFoundException("none"));
        // A memory of 0 sets no limit, so the container has the host's, 32 bytes here.
        InfoCmd info = mock(InfoCmd.class);
        Info host = mock(Info.class);
        when(host.getMemTotal()).thenReturn(32L);
        when(info.exec()).thenReturn(host);
        when(docker.infoCmd()).thenReturn(info);

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> ticking.hdfs("j-1",
                "123456789012", "us-east-1", HOST, IMAGE, "floci-network", ldapMetastore(0), null, NOT_STOPPED));

        assertTrue(refused.getMessage().endsWith("is 64 bytes, more than the 32 it may be"), refused.getMessage());
        verify(docker, never()).copyArchiveToContainerCmd("t-1");
        verify(image.remove()).exec();
    }

    // Trino started with the files its password authenticator names copied in first, from the image the cluster's
    // bootstrap actions left, sha256:bootstrapped, read in a container made from it, source-1.
    private BootstrapImageStubs trinoCopiesFromTheBootstrapImage() {
        String trinoName = ContainerStorageHelper.dockerName(config, "emr-j-1-trino");
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-6", Map.of()));
        List<String> copiedBeforeStart = new ArrayList<>();
        when(lifecycle.createAndStart(any(), any(Consumer.class))).thenAnswer(starting -> {
            starting.<Consumer<String>>getArgument(1).accept("t-1");
            copiedBeforeStart.add("t-1");
            return new ContainerLifecycleManager.ContainerInfo("t-1", Map.of());
        });
        trinoStarts(trinoName);
        CreateContainerCmd create = mock(CreateContainerCmd.class, RETURNS_SELF);
        CreateContainerResponse created = mock(CreateContainerResponse.class);
        when(created.getId()).thenReturn("source-1");
        when(create.exec()).thenReturn(created);
        when(docker.createContainerCmd("sha256:bootstrapped")).thenReturn(create);
        RemoveContainerCmd remove = mock(RemoveContainerCmd.class, RETURNS_SELF);
        when(docker.removeContainerCmd("source-1")).thenReturn(remove);
        return new BootstrapImageStubs(create, remove, copiedBeforeStart);
    }

    private record BootstrapImageStubs(CreateContainerCmd create, RemoveContainerCmd remove,
                                       List<String> copiedBeforeStart) {
    }

    // A cluster whose Trino, its container given memoryMb, has an LDAP authenticator naming a trust store and a key
    // store, from its bootstrap image.
    private static ClusterStorage.HiveMetastore ldapMetastore(int memoryMb) {
        Map<String, String> ldap = new LinkedHashMap<>();
        ldap.put("password-authenticator.name", "ldap");
        ldap.put("ldap.url", "ldaps://ldap.example.com:636");
        ldap.put("ldap.ssl.truststore.path", "/home/hadoop/ldap/truststore.pem");
        ldap.put("ldap.ssl.keystore.path", "/home/hadoop/ldap/keystore.pem");
        return new ClusterStorage.HiveMetastore("arn:aws:iam::123456789012:role/r", Map.of(),
                new ClusterStorage.QueryEngine(EmrTrino.ENGINE, "trinodb/trino:446", memoryMb, Map.of(), Map.of(),
                        Map.of(), Map.of(), Map.of(), null, ldap, "sha256:bootstrapped", 0, 1024, null));
    }

    // An archive whose one file's header says it is size bytes, with none of its content after it.
    private static byte[] headerOnly(String name, long size) {
        TarArchiveEntry entry = new TarArchiveEntry(name);
        entry.setSize(size);
        byte[] header = new byte[512];
        entry.writeEntryHeader(header);
        return Arrays.copyOf(header, 512 * 3);
    }

    @Test
    void trinoIsReadyOnceItsHealthCheckHasPassedForTenSecondsAFailureBetweenStartingThemAgain() {
        String trinoName = ContainerStorageHelper.dockerName(config, "emr-j-1-trino");
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-6", Map.of()),
                new ContainerLifecycleManager.ContainerInfo("t-1", Map.of()));
        trinoStarts(trinoName);
        // It answers, then fails, as Trino may before its node manager has caught up, then answers on.
        List<List<String>> asked = ContainerExecStubs.completeEveryExec(docker, trinoName, List.of(0L, 1L, 0L), "",
                "");

        ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", TRINO_METASTORE, null,
                NOT_STOPPED);

        // Five seconds between each: ten seconds of answers only from the third. Each its image's health check,
        // which takes no credentials.
        assertEquals(5, asked.size(), asked.toString());
        assertEquals(EmrTrino.READY_CHECK, asked.get(0));
    }

    @Test
    void theClustersNextStepHasATrinoThatBecameReadyAtOnce() {
        String trinoName = ContainerStorageHelper.dockerName(config, "emr-j-1-trino");
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-6", Map.of()),
                new ContainerLifecycleManager.ContainerInfo("t-1", Map.of()));
        TrinoStubs trino = trinoStarts(trinoName);
        // Started by this process, then found running by the cluster's next step, Trino on its network.
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING, ContainerLiveness.RUNNING);
        when(lifecycle.resolveContainerNetworkIp(anyString(), eq(hdfsName))).thenReturn("172.18.0.7");
        runningOn(hdfsName, hdfsName);
        when(docker.inspectContainerCmd(hdfsName).exec().getId()).thenReturn("c6c6c6");
        ContainerExecStubs.completeEveryExec(docker, hdfsName, 0L, "", "");
        runningOn(trinoName, "container:c6c6c6");
        ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", TRINO_METASTORE, null,
                NOT_STOPPED);
        int asked = trino.asked().size();

        ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", TRINO_METASTORE, null,
                NOT_STOPPED);

        // No other container, and no other wait.
        verify(lifecycle, times(2)).createAndStart(any());
        assertEquals(asked, trino.asked().size());
    }

    @Test
    void aTrinoATeardownPassedByWhileDockerMadeItGoesWithTheHdfs() {
        String trinoName = ContainerStorageHelper.dockerName(config, "emr-j-1-trino");
        TrinoStubs trino = trinoStarts(trinoName);
        // A reset looks for Trino while Docker makes its container, so it finds none to remove.
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-6", Map.of()))
                .thenAnswer(starting -> {
                    ticking.stopManagedContainers();
                    trino.removed().add("made");
                    return new ContainerLifecycleManager.ContainerInfo("t-1", Map.of());
                });

        assertThrows(ClusterStorage.Stopped.class, () -> ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE,
                "floci-network", TRINO_METASTORE, null, NOT_STOPPED));

        // Once made, it goes, before the HDFS it shares a network with, and is not waited for. The teardown has let go
        // of which engine the cluster runs, so each engine's coordinator is looked for.
        List<String> afterMade = trino.removed().subList(trino.removed().indexOf("made") + 1, trino.removed().size());
        assertTrue(afterMade.indexOf(trinoName) >= 0 && afterMade.indexOf(trinoName) < afterMade.indexOf(hdfsName),
                afterMade.toString());
        assertEquals(hdfsName, afterMade.get(afterMade.size() - 1));
        assertEquals(List.of(), trino.asked());
        verify(roleCredentials).unregister("123456789012", "ASIATRINO");
    }

    @Test
    void trinoStartsOnceTheNodesAreReadySoItsWaitLeavesThemTheirDeadline() {
        String trinoName = ContainerStorageHelper.dockerName(config, "emr-j-1-trino");
        trinoStarts(trinoName);
        when(awsEnv.flociEndpoint()).thenReturn("http://floci:4566");
        // When the nodes are looked at, and when Trino's container is made.
        List<String> events = new ArrayList<>();
        when(lifecycle.createAndStart(any())).thenAnswer(creating -> {
            ContainerSpec created = creating.getArgument(0);
            events.add("made " + created.image());
            return new ContainerLifecycleManager.ContainerInfo("sha256:trino".equals(created.image()) ? "t-1" : "c-6",
                    Map.of());
        });
        for (String node : List.of(coreName, taskName)) {
            when(lifecycle.probeContainer(node)).thenAnswer(looking -> {
                events.add("looked at " + node);
                return ContainerLiveness.RUNNING;
            });
            ContainerExecStubs.completeEveryExec(docker, node, 0L, "", "");
        }

        ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", TRINO_METASTORE,
                () -> TWO_NODES, NOT_STOPPED);

        assertTrue(events.contains("made sha256:trino"), events.toString());
        assertTrue(events.lastIndexOf("looked at " + coreName) < events.indexOf("made sha256:trino"),
                events.toString());
        assertTrue(events.lastIndexOf("looked at " + taskName) < events.indexOf("made sha256:trino"),
                events.toString());
    }

    // The containers beside a primary node, by their component label (EmrTrino.COMPONENT, EmrHue.COMPONENT) and the
    // end of their name.
    @ParameterizedTest
    @CsvSource({"emr-trino, trino", "emr-hue, hue"})
    void theContainerBesideAPrimaryNodeAnEarlierFlociLeftGoesAtStartWhateverItsCluster(String component,
                                                                                         String suffix) {
        String name = ContainerStorageHelper.dockerName(config, "emr-j-up-" + suffix);
        Container left = nodeOf("j-up", name);
        AtomicReference<Map<String, String>> filter = new AtomicReference<>();
        ListContainersCmd list = mock(ListContainersCmd.class, RETURNS_SELF);
        when(docker.listContainersCmd()).thenReturn(list);
        when(list.withLabelFilter(any(Map.class))).thenAnswer(asked -> {
            filter.set(asked.getArgument(0));
            return list;
        });
        when(list.exec()).thenAnswer(reading ->
                component.equals(filter.get().get(ContainerStorageHelper.COMPONENT_LABEL)) ? List.of(left) : List.of());
        ListNetworksCmd networks = mock(ListNetworksCmd.class, RETURNS_SELF);
        when(docker.listNetworksCmd()).thenReturn(networks);
        when(networks.exec()).thenReturn(List.of());
        ListVolumesCmd volumes = mock(ListVolumesCmd.class, RETURNS_SELF);
        when(docker.listVolumesCmd()).thenReturn(volumes);
        when(volumes.exec()).thenReturn(mock(ListVolumesResponse.class));

        // Its cluster is up, but its session or signing key went with the Floci that left it: the cluster's next step
        // starts another.
        storage.removeAllBut(Set.of("j-up"));

        verify(lifecycle).removeIfExistsStrict(name);
    }

    @Test
    void aClusterWithFlocisHueRunsItBesideItsPrimaryNodeOnItsNetworkAndRemovesItBeforeTheNode() {
        String hueName = ContainerStorageHelper.dockerName(config, "emr-j-1-hue");
        String hueData = ContainerStorageHelper.dockerName(config, "emr-j-1-hue-data");
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-6", Map.of()),
                new ContainerLifecycleManager.ContainerInfo("h-1", Map.of()));
        ContainerBuilder.Builder hueSpec = hueBesidePrimary();
        List<String> removed = new ArrayList<>();
        doAnswer(removing -> removed.add(removing.getArgument(0))).when(lifecycle).removeIfExistsStrict(anyString());
        doAnswer(removing -> removed.add(removing.getArgument(0))).when(lifecycle).removeVolume(anyString());

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null,
                () -> new ClusterStorage.Yarn(4096, 4).withSparkHistory(true).withSidecars(List.of(HUE)), NOT_STOPPED);

        verify(hueSpec).withName(hueName);
        // On the primary node's network, as a daemon of it, with its memory, writing its files before Hue starts.
        verify(hueSpec).withNetworkMode("container:c6c6c6");
        verify(hueSpec).withMemoryMb(1024);
        verify(hueSpec).withEntrypoint(List.of("/bin/sh", "-c", EmrHue.ENTRYPOINT));
        // Its database and signing key on a volume of the cluster's, which its start, as root, gives Hue's user.
        verify(lifecycle).ensureVolume(eq(hueData), argThat(labels ->
                "emr-storage".equals(labels.get(ContainerStorageHelper.COMPONENT_LABEL))
                        && "j-1".equals(labels.get(ContainerStorageHelper.RESOURCE_ID_LABEL))));
        verify(hueSpec).withNamedVolume(hueData, EmrHue.DATA);
        verify(hueSpec).withUser("root");
        // Floci's settings, the cluster's HDFS, YARN, Livy, Oozie and HiveServer2 on the primary node, the key and the
        // database on the volume, and S3 through Floci at the address the node reaches it at, with the account's
        // credentials where IAM holds no such role, then the cluster's.
        verify(hueSpec).withEnv(EmrHue.FLOCI_INI_VARIABLE, EmrHue.flociIni(HOST, true, false, false, false, 8998, false,
                11000, false, 10000, false, new EmrHue.S3("us-east-1", "http://floci:4566", ACCOUNT_CREDENTIALS)));
        verify(hueSpec).withEnv(EmrHue.CLUSTER_INI_VARIABLE, HUE.clusterIni());
        verify(hueSpec).withLabels(argThat(labels ->
                EmrHue.COMPONENT.equals(labels.get(ContainerStorageHelper.COMPONENT_LABEL))));

        storage.remove("j-1");

        // It goes before the primary node, whose network it shares, and its volume goes with the cluster, after it.
        int hueGone = removed.lastIndexOf(hueName);
        assertTrue(hueGone >= 0 && hueGone < removed.lastIndexOf(hdfsName), removed::toString);
        assertTrue(removed.lastIndexOf(hueData) > hueGone, removed::toString);
    }

    @Test
    void aClusterWithFlocisJupyterHubMakesItsImageThenRunsItBesideItsPrimaryNode() {
        String name = ContainerStorageHelper.dockerName(config, "emr-j-1-jupyterhub");
        String homes = ContainerStorageHelper.dockerName(config, "emr-j-1-jupyterhub-data");
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-6", Map.of()),
                new ContainerLifecycleManager.ContainerInfo("jh-1", Map.of()));
        ContainerBuilder.Builder hubSpec = jupyterHubBesidePrimary();
        CreateContainerCmd install = jupyterHubImageMissing();
        List<String> removed = new ArrayList<>();
        doAnswer(removing -> removed.add(removing.getArgument(0))).when(lifecycle).removeIfExistsStrict(anyString());

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null,
                () -> new ClusterStorage.Yarn(4096, 4).withSidecars(List.of(JUPYTERHUB)), NOT_STOPPED);

        // Sparkmagic installed as root in a container of the Jupyter project's image, which becomes Floci's image, as
        // that image's own user.
        verify(install).withUser("0");
        verify(install).withEntrypoint("/bin/sh", "-c");
        verify(install).withCmd(EmrJupyterHub.INSTALL);
        verify(lifecycle).commit(eq("install-1"), eq(jupyterHubRepository), eq(JUPYTERHUB_TAG), eq("1000"),
                argThat(labels -> EmrJupyterHub.COMPONENT.equals(labels.get(ContainerStorageHelper.COMPONENT_LABEL))));
        // The primary node publishes its port, and it runs on the node's network from Floci's image, as root, its
        // users' homes on a volume of the cluster's, with Floci's configuration and Sparkmagic's.
        verify(spec).withLoopbackPortBinding(EmrJupyterHub.PORT, 0);
        verify(containerBuilder).newContainer("sha256:jupyterhub");
        verify(hubSpec).withName(name);
        verify(hubSpec).withNetworkMode("container:c6c6c6");
        verify(hubSpec).withMemoryMb(2048);
        verify(hubSpec).withUser("root");
        verify(hubSpec).withEntrypoint(List.of("/bin/sh", "-c", EmrJupyterHub.ENTRYPOINT));
        verify(hubSpec).withNamedVolume(homes, EmrJupyterHub.HOMES);
        verify(hubSpec).withEnv(EmrJupyterHub.HUB_CONFIG_VARIABLE, EmrJupyterHub.HUB_CONFIG);
        verify(hubSpec).withEnv(EmrJupyterHub.SPARKMAGIC_CONFIG_VARIABLE, JUPYTERHUB.sparkmagicConfig());
        verify(hubSpec).withLabels(argThat(labels ->
                EmrJupyterHub.COMPONENT.equals(labels.get(ContainerStorageHelper.COMPONENT_LABEL))));

        storage.remove("j-1");

        int hubGone = removed.lastIndexOf(name);
        assertTrue(hubGone >= 0 && hubGone < removed.lastIndexOf(hdfsName), removed::toString);
        verify(lifecycle).removeVolume(homes);
    }

    @Test
    void anImageFlociMadeForJupyterHubIsUsedAsItIs() {
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-6", Map.of()),
                new ContainerLifecycleManager.ContainerInfo("jh-1", Map.of()));
        jupyterHubBesidePrimary();
        InspectImageCmd made = mock(InspectImageCmd.class, RETURNS_DEEP_STUBS);
        when(made.exec().getId()).thenReturn("sha256:jupyterhub");
        when(docker.inspectImageCmd(jupyterHubRepository + ":" + JUPYTERHUB_TAG)).thenReturn(made);

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null,
                () -> new ClusterStorage.Yarn(4096, 4).withSidecars(List.of(JUPYTERHUB)), NOT_STOPPED);

        verify(lifecycle, never()).runHelper(any(), anyString(), any(), any(), any());
        verify(containerBuilder).newContainer("sha256:jupyterhub");
    }

    @Test
    void aJupyterHubOfAnImageOfTheUsersOwnRunsFromItAsItIs() {
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-6", Map.of()),
                new ContainerLifecycleManager.ContainerInfo("jh-1", Map.of()));
        ContainerBuilder.Builder hubSpec = besidePrimary("my/jupyterhub:1", "sha256:mine");

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null,
                () -> new ClusterStorage.Yarn(4096, 4).withSidecars(List.of(new ClusterStorage.JupyterHub(
                        "my/jupyterhub:1", 2048, "{}", null, null, null))), NOT_STOPPED);

        verify(lifecycle, never()).runHelper(any(), anyString(), any(), any(), any());
        verify(hubSpec).withEntrypoint(List.of("/bin/sh", "-c", EmrJupyterHub.ENTRYPOINT));
    }

    @Test
    void aJupyterHubWhoseImageCannotBeMadeLeavesTheClusterRunningWithoutIt() {
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-6", Map.of()));
        jupyterHubBesidePrimary();
        jupyterHubImageMissing();
        doThrow(new IllegalStateException("Making the JupyterHub image of EMR clusters exited with status 1"))
                .when(lifecycle).runHelper(any(), anyString(), any(), any(), any());

        SparkJobRunner.Storage onNodes = storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE,
                "floci-network", null, () -> new ClusterStorage.Yarn(4096, 4).withSidecars(List.of(JUPYTERHUB)),
                NOT_STOPPED);

        assertNotNull(onNodes);
        verify(containerBuilder, never()).newContainer("sha256:jupyterhub");
        verify(lifecycle, times(1)).createAndStart(any());
        // Its next step does not wait on another make, which may take minutes.
        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null,
                () -> new ClusterStorage.Yarn(4096, 4).withSidecars(List.of(JUPYTERHUB)), NOT_STOPPED);
        verify(lifecycle, times(1)).runHelper(any(), anyString(), any(), any(), any());
        // A cluster after it tries again.
        storage.remove("j-1");
        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null,
                () -> new ClusterStorage.Yarn(4096, 4).withSidecars(List.of(JUPYTERHUB)), NOT_STOPPED);
        verify(lifecycle, times(2)).runHelper(any(), anyString(), any(), any(), any());
    }

    @Test
    void aHueAnEarlierFlociLeftGoesWithItsClusterBeforeItsPrimaryNode() {
        String hueName = ContainerStorageHelper.dockerName(config, "emr-j-1-hue");
        List<String> removed = new ArrayList<>();
        doAnswer(removing -> removed.add(removing.getArgument(0))).when(lifecycle).removeIfExistsStrict(anyString());

        // This process started none, and its startup sweep did not run.
        storage.remove("j-1");

        int hueGone = removed.indexOf(hueName);
        assertTrue(hueGone >= 0 && hueGone < removed.indexOf(hdfsName), removed::toString);
    }

    @Test
    void aHueATeardownPassedByWhileDockerMadeItGoesWithTheHdfs() {
        String hueName = ContainerStorageHelper.dockerName(config, "emr-j-1-hue");
        hueBesidePrimary();
        List<String> removed = new ArrayList<>();
        doAnswer(removing -> removed.add(removing.getArgument(0))).when(lifecycle).removeIfExistsStrict(anyString());
        // A reset looks for Hue while Docker makes its container, so it finds none to remove.
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-6", Map.of()))
                .thenAnswer(starting -> {
                    ticking.stopManagedContainers();
                    removed.add("made");
                    return new ContainerLifecycleManager.ContainerInfo("h-1", Map.of());
                });

        assertThrows(ClusterStorage.Stopped.class, () -> ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE,
                "floci-network", null, () -> new ClusterStorage.Yarn(4096, 4).withSidecars(List.of(HUE)), NOT_STOPPED));

        // Once made, it goes, before the HDFS it shares a network with.
        List<String> afterMade = removed.subList(removed.indexOf("made") + 1, removed.size());
        assertTrue(afterMade.indexOf(hueName) >= 0 && afterMade.indexOf(hueName) < afterMade.indexOf(hdfsName),
                afterMade::toString);
    }

    @Test
    void aHueDockerCannotTellAboutIsKeptWithTheUsersAndDocumentsInIt() {
        String hueName = ContainerStorageHelper.dockerName(config, "emr-j-1-hue");
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-6", Map.of()),
                new ContainerLifecycleManager.ContainerInfo("h-1", Map.of()));
        primaryFoundRunningAtTheNextStep();
        List<String> removed = new ArrayList<>();
        doAnswer(removing -> removed.add(removing.getArgument(0))).when(lifecycle).removeIfExistsStrict(anyString());
        ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, WITH_HUE, NOT_STOPPED);
        when(lifecycle.probeContainer(hueName)).thenReturn(ContainerLiveness.UNKNOWN);
        removed.clear();

        ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, WITH_HUE, NOT_STOPPED);

        // No other Hue, and the one there stays.
        verify(lifecycle, times(2)).createAndStart(any());
        assertFalse(removed.contains(hueName), removed::toString);
    }

    @Test
    void aHueThatCannotStartLeavesTheClusterRunningAndItsNextStepStartsAnother() {
        String hueName = ContainerStorageHelper.dockerName(config, "emr-j-1-hue");
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-6", Map.of()))
                .thenThrow(new IllegalStateException("Docker refused the container"))
                .thenReturn(new ContainerLifecycleManager.ContainerInfo("h-1", Map.of()));
        primaryFoundRunningAtTheNextStep();
        when(roleCredentials.forRole(HUE.role(), "123456789012", hueName)).thenReturn(
                Optional.of(new SessionCreds("ASIAHUE1", "secret", "token")),
                Optional.of(new SessionCreds("ASIAHUE2", "secret", "token")));

        // No step uses it, so the step goes on.
        assertDoesNotThrow(() -> ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null,
                WITH_HUE, NOT_STOPPED));
        ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, WITH_HUE, NOT_STOPPED);

        verify(lifecycle, times(3)).createAndStart(any());
        verify(lifecycle, atLeastOnce()).removeIfExistsStrict(hueName);
        // The session of the one that could not start went with it; the one running keeps its own.
        verify(roleCredentials).unregister("123456789012", "ASIAHUE1");
        verify(roleCredentials, never()).unregister("123456789012", "ASIAHUE2");
    }

    @Test
    void huesS3BrowserSignsWithASessionOfTheInstanceProfilesRoleThatGoesWithItsContainer() {
        String hueName = ContainerStorageHelper.dockerName(config, "emr-j-1-hue");
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-6", Map.of()),
                new ContainerLifecycleManager.ContainerInfo("h-1", Map.of()));
        ContainerBuilder.Builder hueSpec = hueBesidePrimary();
        SessionCreds session = new SessionCreds("ASIAHUE", "secret", "token");
        when(roleCredentials.forRole(HUE.role(), "123456789012", hueName)).thenReturn(Optional.of(session));

        storage.hdfs("j-1", "123456789012", "eu-west-1", HOST, IMAGE, "floci-network", null, WITH_HUE, NOT_STOPPED);

        verify(hueSpec).withEnv(EmrHue.FLOCI_INI_VARIABLE, EmrHue.flociIni(HOST, false, false, false, false, 8998,
                false, 11000, false, 10000, false, new EmrHue.S3("eu-west-1", "http://floci:4566", session)));
        verify(roleCredentials, never()).unregister(anyString(), anyString());

        storage.remove("j-1");

        verify(roleCredentials).unregister("123456789012", "ASIAHUE");
    }

    @Test
    void aHueRunningOnItsPrimaryNodeIsKeptUntilFlocisAddressThereChangesThenStartsAgainWithANewSession() {
        String hueName = ContainerStorageHelper.dockerName(config, "emr-j-1-hue");
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-6", Map.of()),
                new ContainerLifecycleManager.ContainerInfo("h-1", Map.of()),
                new ContainerLifecycleManager.ContainerInfo("h-2", Map.of()));
        primaryFoundRunningAtTheNextStep();
        when(roleCredentials.forRole(HUE.role(), "123456789012", hueName)).thenReturn(
                Optional.of(new SessionCreds("ASIAHUE1", "secret", "token")),
                Optional.of(new SessionCreds("ASIAHUE2", "secret", "token")));
        ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, WITH_HUE, NOT_STOPPED);
        when(lifecycle.probeContainer(hueName)).thenReturn(ContainerLiveness.RUNNING);
        runningOn(hueName, "container:c6c6c6");

        ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, WITH_HUE, NOT_STOPPED);

        // Kept, with its session.
        verify(lifecycle, times(2)).createAndStart(any());
        verify(roleCredentials, never()).unregister(anyString(), anyString());

        // Floci answers at another address: its S3 browser would not reach it.
        when(awsEnv.flociEndpoint()).thenReturn("http://floci:4567");
        ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, WITH_HUE, NOT_STOPPED);

        verify(lifecycle, times(3)).createAndStart(any());
        verify(roleCredentials).unregister("123456789012", "ASIAHUE1");
    }

    @Test
    void aHueRunningOnItsPrimaryNodeStartsAgainOnceItsClusterAsksForOtherSettingsOfItsAndIsKeptOtherwise() {
        String hueName = ContainerStorageHelper.dockerName(config, "emr-j-1-hue");
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-6", Map.of()),
                new ContainerLifecycleManager.ContainerInfo("h-1", Map.of()),
                new ContainerLifecycleManager.ContainerInfo("h-2", Map.of()));
        primaryFoundRunningAtTheNextStep();
        ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, WITH_HUE, NOT_STOPPED);
        when(lifecycle.probeContainer(hueName)).thenReturn(ContainerLiveness.RUNNING);
        runningOn(hueName, "container:c6c6c6");

        // Asked for as it was, by settings read again: kept.
        ClusterStorage.Hue same = new ClusterStorage.Hue(HUE.image(), HUE.memoryMb(), HUE.port(), HUE.tls(),
                HUE.clusterIni(), HUE.livyPort(), HUE.livyTls(), HUE.ooziePort(), HUE.oozieTls(), HUE.hiveServerPort(),
                false, HUE.hiveConf(), HUE.role());
        ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null,
                () -> new ClusterStorage.Yarn(4096, 4).withSidecars(List.of(same)), NOT_STOPPED);
        verify(lifecycle, times(2)).createAndStart(any());
        clearInvocations(lifecycle);

        // A reconfiguration of its primary node gives its hue-ini another time zone.
        ClusterStorage.Hue reconfigured = new ClusterStorage.Hue(HUE.image(), HUE.memoryMb(), HUE.port(), HUE.tls(),
                "[desktop]\ntime_zone=Europe/Madrid\n", HUE.livyPort(), HUE.livyTls(), HUE.ooziePort(), HUE.oozieTls(),
                HUE.hiveServerPort(), false, HUE.hiveConf(), HUE.role());
        ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null,
                () -> new ClusterStorage.Yarn(4096, 4).withSidecars(List.of(reconfigured)), NOT_STOPPED);

        // The one there goes first.
        verify(lifecycle).removeIfExistsStrict(hueName);
        verify(lifecycle).createAndStart(any());
    }

    @Test
    void aHueImageDockerCannotPullLeavesTheClusterRunningWithoutHue() {
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-6", Map.of()));
        hueBesidePrimary();
        when(lifecycle.resolveImageForLaunch("gethue/hue:4.11.0", ImagePullPolicy.PREFER_CACHED, null))
                .thenThrow(new IllegalStateException("Docker Hub did not answer"));

        assertDoesNotThrow(() -> ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null,
                WITH_HUE, NOT_STOPPED));

        verify(lifecycle, times(1)).createAndStart(any());
        verify(containerBuilder, never()).newContainer("sha256:hue");
    }

    @Test
    void aHueAnEarlierFlociLeftThatDockerWouldNotRemoveIsNotReached() {
        String hueName = ContainerStorageHelper.dockerName(config, "emr-j-up-hue");
        String upHdfs = ContainerStorageHelper.dockerName(config, "emr-j-up-hdfs");
        Container left = nodeOf("j-up", hueName);
        AtomicReference<Map<String, String>> filter = new AtomicReference<>();
        ListContainersCmd list = mock(ListContainersCmd.class, RETURNS_SELF);
        when(docker.listContainersCmd()).thenReturn(list);
        when(list.withLabelFilter(any(Map.class))).thenAnswer(asked -> {
            filter.set(asked.getArgument(0));
            return list;
        });
        when(list.exec()).thenAnswer(reading ->
                EmrHue.COMPONENT.equals(filter.get().get(ContainerStorageHelper.COMPONENT_LABEL))
                        ? List.of(left) : List.of());
        ListNetworksCmd networks = mock(ListNetworksCmd.class, RETURNS_SELF);
        when(docker.listNetworksCmd()).thenReturn(networks);
        when(networks.exec()).thenReturn(List.of());
        ListVolumesCmd volumes = mock(ListVolumesCmd.class, RETURNS_SELF);
        when(docker.listVolumesCmd()).thenReturn(volumes);
        when(volumes.exec()).thenReturn(mock(ListVolumesResponse.class));
        doThrow(new IllegalStateException("Docker refused")).when(lifecycle).removeIfExistsStrict(hueName);
        // It still runs, on its cluster's primary node, which publishes its port.
        when(lifecycle.probeContainer(hueName)).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.probeContainer(upHdfs)).thenReturn(ContainerLiveness.RUNNING);
        ContainerExecStubs.completeEveryExec(docker, upHdfs, 0L, "", "");
        when(lifecycle.resolveEndpoint(upHdfs, 8888, upHdfs))
                .thenReturn(new ContainerLifecycleManager.EndpointInfo("localhost", 32803));
        when(currentContainer.resolveContainerId()).thenReturn(Optional.empty());

        storage.removeAllBut(Set.of("j-up"));

        // This process did not start it, and its host reaches none of an earlier process's.
        assertTrue(storage.sidecarInterface("j-up", EmrHue.SIDECAR, 8888).isEmpty());
    }

    @Test
    void huesPortIsPublishedOnThePrimaryNodeAndReachedWhileHuesContainerRunsUntilItGoes() {
        String hueName = ContainerStorageHelper.dockerName(config, "emr-j-1-hue");
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-6", Map.of()),
                new ContainerLifecycleManager.ContainerInfo("h-1", Map.of()));
        hueBesidePrimary();
        ContainerLifecycleManager.EndpointInfo published = new ContainerLifecycleManager.EndpointInfo("localhost",
                32803);
        when(lifecycle.resolveEndpoint(hdfsName, 8888, hdfsName)).thenReturn(published);
        when(currentContainer.resolveContainerId()).thenReturn(Optional.empty());

        // Not started yet.
        assertTrue(ticking.sidecarInterface("j-1", EmrHue.SIDECAR, 8888).isEmpty());
        ticking.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null,
                () -> new ClusterStorage.Yarn(4096, 4).withSidecars(List.of(HUE)), NOT_STOPPED);

        // Its port, on the node's container, whose network Hue's shares, as the node's web interfaces' are.
        verify(spec).withLoopbackPortBinding(8888, 0);
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.probeContainer(hueName)).thenReturn(ContainerLiveness.RUNNING);
        ContainerExecStubs.completeEveryExec(docker, hdfsName, 0L, "", "");
        assertEquals(Optional.of(published), ticking.sidecarInterface("j-1", EmrHue.SIDECAR, 8888));
        // A Hue that has stopped is not reached.
        when(lifecycle.probeContainer(hueName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        assertTrue(ticking.sidecarInterface("j-1", EmrHue.SIDECAR, 8888).isEmpty());
        when(lifecycle.probeContainer(hueName)).thenReturn(ContainerLiveness.RUNNING);

        ticking.remove("j-1");

        assertTrue(ticking.sidecarInterface("j-1", EmrHue.SIDECAR, 8888).isEmpty());
    }

    @Test
    void aMetastoresSessionGoesWithItsContainerOnAResetOrAShutdownAndWhenItCannotStart() {
        ClusterStorage.HiveMetastore metastore = METASTORE;
        when(roleCredentials.forRole("arn:aws:iam::123456789012:role/r", "123456789012", hdfsName))
                .thenReturn(Optional.of(new SessionCreds("ASIAONE", "s", "t")), Optional.of(new SessionCreds("ASIATWO",
                        "s", "t")));
        when(awsEnv.flociEndpoint(false)).thenReturn("http://host.docker.internal:4566");
        when(awsEnv.sdkBaselineEnv(anyString(), any(), anyString(), any(), anyString())).thenReturn(List.of());
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-8", Map.of()))
                .thenThrow(new IllegalStateException("Could not start the container"));
        when(lifecycle.probeContainer("c-8")).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.resolveContainerNetworkIp("c-8", hdfsName)).thenReturn("172.18.0.10");
        ContainerExecStubs.completeEveryExec(docker, "c-8", 0L, "", "");
        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", metastore, null, NOT_STOPPED);

        storage.stopManagedContainers();
        verify(roleCredentials).unregister("123456789012", "ASIAONE");
        assertThrows(IllegalStateException.class, () -> storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE,
                "floci-network", metastore, null, NOT_STOPPED));

        verify(roleCredentials).unregister("123456789012", "ASIATWO");
    }

    @Test
    void aMetastoreStartedAgainAfterItsContainerStoppedReleasesTheSessionOfTheOneBefore() {
        ClusterStorage.HiveMetastore metastore = METASTORE;
        when(roleCredentials.forRole("arn:aws:iam::123456789012:role/r", "123456789012", hdfsName))
                .thenReturn(Optional.of(new SessionCreds("ASIAONE", "s", "t")),
                        Optional.of(new SessionCreds("ASIATWO", "s", "t")));
        when(awsEnv.flociEndpoint(false)).thenReturn("http://host.docker.internal:4566");
        when(awsEnv.sdkBaselineEnv(anyString(), any(), anyString(), any(), anyString())).thenReturn(List.of());
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-8", Map.of()),
                new ContainerLifecycleManager.ContainerInfo("c-9", Map.of()));
        when(lifecycle.probeContainer("c-8")).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.probeContainer("c-9")).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.resolveContainerNetworkIp("c-8", hdfsName)).thenReturn("172.18.0.10");
        when(lifecycle.resolveContainerNetworkIp("c-9", hdfsName)).thenReturn("172.18.0.11");
        ContainerExecStubs.completeEveryExec(docker, "c-8", 0L, "", "");
        ContainerExecStubs.completeEveryExec(docker, "c-9", 0L, "", "");
        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", metastore, null, NOT_STOPPED);

        // Its metastore exited, which ended the container; the cluster's next step starts it again.
        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", metastore, null, NOT_STOPPED);

        verify(roleCredentials).unregister("123456789012", "ASIAONE");
        verify(roleCredentials, never()).unregister("123456789012", "ASIATWO");
    }

    @Test
    void aMetastoresSessionStaysWhileDockerKeepsItsContainer() {
        ClusterStorage.HiveMetastore metastore = METASTORE;
        when(roleCredentials.forRole("arn:aws:iam::123456789012:role/r", "123456789012", hdfsName))
                .thenReturn(Optional.of(new SessionCreds("ASIAONE", "s", "t")));
        when(awsEnv.flociEndpoint(false)).thenReturn("http://host.docker.internal:4566");
        when(awsEnv.sdkBaselineEnv(anyString(), any(), anyString(), any(), anyString())).thenReturn(List.of());
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-8", Map.of()));
        when(lifecycle.probeContainer("c-8")).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.resolveContainerNetworkIp("c-8", hdfsName)).thenReturn("172.18.0.10");
        ContainerExecStubs.completeEveryExec(docker, "c-8", 0L, "", "");
        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", metastore, null, NOT_STOPPED);
        doThrow(new IllegalStateException("Failed to remove container " + hdfsName)).doNothing()
                .when(lifecycle).removeIfExistsStrict(hdfsName);

        storage.stopManagedContainers();
        // Its metastore may still reach S3 with it.
        verify(roleCredentials, never()).unregister(anyString(), anyString());
        storage.stopManagedContainers();

        verify(roleCredentials).unregister("123456789012", "ASIAONE");
    }

    @Test
    void aPrimaryNodeWithoutHdfsRunsItsMetastoreAloneAndIsReadyWithoutANameNode() {
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-6", Map.of()));
        when(lifecycle.probeContainer("c-6")).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.resolveContainerNetworkIp("c-6", hdfsName)).thenReturn("172.18.0.7");
        ContainerExecStubs.completeEveryExec(docker, "c-6", 0L, "", "");

        // A cluster with Trino alone from emr-7.14.0, whose metastore EMR installs with Trino.
        SparkJobRunner.Storage started = storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE,
                "floci-network", new ClusterStorage.HiveMetastore("arn:aws:iam::123456789012:role/r", Map.of(), null,
                        false), null, NOT_STOPPED);

        verify(spec).withEnv("FLOCI_NO_HDFS", "1");
        verify(spec).withEnv(eq("FLOCI_HIVE_METASTORE"), anyString());
        assertEquals("thrift://" + HOST + ":9083", started.hiveMetastore());
        // No NameNode or DataNode starts, and none is waited for, nor the folders and Hive's jar put in its HDFS.
        verify(spec).withEntrypoint(argThat(entrypoint -> entrypoint.get(2).contains(
                "n=0; if [ -z \"$FLOCI_NO_HDFS\" ]; then [ -d /mnt/namenode/current ]")
                && entrypoint.get(2).contains("if [ -z \"$FLOCI_NO_HDFS\" ]; then until curl -sf -m 5 ")
                && entrypoint.get(2).contains("hdfs dfs -mkdir -p $dirs || exit 1; fi; ")
                && entrypoint.get(2).contains("if [ -z \"$FLOCI_NO_HDFS\" ]; then jar=$(ls /usr/lib/hive/lib/")));
    }

    @Test
    void aPrimaryNodeWithHdfsIsToldNothingOfIt() {
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-6", Map.of()));
        when(lifecycle.probeContainer("c-6")).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.resolveContainerNetworkIp("c-6", hdfsName)).thenReturn("172.18.0.7");
        ContainerExecStubs.completeEveryExec(docker, "c-6", 0L, "", "");

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", METASTORE, null, NOT_STOPPED);

        verify(spec, never()).withEnv(eq("FLOCI_NO_HDFS"), anyString());
    }

    @Test
    void inANamespaceTheStepsShareAPrimaryNodeWithoutHdfsRunsNothing() {
        when(containerBuilder.resolveDockerNetwork(Optional.of("host"))).thenReturn(Optional.of("host"));

        // Its metastore does not run there, and it has no HDFS.
        SparkJobRunner.Storage started = storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "host",
                new ClusterStorage.HiveMetastore("arn:aws:iam::123456789012:role/r", Map.of(), null, false), null,
                NOT_STOPPED);

        assertEquals(storage.volumes("j-1"), started);
        verify(lifecycle, never()).createAndStart(any());
    }

    @Test
    void inANamespaceTheStepsShareTheMetastoreServiceDoesNotRunAsItWouldServeEveryInterface() {
        when(containerBuilder.resolveDockerNetwork(Optional.of("host"))).thenReturn(Optional.of("host"));
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-1", Map.of()));
        when(lifecycle.probeContainer("c-1")).thenReturn(ContainerLiveness.RUNNING);
        ContainerExecStubs.completeEveryExec(docker, "c-1", 0L, "", "");

        SparkJobRunner.Storage started = storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "host",
                METASTORE, null, NOT_STOPPED);

        // Hive steps keep a metastore of their own.
        assertNull(started.hiveMetastore());
        verify(spec, never()).withEnv(eq("FLOCI_HIVE_METASTORE"), anyString());
        verify(roleCredentials, never()).forRole(anyString(), anyString(), anyString());
    }

    @Test
    void withFlociInAContainerItsContainerJoinsTheClustersNetworkForTheMetastoreToReachItsS3() {
        when(currentContainer.resolveContainerId()).thenReturn(Optional.of("floci-container"));
        when(awsEnv.flociEndpoint(false)).thenReturn("http://172.20.0.2:4566");
        when(awsEnv.sdkBaselineEnv(anyString(), any(), anyString(), any(), anyString())).thenReturn(List.of());
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-6", Map.of()));
        when(lifecycle.probeContainer("c-6")).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.resolveContainerNetworkIp("c-6", hdfsName)).thenReturn("172.18.0.7");
        ContainerExecStubs.completeEveryExec(docker, "c-6", 0L, "", "");

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network",
                METASTORE, null, NOT_STOPPED);

        // Docker keeps the cluster's network apart from Floci's, where Floci's address is.
        InOrder start = inOrder(lifecycle);
        start.verify(lifecycle).ensureNetwork(eq(hdfsName), any());
        start.verify(lifecycle).ensureConnected("floci-container", hdfsName, "floci");
        start.verify(lifecycle).createAndStart(any());
        verify(awsEnv).sdkBaselineEnv(anyString(), any(), eq("http://floci:4566"), any(), anyString());
        verify(spec).withEnv(eq("FLOCI_HIVE_METASTORE"), argThat(settings -> settings.startsWith(
                "--hiveconf fs.s3a.endpoint=http://floci:4566 ")));

        // It leaves the network with the container, so the network can go.
        when(lifecycle.removeNetwork(hdfsName)).thenReturn(true);
        storage.remove("j-1");
        InOrder removal = inOrder(lifecycle);
        removal.verify(lifecycle).removeIfExistsStrict(hdfsName);
        removal.verify(lifecycle).disconnectFromNetwork("floci-container", hdfsName);
        removal.verify(lifecycle).removeNetwork(hdfsName);
    }

    @Test
    void aFlociContainerThatCannotJoinTheClustersNetworkLeavesTheMetastoreFlocisOwnAddress() {
        when(currentContainer.resolveContainerId()).thenReturn(Optional.of("floci-container"));
        doThrow(new DockerException("No such container: floci-container", 404))
                .when(lifecycle).ensureConnected("floci-container", hdfsName, "floci");
        when(awsEnv.flociEndpoint(false)).thenReturn("http://192.168.1.5:4566");
        when(awsEnv.sdkBaselineEnv(anyString(), any(), anyString(), any(), anyString())).thenReturn(List.of());
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-6", Map.of()));
        when(lifecycle.probeContainer("c-6")).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.resolveContainerNetworkIp("c-6", hdfsName)).thenReturn("172.18.0.7");
        ContainerExecStubs.completeEveryExec(docker, "c-6", 0L, "", "");

        SparkJobRunner.Storage started = storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE,
                "floci-network", METASTORE, null, NOT_STOPPED);

        // The HDFS still starts, as do its steps' tables there.
        assertEquals("172.18.0.7", started.hdfsAddress());
        verify(spec).withEnv(eq("FLOCI_HIVE_METASTORE"), argThat(settings -> settings.startsWith(
                "--hiveconf fs.s3a.endpoint=http://192.168.1.5:4566 ")));
    }

    @Test
    void aMetastoreThisFlociStartedIsUsedAsItIsHavingFlocisContainerJoinItsNetworkAgain() {
        when(currentContainer.resolveContainerId()).thenReturn(Optional.of("floci-container"));
        when(awsEnv.flociEndpoint(false)).thenReturn("http://172.20.0.2:4566");
        when(awsEnv.sdkBaselineEnv(anyString(), any(), anyString(), any(), anyString())).thenReturn(List.of());
        // Started by this process, then found running by the cluster's next step.
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING, ContainerLiveness.RUNNING);
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-6", Map.of()));
        when(lifecycle.probeContainer("c-6")).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.resolveContainerNetworkIp(anyString(), eq(hdfsName))).thenReturn("172.18.0.7");
        runningOn(hdfsName, hdfsName);
        ContainerExecStubs.completeEveryExec(docker, "c-6", 0L, "", "");
        ContainerExecStubs.completeEveryExec(docker, hdfsName, 0L, "", "");
        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", METASTORE, null, NOT_STOPPED);

        SparkJobRunner.Storage found = storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE,
                "floci-network", METASTORE, null, NOT_STOPPED);

        assertEquals("thrift://ip-10-0-0-1.ec2.internal:9083", found.hiveMetastore());
        verify(lifecycle, times(1)).createAndStart(any());
        // In case Floci's container has left the network since.
        verify(lifecycle, times(2)).ensureConnected("floci-container", hdfsName, "floci");
    }

    @Test
    void aMetastoreAnEarlierFlociLeftRunningStartsAgainWithASessionOfThisOnes() {
        // Its session went with the process that started it.
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.RUNNING);
        runningOn(hdfsName, hdfsName);
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-9", Map.of()));
        when(lifecycle.probeContainer("c-9")).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.resolveContainerNetworkIp("c-9", hdfsName)).thenReturn("172.18.0.9");
        ContainerExecStubs.completeEveryExec(docker, "c-9", 0L, "", "");
        Optional<SessionCreds> session = Optional.of(new SessionCreds("ASIANEW", "s", "t"));
        when(roleCredentials.forRole("arn:aws:iam::123456789012:role/r", "123456789012", hdfsName)).thenReturn(session);
        when(awsEnv.flociEndpoint(false)).thenReturn("http://host.docker.internal:4566");
        when(awsEnv.sdkBaselineEnv("us-east-1", Optional.empty(), "http://host.docker.internal:4566", session,
                "123456789012")).thenReturn(List.of("AWS_ACCESS_KEY_ID=ASIANEW"));

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", METASTORE, null, NOT_STOPPED);

        InOrder order = inOrder(lifecycle);
        order.verify(lifecycle).removeIfExistsStrict(hdfsName);
        order.verify(lifecycle).createAndStart(any());
        verify(spec).withEnv(List.of("AWS_ACCESS_KEY_ID=ASIANEW"));
        // On the data its volume keeps.
        verify(lifecycle, never()).removeVolume(anyString());
    }

    @Test
    void aMetastoreStartedWhileFlocisContainerCouldNotJoinItsNetworkStartsAgainOnceItCan() {
        when(currentContainer.resolveContainerId()).thenReturn(Optional.of("floci-container"));
        doThrow(new DockerException("The daemon is busy", 500)).doNothing()
                .when(lifecycle).ensureConnected("floci-container", hdfsName, "floci");
        when(awsEnv.flociEndpoint(false)).thenReturn("http://172.20.0.2:4566");
        when(awsEnv.sdkBaselineEnv(anyString(), any(), anyString(), any(), anyString())).thenReturn(List.of());
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING, ContainerLiveness.RUNNING);
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-6", Map.of()),
                new ContainerLifecycleManager.ContainerInfo("c-7", Map.of()));
        when(lifecycle.probeContainer("c-6")).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.probeContainer("c-7")).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.resolveContainerNetworkIp(anyString(), eq(hdfsName))).thenReturn("172.18.0.7");
        runningOn(hdfsName, hdfsName);
        ContainerExecStubs.completeEveryExec(docker, "c-6", 0L, "", "");
        ContainerExecStubs.completeEveryExec(docker, "c-7", 0L, "", "");
        // Given Floci's address on Floci's network, which the cluster's does not reach.
        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", METASTORE, null, NOT_STOPPED);

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", METASTORE, null, NOT_STOPPED);

        // A join cannot change the address it was given, so it starts again with Floci's on its network.
        verify(lifecycle, times(2)).createAndStart(any());
        // It had no session to give back: the role has none here.
        verify(roleCredentials, never()).unregister(any(), any());
        verify(spec).withEnv(eq("FLOCI_HIVE_METASTORE"), argThat(settings -> settings.startsWith(
                "--hiveconf fs.s3a.endpoint=http://floci:4566 ")));
    }

    @Test
    void aMetastoreThatFailsToStartHasFlocisContainerLeaveItsNetwork() {
        when(currentContainer.resolveContainerId()).thenReturn(Optional.of("floci-container"));
        when(awsEnv.flociEndpoint(false)).thenReturn("http://172.20.0.2:4566");
        when(awsEnv.sdkBaselineEnv(anyString(), any(), anyString(), any(), anyString())).thenReturn(List.of());
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        when(lifecycle.createAndStart(any())).thenThrow(new IllegalStateException("Could not start the container"));

        assertThrows(IllegalStateException.class, () -> storage.hdfs("j-1", "123456789012", "us-east-1", HOST,
                IMAGE, "floci-network", METASTORE, null, NOT_STOPPED));

        InOrder order = inOrder(lifecycle);
        order.verify(lifecycle).ensureConnected("floci-container", hdfsName, "floci");
        order.verify(lifecycle).createAndStart(any());
        order.verify(lifecycle).disconnectFromNetwork("floci-container", hdfsName);
    }

    @Test
    void anHdfsWhoseNetworkDockerKeepsFlocisContainerOnStaysKnownForTheNextTeardown() {
        when(currentContainer.resolveContainerId()).thenReturn(Optional.of("floci-container"));
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.resolveContainerNetworkIp(hdfsName, hdfsName)).thenReturn("172.18.0.9");
        runningOn(hdfsName, hdfsName, EmrClusterStorage.primarySpec(false, null, null));
        ContainerExecStubs.completeEveryExec(docker, hdfsName, 0L, "", "");
        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, null, NOT_STOPPED);
        when(lifecycle.disconnectFromNetwork("floci-container", hdfsName)).thenReturn(false, true);

        storage.stopManagedContainers();
        storage.stopManagedContainers();
        storage.stopManagedContainers();

        // Kept on it the first time, so still known; off it the second; not asked again the third.
        verify(lifecycle, times(2)).disconnectFromNetwork("floci-container", hdfsName);
        // Nor is a storage whose network Docker keeps it on gone.
        when(lifecycle.disconnectFromNetwork("floci-container", hdfsName)).thenReturn(false);
        when(lifecycle.removeVolume(anyString())).thenReturn(true);
        when(lifecycle.removeNetwork(hdfsName)).thenReturn(true);
        assertFalse(storage.remove("j-1"));
    }

    @Test
    void aMetastoreGetsTheClustersCoreSiteAndHiveSiteAfterItsOwnSettings() {
        when(awsEnv.flociEndpoint(false)).thenReturn("http://host.docker.internal:4566");
        when(awsEnv.sdkBaselineEnv(anyString(), any(), anyString(), any(), anyString())).thenReturn(List.of());
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-6", Map.of()));
        when(lifecycle.probeContainer("c-6")).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.resolveContainerNetworkIp("c-6", hdfsName)).thenReturn("172.18.0.7");
        ContainerExecStubs.completeEveryExec(docker, "c-6", 0L, "", "");
        Map<String, String> settings = new LinkedHashMap<>();
        settings.put("fs.s3a.endpoint", "http://s3.example:9000");
        settings.put("hive.metastore.warehouse.dir", "s3://bucket/warehouse dir");

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network",
                new ClusterStorage.HiveMetastore("arn:aws:iam::123456789012:role/r", settings), null, NOT_STOPPED);

        // One to a line, so a value with a space stays one argument.
        verify(spec).withEnv("FLOCI_HIVE_METASTORE_SITE", String.join("\n", "--hiveconf",
                "fs.s3a.endpoint=http://s3.example:9000", "--hiveconf",
                "hive.metastore.warehouse.dir=s3://bucket/warehouse dir"));
        // Last, so each replaces the service's own, its S3 and warehouse among them.
        verify(spec).withEntrypoint(argThat(entrypoint -> entrypoint.get(2).contains(
                "[ -z \"$FLOCI_HIVE_METASTORE_SITE\" ] || mapfile -t site <<< \"$FLOCI_HIVE_METASTORE_SITE\"; cd /tmp;")
                && entrypoint.get(2).contains(
                        "hive.metastore.warehouse.dir=hdfs://$FLOCI_HDFS_HOST:8020/user/hive/warehouse"
                                + " \"${site[@]}\" & n=$((n + 1));")));
    }

    @Test
    void aClustersHdfsStartsFromTheImageIdItsPullResolvedWhichAnotherPullCannotMove() {
        String id = "sha256:" + "a".repeat(64);
        when(lifecycle.resolveImageForLaunch(IMAGE, ImagePullPolicy.PREFER_CACHED, null))
                .thenReturn(new LaunchImage(id, null));
        when(containerBuilder.newContainer(id)).thenReturn(spec);
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-1", Map.of()));
        when(lifecycle.probeContainer("c-1")).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.resolveContainerNetworkIp("c-1", hdfsName)).thenReturn("172.18.0.5");
        ContainerExecStubs.completeEveryExec(docker, "c-1", 0L, "", "");

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, null, NOT_STOPPED);

        verify(containerBuilder).newContainer(id);
        verify(containerBuilder, never()).newContainer(IMAGE);
    }

    @Test
    void anHdfsAnotherDockerNetworkLeftRunningStartsAgainInTheStepsNamespaceOnItsData() {
        // A process on the cluster's own network left it there, running and ready; this one's steps run on the host's.
        when(containerBuilder.resolveDockerNetwork(Optional.of("host"))).thenReturn(Optional.of("host"));
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.RUNNING);
        runningOn(hdfsName, hdfsName);
        ContainerExecStubs.completeEveryExec(docker, hdfsName, 0L, "", "");
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-1", Map.of()));
        when(lifecycle.probeContainer("c-1")).thenReturn(ContainerLiveness.RUNNING);
        ContainerExecStubs.completeEveryExec(docker, "c-1", 0L, "", "");

        assertEquals("127.0.0.1", storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "host", null, null,
                NOT_STOPPED).hdfsAddress());

        verify(lifecycle).removeIfExistsStrict(hdfsName);
        verify(lifecycle).createAndStart(any());
        verify(spec).withDockerNetwork(Optional.of("host"));
        verify(spec).withNamedVolume(hdfsName, "/mnt");
    }

    @Test
    void twoClustersStartingTheirHdfsOnTheHostsNetworkAtOnceStartOneOfThem() throws Exception {
        when(containerBuilder.resolveDockerNetwork(Optional.of("host"))).thenReturn(Optional.of("host"));
        String secondName = ContainerStorageHelper.dockerName(config, "emr-j-2-hdfs");
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        when(lifecycle.probeContainer(secondName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        // Once the first cluster's HDFS is created it is running, on the host's network.
        List<Container> running = new CopyOnWriteArrayList<>();
        ListContainersCmd list = mock(ListContainersCmd.class, RETURNS_SELF);
        when(docker.listContainersCmd()).thenReturn(list);
        when(list.exec()).thenAnswer(listing -> List.copyOf(running));
        Container first = hdfsContainer("c-1", "j-1");
        ContainerHostConfig hostNetwork = mock(ContainerHostConfig.class);
        when(hostNetwork.getNetworkMode()).thenReturn("host");
        when(first.getHostConfig()).thenReturn(hostNetwork);
        when(lifecycle.createAndStart(any())).thenAnswer(creating -> {
            running.add(first);
            return new ContainerLifecycleManager.ContainerInfo("c-1", Map.of());
        });
        when(lifecycle.probeContainer("c-1")).thenReturn(ContainerLiveness.RUNNING);
        ContainerExecStubs.completeEveryExec(docker, "c-1", 0L, "", "");
        // The first's start, past its look for another cluster's, waits until the second has looked too, or waits
        // for it to look.
        AtomicReference<Thread> second = new AtomicReference<>();
        CountDownLatch firstLooked = new CountDownLatch(1);
        ExecutorService steps = Executors.newFixedThreadPool(2);
        try {
            doAnswer(volume -> {
                firstLooked.countDown();
                awaitBlockedOrDone(second);
                return null;
            }).when(lifecycle).ensureVolume(eq(hdfsName), any());
            Future<SparkJobRunner.Storage> starting = steps.submit(
                    () -> storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "host", null, null,
                            NOT_STOPPED));
            assertTrue(firstLooked.await(10, TimeUnit.SECONDS));
            Future<SparkJobRunner.Storage> waiting = steps.submit(() -> {
                second.set(Thread.currentThread());
                return storage.hdfs("j-2", "123456789012", "us-east-1", HOST, IMAGE, "host", null, null, NOT_STOPPED);
            });

            assertEquals("127.0.0.1", starting.get(10, TimeUnit.SECONDS).hdfsAddress());
            ExecutionException refused = assertThrows(ExecutionException.class,
                    () -> waiting.get(10, TimeUnit.SECONDS));

            assertEquals("The HDFS of EMR cluster j-2 cannot start while that of EMR cluster j-1 runs in the network"
                    + " namespace they share", refused.getCause().getMessage());
            verify(lifecycle, times(1)).createAndStart(any());
        } finally {
            steps.shutdownNow();
        }
    }

    @Test
    void anotherClustersHdfsOnItsOwnNetworkDoesNotKeepOneFromStartingOnTheHosts() {
        when(containerBuilder.resolveDockerNetwork(Optional.of("host"))).thenReturn(Optional.of("host"));
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        ListContainersCmd running = mock(ListContainersCmd.class, RETURNS_SELF);
        when(docker.listContainersCmd()).thenReturn(running);
        Container bridged = hdfsContainer("c-other", "j-2");
        ContainerHostConfig ownNetwork = mock(ContainerHostConfig.class);
        when(ownNetwork.getNetworkMode()).thenReturn("emr-j-2-hdfs");
        when(bridged.getHostConfig()).thenReturn(ownNetwork);
        when(running.exec()).thenReturn(List.of(bridged));
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-1", Map.of()));
        when(lifecycle.probeContainer("c-1")).thenReturn(ContainerLiveness.RUNNING);
        ContainerExecStubs.completeEveryExec(docker, "c-1", 0L, "", "");

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "host", null, null, NOT_STOPPED);

        verify(lifecycle).createAndStart(any());
    }

    @Test
    void aStaleHdfsContainerDockerWillNotRemoveFailsTheStartAsSuch() {
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        doThrow(new IllegalStateException("Failed to remove stale container " + hdfsName))
                .when(lifecycle).removeIfExistsStrict(hdfsName);

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE,
                        "floci-network", null, null, NOT_STOPPED));

        // Not a name clash on the create that follows.
        assertEquals("Failed to remove stale container " + hdfsName, failure.getMessage());
        verify(lifecycle, never()).createAndStart(any());
    }

    @Test
    void aClustersHdfsWithNoAddressOnItsNetworkFailsTheStep() {
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-1", Map.of()));
        when(lifecycle.probeContainer("c-1")).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.resolveContainerNetworkIp("c-1", hdfsName)).thenReturn("");
        ContainerExecStubs.completeEveryExec(docker, "c-1", 0L, "", "");

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE,
                        "floci-network", null, null, NOT_STOPPED));

        assertEquals("The HDFS of EMR cluster j-1 has no address on Docker network " + hdfsName,
                failure.getMessage());
    }

    @Test
    void aClustersHdfsThatRunsIsUsedAsItIs() {
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.resolveContainerNetworkIp(hdfsName, hdfsName)).thenReturn("172.18.0.6");
        runningOn(hdfsName, hdfsName, EmrClusterStorage.primarySpec(false, null, null));
        ContainerExecStubs.completeEveryExec(docker, hdfsName, 0L, "", "");

        assertEquals("172.18.0.6", storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE,
                "floci-network", null, null, NOT_STOPPED).hdfsAddress());

        verify(lifecycle, never()).createAndStart(any());
        verify(lifecycle, never()).removeIfExists(anyString());
        verify(lifecycle, never()).removeIfExistsStrict(anyString());
    }

    @Test
    void aClustersHdfsThatDockerCannotTellTheStateOfIsLeftAsItIs() {
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.UNKNOWN);

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE,
                        "floci-network", null, null, NOT_STOPPED));

        assertEquals("Could not tell whether the HDFS of EMR cluster j-1 runs", failure.getMessage());
        verify(lifecycle, never()).removeIfExists(anyString());
        verify(lifecycle, never()).removeIfExistsStrict(anyString());
        verify(lifecycle, never()).createAndStart(any());
    }

    @Test
    void aClustersHdfsFoundRunningThatStopsBeforeItIsReadyIsStartedAgainOnItsData() {
        // Found running, then stopped, as a container whose daemon has just exited is.
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.RUNNING, ContainerLiveness.NOT_RUNNING);
        runningOn(hdfsName, hdfsName);
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-7", Map.of()));
        when(lifecycle.probeContainer("c-7")).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.resolveContainerNetworkIp("c-7", hdfsName)).thenReturn("172.18.0.8");
        ContainerExecStubs.completeEveryExec(docker, "c-7", 0L, "", "");

        assertEquals("172.18.0.8", storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE,
                "floci-network", null, null, NOT_STOPPED).hdfsAddress());

        InOrder order = inOrder(lifecycle);
        order.verify(lifecycle).removeIfExistsStrict(hdfsName);
        order.verify(lifecycle).createAndStart(any());
        verify(spec).withNamedVolume(hdfsName, "/mnt");
    }

    @Test
    void aClustersHdfsThatStopsBeforeItIsReadyFailsWithoutAnExecDockerWouldRefuse() {
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-3", Map.of()));
        when(lifecycle.probeContainer("c-3")).thenReturn(ContainerLiveness.NOT_RUNNING);
        List<List<String>> looks = ContainerExecStubs.completeEveryExec(docker, "c-3", 1L, "", "");

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE,
                        "floci-network", null, null, NOT_STOPPED));

        assertEquals("The HDFS of EMR cluster j-1 stopped before it was ready", failure.getMessage());
        assertEquals(List.of(), looks);
        // What it last wrote is in Floci's log, as the container goes with its cluster.
        verify(lifecycle).lastLogLines("c-3", 40, Duration.ofSeconds(5));
    }

    @Test
    void aClustersHdfsThatIsNotReadyInTimeFailsToStart() {
        EmrClusterStorage impatient = new EmrClusterStorage(lifecycle, containerBuilder, awsEnv,
                roleCredentials, currentContainer, config, s3, Duration.ZERO,
                System::nanoTime);
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-4", Map.of()));
        when(lifecycle.probeContainer("c-4")).thenReturn(ContainerLiveness.RUNNING);
        ContainerExecStubs.completeEveryExec(docker, "c-4", 1L, "", "");

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> impatient.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE,
                        "floci-network", null, null, NOT_STOPPED));

        assertEquals("The HDFS of EMR cluster j-1 did not start within 0 seconds", failure.getMessage());
        verify(lifecycle).lastLogLines("c-4", 40, Duration.ofSeconds(5));
    }

    @Test
    void aStepWaitingWhileAnotherStartsItsClustersHdfsHasOnlyWhatIsLeftOfTheStartTimeout() throws Exception {
        AtomicLong clock = new AtomicLong();
        long timeout = Duration.ofMinutes(2).toNanos();
        EmrClusterStorage timed = new EmrClusterStorage(lifecycle, containerBuilder, awsEnv,
                roleCredentials, currentContainer, config, s3, Duration.ofMinutes(2),
                clock::get, Runnable::run, Duration.ZERO, null, NO_PAUSE);
        // The first step starts it; the second, which waited for it, finds it running.
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING, ContainerLiveness.RUNNING);
        runningOn(hdfsName, hdfsName);
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-6", Map.of()));
        when(lifecycle.probeContainer("c-6")).thenReturn(ContainerLiveness.RUNNING);
        ContainerExecStubs.completeEveryExec(docker, "c-6", 1L, "", "");
        List<List<String>> secondLooks = ContainerExecStubs.completeEveryExec(docker, hdfsName, 1L, "", "");
        CountDownLatch firstLooks = new CountDownLatch(1);
        AtomicReference<Thread> second = new AtomicReference<>();
        // The first step's look lasts until the second waits for it, and past the timeout.
        onEachExec("c-6", () -> {
            firstLooks.countDown();
            awaitBlocked(second);
            clock.addAndGet(timeout + 1);
        });
        // Each of the second's looks takes a minute, which would leave it time for another from a deadline of its own.
        onEachExec(hdfsName, () -> clock.addAndGet(Duration.ofMinutes(1).toNanos()));
        ExecutorService steps = Executors.newFixedThreadPool(2);
        try {
            Future<SparkJobRunner.Storage> first = steps.submit(
                    () -> timed.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE,
                            "floci-network", null, null, NOT_STOPPED));
            assertTrue(firstLooks.await(10, TimeUnit.SECONDS));
            Future<SparkJobRunner.Storage> waiting = steps.submit(() -> {
                second.set(Thread.currentThread());
                return timed.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, null,
                        NOT_STOPPED);
            });

            assertThrows(ExecutionException.class, () -> first.get(10, TimeUnit.SECONDS));
            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> waiting.get(10, TimeUnit.SECONDS));

            assertEquals("The HDFS of EMR cluster j-1 did not start within 120 seconds",
                    failure.getCause().getMessage());
            assertEquals(1, secondLooks.size());
        } finally {
            steps.shutdownNow();
        }
    }

    @Test
    void aStepWaitingForItsClustersHdfsThroughATeardownStopsAsItsDriverWouldAndStartsItNoMore() {
        AtomicLong clock = new AtomicLong();
        EmrClusterStorage timed = new EmrClusterStorage(lifecycle, containerBuilder, awsEnv,
                roleCredentials, currentContainer, config, s3, Duration.ofMinutes(2),
                clock::get, Runnable::run, Duration.ZERO, null, NO_PAUSE);
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-5", Map.of()));
        when(lifecycle.probeContainer("c-5")).thenReturn(ContainerLiveness.RUNNING);
        ContainerExecStubs.completeEveryExec(docker, "c-5", 1L, "", "");
        // A reset or a shutdown tears it down while it is being looked at; each look takes a minute.
        onEachExec("c-5", () -> {
            timed.stopManagedContainers();
            clock.addAndGet(Duration.ofMinutes(1).toNanos());
        });

        assertThrows(ClusterStorage.Stopped.class,
                () -> timed.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, null,
                        NOT_STOPPED));

        verify(lifecycle, times(1)).createAndStart(any());
        // As it starts, one left from before goes, and the teardown removes it; the step does again, in case it
        // started it after the teardown looked.
        verify(lifecycle, times(3)).removeIfExistsStrict(hdfsName);
        verify(lifecycle, never()).removeIfExists(anyString());
    }

    @Test
    void aStepPastStartingStartsNoHdfsAndRemovesNone() {
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING);

        assertThrows(ClusterStorage.Stopped.class,
                () -> storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, null,
                        () -> true));

        verify(lifecycle, never()).createAndStart(any());
        verify(lifecycle, never()).removeIfExists(anyString());
        verify(lifecycle, never()).removeIfExistsStrict(anyString());
        verify(lifecycle, never()).resolveImageForLaunch(anyString(), any(), any());
    }

    @Test
    void theFirstPullOfItsImageIsNoPartOfTheHdfsStartTimeout() {
        AtomicLong clock = new AtomicLong();
        EmrClusterStorage timed = new EmrClusterStorage(lifecycle, containerBuilder, awsEnv,
                roleCredentials, currentContainer, config, s3, Duration.ofMinutes(2),
                clock::get, Runnable::run, Duration.ZERO, null, NO_PAUSE);
        // The Hive image is not there yet, and its pull takes five minutes.
        when(lifecycle.resolveImageForLaunch(IMAGE, ImagePullPolicy.PREFER_CACHED, null)).thenAnswer(pull -> {
            clock.addAndGet(Duration.ofMinutes(5).toNanos());
            return new LaunchImage(IMAGE, null);
        });
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-4", Map.of()));
        when(lifecycle.probeContainer("c-4")).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.resolveContainerNetworkIp("c-4", hdfsName)).thenReturn("172.18.0.11");
        // Not ready the first time it is looked at, then ready.
        ContainerExecStubs.completeEveryExec(docker, "c-4", List.of(1L, 0L), "", "");

        assertEquals("172.18.0.11", timed.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network",
                null, null,
                NOT_STOPPED).hdfsAddress());
    }

    @Test
    void inANamespaceAnotherClustersHdfsRunsInItsClustersHdfsDoesNotStart() {
        when(containerBuilder.resolveDockerNetwork(Optional.of("host"))).thenReturn(Optional.of("host"));
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        ListContainersCmd running = mock(ListContainersCmd.class, RETURNS_SELF);
        when(docker.listContainersCmd()).thenReturn(running);
        Container other = hdfsContainer("c-other", "j-2");
        ContainerHostConfig hostNetwork = mock(ContainerHostConfig.class);
        when(hostNetwork.getNetworkMode()).thenReturn("host");
        when(other.getHostConfig()).thenReturn(hostNetwork);
        when(running.exec()).thenReturn(List.of(other));

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "host", null, null, NOT_STOPPED));

        // Its daemons, on the ports j-2's hold, would never bind, and j-2's would answer for them.
        assertEquals("The HDFS of EMR cluster j-1 cannot start while that of EMR cluster j-2 runs in the network"
                + " namespace they share", failure.getMessage());
        verify(running).withLabelFilter(argThat((Map<String, String> filter) ->
                "emr-hdfs".equals(filter.get(ContainerStorageHelper.COMPONENT_LABEL))));
        verify(lifecycle, never()).createAndStart(any());
    }

    @Test
    void aStepCancelledWhileItsClustersHdfsStartsStopsAndLeavesItToTheClustersOtherSteps() {
        AtomicBoolean cancelled = new AtomicBoolean();
        AtomicLong clock = new AtomicLong();
        EmrClusterStorage timed = new EmrClusterStorage(lifecycle, containerBuilder, awsEnv,
                roleCredentials, currentContainer, config, s3, Duration.ofMinutes(2),
                clock::get, Runnable::run, Duration.ZERO, null, NO_PAUSE);
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-8", Map.of()));
        when(lifecycle.probeContainer("c-8")).thenReturn(ContainerLiveness.RUNNING);
        ContainerExecStubs.completeEveryExec(docker, "c-8", 1L, "", "");
        // The step is cancelled while its HDFS is looked at; each look takes a minute.
        onEachExec("c-8", () -> {
            cancelled.set(true);
            clock.addAndGet(Duration.ofMinutes(1).toNanos());
        });

        assertThrows(ClusterStorage.Stopped.class,
                () -> timed.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE,
                        "floci-network", null, null, cancelled::get));

        // Only one left from before went, as it started; the one it started is the next step's.
        verify(lifecycle, times(1)).removeIfExistsStrict(hdfsName);
    }

    @Test
    void aClustersHdfsThatStopsWhileItsReadinessIsLookedAtIsStartedAgainOnItsData() {
        // Found running, still running when looked at, then stopped, so Docker refuses the exec.
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.RUNNING, ContainerLiveness.RUNNING,
                ContainerLiveness.NOT_RUNNING);
        runningOn(hdfsName, hdfsName);
        when(docker.execCreateCmd(hdfsName)).thenThrow(new ConflictException("Container is not running"));
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-9", Map.of()));
        when(lifecycle.probeContainer("c-9")).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.resolveContainerNetworkIp("c-9", hdfsName)).thenReturn("172.18.0.10");
        ContainerExecStubs.completeEveryExec(docker, "c-9", 0L, "", "");

        assertEquals("172.18.0.10", storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE,
                "floci-network", null, null, NOT_STOPPED).hdfsAddress());

        verify(lifecycle).createAndStart(any());
    }

    @Test
    void aClustersHdfsWhoseReadinessDockerCannotLookAtWhileItRunsFailsTheStepAndIsLeftAsItIs() {
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.RUNNING);
        runningOn(hdfsName, hdfsName, EmrClusterStorage.primarySpec(false, null, null));
        when(docker.execCreateCmd(hdfsName)).thenThrow(new DockerException("The daemon is busy", 500));

        assertThrows(DockerException.class,
                () -> storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE,
                        "floci-network", null, null, NOT_STOPPED));

        verify(lifecycle, never()).createAndStart(any());
        verify(lifecycle, never()).removeIfExists(anyString());
        verify(lifecycle, never()).removeIfExistsStrict(anyString());
    }

    @Test
    void aClustersHdfsIsTornDownAfterTheDriversThatUseIt() {
        ContainerTeardown drivers = () -> { };

        assertTrue(storage.teardownOrder() > drivers.teardownOrder());
    }

    @Test
    void aClustersStorageGoesWithItsHdfsFirstAsItHoldsTheVolumeOfItsData() {
        SparkJobRunner.Storage volumes = storage.volumes("j-1");
        when(lifecycle.removeVolume(anyString())).thenReturn(true);
        when(lifecycle.removeNetwork(hdfsName)).thenReturn(true);

        assertTrue(storage.remove("j-1"));

        InOrder order = inOrder(lifecycle);
        order.verify(lifecycle).removeIfExistsStrict(hdfsName);
        order.verify(lifecycle).removeNetwork(hdfsName);
        order.verify(lifecycle).removeVolume(hdfsName);
        verify(lifecycle).removeVolume(volumes.home());
        verify(lifecycle).removeVolume(volumes.mnt());
    }

    @Test
    void aClustersStorageThatDockerKeepsAnyOfIsNotGone() {
        when(lifecycle.removeVolume(anyString())).thenReturn(true);
        when(lifecycle.removeNetwork(hdfsName)).thenReturn(true);
        when(lifecycle.removeVolume(hdfsName)).thenReturn(false);

        assertFalse(storage.remove("j-1"));

        // Nor is one whose network Docker keeps.
        when(lifecycle.removeVolume(hdfsName)).thenReturn(true);
        when(lifecycle.removeNetwork(hdfsName)).thenReturn(false);

        assertFalse(storage.remove("j-1"));
    }

    @Test
    void aClustersStorageWhoseHdfsDockerKeepsIsNotGoneAndItsHdfsStaysKnown() {
        when(lifecycle.removeVolume(anyString())).thenReturn(true);
        when(lifecycle.removeNetwork(hdfsName)).thenReturn(true);
        doThrow(new IllegalStateException("Failed to remove stale container " + hdfsName)).doNothing()
                .when(lifecycle).removeIfExistsStrict(hdfsName);
        // Known from a step's start.
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.resolveContainerNetworkIp(hdfsName, hdfsName)).thenReturn("172.18.0.9");
        runningOn(hdfsName, hdfsName, EmrClusterStorage.primarySpec(false, null, null));
        ContainerExecStubs.completeEveryExec(docker, hdfsName, 0L, "", "");
        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, null, NOT_STOPPED);

        assertFalse(storage.remove("j-1"));
        // The next reset or shutdown removes it.
        storage.stopManagedContainers();

        verify(lifecycle, times(2)).removeIfExistsStrict(hdfsName);
    }

    @Test
    void withNoNetworkItsStepsRunWithoutAnHdfs() {
        when(containerBuilder.resolveDockerNetwork(Optional.of("none"))).thenReturn(Optional.of("none"));

        SparkJobRunner.Storage storageOnly = storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "none",
                null, null,
                NOT_STOPPED);

        // Docker joins a container placed there to no network, the HDFS's included.
        assertEquals(storage.volumes("j-1"), storageOnly);
        verify(lifecycle, never()).resolveImageForLaunch(anyString(), any(), any());
        verify(lifecycle, never()).createAndStart(any());
    }

    @Test
    void anHdfsLeftInAnotherContainersNamespaceStartsAgainInTheStepsOne() {
        when(containerBuilder.resolveDockerNetwork(Optional.of("container:b"))).thenReturn(Optional.of("container:b"));
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.RUNNING);
        runningOn(hdfsName, "container:a");
        containerIdOf("a", "1111");
        containerIdOf("b", "2222");
        ContainerExecStubs.completeEveryExec(docker, hdfsName, 0L, "", "");
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-1", Map.of()));
        when(lifecycle.probeContainer("c-1")).thenReturn(ContainerLiveness.RUNNING);
        ContainerExecStubs.completeEveryExec(docker, "c-1", 0L, "", "");

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "container:b", null, null, NOT_STOPPED);

        verify(lifecycle).createAndStart(any());
        verify(spec).withDockerNetwork(Optional.of("container:b"));
    }

    @Test
    void anHdfsInTheSameContainersNamespaceByItsIdIsUsedAsItIs() {
        // Docker records the namespace's container by its id; the steps name it.
        when(containerBuilder.resolveDockerNetwork(Optional.of("container:floci")))
                .thenReturn(Optional.of("container:floci"));
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.RUNNING);
        runningOn(hdfsName, "container:3333", EmrClusterStorage.primarySpec(true, null, null));
        containerIdOf("floci", "3333");
        containerIdOf("3333", "3333");
        ContainerExecStubs.completeEveryExec(docker, hdfsName, 0L, "", "");

        assertEquals("127.0.0.1", storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "container:floci",
                null, null,
                NOT_STOPPED).hdfsAddress());

        verify(lifecycle, never()).createAndStart(any());
    }

    @Test
    void anotherClustersHdfsInAnotherNamespaceDoesNotKeepOneFromStarting() {
        when(containerBuilder.resolveDockerNetwork(Optional.of("container:b"))).thenReturn(Optional.of("container:b"));
        containerIdOf("b", "2222");
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        ListContainersCmd running = mock(ListContainersCmd.class, RETURNS_SELF);
        when(docker.listContainersCmd()).thenReturn(running);
        Container onHost = hdfsContainer("c-other", "j-2");
        ContainerHostConfig hostNetwork = mock(ContainerHostConfig.class);
        when(hostNetwork.getNetworkMode()).thenReturn("host");
        when(onHost.getHostConfig()).thenReturn(hostNetwork);
        when(running.exec()).thenReturn(List.of(onHost));
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-1", Map.of()));
        when(lifecycle.probeContainer("c-1")).thenReturn(ContainerLiveness.RUNNING);
        ContainerExecStubs.completeEveryExec(docker, "c-1", 0L, "", "");

        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "container:b", null, null, NOT_STOPPED);

        verify(lifecycle).createAndStart(any());
    }

    @Test
    void aResetOrAShutdownRemovesTheHdfsItFoundRunningAndKeepsTheVolumeOfItsData() {
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.resolveContainerNetworkIp(hdfsName, hdfsName)).thenReturn("172.18.0.9");
        runningOn(hdfsName, hdfsName, EmrClusterStorage.primarySpec(false, null, null));
        ContainerExecStubs.completeEveryExec(docker, hdfsName, 0L, "", "");
        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, null, NOT_STOPPED);

        storage.stopManagedContainers();
        storage.stopManagedContainers();

        verify(lifecycle).removeIfExistsStrict(hdfsName);
        verify(lifecycle, never()).removeVolume(anyString());
        verify(lifecycle, never()).removeNetwork(anyString());
    }

    @Test
    void anHdfsDockerKeptThroughATeardownIsRemovedByTheNext() {
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.resolveContainerNetworkIp(hdfsName, hdfsName)).thenReturn("172.18.0.9");
        runningOn(hdfsName, hdfsName, EmrClusterStorage.primarySpec(false, null, null));
        ContainerExecStubs.completeEveryExec(docker, hdfsName, 0L, "", "");
        storage.hdfs("j-1", "123456789012", "us-east-1", HOST, IMAGE, "floci-network", null, null, NOT_STOPPED);
        doThrow(new IllegalStateException("Failed to remove container " + hdfsName)).doNothing()
                .when(lifecycle).removeIfExistsStrict(hdfsName);

        storage.stopManagedContainers();
        storage.stopManagedContainers();
        storage.stopManagedContainers();

        // Refused the first time, so still known; removed the second; not asked for again the third.
        verify(lifecycle, times(2)).removeIfExistsStrict(hdfsName);
    }

    @Test
    void aResetOrAShutdownAsksDockerNothingWhenNoClustersHdfsRuns() {
        storage.stopManagedContainers();

        verify(lifecycle, never()).getDockerClient();
        verify(lifecycle, never()).removeIfExistsStrict(anyString());
    }

    @Test
    void theHdfsOfClustersThatAreGoneOrHaveEndedGoesWithTheirStorage() {
        ListContainersCmd list = mock(ListContainersCmd.class, RETURNS_SELF);
        when(docker.listContainersCmd()).thenReturn(list);
        Container kept = hdfsContainer("c-kept", "j-up");
        Container gone = hdfsContainer("c-gone", "j-ended");
        when(list.exec()).thenReturn(List.of(kept, gone));
        ListNetworksCmd networks = mock(ListNetworksCmd.class, RETURNS_SELF);
        when(docker.listNetworksCmd()).thenReturn(networks);
        Network keptNetwork = hdfsNetwork("emr-j-up-hdfs", "j-up");
        Network goneNetwork = hdfsNetwork("emr-j-ended-hdfs", "j-ended");
        when(networks.exec()).thenReturn(List.of(keptNetwork, goneNetwork));
        ListVolumesCmd volumes = mock(ListVolumesCmd.class, RETURNS_SELF);
        when(docker.listVolumesCmd()).thenReturn(volumes);
        when(volumes.exec()).thenReturn(mock(ListVolumesResponse.class));

        storage.removeAllBut(Set.of("j-up"));

        verify(list).withLabelFilter(argThat((Map<String, String> filter) ->
                "emr-hdfs".equals(filter.get(ContainerStorageHelper.COMPONENT_LABEL))));
        verify(lifecycle).removeIfExistsStrict(ContainerStorageHelper.dockerName(config, "emr-j-ended-hdfs"));
        verify(lifecycle, never()).removeIfExists(anyString());
        verify(networks).withFilter(eq("label"), argThat((List<String> filter) ->
                filter.contains(ContainerStorageHelper.COMPONENT_LABEL + "=emr-hdfs")));
        verify(lifecycle).removeNetwork("emr-j-ended-hdfs");
        verify(lifecycle, never()).removeNetwork("emr-j-up-hdfs");
        // The one kept, which an earlier process left, goes with the next reset or shutdown.
        storage.stopManagedContainers();
        verify(lifecycle).removeIfExistsStrict(ContainerStorageHelper.dockerName(config, "emr-j-up-hdfs"));
    }

    @Test
    void anEndedClustersHdfsDockerKeepsThroughTheSweepIsRemovedByTheNextTeardown() {
        String ended = ContainerStorageHelper.dockerName(config, "emr-j-ended-hdfs");
        ListContainersCmd list = mock(ListContainersCmd.class, RETURNS_SELF);
        when(docker.listContainersCmd()).thenReturn(list);
        Container gone = hdfsContainer("c-gone", "j-ended");
        when(list.exec()).thenReturn(List.of(gone));
        ListNetworksCmd networks = mock(ListNetworksCmd.class, RETURNS_SELF);
        when(docker.listNetworksCmd()).thenReturn(networks);
        when(networks.exec()).thenReturn(List.of());
        ListVolumesCmd volumes = mock(ListVolumesCmd.class, RETURNS_SELF);
        when(docker.listVolumesCmd()).thenReturn(volumes);
        when(volumes.exec()).thenReturn(mock(ListVolumesResponse.class));
        doThrow(new IllegalStateException("Failed to remove stale container " + ended)).doNothing()
                .when(lifecycle).removeIfExistsStrict(ended);

        storage.removeAllBut(Set.of());
        storage.stopManagedContainers();
        storage.stopManagedContainers();

        // Refused in the sweep, so still known; removed by the next teardown; not asked for again after.
        verify(lifecycle, times(2)).removeIfExistsStrict(ended);
    }

    @Test
    void theSweepHasFlocisContainerLeaveTheNetworksItRemoves() {
        when(currentContainer.resolveContainerId()).thenReturn(Optional.of("floci-container"));
        ListContainersCmd list = mock(ListContainersCmd.class, RETURNS_SELF);
        when(docker.listContainersCmd()).thenReturn(list);
        when(list.exec()).thenReturn(List.of());
        ListNetworksCmd networks = mock(ListNetworksCmd.class, RETURNS_SELF);
        when(docker.listNetworksCmd()).thenReturn(networks);
        Network keptNetwork = hdfsNetwork("emr-j-up-hdfs", "j-up");
        Network goneNetwork = hdfsNetwork("emr-j-ended-hdfs", "j-ended");
        when(networks.exec()).thenReturn(List.of(keptNetwork, goneNetwork));
        ListVolumesCmd volumes = mock(ListVolumesCmd.class, RETURNS_SELF);
        when(docker.listVolumesCmd()).thenReturn(volumes);
        when(volumes.exec()).thenReturn(mock(ListVolumesResponse.class));

        storage.removeAllBut(Set.of("j-up"));

        // An earlier Floci's container, this one after a restart, joined it, and Docker removes no network in use.
        InOrder order = inOrder(lifecycle);
        order.verify(lifecycle).disconnectFromNetwork("floci-container", "emr-j-ended-hdfs");
        order.verify(lifecycle).removeNetwork("emr-j-ended-hdfs");
        verify(lifecycle, never()).disconnectFromNetwork("floci-container", "emr-j-up-hdfs");
    }

    // The primary node's container logs, by their path under the NodeManager's folder, as it lists and gives them. What
    // it is asked to list.
    private List<List<String>> nodeLogs(Map<String, String> logs) throws IOException {
        return nodeLogs(hdfsName, logs);
    }

    private List<List<String>> nodeLogs(String node, Map<String, String> logs) throws IOException {
        StringBuilder listing = new StringBuilder();
        for (Map.Entry<String, String> log : logs.entrySet()) {
            listing.append(log.getValue().length()).append(' ').append(log.getKey()).append('\n');
            byte[] archive = tar(Map.of(log.getKey().substring(log.getKey().lastIndexOf('/') + 1), log.getValue()));
            CopyArchiveFromContainerCmd copy = mock(CopyArchiveFromContainerCmd.class);
            when(copy.exec()).thenAnswer(reading -> new ByteArrayInputStream(archive));
            when(docker.copyArchiveFromContainerCmd(node, "/mnt/yarn/logs/" + log.getKey())).thenReturn(copy);
        }
        return ContainerExecStubs.completeEveryExec(docker, node, 0L, listing.toString(), "");
    }

    // The primary node starts and answers ready, and so does each node named.
    private void nodesStart(String... names) {
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        when(lifecycle.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo("c-1", Map.of()));
        when(lifecycle.probeContainer("c-1")).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.resolveContainerNetworkIp("c-1", hdfsName)).thenReturn("172.18.0.5");
        ContainerExecStubs.completeEveryExec(docker, "c-1", 0L, "", "");
        for (String name : names) {
            when(lifecycle.probeContainer(name)).thenReturn(ContainerLiveness.RUNNING);
            ContainerExecStubs.completeEveryExec(docker, name, 0L, "", "");
        }
    }

    private void runningNodes(Container... nodes) {
        ListContainersCmd list = mock(ListContainersCmd.class, RETURNS_SELF);
        when(docker.listContainersCmd()).thenReturn(list);
        when(list.exec()).thenReturn(List.of(nodes));
    }

    // A node of a cluster whose YARN is TWO_NODES's but for its nodes, as Docker lists it.
    private static Container node(String name, String state, String image, String host, boolean core) {
        return node(name, state, image, host, core,
                EmrClusterStorage.nodeSpec(TWO_NODES, core, core ? TWO_NODES.hbase() : null));
    }

    // A node that runs what spec says (EmrClusterStorage.NODE_SPEC_LABEL).
    private static Container node(String name, String state, String image, String host, boolean core, String spec) {
        Container container = mock(Container.class);
        when(container.getNames()).thenReturn(new String[]{"/" + name});
        when(container.getState()).thenReturn(state);
        when(container.getImageId()).thenReturn(image);
        when(container.getLabels()).thenReturn(Map.of("io.floci.emr.node-host", host, "io.floci.emr.node-core",
                String.valueOf(core), EmrClusterStorage.NODE_SPEC_LABEL, spec));
        // On its cluster's network and on the one its steps run on.
        ContainerNetworkSettings networks = mock(ContainerNetworkSettings.class);
        when(networks.getNetworks()).thenReturn(Map.of("floci-network", new ContainerNetwork()));
        when(container.getNetworkSettings()).thenReturn(networks);
        return container;
    }

    // The volumes of cluster j-1's nodes Docker lists, whatever their containers.
    private void nodeVolumes(InspectVolumeResponse... volumes) {
        ListVolumesCmd list = mock(ListVolumesCmd.class, RETURNS_SELF);
        when(docker.listVolumesCmd()).thenReturn(list);
        ListVolumesResponse response = mock(ListVolumesResponse.class);
        when(response.getVolumes()).thenReturn(List.of(volumes));
        when(list.exec()).thenReturn(response);
    }

    private static InspectVolumeResponse nodeVolume(String name, String host, boolean core) {
        InspectVolumeResponse volume = mock(InspectVolumeResponse.class);
        when(volume.getName()).thenReturn(name);
        when(volume.getLabels()).thenReturn(Map.of(ContainerStorageHelper.RESOURCE_ID_LABEL, "j-1",
                "io.floci.emr.node-host", host, "io.floci.emr.node-core", String.valueOf(core)));
        return volume;
    }

    // What a Trino container named trinoName meets beside a primary node that starts as c-6: its image, the query
    // it runs once its coordinator schedules on itself, failing first, its session, and the removals, in order.
    private TrinoStubs trinoStarts(String trinoName) {
        return engineStarts(trinoName, "trinodb/trino:446");
    }

    // The same for a query engine's container named so, from image.
    private TrinoStubs engineStarts(String trinoName, String image) {
        // Trino's container, which runs a query once its coordinator schedules on itself.
        ContainerBuilder.Builder trinoSpec = besidePrimary(image, "sha256:trino");
        when(lifecycle.probeContainer(trinoName)).thenReturn(ContainerLiveness.RUNNING);
        List<List<String>> asked = ContainerExecStubs.completeEveryExec(docker, trinoName, List.of(1L, 0L), "\"1\"",
                "");
        // Its own session for the cluster's instance profile's role, as the metastore has.
        Optional<SessionCreds> trinoSession = Optional.of(new SessionCreds("ASIATRINO", "s", "t"));
        when(roleCredentials.forRole("arn:aws:iam::123456789012:role/r", "123456789012", hdfsName))
                .thenReturn(Optional.of(new SessionCreds("ASIAMETASTORE", "s", "t")));
        when(roleCredentials.forRole("arn:aws:iam::123456789012:role/r", "123456789012", trinoName))
                .thenReturn(trinoSession);
        when(awsEnv.flociEndpoint(false)).thenReturn("http://host.docker.internal:4566");
        when(awsEnv.sdkBaselineEnv(anyString(), any(), anyString(), any(), anyString())).thenReturn(List.of());
        when(awsEnv.sdkBaselineEnv("us-east-1", Optional.empty(), "http://host.docker.internal:4566", trinoSession,
                "123456789012")).thenReturn(List.of("AWS_ACCESS_KEY_ID=ASIATRINO"));
        List<String> removed = new ArrayList<>();
        doAnswer(removing -> removed.add(removing.getArgument(0))).when(lifecycle).removeIfExistsStrict(anyString());
        return new TrinoStubs(trinoSpec, asked, removed);
    }

    private record TrinoStubs(ContainerBuilder.Builder spec, List<List<String>> asked, List<String> removed) {
    }

    // A primary node with Hue that starts as c-6, then is found running by the cluster's next step, as hdfsName, the
    // container c6c6c6.
    private void primaryFoundRunningAtTheNextStep() {
        hueBesidePrimary();
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING, ContainerLiveness.RUNNING);
        when(lifecycle.resolveContainerNetworkIp(anyString(), eq(hdfsName))).thenReturn("172.18.0.7");
        runningOn(hdfsName, hdfsName);
        when(docker.inspectContainerCmd(hdfsName).exec().getId()).thenReturn("c6c6c6");
        ContainerExecStubs.completeEveryExec(docker, hdfsName, 0L, "", "");
    }

    // What a Hue beside a primary node that starts as c-6 meets (besidePrimary), with Floci at http://floci:4566 on
    // the steps' network, which the node joins, and IAM holding no role for it unless a test says so. The spec of its
    // container.
    private ContainerBuilder.Builder hueBesidePrimary() {
        when(awsEnv.flociEndpoint()).thenReturn("http://floci:4566");
        when(awsEnv.fallbackCredentials("123456789012")).thenReturn(ACCOUNT_CREDENTIALS);
        return besidePrimary("gethue/hue:4.11.0", "sha256:hue");
    }

    // What a JupyterHub beside a primary node that starts as c-6 meets (besidePrimary), its image the Jupyter
    // project's, from which Floci's is sha256:jupyterhub. The spec of its container.
    private ContainerBuilder.Builder jupyterHubBesidePrimary() {
        when(awsEnv.flociEndpoint()).thenReturn("http://floci:4566");
        when(awsEnv.fallbackCredentials("123456789012")).thenReturn(ACCOUNT_CREDENTIALS);
        ContainerBuilder.Builder beside = besidePrimary("jupyter/scipy-notebook:hub-1.5.0", "sha256:scipy");
        when(containerBuilder.newContainer("sha256:jupyterhub")).thenReturn(beside);
        InspectImageCmd scipy = mock(InspectImageCmd.class, RETURNS_DEEP_STUBS);
        when(scipy.exec().getConfig().getUser()).thenReturn("1000");
        when(docker.inspectImageCmd("sha256:scipy")).thenReturn(scipy);
        return beside;
    }

    // Floci's JupyterHub image not made yet: the container its install runs in, install-1, ends well, and its commit is
    // sha256:jupyterhub. The command that container is made from.
    @SuppressWarnings("unchecked")
    private CreateContainerCmd jupyterHubImageMissing() {
        InspectImageCmd missing = mock(InspectImageCmd.class);
        when(missing.exec()).thenThrow(new NotFoundException("No such image"));
        when(docker.inspectImageCmd(jupyterHubRepository + ":" + JUPYTERHUB_TAG)).thenReturn(missing);
        CreateContainerCmd install = mock(CreateContainerCmd.class, RETURNS_SELF);
        when(docker.createContainerCmd("sha256:scipy")).thenReturn(install);
        doAnswer(running -> {
            running.<Consumer<String>>getArgument(3).accept("install-1");
            running.<Consumer<String>>getArgument(4).accept("install-1");
            return null;
        }).when(lifecycle).runHelper(same(install), anyString(), any(), any(), any());
        when(lifecycle.commit(eq("install-1"), anyString(), anyString(), anyString(), any()))
                .thenReturn("sha256:jupyterhub");
        return install;
    }

    // What a container beside a primary node that starts as c-6 meets: the node, its network the namespace of the
    // container c6c6c6, and its own image, pulled as the HDFS's is, as imageId. The spec of the container it makes.
    private ContainerBuilder.Builder besidePrimary(String image, String imageId) {
        when(lifecycle.probeContainer(hdfsName)).thenReturn(ContainerLiveness.NOT_RUNNING);
        when(lifecycle.probeContainer("c-6")).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.resolveContainerNetworkIp("c-6", hdfsName)).thenReturn("172.18.0.7");
        ContainerExecStubs.completeEveryExec(docker, "c-6", 0L, "", "");
        InspectContainerCmd primary = mock(InspectContainerCmd.class, RETURNS_DEEP_STUBS);
        when(primary.exec().getId()).thenReturn("c6c6c6");
        when(docker.inspectContainerCmd("c-6")).thenReturn(primary);
        ContainerBuilder.Builder beside = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.resolveImage(image)).thenReturn(image);
        when(lifecycle.resolveImageForLaunch(image, ImagePullPolicy.PREFER_CACHED, null))
                .thenReturn(new LaunchImage(imageId, null));
        when(containerBuilder.newContainer(imageId)).thenReturn(beside);
        when(beside.build()).thenReturn(new ContainerSpec(imageId));
        return beside;
    }

    // Whether config is the coordinator's configuration, running the queries too or not, with a shared secret Floci
    // made.
    private static boolean coordinatorConfig(boolean includesItself, String config) {
        return withSecret(EmrQueryEngine.properties(EmrTrino.ENGINE.config(Map.of(), !includesItself, "SECRET")),
                config);
    }

    // Whether actual is expected with a secret Floci made, 32 random bytes in Base64, where it says SECRET.
    private static boolean withSecret(String expected, String actual) {
        return Pattern.matches(Pattern.quote(expected).replace("SECRET", "\\E[A-Za-z0-9+/]{43}=\\Q"), actual);
    }

    // The shared secret a Trino configuration gives its node.
    private static String secretIn(String config) {
        return config.substring(config.indexOf(EmrTrino.SHARED_SECRET + "=") + EmrTrino.SHARED_SECRET.length() + 1)
                .split("\n")[0];
    }

    private static Container nodeOf(String clusterId, String name) {
        Container container = mock(Container.class);
        when(container.getNames()).thenReturn(new String[]{"/" + name});
        when(container.getLabels()).thenReturn(Map.of(ContainerStorageHelper.RESOURCE_ID_LABEL, clusterId));
        return container;
    }

    private EmrClusterStorage queuingDecommissions(List<Runnable> queued) {
        return queuingDecommissions(queued, Duration.ZERO);
    }

    // Its decommissioning queued on {@code queued}, each round {@code poll} after the one before.
    private EmrClusterStorage queuingDecommissions(List<Runnable> queued, Duration poll) {
        return new EmrClusterStorage(lifecycle, containerBuilder, awsEnv, roleCredentials, currentContainer, config, s3,
                Duration.ofSeconds(120), System::nanoTime, queued::add, poll);
    }

    // The files of a tar archive, by their paths in it.
    private static Map<String, byte[]> untar(byte[] archive) throws IOException {
        Map<String, byte[]> files = new LinkedHashMap<>();
        try (TarArchiveInputStream entries = new TarArchiveInputStream(new ByteArrayInputStream(archive))) {
            for (TarArchiveEntry entry = entries.getNextEntry(); entry != null; entry = entries.getNextEntry()) {
                files.put(entry.getName(), entries.readAllBytes());
            }
        }
        return files;
    }

    // The files, by their paths in the archive, as Docker archives a folder.
    private static byte[] tar(Map<String, String> files) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (TarArchiveOutputStream out = new TarArchiveOutputStream(bytes)) {
            for (Map.Entry<String, String> file : files.entrySet()) {
                byte[] content = file.getValue().getBytes(UTF_8);
                TarArchiveEntry entry = new TarArchiveEntry(file.getKey());
                entry.setSize(content.length);
                out.putArchiveEntry(entry);
                out.write(content);
                out.closeArchiveEntry();
            }
        }
        return bytes.toByteArray();
    }

    // The container name runs with networkMode as its network mode, of the image the steps run in, as Docker inspects
    // it, with the labels this test last created a container of that name with: none where it created none, as for
    // one an earlier Floci left.
    private void runningOn(String name, String networkMode) {
        runningOn(name, networkMode, () -> createdLabels(name));
    }

    // The same, an earlier Floci's container that runs what spec says (EmrClusterStorage.NODE_SPEC_LABEL).
    private void runningOn(String name, String networkMode, String spec) {
        runningOn(name, networkMode, () -> Map.of(EmrClusterStorage.NODE_SPEC_LABEL, spec));
    }

    private void runningOn(String name, String networkMode, Supplier<Map<String, String>> labels) {
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        InspectContainerResponse response = mock(InspectContainerResponse.class);
        when(docker.inspectContainerCmd(name)).thenReturn(inspect);
        when(inspect.exec()).thenReturn(response);
        when(response.getHostConfig()).thenReturn(HostConfig.newHostConfig().withNetworkMode(networkMode));
        when(response.getImageId()).thenReturn(IMAGE);
        NetworkSettings networks = mock(NetworkSettings.class);
        when(networks.getNetworks()).thenReturn(Map.of(networkMode, new ContainerNetwork(), "floci-network",
                new ContainerNetwork()));
        when(response.getNetworkSettings()).thenReturn(networks);
        ContainerConfig created = mock(ContainerConfig.class);
        when(created.getLabels()).thenAnswer(asked -> labels.get());
        when(response.getConfig()).thenReturn(created);
    }

    // The labels this test last gave a container named so, through spec, null where it gave it none.
    private Map<String, String> createdLabels(String name) {
        Map<String, String> labels = null;
        String named = null;
        for (Invocation invocation : mockingDetails(spec).getInvocations()) {
            switch (invocation.getMethod().getName()) {
                case "withName" -> {
                    named = invocation.getArgument(0);
                    if (name.equals(named)) {
                        labels = new LinkedHashMap<>();
                    }
                }
                case "withLabel" -> {
                    if (name.equals(named)) {
                        labels.put(invocation.getArgument(0), invocation.getArgument(1));
                    }
                }
                case "withLabels" -> {
                    if (name.equals(named)) {
                        labels.putAll(invocation.getArgument(0));
                    }
                }
                default -> {
                }
            }
        }
        return labels;
    }

    // Docker inspects the container nameOrId as the one of id.
    private void containerIdOf(String nameOrId, String id) {
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        InspectContainerResponse response = mock(InspectContainerResponse.class);
        when(docker.inspectContainerCmd(nameOrId)).thenReturn(inspect);
        when(inspect.exec()).thenReturn(response);
        when(response.getId()).thenReturn(id);
    }

    // Runs hook as each exec into containerId is made, which then answers as its stubs say.
    private void onEachExec(String containerId, Runnable hook) {
        ExecCreateCmd stubbed = docker.execCreateCmd(containerId);
        when(docker.execCreateCmd(containerId)).thenAnswer(invocation -> {
            hook.run();
            return stubbed;
        });
    }

    // Waits until the thread of thread waits for a lock another holds, or has ended, or a second has passed.
    private static void awaitBlockedOrDone(AtomicReference<Thread> thread) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
        while (System.nanoTime() < deadline) {
            Thread waiting = thread.get();
            if (waiting != null && (waiting.getState() == Thread.State.BLOCKED
                    || waiting.getState() == Thread.State.TERMINATED || waiting.getState() == Thread.State.WAITING)) {
                return;
            }
            Thread.onSpinWait();
        }
    }

    // Waits until the thread of thread waits for a lock another holds.
    private static void awaitBlocked(AtomicReference<Thread> thread) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (thread.get() == null || thread.get().getState() != Thread.State.BLOCKED) {
            if (System.nanoTime() > deadline) {
                throw new IllegalStateException("The second step never waited for the first");
            }
            Thread.onSpinWait();
        }
    }

    @Test
    void aSweepThatDockerRefusesTheNetworksOfStillRemovesTheVolumes() {
        ListContainersCmd list = mock(ListContainersCmd.class, RETURNS_SELF);
        when(docker.listContainersCmd()).thenReturn(list);
        when(list.exec()).thenReturn(List.of());
        ListNetworksCmd networks = mock(ListNetworksCmd.class, RETURNS_SELF);
        when(docker.listNetworksCmd()).thenReturn(networks);
        when(networks.exec()).thenThrow(new DockerException("The daemon is busy", 500));
        ListVolumesCmd volumes = mock(ListVolumesCmd.class, RETURNS_SELF);
        when(docker.listVolumesCmd()).thenReturn(volumes);
        ListVolumesResponse response = mock(ListVolumesResponse.class);
        InspectVolumeResponse ended = mock(InspectVolumeResponse.class);
        when(ended.getName()).thenReturn("emr-j-ended-mnt");
        when(ended.getLabels()).thenReturn(Map.of(ContainerStorageHelper.RESOURCE_ID_LABEL, "j-ended"));
        when(response.getVolumes()).thenReturn(List.of(ended));
        when(volumes.exec()).thenReturn(response);

        storage.removeAllBut(Set.of("j-up"));

        verify(lifecycle).removeVolume("emr-j-ended-mnt");
    }

    private static Network hdfsNetwork(String name, String clusterId) {
        Network network = mock(Network.class);
        when(network.getName()).thenReturn(name);
        when(network.getLabels()).thenReturn(Map.of(ContainerStorageHelper.RESOURCE_ID_LABEL, clusterId));
        return network;
    }

    private static Container hdfsContainer(String id, String clusterId) {
        Container container = mock(Container.class);
        when(container.getId()).thenReturn(id);
        when(container.getLabels()).thenReturn(Map.of(ContainerStorageHelper.RESOURCE_ID_LABEL, clusterId));
        return container;
    }
}
