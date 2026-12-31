package io.floci.aws.services.lambda.launcher;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.CopyArchiveFromContainerCmd;
import com.github.dockerjava.api.command.CopyArchiveToContainerCmd;
import com.github.dockerjava.api.command.ExecCreateCmd;
import com.github.dockerjava.api.command.ExecCreateCmdResponse;
import com.github.dockerjava.api.command.ExecStartCmd;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.InspectExecCmd;
import com.github.dockerjava.api.command.InspectExecResponse;
import com.github.dockerjava.api.command.ListContainersCmd;
import com.github.dockerjava.api.command.WaitContainerCmd;
import com.github.dockerjava.api.exception.DockerException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.AccessMode;
import com.github.dockerjava.api.model.ContainerConfig;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.Mount;
import com.github.dockerjava.api.model.MountType;
import com.github.dockerjava.api.model.StreamType;
import com.github.dockerjava.api.model.VersionComponent;
import com.github.dockerjava.transport.DockerHttpClient;
import com.google.common.net.UrlEscapers;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerEngineDetector;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.core.common.docker.DockerExitEvents;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsContainerLogSink;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.common.container.LaunchedContainerAwsEnv;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.services.efs.EfsService;
import io.floci.aws.services.efs.model.AccessPointDescription;
import io.floci.aws.services.efs.model.CreationInfo;
import io.floci.aws.services.efs.model.PosixUser;
import io.floci.aws.services.efs.model.RootDirectory;
import io.floci.aws.services.iam.model.SessionCreds;
import io.floci.aws.services.lambda.LambdaLayerFixtures;
import io.floci.aws.services.lambda.LambdaLayerService;
import io.floci.aws.services.lambda.model.LambdaFileSystemConfig;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.lambda.model.LambdaLayerVersion;
import io.floci.aws.services.lambda.runtime.RuntimeApiServer;
import io.floci.aws.services.lambda.runtime.RuntimeApiServerFactory;
import io.floci.aws.services.lambda.runtime.TelemetrySource;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.docker.DockerHostResolver;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static io.floci.aws.testing.DockerDaemonVersionFixtures.stubDaemonVersion;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.longThat;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class ContainerLauncherTest {

    @Mock ContainerLifecycleManager lifecycleManager;
    @Mock ContainerLogStreamer logStreamer;
    @Mock ImageResolver imageResolver;
    @Mock RuntimeApiServerFactory runtimeApiServerFactory;
    @Mock DockerHostResolver dockerHostResolver;
    @Mock EmulatorConfig config;
    @Mock EcrRegistryManager ecrRegistryManager;
    @Mock EmbeddedDnsServer embeddedDnsServer;
    @Mock RuntimeApiServer runtimeApiServer;
    @Mock DockerClient dockerClient;
    @Mock DockerClient streamingDockerClient;
    @Mock DockerHttpClient dockerHttp;
    @Mock LambdaExecutionRoleCredentials executionRoleCredentials;
    @Mock LambdaLayerService layerService;
    @Mock Ec2Service ec2Service;
    @Mock EfsService efsService;

    @TempDir
    Path tempDir;

    ContainerLauncher launcher;
    RegionResolver regionResolver = new RegionResolver("us-east-1", "000000000000");
    /** Collects remote paths passed to withRemotePath across all copy mocks. */
    final List<String> capturedRemotePaths = new ArrayList<>();
    String capturedRuntimeBootstrap;
    final Map<String, String> capturedLayerFiles = new LinkedHashMap<>();

    @BeforeEach
    void setUp() throws Exception {
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.LambdaServiceConfig lambda = mock(EmulatorConfig.LambdaServiceConfig.class);
        EmulatorConfig.DockerConfig docker = mock(EmulatorConfig.DockerConfig.class);
        EmulatorConfig.StorageConfig storage = mock(EmulatorConfig.StorageConfig.class);
        EmulatorConfig.EfsSharingConfig efs = mock(EmulatorConfig.EfsSharingConfig.class);

        when(config.services()).thenReturn(services);
        when(services.lambda()).thenReturn(lambda);
        lenient().when(lambda.reconcileContainersOnStartup()).thenReturn(true);
        when(lambda.dockerNetwork()).thenReturn(Optional.empty());
        lenient().when(lambda.extraHosts()).thenReturn(Optional.empty());
        lenient().when(lambda.awsConfigPath()).thenReturn(Optional.empty());
        // The hot-reload directories the tests below mount, checked again at every launch.
        EmulatorConfig.LambdaServiceConfig.HotReload hotReload = mock(EmulatorConfig.LambdaServiceConfig.HotReload.class);
        lenient().when(lambda.hotReload()).thenReturn(hotReload);
        lenient().when(hotReload.enabled()).thenReturn(true);
        lenient().when(hotReload.allowedPaths()).thenReturn(Optional.of(List.of("/home/ci/code", tempDir.toString())));
        when(config.docker()).thenReturn(docker);
        when(docker.logMaxSize()).thenReturn("10m");
        when(docker.logMaxFile()).thenReturn("3");
        lenient().when(config.baseUrl()).thenReturn("http://localhost:4566");
        lenient().when(config.port()).thenReturn(4566);
        lenient().when(config.tls()).thenReturn(mock(EmulatorConfig.TlsConfig.class));
        lenient().when(config.defaultRegion()).thenReturn("us-east-1");
        lenient().when(config.defaultAccountId()).thenReturn("000000000000");
        lenient().when(config.hostname()).thenReturn(Optional.empty());
        // The large-code path resolves a code-volume completion marker under the storage persistent path.
        lenient().when(config.storage()).thenReturn(storage);
        lenient().when(storage.persistentPath()).thenReturn(tempDir.toString());
        lenient().when(storage.efs()).thenReturn(efs);
        lenient().when(efs.ownerUid()).thenReturn(OptionalInt.empty());
        lenient().when(efs.ownerGid()).thenReturn(OptionalInt.empty());
        lenient().when(efs.rootPermissions()).thenReturn(Optional.empty());
        lenient().when(efs.initImage()).thenReturn("busybox:stable");
        lenient().when(efs.mountUser()).thenReturn(Optional.empty());
        lenient().when(efs.mountGroupAdd()).thenReturn(OptionalInt.empty());

        lenient().when(runtimeApiServer.awaitStopped(anyLong())).thenReturn(true);
        when(embeddedDnsServer.getServerIp()).thenReturn(Optional.empty());
        // Default: pass images through unchanged, matching the real EcrRegistryManager's
        // behavior for non-ECR-shaped images. Individual ECR-rewrite tests override this.
        lenient().when(ecrRegistryManager.rewriteImageUri(any()))
                .thenAnswer(inv -> inv.getArgument(0));

        launcher = newLauncher(imageResolver);

        when(runtimeApiServerFactory.create()).thenReturn(runtimeApiServer);
        when(runtimeApiServer.getPort()).thenReturn(9000);
        lenient().when(runtimeApiServer.stop()).thenReturn(CompletableFuture.completedFuture(null));
        // stop() quiesces then close()s; the unregister assertions below run past that call.
        lenient().when(runtimeApiServer.close()).thenReturn(CompletableFuture.completedFuture(null));
        when(dockerHostResolver.resolve()).thenReturn("127.0.0.1");
        lenient().when(executionRoleCredentials.forFunction(any())).thenReturn(Optional.empty());

        // lenient: the failure-path test (populate fails before any container is created) never
        // reaches these, but every success-path test does — they must not trip strict-stubs.
        lenient().when(lifecycleManager.create(any())).thenReturn("container-123");
        lenient().when(lifecycleManager.create(any(), anyString())).thenReturn("container-123");
        ContainerLifecycleManager.ContainerInfo info =
                new ContainerLifecycleManager.ContainerInfo("container-123", Map.of());
        lenient().when(lifecycleManager.startCreated(eq("container-123"), any())).thenReturn(info);
        lenient().when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
        workingDirectory("");
        ListContainersCmd inventory = mock(ListContainersCmd.class, RETURNS_SELF);
        lenient().when(dockerClient.listContainersCmd()).thenReturn(inventory);
        lenient().when(inventory.exec()).thenReturn(List.of());

        // Stub the Docker copy chain so code and bootstrap archive copies
        // don't throw when the mock DockerClient is used. Each invocation
        // returns a fresh mock that drains the tar InputStream on exec() to
        // prevent the background PipedOutputStream writer thread from blocking
        // when the pipe buffer fills.
        capturedRemotePaths.clear();
        capturedRuntimeBootstrap = null;
        capturedLayerFiles.clear();
        lenient().when(dockerClient.copyArchiveToContainerCmd(any())).thenAnswer(inv -> {
            CopyArchiveToContainerCmd cmd = mock(CopyArchiveToContainerCmd.class);
            final InputStream[] captured = {null};
            String[] remote = {null};
            when(cmd.withRemotePath(any())).thenAnswer(pathInv -> {
                capturedRemotePaths.add(pathInv.getArgument(0));
                remote[0] = pathInv.getArgument(0);
                return cmd;
            });
            when(cmd.withTarInputStream(any())).thenAnswer(streamInv -> {
                captured[0] = streamInv.getArgument(0);
                return cmd;
            });
            doAnswer(execInv -> {
                if (captured[0] != null) {
                    if ("/var/runtime".equals(remote[0])) {
                        try (TarArchiveInputStream tar = new TarArchiveInputStream(captured[0])) {
                            assertEquals("bootstrap", tar.getNextEntry().getName());
                            capturedRuntimeBootstrap = new String(tar.readAllBytes(), StandardCharsets.UTF_8);
                        }
                        return null;
                    }
                    if ("/opt".equals(remote[0])) {
                        try (TarArchiveInputStream tar = new TarArchiveInputStream(captured[0])) {
                            TarArchiveEntry entry;
                            while ((entry = tar.getNextEntry()) != null) {
                                if (!entry.isDirectory()) {
                                    capturedLayerFiles.put(entry.getName(),
                                            new String(tar.readAllBytes(), StandardCharsets.UTF_8));
                                }
                            }
                        }
                        return null;
                    }
                    try { captured[0].transferTo(OutputStream.nullOutputStream()); }
                    catch (Exception ignored) {}
                }
                return null;
            }).when(cmd).exec();
            return cmd;
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"000000000000", "123456789012"})
    void backgroundColdStartCopiesOnlyTheFunctionsOwnedLayer(String account) throws Exception {
        String defaultAccount = "000000000000";
        String owner = "123456789012";
        String region = "eu-west-1";
        LambdaLayerVersion defaultLayer = LambdaLayerFixtures.layer(defaultAccount, region, "shared", 1);
        LambdaLayerVersion ownerLayer = LambdaLayerFixtures.layer(owner, region, "shared", 1);
        Map<String, LambdaLayerVersion> ownedLayers = Map.of(defaultAccount, defaultLayer, owner, ownerLayer);
        for (Map.Entry<String, LambdaLayerVersion> entry : ownedLayers.entrySet()) {
            Path layerPath = Files.createDirectory(tempDir.resolve(entry.getKey()));
            Files.writeString(layerPath.resolve("owner.txt"), entry.getKey());
            entry.getValue().setCodeLocalPath(layerPath.toString());
        }
        LambdaLayerService layers = LambdaLayerFixtures.accountScopedService(
                defaultAccount, region, Map.of(defaultAccount, defaultLayer, owner, ownerLayer));
        ContainerReachableEndpoint endpoint =
                new ContainerReachableEndpoint(config, dockerHostResolver, embeddedDnsServer, null, 4566);
        ContainerLauncher backgroundLauncher = new ContainerLauncher(
                new ContainerBuilder(config, dockerHostResolver, embeddedDnsServer),
                lifecycleManager, streamingDockerClient, dockerHttp, logStreamer, imageResolver, runtimeApiServerFactory,
                dockerHostResolver, config, regionResolver, ecrRegistryManager, layers,
                new LaunchedContainerAwsEnv(endpoint), executionRoleCredentials, ec2Service, efsService,
                mock(DockerExitEvents.class));
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("background-layer");
        fn.setFunctionArn("arn:aws:lambda:" + region + ":" + account + ":function:background-layer");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setHotReloadHostPath(tempDir.toString());
        fn.setLayers(List.of((defaultAccount.equals(account) ? defaultLayer : ownerLayer).getLayerVersionArn()));

        ContainerHandle handle = CompletableFuture.supplyAsync(() -> backgroundLauncher.launch(fn))
                .get(10, TimeUnit.SECONDS);
        try {
            assertEquals(Map.of("owner.txt", account), capturedLayerFiles);
        } finally {
            backgroundLauncher.stop(handle);
        }
    }

    /**
     * Captures every {@link ContainerSpec} passed to {@code lifecycleManager.create(...)} and
     * returns the REAL Lambda container's spec.
     *
     * <p>Small code (below {@link ContainerLauncher#CODE_VOLUME_MIN_BYTES}, the case for these
     * tempdir-backed tests) is copied directly into {@code /var/task} on the real container, so
     * {@code create} is called exactly once. Large code is instead served from a read-only named
     * volume populated by a throwaway helper container (also via {@code create}), so {@code create}
     * is called twice: the helper first, then the real container. The real container is the one that
     * mounts {@code /var/task} read-only from the volume, so we identify it by that mount when
     * present, otherwise fall back to the last (only) {@code create}.
     */
    private ContainerSpec captureRealContainerSpec() {
        ArgumentCaptor<ContainerSpec> specCaptor = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager, atLeastOnce()).create(specCaptor.capture());
        List<ContainerSpec> specs = specCaptor.getAllValues();
        // The real container (volume path) mounts /var/task read-only; the helper mounts it read-write.
        return specs.stream()
                .filter(s -> s.mounts() != null && s.mounts().stream()
                        .anyMatch(m -> "/var/task".equals(m.getTarget()) && Boolean.TRUE.equals(m.getReadOnly())))
                .reduce((first, second) -> second)   // last match, defensively
                // Fall back to the last create() (the real container) for the direct-copy path.
                .orElseGet(() -> specs.get(specs.size() - 1));
    }

    /** The extra hosts a container ends up with: the given ones, then the names of a Telemetry API listener. */
    private static List<String> withSandboxNames(String... entries) {
        return Stream.concat(Stream.of(entries),
                Stream.of("sandbox.localdomain:0.0.0.0", "sandbox:0.0.0.0")).toList();
    }

    private String captureRealContainerPlatform() {
        ArgumentCaptor<String> platformCaptor = ArgumentCaptor.forClass(String.class);
        verify(lifecycleManager, atLeastOnce()).create(any(ContainerSpec.class), platformCaptor.capture());
        List<String> platforms = platformCaptor.getAllValues();
        return platforms.get(platforms.size() - 1);
    }

    /** Returns the read-only {@code /var/task} volume mount on the spec, or null if absent. */
    private static Mount varTaskVolumeMount(ContainerSpec spec) {
        if (spec.mounts() == null) {
            return null;
        }
        return spec.mounts().stream()
                .filter(m -> m.getType() == MountType.VOLUME && "/var/task".equals(m.getTarget()))
                .findFirst()
                .orElse(null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"$LATEST", "1", "7"})
    void launchExposesTheExecutingVersion(String version) {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("version-fn");
        fn.setHotReloadHostPath("/home/ci/code");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setVersion(version);

        launcher.launch(fn);

        assertEquals(List.of("AWS_LAMBDA_FUNCTION_VERSION=" + version),
                captureRealContainerSpec().env().stream()
                        .filter(value -> value.startsWith("AWS_LAMBDA_FUNCTION_VERSION=")).toList());
    }

    @Test
    void launchPreventsAnEnvironmentOverrideOfTheExecutingVersion() {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("version-fn");
        fn.setHotReloadHostPath("/home/ci/code");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setVersion("7");
        fn.setEnvironment(Map.of("AWS_LAMBDA_FUNCTION_VERSION", "user-override"));

        launcher.launch(fn);

        assertEquals(List.of("AWS_LAMBDA_FUNCTION_VERSION=7"),
                captureRealContainerSpec().env().stream()
                        .filter(value -> value.startsWith("AWS_LAMBDA_FUNCTION_VERSION=")).toList());
    }

    @ParameterizedTest
    @CsvSource({"JSON, DEBUG, DEBUG", "JSON, , INFO", "Text, , "})
    void launchPassesTheLoggingConfigToTheRuntime(String logFormat, String level, String runtimeLevel) {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("logging-config-fn");
        fn.setHotReloadHostPath("/home/ci/code");
        fn.setRuntime("python3.13");
        fn.setHandler("fn.handler");
        fn.setLogFormat(logFormat);
        fn.setApplicationLogLevel(level);

        launcher.launch(fn);

        List<String> expected = new ArrayList<>(List.of("AWS_LAMBDA_LOG_FORMAT=" + logFormat));
        if (runtimeLevel != null) {
            expected.add("AWS_LAMBDA_LOG_LEVEL=" + runtimeLevel);
        }
        assertEquals(expected,
                captureRealContainerSpec().env().stream()
                        .filter(value -> value.startsWith("AWS_LAMBDA_LOG_FORMAT=")
                                || value.startsWith("AWS_LAMBDA_LOG_LEVEL="))
                        .toList());
    }

    @Test
    void launchLimitsMemoryAndSwapTogetherToTheDeclaredMemorySize() {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("memory-fn");
        fn.setHotReloadHostPath("/home/ci/code");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setMemorySize(256);

        launcher.launch(fn);

        ContainerSpec spec = captureRealContainerSpec();
        assertEquals(256L * 1024 * 1024, spec.memoryBytes());
        assertNull(spec.nanoCpus());
        assertEquals(256L * 1024 * 1024, spec.linuxOptions().memorySwapBytes(),
                "memory plus swap equal to the memory limit: no swap");
    }

    @Test
    void launchLimitsMemoryAndSwapTogetherToLambdasDefaultWhereNoneIsDeclared() {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("default-memory-fn");
        fn.setHotReloadHostPath("/home/ci/code");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");

        launcher.launch(fn);

        ContainerSpec spec = captureRealContainerSpec();
        assertEquals(128L * 1024 * 1024, spec.memoryBytes());
        assertEquals(128L * 1024 * 1024, spec.linuxOptions().memorySwapBytes(),
                "memory plus swap equal to the memory limit: no swap");
    }

    @ParameterizedTest
    @CsvSource({", 72357263", "1536, 868287167", "1769, 1000000000", "10240, 5788581119"})
    void launchScalesCpuQuotaWithFunctionMemory(Integer memorySize, long expectedNanoCpus) {
        EmulatorConfig.LambdaServiceConfig lambda = config.services().lambda();
        when(lambda.scaleCpuWithMemory()).thenReturn(true);
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("cpu-fn");
        fn.setHotReloadHostPath("/home/ci/code");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        if (memorySize != null) {
            fn.setMemorySize(memorySize);
        }

        launcher.launch(fn);

        assertEquals(expectedNanoCpus, captureRealContainerSpec().nanoCpus());
    }

    @Test
    void launchSkipsCpuQuotaForLegacyMemoryBelowTheSupportedRange() {
        EmulatorConfig.LambdaServiceConfig lambda = config.services().lambda();
        when(lambda.scaleCpuWithMemory()).thenReturn(true);
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("legacy-memory");
        fn.setHotReloadHostPath("/home/ci/code");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setMemorySize(16);

        launcher.launch(fn);

        ContainerSpec spec = captureRealContainerSpec();
        assertNull(spec.nanoCpus());
        assertEquals(16L * 1024 * 1024, spec.memoryBytes());
    }

    @Test
    void launchSkipsCpuQuotaWhenDockerCannotSupplyIt() {
        EmulatorConfig.LambdaServiceConfig lambda = config.services().lambda();
        when(lambda.scaleCpuWithMemory()).thenReturn(true);
        when(lifecycleManager.cpuQuotaUnavailable()).thenReturn(true);
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("no-cpu-quota");
        fn.setHotReloadHostPath("/home/ci/code");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");

        launcher.launch(fn);

        assertNull(captureRealContainerSpec().nanoCpus());
    }

    @Test
    void launchFunction_hotReloadMountsTheHostDirectoryReadOnlyAtVarTask() {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("hot-reload-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setHotReloadHostPath("/home/ci/code");

        launcher.launch(fn);

        ContainerSpec spec = captureRealContainerSpec();
        assertEquals(1, spec.binds().stream()
                .filter(b -> "/home/ci/code".equals(b.getPath()) && "/var/task".equals(b.getVolume().getPath()))
                .count());
        assertEquals(AccessMode.ro, spec.binds().stream()
                .filter(b -> "/var/task".equals(b.getVolume().getPath()))
                .findFirst().orElseThrow().getAccessMode());
    }

    @Test
    void launchFunction_usesArm64DockerPlatformWhenArchitectureHonouringIsEnabled() throws Exception {
        EmulatorConfig.LambdaServiceConfig lambda = config.services().lambda();
        when(lambda.honourArchitectures()).thenReturn(true);
        Path codePath = Files.createDirectory(tempDir.resolve("arm64-code"));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("arm64-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());
        fn.setArchitectures(List.of("arm64"));

        launcher.launch(fn);

        assertEquals("linux/arm64", captureRealContainerPlatform());
    }

    @Test
    void launchFunction_usesAmd64DockerPlatformForX86Architecture() throws Exception {
        EmulatorConfig.LambdaServiceConfig lambda = config.services().lambda();
        when(lambda.honourArchitectures()).thenReturn(true);
        Path codePath = Files.createDirectory(tempDir.resolve("x86-code"));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("x86-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());
        fn.setArchitectures(List.of("x86_64"));

        launcher.launch(fn);

        assertEquals("linux/amd64", captureRealContainerPlatform());
    }

    @Test
    void launchFunction_usesAmd64DockerPlatformWhenArchitectureIsOmitted() throws Exception {
        EmulatorConfig.LambdaServiceConfig lambda = config.services().lambda();
        when(lambda.honourArchitectures()).thenReturn(true);
        Path codePath = Files.createDirectory(tempDir.resolve("default-architecture-code"));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("default-architecture-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());

        launcher.launch(fn);

        assertEquals("linux/amd64", captureRealContainerPlatform());
    }

    @Test
    void launchFunction_keepsDaemonDefaultPlatformWhenArchitectureHonouringIsDisabled() throws Exception {
        Path codePath = Files.createDirectory(tempDir.resolve("native-platform-code"));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("native-platform-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());
        fn.setArchitectures(List.of("arm64"));

        launcher.launch(fn);

        captureRealContainerSpec();
        verify(lifecycleManager, never()).create(any(ContainerSpec.class), anyString());
    }

    private ContainerLauncher newLauncher(ImageResolver selectedResolver) {
        return newLauncher(selectedResolver, null);
    }

    private ContainerLauncher newLauncher(ImageResolver selectedResolver,
                                          CurrentContainerNetworkResolver networkResolver) {
        return newLauncher(selectedResolver, networkResolver,
                new ContainerReachableEndpoint(config, dockerHostResolver, embeddedDnsServer, null, 4566));
    }

    private ContainerLauncher newLauncher(ImageResolver selectedResolver,
                                          CurrentContainerNetworkResolver networkResolver,
                                          ContainerReachableEndpoint endpoint) {
        ContainerBuilder builder = new ContainerBuilder(config, dockerHostResolver, embeddedDnsServer,
                networkResolver, new ContainerEngineDetector(dockerClient));
        return new ContainerLauncher(builder, lifecycleManager, streamingDockerClient, dockerHttp, logStreamer, selectedResolver,
                runtimeApiServerFactory, dockerHostResolver, config, regionResolver, ecrRegistryManager,
                layerService, new LaunchedContainerAwsEnv(endpoint),
                executionRoleCredentials, ec2Service, efsService, mock(DockerExitEvents.class));
    }

    @ParameterizedTest
    @CsvSource({
            "arm64, true, , linux/arm64, arm64",
            "x86_64, true, , linux/amd64, amd64",
            ", true, , linux/amd64, amd64",
            "arm64, false, , , fallback",
            "arm64, true, --platform linux/amd64, linux/amd64, amd64",
            "x86_64, false, --platform linux/arm64, linux/arm64, arm64"
    })
    void launchFunction_selectsRuntimePinForEffectiveContainerPlatform(
            String architecture, boolean honourArchitecture, String flags,
            String expectedPlatform, String expectedImage) throws Exception {
        EmulatorConfig.LambdaServiceConfig lambda = config.services().lambda();
        lenient().when(lambda.honourArchitectures()).thenReturn(honourArchitecture);
        when(lambda.dockerFlags()).thenReturn(Optional.ofNullable(flags));
        when(lambda.runtimeImages()).thenReturn(Map.of(
                "nodejs20.x", "registry.example/node:fallback",
                "nodejs20.x.linux.amd64", "registry.example/node:amd64",
                "nodejs20.x.linux.arm64", "registry.example/node:arm64"));
        launcher = newLauncher(new ImageResolver(config));
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("runtime-pin-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(Files.createDirectory(tempDir.resolve("runtime-pin-code")).toString());
        if (architecture != null) {
            fn.setArchitectures(List.of(architecture));
        }

        launcher.launch(fn);

        ArgumentCaptor<ContainerSpec> spec = ArgumentCaptor.forClass(ContainerSpec.class);
        if (expectedPlatform == null) {
            verify(lifecycleManager).create(spec.capture());
            verify(lifecycleManager, never()).create(any(ContainerSpec.class), anyString());
        } else {
            verify(lifecycleManager).create(spec.capture(), eq(expectedPlatform));
        }
        assertEquals("registry.example/node:" + expectedImage, spec.getValue().image());
    }

    @ParameterizedTest
    @MethodSource("invalidPersistedArchitectures")
    void launchFunction_rejectsInvalidPersistedArchitecturesBeforeCreatingContainer(
            List<String> architectures) throws Exception {
        EmulatorConfig.LambdaServiceConfig lambda = config.services().lambda();
        when(lambda.honourArchitectures()).thenReturn(true);
        Path codePath = Files.createDirectory(tempDir.resolve("legacy-invalid-architecture-code"));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("legacy-invalid-architecture-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());
        fn.setArchitectures(architectures);

        IllegalStateException exception = assertThrows(IllegalStateException.class,
                () -> launcher.launch(fn));

        assertEquals("Invalid persisted architectures " + architectures
                + " for function 'legacy-invalid-architecture-fn'", exception.getMessage());
        verify(lifecycleManager, never()).create(any(ContainerSpec.class));
        verify(lifecycleManager, never()).create(any(ContainerSpec.class), anyString());
        assertSame(architectures, fn.getArchitectures());
    }

    private static Stream<List<String>> invalidPersistedArchitectures() {
        return Stream.of(
                List.of(),
                List.of("riscv64"),
                List.of("arm64", "x86_64"));
    }

    @ParameterizedTest
    @CsvSource({"arm64, ", "x86_64, --platform linux/arm64"})
    void launchFunction_usesArm64DockerPlatformForCodeVolumeHelper(String architecture, String flags)
            throws Exception {
        EmulatorConfig.LambdaServiceConfig lambda = config.services().lambda();
        lenient().when(lambda.honourArchitectures()).thenReturn(true);
        when(lambda.dockerFlags()).thenReturn(Optional.ofNullable(flags));
        Path codePath = Files.createDirectory(tempDir.resolve("large-arm64-code"));
        Files.write(codePath.resolve("bundle.bin"), new byte[8 * 1024]);

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("large-arm64-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());
        fn.setCodeSha256("large-arm64-code-sha");
        fn.setArchitectures(List.of(architecture));

        withLoweredCodeVolumeThreshold(() -> {
            launcher.launch(fn);
        });

        ArgumentCaptor<String> platformCaptor = ArgumentCaptor.forClass(String.class);
        verify(lifecycleManager, times(2)).create(any(ContainerSpec.class), platformCaptor.capture());
        assertTrue(platformCaptor.getAllValues().stream()
                .allMatch("linux/arm64"::equals));
        ArgumentCaptor<ContainerSpec> specs = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager, times(2)).create(specs.capture(), anyString());
        for (ContainerSpec spec : specs.getAllValues()) {
            assertEquals("4566", spec.labels().get("io.floci.owner"));
            assertEquals("lambda", spec.labels().get("io.floci.service"));
            assertNotNull(spec.labels().get("io.floci.lambda.run"));
        }
        assertEquals(specs.getAllValues().getFirst().labels().get("io.floci.lambda.run"),
                specs.getAllValues().getLast().labels().get("io.floci.lambda.run"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void coldStartRetriesAFailedStartupSweepOnlyWhenEnabled(boolean enabled) throws Exception {
        when(config.services().lambda().reconcileContainersOnStartup()).thenReturn(enabled);
        ListContainersCmd inventory = dockerClient.listContainersCmd();
        lenient().when(inventory.exec()).thenThrow(new IllegalStateException("daemon unavailable"))
                .thenReturn(List.of());
        launcher.removeLeftoverContainers();

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("retry-cleanup");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(Files.createDirectory(tempDir.resolve("code")).toString());
        launcher.launch(fn);
        launcher.removeLeftoverContainers();

        verify(inventory, times(enabled ? 3 : 0)).exec();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "--label io.floci.owner=foreign --label io.floci.lambda.run=forged --label io.floci.service=ecs"})
    void launchFunction_labelsContainerWithResourceIdentity(String flags) throws Exception {
        when(config.services().lambda().dockerFlags()).thenReturn(Optional.of(flags));
        Path codePath = Files.createDirectory(tempDir.resolve("code"));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("standard-fn");
        fn.setFunctionArn("arn:aws:lambda:us-west-2:222222222222:function:standard-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());

        launcher.launch(fn);

        ContainerSpec spec = captureRealContainerSpec();
        assertEquals("4566", spec.labels().get("io.floci.owner"));
        assertNotNull(spec.labels().get("io.floci.lambda.run"));
        assertNotEquals("forged", spec.labels().get("io.floci.lambda.run"));
        assertEquals(Map.of(
                "io.floci", "aws",
                "io.floci.service", "lambda",
                "io.floci.resource-id", "standard-fn",
                "io.floci.account", "222222222222",
                "io.floci.region", "us-west-2",
                "io.floci.owner", "4566",
                "io.floci.lambda.run", spec.labels().get("io.floci.lambda.run")),
                spec.labels());
    }

    @ParameterizedTest
    @CsvSource({"java21, true", "java8.al2, true", "java17, true", "nodejs20.x, false", "python3.13, false",
            "provided.al2023, false"})
    void launchFunction_hasTheJvmsOfAJavaRuntimeTrustFlocisCa(String runtime, boolean javaTrustStore)
            throws Exception {
        Path codePath = Files.createDirectory(tempDir.resolve("code"));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("runtime-fn");
        fn.setRuntime(runtime);
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());

        launcher.launch(fn);

        assertEquals(javaTrustStore, captureRealContainerSpec().javaTrustStore());
    }

    @ParameterizedTest
    @CsvSource({"python3.12, true", "nodejs22.x, true", "java21, true", "ruby3.3, true", "dotnet8, true",
            "provided.al2023, false", "provided.al2, false"})
    void launchFunction_namesFlociOverHttpsUnderTlsForAManagedRuntime(String runtime, boolean https)
            throws Exception {
        TlsCertificateManager certificates = enableTlsServing();

        newLauncher(imageResolver, null, new ContainerReachableEndpoint(config, dockerHostResolver,
                embeddedDnsServer, certificates, 4566)).launch(presigningFunction(runtime));

        ContainerSpec spec = captureRealContainerSpec();
        assertTrue(spec.env().contains("AWS_ENDPOINT_URL=http://127.0.0.1:4566"));
        assertEquals(https ? "https://127.0.0.1:4566" : null, spec.httpsFlociEndpoint());
    }

    @Test
    void launchFunction_keepsAContainerImageOnFlociOverHttpUnderTls() {
        TlsCertificateManager certificates = enableTlsServing();

        newLauncher(imageResolver, null, new ContainerReachableEndpoint(config, dockerHostResolver,
                embeddedDnsServer, certificates, 4566)).launch(imageFunction());

        assertNull(captureRealContainerSpec().httpsFlociEndpoint());
    }

    @Test
    void launchFunction_keepsFlociOverHttpWhenTheCertificateDoesNotNameItsHost() throws Exception {
        TlsCertificateManager certificates = enableTlsServing();
        when(certificates.serves("127.0.0.1")).thenReturn(false);

        newLauncher(imageResolver, null, new ContainerReachableEndpoint(config, dockerHostResolver,
                embeddedDnsServer, certificates, 4566)).launch(presigningFunction("python3.12"));

        assertNull(captureRealContainerSpec().httpsFlociEndpoint());
    }

    @Test
    void launchFunction_keepsFlociOverHttpWithTlsOff() throws Exception {
        launcher.launch(presigningFunction("python3.12"));

        assertNull(captureRealContainerSpec().httpsFlociEndpoint());
    }

    // A zip function on runtime, with an empty code directory: one whose SDK presigns URLs naming Floci.
    private LambdaFunction presigningFunction(String runtime) throws IOException {
        Path codePath = Files.createDirectory(tempDir.resolve("code"));
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("presigning-fn");
        fn.setRuntime(runtime);
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());
        return fn;
    }

    // TLS on, Floci on port 4566, under a certificate that names every host.
    private TlsCertificateManager enableTlsServing() {
        EmulatorConfig.TlsConfig tls = mock(EmulatorConfig.TlsConfig.class);
        lenient().when(tls.enabled()).thenReturn(true);
        lenient().when(config.tls()).thenReturn(tls);
        lenient().when(config.port()).thenReturn(4566);
        TlsCertificateManager certificates = mock(TlsCertificateManager.class);
        lenient().when(certificates.serves(anyString())).thenReturn(true);
        return certificates;
    }

    @Test
    void launchFunction_hasTheJvmsOfAContainerImageTrustFlocisCa() {
        launcher.launch(imageFunction());

        assertTrue(captureRealContainerSpec().javaTrustStore());
    }

    @Test
    void launchFunction_createsWithoutBindMountsOrVolume_forSmallCode() throws Exception {
        Path codePath = Files.createDirectory(tempDir.resolve("code"));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("standard-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());

        launcher.launch(fn);

        ContainerSpec spec = captureRealContainerSpec();
        // Small code is copied directly into /var/task (the fast path), NOT bind-mounted...
        assertTrue(spec.binds().isEmpty(), "Function should NOT have bind mounts");
        // ...and NOT served from a named volume (that's reserved for large code).
        assertNull(varTaskVolumeMount(spec), "small code should NOT mount /var/task from a volume");
        // The code is tar-copied straight into /var/task on the real container.
        assertTrue(capturedRemotePaths.contains("/var/task"),
                "small code should be copied directly into /var/task");
    }

    @Test
    void launchFunction_inPodmanComposeBridgeUsesFlociIpWithoutHostGateway() {
        CurrentContainerNetworkResolver networkResolver = mock(CurrentContainerNetworkResolver.class);
        when(networkResolver.resolveNetworkName()).thenReturn(Optional.of("podman_compose_default"));
        when(dockerHostResolver.resolve()).thenReturn("10.89.0.5");
        lenient().when(dockerHostResolver.isLinuxHost()).thenReturn(true);
        when(config.services().lambda().extraHosts()).thenReturn(Optional.of(List.of("db.internal:10.0.0.5")));
        stubDaemonVersion(dockerClient, "linux/amd64/fedora-42",
                List.of(new VersionComponent().withName("Podman Engine")));

        newLauncher(imageResolver, networkResolver).launch(imageFunction());

        ContainerSpec spec = captureRealContainerSpec();
        assertEquals("podman_compose_default", spec.networkMode());
        assertTrue(spec.env().contains("AWS_LAMBDA_RUNTIME_API=10.89.0.5:9000"));
        assertTrue(spec.env().contains("AWS_ENDPOINT_URL=http://10.89.0.5:4566"));
        assertEquals(withSandboxNames("db.internal:10.0.0.5"), spec.extraHosts());
    }

    @Test
    void launchFunction_inNativeLinuxDockerBridgeKeepsHostAliasWithFlociIpCallback() {
        CurrentContainerNetworkResolver networkResolver = mock(CurrentContainerNetworkResolver.class);
        when(networkResolver.resolveNetworkName()).thenReturn(Optional.of("docker_compose_default"));
        when(dockerHostResolver.resolve()).thenReturn("172.18.0.5");
        lenient().when(dockerHostResolver.isLinuxHost()).thenReturn(true);
        stubDaemonVersion(dockerClient, "Docker Engine - Community", List.of());
        LambdaFunction fn = imageFunction();
        fn.setEnvironment(Map.of("HOST_SERVICE_URL", "http://host.docker.internal:8080"));

        newLauncher(imageResolver, networkResolver).launch(fn);

        ContainerSpec spec = captureRealContainerSpec();
        assertEquals("docker_compose_default", spec.networkMode());
        assertTrue(spec.env().contains("AWS_LAMBDA_RUNTIME_API=172.18.0.5:9000"));
        assertTrue(spec.env().contains("HOST_SERVICE_URL=http://host.docker.internal:8080"));
        assertTrue(spec.extraHosts().contains("host.docker.internal:host-gateway"));
    }

    @Test
    void launchFunction_onNativeLinuxDockerAddsHostGatewayForCallback() {
        when(dockerHostResolver.resolve()).thenReturn("host.docker.internal");
        when(dockerHostResolver.isLinuxHost()).thenReturn(true);
        stubDaemonVersion(dockerClient, "Docker Engine - Community", List.of());

        launcher.launch(imageFunction());

        ContainerSpec spec = captureRealContainerSpec();
        assertTrue(spec.env().contains("AWS_LAMBDA_RUNTIME_API=host.docker.internal:9000"));
        assertTrue(spec.env().contains("AWS_ENDPOINT_URL=http://host.docker.internal:4566"));
        assertEquals(withSandboxNames("host.docker.internal:host-gateway"), spec.extraHosts());
    }

    @Test
    void launchFunction_prefersHostAliasFromDockerFlags() {
        when(config.services().lambda().dockerFlags()).thenReturn(Optional.of(
                "--add-host host.docker.internal:192.0.2.10"));
        when(dockerHostResolver.isLinuxHost()).thenReturn(true);

        launcher.launch(imageFunction());

        assertEquals(withSandboxNames("host.docker.internal:192.0.2.10"), captureRealContainerSpec().extraHosts());
        verify(dockerClient, never()).versionCmd();
    }

    @Test
    void launchFunction_prefersHostAliasFromExtraHosts() {
        when(config.services().lambda().extraHosts()).thenReturn(Optional.of(List.of(
                "host.docker.internal:192.0.2.11", "db.internal:192.0.2.12")));
        when(dockerHostResolver.isLinuxHost()).thenReturn(true);

        launcher.launch(imageFunction());

        assertEquals(withSandboxNames("host.docker.internal:192.0.2.11", "db.internal:192.0.2.12"),
                captureRealContainerSpec().extraHosts());
        verify(dockerClient, never()).versionCmd();
    }

    @Test
    void launchFunction_ignoresEmptyHostAliasFromExtraHosts() {
        when(config.services().lambda().extraHosts()).thenReturn(Optional.of(List.of("host.docker.internal:")));
        when(dockerHostResolver.isLinuxHost()).thenReturn(true);
        stubDaemonVersion(dockerClient, "Docker Engine - Community", List.of());

        launcher.launch(imageFunction());

        assertEquals(withSandboxNames("host.docker.internal:host-gateway"), captureRealContainerSpec().extraHosts());
        verify(dockerClient, times(1)).versionCmd();
    }

    @Test
    void launchFunction_appliesConfiguredDockerFlagsToRealContainer() throws Exception {
        lenient().when(embeddedDnsServer.getServerIp()).thenReturn(Optional.of("172.18.0.4"));
        when(dockerHostResolver.resolve()).thenReturn("172.18.0.9");
        when(config.services().lambda().dockerFlags()).thenReturn(Optional.of(
                "--env NODE_EXTRA_CA_CERTS=/opt/certs/root.pem "
                        + "--volume /tmp/certs:/opt/certs:ro --add-host api.local:host-gateway "
                        + "--tmpfs /tmp:rw,exec,size=512m --tmpfs /scratch --storage-opt size=1g "
                        + "--dns 1.1.1.1 --label purpose=debug --network lambda-net "
                        + "--user 1000:1000 --privileged --publish 127.0.0.1:5050:5050"));
        Path codePath = Files.createDirectory(tempDir.resolve("flags-code"));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("flags-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());

        launcher.launch(fn);

        ContainerSpec spec = captureRealContainerSpec();
        assertTrue(spec.env().contains("NODE_EXTRA_CA_CERTS=/opt/certs/root.pem"));
        assertEquals(Map.of("/tmp", "rw,exec,size=512m", "/scratch", ""), spec.linuxOptions().tmpfs());
        assertEquals(Map.of("size", "1g"), spec.linuxOptions().storageOpts());
        assertEquals("lambda-net", spec.networkMode());
        assertEquals("1000:1000", spec.user());
        assertTrue(spec.privileged());
        assertEquals(Map.of(5050, 5050), spec.portBindings());
        assertEquals(List.of(5050), spec.loopbackPortBindings());
        assertTrue(spec.extraHosts().contains("api.local:host-gateway"));
        assertEquals(List.of("1.1.1.1"), spec.dnsServers());
        assertTrue(spec.env().contains("AWS_ENDPOINT_URL=http://172.18.0.9:4566"));
        assertEquals("debug", spec.labels().get("purpose"));
        assertEquals("/opt/certs", spec.binds().getFirst().getVolume().getPath());
        assertEquals("/tmp/certs", spec.binds().getFirst().getPath());
    }

    @Test
    void launchFunction_usesEmbeddedDnsEndpointWithoutExplicitResolvers() throws Exception {
        when(embeddedDnsServer.getServerIp()).thenReturn(Optional.of("172.18.0.4"));
        when(config.dns()).thenReturn(mock(EmulatorConfig.DnsConfig.class));
        Path codePath = Files.createDirectory(tempDir.resolve("embedded-dns-code"));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("embedded-dns-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());

        launcher.launch(fn);

        ContainerSpec spec = captureRealContainerSpec();
        assertEquals("172.18.0.4", spec.dnsServers().getFirst());
        assertTrue(spec.env().contains("AWS_ENDPOINT_URL=http://localhost.floci.io:4566"));
    }

    @Test
    void launchFunction_rejectsBlankTmpfsTarget() {
        when(config.services().lambda().dockerFlags()).thenReturn(Optional.of("--tmpfs :size=512m"));

        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class,
                () -> launcher.launch(imageFunction()));

        assertTrue(exception.getMessage().contains("tmpfs target"));
    }

    @Test
    void launchFunction_rejectsPublishedPortBoundToUnsupportedHostAddress() throws Exception {
        when(config.services().lambda().dockerFlags()).thenReturn(Optional.of(
                "--publish 192.0.2.10:5050:5050"));
        Path codePath = Files.createDirectory(tempDir.resolve("unsupported-publish-address-code"));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("unsupported-publish-address-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());

        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class,
                () -> launcher.launch(fn));

        assertTrue(exception.getMessage().contains("127.0.0.1"));
    }

    @Test
    void launchFunction_mountsConfiguredFileSystemVolume() throws Exception {
        Path codePath = Files.createDirectory(tempDir.resolve("efs-code"));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("efs-fn");
        fn.setFunctionArn("arn:aws:lambda:us-east-1:000000000000:function:efs-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());
        fn.setFileSystemConfigs(List.of(new LambdaFileSystemConfig(
                "arn:aws:elasticfilesystem:us-east-1:000000000000:access-point/fsap-0123456789abcdef0",
                "/mnt/shared")));

        launcher.launch(fn);

        String expectedVolumeName = "floci-aws-efs-fsap-0123456789abcdef0-"
                + "9d6eafd2aec94d4518a004f005725b4b3c673c1506436bb7368cfd5450fc0810";
        verify(lifecycleManager).ensureSharedVolume(expectedVolumeName,
                OptionalInt.empty(), OptionalInt.empty(), Optional.empty(), "busybox:stable");
        Mount mount = captureRealContainerSpec().mounts().stream()
                .filter(candidate -> "/mnt/shared".equals(candidate.getTarget()))
                .findFirst()
                .orElseThrow();
        assertEquals(MountType.VOLUME, mount.getType());
        assertEquals(expectedVolumeName, mount.getSource());
        assertTrue(!Boolean.TRUE.equals(mount.getReadOnly()));
    }

    @Test
    void backgroundLaunchAppliesAccessPointOwnershipFromOwningAccount() throws Exception {
        String accessPointId = "fsap-0123456789abcdef0";
        String owner = "123456789012";
        String accessPointArn = "arn:aws:elasticfilesystem:us-west-2:" + owner + ":access-point/" + accessPointId;
        CreationInfo creationInfo = new CreationInfo();
        creationInfo.setOwnerUid(1000L);
        creationInfo.setOwnerGid(1001L);
        creationInfo.setPermissions("2775");
        RootDirectory rootDirectory = new RootDirectory();
        rootDirectory.setCreationInfo(creationInfo);
        PosixUser posixUser = new PosixUser();
        posixUser.setUid(1000L);
        posixUser.setGid(1001L);
        posixUser.setSecondaryGids(List.of(1002L, 1003L));
        AccessPointDescription accessPoint = new AccessPointDescription();
        accessPoint.setAccessPointId(accessPointId);
        accessPoint.setAccessPointArn(accessPointArn);
        accessPoint.setRootDirectory(rootDirectory);
        accessPoint.setPosixUser(posixUser);
        AccountAwareStorageBackend<AccessPointDescription> accessPoints =
                AccountAwareStorageBackend.inMemory("000000000000");
        accessPoints.putForAccount(owner, "us-west-2::" + accessPointId, accessPoint);
        EfsService storedEfs = new EfsService(new InMemoryStorageFactory("000000000000")
                .withStore("efs-accesspoints.json", accessPoints), regionResolver, mock(Ec2Service.class));
        when(efsService.findAccessPointByArn(accessPointArn))
                .thenAnswer(call -> storedEfs.findAccessPointByArn(call.getArgument(0)));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("efs-posix-fn");
        fn.setFunctionArn("arn:aws:lambda:us-west-2:" + owner + ":function:efs-posix-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(Files.createDirectory(tempDir.resolve("efs-posix-code")).toString());
        fn.setFileSystemConfigs(List.of(new LambdaFileSystemConfig(accessPointArn, "/mnt/shared")));

        ContainerHandle handle = CompletableFuture.supplyAsync(() -> launcher.launch(fn)).get(10, TimeUnit.SECONDS);

        try {
            String volumeName = "floci-aws-" + ContainerLauncher.efsVolumeToken(accessPointArn);
            verify(lifecycleManager).ensureAccessPointVolume(volumeName, 1000L, 1001L, "2775", "busybox:stable");
            ContainerSpec spec = captureRealContainerSpec();
            Mount accessPointMount = spec.mounts().stream()
                    .filter(mount -> "/mnt/shared".equals(mount.getTarget()))
                    .findFirst()
                    .orElseThrow();
            assertEquals(Boolean.TRUE, accessPointMount.getVolumeOptions().getNoCopy());
            assertEquals(List.of("1001", "1002", "1003"), spec.groupAdd());
            assertNull(spec.user());
        } finally {
            launcher.stop(handle);
        }
    }

    @Test
    void launchFunction_createsBeforeCopyAndStartsAfter() throws Exception {
        Path codePath = Files.createDirectory(tempDir.resolve("code"));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("order-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());

        launcher.launch(fn);

        // Small code takes the direct-copy path: the real container is created, its code is
        // tar-copied straight into /var/task, and only then is it started. No populate helper.
        //   create(real) -> copy /var/task (real) -> start(real).
        InOrder inOrder = inOrder(lifecycleManager, dockerClient);
        inOrder.verify(lifecycleManager).create(any());
        inOrder.verify(dockerClient).copyArchiveToContainerCmd("container-123");
        inOrder.verify(lifecycleManager).startCreated(eq("container-123"), any());

        // The code is copied to /var/task on the real container (no helper populate for small code).
        assertTrue(capturedRemotePaths.contains("/var/task"),
                "small code should be tar-copied directly to /var/task");
        assertEquals(1, capturedRemotePaths.stream().filter("/var/task"::equals).count(),
                "/var/task should be copied exactly once (the direct per-container copy)");

        // No populate helper is created/discarded for small code.
        verify(lifecycleManager, times(1)).create(any());
        verify(lifecycleManager, never()).stopAndRemoveStrict(any(), any());

        // createAndStart must NOT be called — Lambda uses the split path
        verify(lifecycleManager, never()).createAndStart(any());
    }

    @Test
    void launchFunction_imageWorkingDirectoryLambdasUserCannotEnter_failsInitWithoutStarting() throws Exception {
        workingDirectory("/home/nonroot");
        directoryMode("/home", 0755);
        directoryMode("/home/nonroot", 0700);

        LambdaInitException error = assertThrows(LambdaInitException.class, () -> launcher.launch(imageFunction()));

        assertEquals("Runtime.InvalidEntrypoint", error.errorType());
        verify(lifecycleManager, never()).startCreated(any(), any());
    }

    @Test
    void launchFunction_imageWorkingDirectoryEveryoneCanEnter_starts() throws Exception {
        workingDirectory("/srv/app");
        directoryMode("/srv", 0755);
        directoryMode("/srv/app", 0755);

        launcher.launch(imageFunction());

        verify(lifecycleManager).startCreated(eq("container-123"), any());
    }

    @Test
    void launchFunction_imageWorkingDirectoryOnAMountedFileSystem_starts() throws Exception {
        workingDirectory("/mnt/efs/app");
        directoryMode("/mnt", 0755);
        directoryMode("/mnt/efs", 0700);
        LambdaFunction fn = imageFunction();
        fn.setFileSystemConfigs(List.of(new LambdaFileSystemConfig(
                "arn:aws:elasticfilesystem:us-east-1:222233334444:access-point/fsap-0123456789abcdef0",
                "/mnt/efs")));

        launcher.launch(fn);

        verify(lifecycleManager).startCreated(eq("container-123"), any());
    }

    private void workingDirectory(String workingDir) {
        ContainerConfig containerConfig = mock(ContainerConfig.class);
        lenient().when(containerConfig.getWorkingDir()).thenReturn(workingDir);
        InspectContainerResponse inspected = mock(InspectContainerResponse.class);
        lenient().when(inspected.getConfig()).thenReturn(containerConfig);
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        lenient().when(inspect.exec()).thenReturn(inspected);
        lenient().when(dockerClient.inspectContainerCmd("container-123")).thenReturn(inspect);
    }

    private void directoryMode(String path, int mode) {
        lenient().when(dockerHttp.execute(argThat(request -> request != null
                        && ("/containers/container-123/archive?path="
                                + UrlEscapers.urlFormParameterEscaper().escape(path)).equals(request.path()))))
                .thenReturn(statResponse(1 << 31 | mode));
    }

    /** The stat answer Docker's {@code HEAD /containers/{id}/archive} sends in its header. */
    private static DockerHttpClient.Response statResponse(int goMode) {
        String stat = Base64.getEncoder().encodeToString(
                ("{\"mode\":" + goMode + ",\"linkTarget\":\"\"}").getBytes(StandardCharsets.UTF_8));
        return new DockerHttpClient.Response() {
            @Override
            public int getStatusCode() {
                return 200;
            }

            @Override
            public Map<String, List<String>> getHeaders() {
                return Map.of("X-Docker-Container-Path-Stat", List.of(stat));
            }

            @Override
            public InputStream getBody() {
                return InputStream.nullInputStream();
            }

            @Override
            public void close() {
            }
        };
    }

    private static LambdaFunction imageFunction() {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("image-function");
        fn.setAccountId("222233334444");
        fn.setFunctionArn("arn:aws:lambda:us-east-1:222233334444:function:image-function");
        fn.setPackageType("Image");
        fn.setImageUri("unit-lambda:latest");
        return fn;
    }

    @Test
    void launchFunction_injectsDefaultAwsCredentials() throws Exception {
        Path codePath = Files.createDirectory(tempDir.resolve("creds-defaults"));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("creds-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());

        launcher.launch(fn);

        List<String> env = captureRealContainerSpec().env();
        assertTrue(env.stream().anyMatch(e -> e.startsWith("AWS_ACCESS_KEY_ID=")),
                "AWS_ACCESS_KEY_ID should be injected when awsConfigPath is absent");
        assertTrue(env.stream().anyMatch(e -> e.startsWith("AWS_SECRET_ACCESS_KEY=")),
                "AWS_SECRET_ACCESS_KEY should be injected when awsConfigPath is absent");
        assertTrue(env.stream().anyMatch(e -> e.startsWith("AWS_SESSION_TOKEN=")),
                "AWS_SESSION_TOKEN should be injected when awsConfigPath is absent");
    }

    @ParameterizedTest
    @ValueSource(strings = {"$LATEST", "1", "7"})
    void onDemandLaunchUsesTheSelectedVersion(String version) {
        LambdaFunction fn = imageFunction();
        fn.setVersion(version);
        fn.setEnvironment(Map.of("AWS_LAMBDA_FUNCTION_VERSION", "user-override"));

        launcher.launch(fn);

        assertEquals(List.of("AWS_LAMBDA_FUNCTION_VERSION=" + version),
                captureRealContainerSpec().env().stream()
                        .filter(value -> value.startsWith("AWS_LAMBDA_FUNCTION_VERSION=")).toList());
    }

    @Test
    void provisionedLaunchUsesTheImmutableVersionAndPlatformInitializationType() throws Exception {
        stubExtensionDiscovery("example-extension");
        when(logStreamer.execLineCallbackForAccount(anyString(), anyString(), anyString(), anyString(), anyString(),
                any(), any())).thenReturn(new ResultCallback.Adapter<>());
        LambdaFunction fn = imageFunction();
        fn.setVersion("7");
        fn.setEnvironment(Map.of("AWS_LAMBDA_INITIALIZATION_TYPE", "on-demand",
                "AWS_LAMBDA_FUNCTION_VERSION", "$LATEST"));
        launcher.launchProvisioned(fn);
        List<String> env = captureRealContainerSpec().env();
        assertEquals(List.of("AWS_LAMBDA_FUNCTION_VERSION=7"),
                env.stream().filter(value -> value.startsWith("AWS_LAMBDA_FUNCTION_VERSION=")).toList());
        assertEquals(List.of("AWS_LAMBDA_INITIALIZATION_TYPE=provisioned-concurrency"),
                env.stream().filter(value -> value.startsWith("AWS_LAMBDA_INITIALIZATION_TYPE=")).toList());
        verify(runtimeApiServer).expectExtensions(1);
        verify(runtimeApiServer, never()).awaitExtensionsReady(anyLong());
        verify(runtimeApiServer, never()).enqueue(any());
    }

    @Test
    void provisionedLaunchRefusesFailedExtensionDiscoveryAndCleansTheCreatedRuntime() {
        LambdaFunction fn = imageFunction();
        fn.setVersion("1");
        CopyArchiveFromContainerCmd archive = mock(CopyArchiveFromContainerCmd.class);
        when(dockerClient.copyArchiveFromContainerCmd("container-123", "/opt/extensions")).thenReturn(archive);
        when(archive.exec()).thenThrow(new IllegalStateException("controlled archive failure"));
        assertThrows(RuntimeException.class, () -> launcher.launchProvisioned(fn));
        verify(runtimeApiServerFactory).release(runtimeApiServer);
        verify(runtimeApiServer, never()).expectExtensions(0);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void provisionedLaunchCopiesTheStoredAccountsLayerWithoutAmbientLookup(boolean legacyAccount) throws Exception {
        LambdaFunction fn = imageFunction();
        fn.setAccountId(legacyAccount ? null : "123456789012");
        fn.setFunctionArn("arn:aws:lambda:eu-west-1:123456789012:function:layer-function");
        fn.setVersion("1");
        String arn = "arn:aws:lambda:eu-west-1:123456789012:layer:owned:1";
        fn.setLayers(List.of(arn));
        Path layerPath = Files.createDirectory(tempDir.resolve("owned-layer"));
        Files.writeString(layerPath.resolve("dependency.txt"), "owned");
        LambdaLayerVersion layer = new LambdaLayerVersion();
        layer.setCodeLocalPath(layerPath.toString());
        when(layerService.resolveLayerByArnForAccount(arn, "123456789012", "eu-west-1")).thenReturn(layer);
        stubExtensionDiscovery();

        launcher.launchProvisioned(fn);

        assertTrue(capturedRemotePaths.contains("/opt"));
        verify(layerService, never()).resolveLayerByArn(anyString());
        verify(lifecycleManager).startCreated(eq("container-123"), any());
        verify(runtimeApiServer).expectExtensions(0);
    }

    @ParameterizedTest
    @MethodSource("unavailableLayerPaths")
    void provisionedLaunchRefusesMissingLayerInputsAndCleansBeforeStart(String pathKind) throws Exception {
        LambdaFunction fn = imageFunction();
        fn.setAccountId("123456789012");
        fn.setFunctionArn("arn:aws:lambda:us-east-1:123456789012:function:missing-layer");
        fn.setVersion("1");
        String arn = "arn:aws:lambda:us-east-1:123456789012:layer:missing:1";
        fn.setLayers(List.of(arn));
        if (!"unresolved".equals(pathKind)) {
            LambdaLayerVersion layer = new LambdaLayerVersion();
            if ("absent".equals(pathKind)) {
                layer.setCodeLocalPath(tempDir.resolve("absent").toString());
            } else if ("regular-file".equals(pathKind)) {
                layer.setCodeLocalPath(Files.writeString(tempDir.resolve("not-a-directory"), "data").toString());
            }
            when(layerService.resolveLayerByArnForAccount(eq(arn), eq("123456789012"), anyString()))
                    .thenReturn(layer);
        }
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> launcher.launchProvisioned(fn));
        assertTrue(error.getMessage().startsWith("Configured layer is unavailable for provisioned initialization:"));
        verify(lifecycleManager, never()).startCreated(anyString(), any());
        verify(lifecycleManager).stopAndRemoveStrict("container-123", null);
        verify(runtimeApiServerFactory).release(runtimeApiServer);
        verify(runtimeApiServer, never()).expectExtensions(anyInt());
        verify(runtimeApiServer, never()).enqueue(any());
    }

    private static Stream<String> unavailableLayerPaths() {
        return Stream.of("unresolved", "null-path", "absent", "regular-file");
    }

    @Test
    void ordinaryLaunchRetainsItsUnresolvedLayerBehavior() {
        LambdaFunction fn = imageFunction();
        String arn = "arn:aws:lambda:us-east-1:123456789012:layer:missing:1";
        fn.setLayers(List.of(arn));
        launcher.launch(fn);
        verify(layerService).resolveLayerByArnForAccount(arn, "222233334444", "us-east-1");
        verify(layerService, never()).resolveLayerByArn(anyString());
        verify(lifecycleManager).startCreated(eq("container-123"), any());
    }

    @Test
    void launchFunction_injectsOwningAccountAsAccessKeyAndFallsBackForTheRest() throws Exception {
        // The access key identifies the container's owning account to AccountResolver, so it is
        // the function's resolved account (here the configured default, since this function has
        // no ARN to derive one from) rather than the literal "test" placeholder. The secret and
        // session token carry no account identity, so they still come from the host env or fall
        // back to "test"; System.getenv can't be controlled here, so both are accepted.
        Path codePath = Files.createDirectory(tempDir.resolve("creds-fallback"));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("fallback-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());

        launcher.launch(fn);

        List<String> env = captureRealContainerSpec().env();
        String accessKey = env.stream().filter(e -> e.startsWith("AWS_ACCESS_KEY_ID=")).findFirst().orElse("");
        String secretKey = env.stream().filter(e -> e.startsWith("AWS_SECRET_ACCESS_KEY=")).findFirst().orElse("");
        String sessionToken = env.stream().filter(e -> e.startsWith("AWS_SESSION_TOKEN=")).findFirst().orElse("");

        // The owning account wins outright — including over a host env var, which describes the
        // Floci server process and not the container it launched.
        String expectedSk = System.getenv("AWS_SECRET_ACCESS_KEY") != null ? System.getenv("AWS_SECRET_ACCESS_KEY") : "test";
        String expectedSt = System.getenv("AWS_SESSION_TOKEN") != null ? System.getenv("AWS_SESSION_TOKEN") : "test";

        assertEquals("AWS_ACCESS_KEY_ID=000000000000", accessKey);
        assertEquals("AWS_SECRET_ACCESS_KEY=" + expectedSk, secretKey);
        assertEquals("AWS_SESSION_TOKEN=" + expectedSt, sessionToken);
    }

    @Test
    void launchFunction_partialUserCredentialEnvironmentDoesNotSplitOwnerAccountTuple() throws Exception {
        // A Lambda with no execution role falls onto the owner-account placeholder tuple. If the
        // function's own Environment config defines only AWS_ACCESS_KEY_ID (no matching secret or
        // session token), that partial value must not leak in and override just the access key —
        // it would pair the user's key with the owner-account's "test" secret/token, a tuple
        // nothing can verify. The injection must be all-or-nothing: since the function does not
        // define the full triad, none of its credential vars should reach the container.
        Path codePath = Files.createDirectory(tempDir.resolve("creds-partial"));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("partial-creds-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());
        fn.setFunctionArn("arn:aws:lambda:us-east-1:111122223333:function:partial-creds-fn");
        fn.setEnvironment(Map.of("AWS_ACCESS_KEY_ID", "user-partial-key"));

        launcher.launch(fn);

        List<String> env = captureRealContainerSpec().env();
        assertEquals(1, env.stream().filter(e -> e.startsWith("AWS_ACCESS_KEY_ID=")).count(),
                "the owner-account access key must not be joined by a second, user-supplied one");
        assertTrue(env.contains("AWS_ACCESS_KEY_ID=111122223333"),
                "the owner-account access key must win when the function's own triad is incomplete");
        assertTrue(env.stream().noneMatch("AWS_ACCESS_KEY_ID=user-partial-key"::equals),
                "a partial user-supplied access key must never override the owner-account baseline");
    }

    @Test
    void launchFunction_writesToTheLogGroupLoggingConfigNames() throws Exception {
        Path codePath = Files.createDirectory(tempDir.resolve("custom-log-group"));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("custom-logs-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());
        fn.setFunctionArn("arn:aws:lambda:us-east-1:000000000000:function:custom-logs-fn");
        fn.setLogGroup("/shared/app-logs");

        launcher.launch(fn);

        List<String> env = captureRealContainerSpec().env();
        assertTrue(env.contains("AWS_LAMBDA_LOG_GROUP_NAME=/shared/app-logs"));
        String stream = env.stream()
                .filter(e -> e.startsWith("AWS_LAMBDA_LOG_STREAM_NAME="))
                .findFirst().orElseThrow()
                .substring("AWS_LAMBDA_LOG_STREAM_NAME=".length());
        assertTrue(stream.matches("\\d{4}/\\d{2}/\\d{2}/custom-logs-fn\\[\\$LATEST][0-9a-f]{8}"), stream);
        verify(logStreamer).ensureLogGroupAndStreamForAccount(
                eq("000000000000"), eq("/shared/app-logs"), eq(stream), eq("us-east-1"));
        verify(logStreamer).attachObservedForAccount(
                eq("000000000000"), eq("container-123"), eq("/shared/app-logs"), eq(stream),
                eq("us-east-1"), eq("lambda:custom-logs-fn"), any());
    }

    @Test
    void launchFunction_endpointUsesListenPortNotAdvertisedBaseUrlPort() throws Exception {
        // docker run -p 4811:4566 -e FLOCI_BASE_URL=http://localhost:4811: 4811 exists only on the
        // host. The function container reaches Floci over the Docker network, where it listens on
        // quarkus.http.port (4566, set in setUp), so that is the port AWS_ENDPOINT_URL must carry.
        Path codePath = Files.createDirectory(tempDir.resolve("endpoint-port"));
        // lenient: the fixed code never reads base-url here; the stub sets up the mismatch.
        lenient().when(config.baseUrl()).thenReturn("http://localhost:4811");

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("endpoint-port-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());

        launcher.launch(fn);

        List<String> env = captureRealContainerSpec().env();
        assertTrue(env.contains("AWS_ENDPOINT_URL=http://127.0.0.1:4566"), env.toString());
    }

    @Test
    void launchFunction_injectsConfiguredDefaultRegionWhenArnMissing() throws Exception {
        Path codePath = Files.createDirectory(tempDir.resolve("region-default"));
        regionResolver = new RegionResolver("eu-central-1", "000000000000");
        launcher = newLauncher(imageResolver);

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("region-default-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());

        launcher.launch(fn);

        List<String> env = captureRealContainerSpec().env();
        assertTrue(env.contains("AWS_DEFAULT_REGION=eu-central-1"));
        assertTrue(env.contains("AWS_REGION=eu-central-1"));
    }

    @Test
    void launchFunction_injectsFunctionArnRegionForAwsSdkSigning() throws Exception {
        Path codePath = Files.createDirectory(tempDir.resolve("region-arn"));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("region-arn-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());
        fn.setFunctionArn("arn:aws:lambda:eu-west-2:000000000000:function:region-arn-fn");

        launcher.launch(fn);

        List<String> env = captureRealContainerSpec().env();
        assertTrue(env.contains("AWS_DEFAULT_REGION=eu-west-2"));
        assertTrue(env.contains("AWS_REGION=eu-west-2"));
        verify(logStreamer).attachObservedForAccount(
                eq("000000000000"), eq("container-123"), any(), any(),
                eq("eu-west-2"), eq("lambda:region-arn-fn"), any());
    }

    @Test
    void launchFunction_executionRoleCredentialsOverrideUserCredentialEnvironment() throws Exception {
        Path codePath = Files.createDirectory(tempDir.resolve("creds-override"));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("override-fn");
        fn.setAccountId("000000000000");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());
        fn.setEnvironment(Map.of(
                "AWS_ACCESS_KEY_ID", "user-key",
                "AWS_SECRET_ACCESS_KEY", "user-secret",
                "AWS_SESSION_TOKEN", "user-token"));
        when(executionRoleCredentials.forFunction(fn)).thenReturn(Optional.of(
                new SessionCreds("ASIAROLEKEY", "role-secret", "role-token")));

        launcher.launch(fn);

        List<String> env = captureRealContainerSpec().env();
        assertTrue(env.contains("AWS_ACCESS_KEY_ID=ASIAROLEKEY"));
        assertTrue(env.contains("AWS_SECRET_ACCESS_KEY=role-secret"));
        assertTrue(env.contains("AWS_SESSION_TOKEN=role-token"));
        assertTrue(env.stream().noneMatch("AWS_ACCESS_KEY_ID=user-key"::equals));
        assertTrue(env.stream().noneMatch("AWS_SECRET_ACCESS_KEY=user-secret"::equals));
        assertTrue(env.stream().noneMatch("AWS_SESSION_TOKEN=user-token"::equals));
        assertEquals(1, env.stream().filter(e -> e.startsWith("AWS_ACCESS_KEY_ID=")).count());
        assertEquals(1, env.stream().filter(e -> e.startsWith("AWS_SECRET_ACCESS_KEY=")).count());
        assertEquals(1, env.stream().filter(e -> e.startsWith("AWS_SESSION_TOKEN=")).count(),
                "execution-role session token should appear exactly once");
    }

    @Test
    void launchImageFunction_rewritesAwsEcrUriUsingRegistryManagerHostnameStyle() {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("image-fn");
        fn.setPackageType("Image");
        fn.setImageUri("123456789012.dkr.ecr.us-east-1.amazonaws.com/backend-user:1");

        when(ecrRegistryManager.rewriteImageUri("123456789012.dkr.ecr.us-east-1.amazonaws.com/backend-user:1"))
                .thenReturn("123456789012.dkr.ecr.us-east-1.localhost:4566/backend-user:1");

        launcher.launch(fn);

        ContainerSpec spec = captureRealContainerSpec();
        verify(ecrRegistryManager).rewriteImageUri("123456789012.dkr.ecr.us-east-1.amazonaws.com/backend-user:1");
        assertEquals("123456789012.dkr.ecr.us-east-1.localhost:4566/backend-user:1",
                spec.image());
    }

    @Test
    void launchImageFunction_rewritesAwsEcrUriUsingRegistryManagerPathStyle() {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("image-path-fn");
        fn.setPackageType("Image");
        fn.setImageUri("123456789012.dkr.ecr.us-east-1.amazonaws.com/backend-user:1");

        when(ecrRegistryManager.rewriteImageUri("123456789012.dkr.ecr.us-east-1.amazonaws.com/backend-user:1"))
                .thenReturn("localhost:4566/123456789012/us-east-1/backend-user:1");

        launcher.launch(fn);

        ContainerSpec spec = captureRealContainerSpec();
        verify(ecrRegistryManager).rewriteImageUri("123456789012.dkr.ecr.us-east-1.amazonaws.com/backend-user:1");
        assertEquals("localhost:4566/123456789012/us-east-1/backend-user:1",
                spec.image());
    }

    @Test
    void launchProvidedRuntime_delegatesToOriginalBootstrapBeforeStart() throws Exception {
        Path codePath = Files.createDirectory(tempDir.resolve("provided-code"));
        Files.writeString(codePath.resolve("bootstrap"), "#!/bin/sh\necho hello");

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("provided-fn");
        fn.setRuntime("provided.al2023");
        fn.setHandler("bootstrap");
        fn.setCodeLocalPath(codePath.toString());

        launcher.launch(fn);

        // The critical invariant preserved from #466: the REAL container must be created before its
        // code and bootstrap are copied, and started only after. Small code takes the direct-copy
        // path, so everything happens on the one real container (no populate helper).
        //
        // Ordering:
        //   real: create -> copy /var/task + install runtime delegate -> start
        // (two copyArchiveToContainerCmd calls on the real container: code, then bootstrap).
        InOrder inOrder = inOrder(lifecycleManager, dockerClient);
        inOrder.verify(lifecycleManager).create(any());
        inOrder.verify(dockerClient, atLeastOnce()).copyArchiveToContainerCmd("container-123");
        inOrder.verify(lifecycleManager).startCreated(eq("container-123"), any());

        // Small code is copied directly to /var/task; bootstrap is copied to /var/runtime — both on
        // the one real container.
        assertTrue(capturedRemotePaths.contains("/var/task"),
                "small code should be tar-copied directly to /var/task");
        assertTrue(capturedRemotePaths.contains("/var/runtime"),
                "runtime delegate should be copied to /var/runtime on the real container");
        assertEquals(ProvidedRuntimeBootstrap.SCRIPT, capturedRuntimeBootstrap);
        assertEquals("#!/bin/sh\necho hello", Files.readString(codePath.resolve("bootstrap")));

        // No populate helper for small code.
        verify(lifecycleManager, times(1)).create(any());
        verify(lifecycleManager, never()).stopAndRemoveStrict(any(), any());
        verify(lifecycleManager, never()).createAndStart(any());
    }

    @Test
    void launchProvidedRuntimeWithoutPackageBootstrapStillInstallsLayerFallback() throws Exception {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("layer-runtime");
        fn.setRuntime("provided.al2023");
        fn.setHandler("bootstrap");
        fn.setCodeLocalPath(Files.createDirectory(tempDir.resolve("without-bootstrap")).toString());

        launcher.launch(fn);

        assertEquals(ProvidedRuntimeBootstrap.SCRIPT, capturedRuntimeBootstrap);
        assertTrue(capturedRemotePaths.contains("/var/task"));
    }

    @Test
    void launchHotReloadProvidedRuntimeInstallsDelegateWithoutCopyingPackage() throws Exception {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("hot-runtime");
        fn.setRuntime("provided.al2023");
        fn.setHandler("bootstrap");
        fn.setHotReloadHostPath(Files.createDirectory(tempDir.resolve("hot-runtime")).toString());

        launcher.launch(fn);

        assertEquals(ProvidedRuntimeBootstrap.SCRIPT, capturedRuntimeBootstrap);
        assertFalse(capturedRemotePaths.contains("/var/task"));
    }

    @Test
    void launchFunction_awsConfigPath_bindsAndSkipsCredentials() throws Exception {
        EmulatorConfig.LambdaServiceConfig lambda = config.services().lambda();
        when(lambda.awsConfigPath()).thenReturn(Optional.of("/home/user/.aws"));

        Path codePath = Files.createDirectory(tempDir.resolve("creds-mount"));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("mount-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());

        launcher.launch(fn);

        ContainerSpec spec = captureRealContainerSpec();

        // Should bind-mount to /opt/aws-config (read-only)
        assertTrue(spec.binds().stream()
                        .anyMatch(b -> b.getPath().equals("/home/user/.aws")
                                && b.getVolume().getPath().equals("/opt/aws-config")
                                && b.getAccessMode() == AccessMode.ro),
                "awsConfigPath should be bind-mounted read-only to /opt/aws-config");

        // Should set explicit file paths for SDK discovery
        List<String> env = spec.env();
        assertTrue(env.contains("AWS_SHARED_CREDENTIALS_FILE=/opt/aws-config/credentials"),
                "AWS_SHARED_CREDENTIALS_FILE should point to mounted path");
        assertTrue(env.contains("AWS_CONFIG_FILE=/opt/aws-config/config"),
                "AWS_CONFIG_FILE should point to mounted path");

        // Should NOT inject credential env vars
        assertTrue(env.stream().noneMatch(e -> e.startsWith("AWS_ACCESS_KEY_ID=")),
                "AWS_ACCESS_KEY_ID should not be injected when awsConfigPath is set");
        assertTrue(env.stream().noneMatch(e -> e.startsWith("AWS_SECRET_ACCESS_KEY=")),
                "AWS_SECRET_ACCESS_KEY should not be injected when awsConfigPath is set");
        assertTrue(env.stream().noneMatch(e -> e.startsWith("AWS_SESSION_TOKEN=")),
                "AWS_SESSION_TOKEN should not be injected when awsConfigPath is set");
        verify(executionRoleCredentials, never()).forFunction(any());
    }

    @Test
    void stopUnregistersExecutionRoleSession() throws Exception {
        Path codePath = Files.createDirectory(tempDir.resolve("role-session-stop"));
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("role-session-stop-fn");
        fn.setAccountId("222233334444");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());
        when(executionRoleCredentials.forFunction(fn)).thenReturn(Optional.of(
                new SessionCreds("ASIASTOPSESSION", "role-secret", "role-token")));

        ContainerHandle handle = launcher.launch(fn);
        launcher.stop(handle);

        verify(executionRoleCredentials).unregister("222233334444", "ASIASTOPSESSION");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void stopRevokesCredentialsOnFailureAndRetainsRuntimeUntilRemovalSucceeds(boolean extensions) throws Exception {
        Path codePath = Files.createDirectory(tempDir.resolve("role-session-stop-retry"));
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("role-session-stop-retry-fn");
        fn.setAccountId("222233334444");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());
        when(executionRoleCredentials.forFunction(fn)).thenReturn(Optional.of(
                new SessionCreds("ASIARETRYSESSION", "role-secret", "role-token")));
        when(runtimeApiServer.hasRegisteredExtensions()).thenReturn(extensions);
        ContainerHandle handle = launcher.launch(fn);
        int timeout = extensions ? 2 : 1;
        IllegalStateException failure = new IllegalStateException("Docker removal failed");
        doThrow(failure).doNothing().when(lifecycleManager)
                .stopAndRemoveStrict("container-123", null, timeout);

        assertSame(failure, assertThrows(IllegalStateException.class, () -> launcher.stop(handle)));

        verify(runtimeApiServer).quiesce();
        verify(runtimeApiServer, never()).close();
        verify(runtimeApiServerFactory, never()).release(runtimeApiServer);
        verify(executionRoleCredentials).unregister("222233334444", "ASIARETRYSESSION");

        launcher.stop(handle);

        InOrder order = inOrder(lifecycleManager, runtimeApiServer, runtimeApiServerFactory,
                executionRoleCredentials);
        order.verify(runtimeApiServer).quiesce();
        order.verify(lifecycleManager).stopAndRemoveStrict("container-123", null, timeout);
        order.verify(executionRoleCredentials).unregister("222233334444", "ASIARETRYSESSION");
        order.verify(runtimeApiServer).quiesce();
        order.verify(lifecycleManager).stopAndRemoveStrict("container-123", null, timeout);
        order.verify(executionRoleCredentials).unregister("222233334444", "ASIARETRYSESSION");
        order.verify(runtimeApiServer).close();
        order.verify(runtimeApiServerFactory).release(runtimeApiServer);
    }

    @Test
    void launchFailureUnregistersExecutionRoleSession() throws Exception {
        Path codePath = Files.createDirectory(tempDir.resolve("role-session-failure"));
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("role-session-failure-fn");
        fn.setAccountId("222233334444");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());
        when(executionRoleCredentials.forFunction(fn)).thenReturn(Optional.of(
                new SessionCreds("ASIAFAILEDSESSION", "role-secret", "role-token")));
        doThrow(new RuntimeException("create failed")).when(lifecycleManager).create(any());

        assertThrows(RuntimeException.class, () -> launcher.launch(fn));

        verify(executionRoleCredentials).unregister("222233334444", "ASIAFAILEDSESSION");
    }

    @Test
    void vpcFunctionJoinsItsVpcNetworkBeforeStartAndReturnsTheAddressAfterRemoval() throws Exception {
        LambdaFunction fn = vpcFunction("vpc-join-fn");
        when(ec2Service.allocateVpcPrivateIp("000000000000", "us-east-1", "subnet-a")).thenReturn(Optional.of("172.31.0.20"));
        when(ec2Service.attachContainerToVpc("000000000000", "us-east-1", "vpc-1", "subnet-a", "container-123", "172.31.0.20"))
                .thenReturn(Optional.of("floci-vpc-1"));

        ContainerHandle handle = launcher.launch(fn);
        verify(ec2Service, never()).releaseVpcPrivateIp(any(), any(), any(), any());
        launcher.stop(handle);

        InOrder order = inOrder(ec2Service, lifecycleManager);
        order.verify(ec2Service).allocateVpcPrivateIp("000000000000", "us-east-1", "subnet-a");
        order.verify(ec2Service).attachContainerToVpc("000000000000", "us-east-1", "vpc-1", "subnet-a", "container-123",
                "172.31.0.20");
        order.verify(lifecycleManager).startCreated(eq("container-123"), any());
        order.verify(lifecycleManager).stopAndRemoveStrict("container-123", null, 1);
        order.verify(ec2Service).releaseVpcPrivateIp("000000000000", "us-east-1", "subnet-a", "172.31.0.20");
    }

    @Test
    void vpcFunctionKeepsItsAddressUntilARetriedRemovalSucceeds() throws Exception {
        LambdaFunction fn = vpcFunction("vpc-retry-fn");
        when(ec2Service.allocateVpcPrivateIp("000000000000", "us-east-1", "subnet-a")).thenReturn(Optional.of("172.31.0.23"));
        when(ec2Service.attachContainerToVpc("000000000000", "us-east-1", "vpc-1", "subnet-a", "container-123", "172.31.0.23"))
                .thenReturn(Optional.of("floci-vpc-1"));
        ContainerHandle handle = launcher.launch(fn);
        doThrow(new RuntimeException("removal failed")).doNothing()
                .when(lifecycleManager).stopAndRemoveStrict("container-123", null, 1);

        assertThrows(RuntimeException.class, () -> launcher.stop(handle));
        verify(ec2Service, never()).releaseVpcPrivateIp(any(), any(), any(), any());

        launcher.stop(handle);
        verify(ec2Service).releaseVpcPrivateIp("000000000000", "us-east-1", "subnet-a", "172.31.0.23");
    }

    @Test
    void vpcFunctionReturnsTheAddressOnceAFailedLaunchRemovesItsContainer() throws Exception {
        LambdaFunction fn = vpcFunction("vpc-launch-failure-fn");
        when(ec2Service.allocateVpcPrivateIp("000000000000", "us-east-1", "subnet-a")).thenReturn(Optional.of("172.31.0.21"));
        when(ec2Service.attachContainerToVpc("000000000000", "us-east-1", "vpc-1", "subnet-a", "container-123", "172.31.0.21"))
                .thenReturn(Optional.of("floci-vpc-1"));
        doThrow(new RuntimeException("start failed")).when(lifecycleManager).startCreated(eq("container-123"), any());

        assertThrows(RuntimeException.class, () -> launcher.launch(fn));

        InOrder order = inOrder(lifecycleManager, ec2Service);
        order.verify(lifecycleManager).stopAndRemoveStrict("container-123", null);
        order.verify(ec2Service).releaseVpcPrivateIp("000000000000", "us-east-1", "subnet-a", "172.31.0.21");
    }

    @Test
    void vpcFunctionKeepsTheAddressWhenAFailedLaunchCannotRemoveItsContainer() throws Exception {
        LambdaFunction fn = vpcFunction("vpc-launch-removal-failure-fn");
        when(ec2Service.allocateVpcPrivateIp("000000000000", "us-east-1", "subnet-a")).thenReturn(Optional.of("172.31.0.24"));
        when(ec2Service.attachContainerToVpc("000000000000", "us-east-1", "vpc-1", "subnet-a", "container-123", "172.31.0.24"))
                .thenReturn(Optional.of("floci-vpc-1"));
        doThrow(new RuntimeException("start failed")).when(lifecycleManager).startCreated(eq("container-123"), any());
        doThrow(new IllegalStateException("removal failed"))
                .when(lifecycleManager).stopAndRemoveStrict("container-123", null);

        assertThrows(RuntimeException.class, () -> launcher.launch(fn));

        verify(ec2Service, never()).releaseVpcPrivateIp(any(), any(), any(), any());
    }

    @Test
    void vpcFunctionReturnsTheAddressAtOnceWhenItCannotJoinTheNetwork() throws Exception {
        LambdaFunction fn = vpcFunction("vpc-attach-failure-fn");
        when(ec2Service.allocateVpcPrivateIp("000000000000", "us-east-1", "subnet-a")).thenReturn(Optional.of("172.31.0.22"));
        when(ec2Service.attachContainerToVpc("000000000000", "us-east-1", "vpc-1", "subnet-a", "container-123", "172.31.0.22"))
                .thenReturn(Optional.empty());

        ContainerHandle handle = launcher.launch(fn);
        launcher.stop(handle);

        InOrder order = inOrder(ec2Service, lifecycleManager);
        order.verify(ec2Service).releaseVpcPrivateIp("000000000000", "us-east-1", "subnet-a", "172.31.0.22");
        order.verify(lifecycleManager).startCreated(eq("container-123"), any());
        verify(ec2Service, times(1)).releaseVpcPrivateIp(any(), any(), any(), any());
    }

    @Test
    void vpcFunctionLeasesItsAddressInTheFunctionsAccountOutsideARequest() throws Exception {
        // A provisioned or cross-account launch has no caller scope of the function's owner, so the
        // owner's account is named on every call: its VPC network is the account's own.
        LambdaFunction fn = vpcFunction("vpc-account-fn");
        fn.setFunctionArn("arn:aws:lambda:eu-west-1:222233334444:function:vpc-account-fn");
        when(ec2Service.allocateVpcPrivateIp("222233334444", "eu-west-1", "subnet-a"))
                .thenReturn(Optional.of("172.31.0.25"));
        when(ec2Service.attachContainerToVpc("222233334444", "eu-west-1", "vpc-1", "subnet-a", "container-123",
                "172.31.0.25")).thenReturn(Optional.of("floci-vpc-1"));

        launcher.stop(launcher.launch(fn));

        verify(ec2Service).attachContainerToVpc("222233334444", "eu-west-1", "vpc-1", "subnet-a", "container-123",
                "172.31.0.25");
        verify(ec2Service).releaseVpcPrivateIp("222233334444", "eu-west-1", "subnet-a", "172.31.0.25");
    }

    @Test
    void functionWithoutVpcConfigNeverCallsEc2() throws Exception {
        LambdaFunction fn = vpcFunction("no-vpc-fn");
        fn.setVpcId(null);
        fn.setVpcConfig(null);

        launcher.stop(launcher.launch(fn));

        verifyNoInteractions(ec2Service);
    }

    private LambdaFunction vpcFunction(String name) throws IOException {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName(name);
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(Files.createDirectory(tempDir.resolve(name)).toString());
        fn.setVpcId("vpc-1");
        fn.setVpcConfig(Map.of("SubnetIds", List.of("subnet-a", "subnet-b"), "SecurityGroupIds", List.of("sg-1")));
        return fn;
    }

    @Test
    void publishedVersionUnregistersUnderTheAccountItRegisteredWith() throws Exception {
        // A published version has no accountId, so both the handle stamp and the revoke must take
        // the account from the function ARN. Reading the field directly revokes under null and
        // leaks a live, non-expiring session for the life of the process.
        Path codePath = Files.createDirectory(tempDir.resolve("role-session-version"));
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("role-session-version-fn");
        fn.setVersion("1");
        fn.setFunctionArn(
                "arn:aws:lambda:us-east-1:222233334444:function:role-session-version-fn:1");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());
        when(executionRoleCredentials.forFunction(fn)).thenReturn(Optional.of(
                new SessionCreds("ASIAVERSIONSESSION", "role-secret", "role-token")));

        ContainerHandle handle = launcher.launch(fn);
        assertEquals("222233334444", handle.getExecutionRoleSessionAccountId());

        launcher.stop(handle);

        verify(executionRoleCredentials).unregister("222233334444", "ASIAVERSIONSESSION");
    }

    @Test
    void publishedVersionLaunchFailureUnregistersUnderTheArnAccount() throws Exception {
        // The launch-failure path recomputes the account rather than reading it back off a handle
        // (there is no handle yet), so it needs the same ARN fallback. Reading the field here
        // revokes under null and leaks the session that forFunction just registered.
        Path codePath = Files.createDirectory(tempDir.resolve("role-session-version-failure"));
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("role-session-version-failure-fn");
        fn.setVersion("2");
        fn.setFunctionArn(
                "arn:aws:lambda:us-east-1:222233334444:function:role-session-version-failure-fn:2");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());
        when(executionRoleCredentials.forFunction(fn)).thenReturn(Optional.of(
                new SessionCreds("ASIAVERSIONFAILURE", "role-secret", "role-token")));
        doThrow(new RuntimeException("create failed")).when(lifecycleManager).create(any());

        assertThrows(RuntimeException.class, () -> launcher.launch(fn));

        verify(executionRoleCredentials).unregister("222233334444", "ASIAVERSIONFAILURE");
    }

    @Test
    void launchFunction_appliesConfiguredExtraHosts_skippingMalformedEntries() throws Exception {
        EmulatorConfig.LambdaServiceConfig lambda = config.services().lambda();
        when(lambda.extraHosts()).thenReturn(Optional.of(List.of(
                "localhost:host-gateway", "db.internal:10.0.0.5",
                "v6.internal:2001:db8::1", "v6end.internal:fd00::",
                "malformed", ":9.9.9.9", "trailing:")));

        Path codePath = Files.createDirectory(tempDir.resolve("extra-hosts"));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("extra-hosts-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());

        launcher.launch(fn);

        assertEquals(withSandboxNames("localhost:host-gateway", "db.internal:10.0.0.5",
                        "v6.internal:2001:db8::1", "v6end.internal:fd00::"),
                captureRealContainerSpec().extraHosts(),
                "IPv6 addresses must survive the hostname/ip split, and entries without a hostname and an ip must be "
                        + "skipped, not passed to Docker");
    }

    @Test
    void launchFunction_noExtraHostsByDefault() throws Exception {
        Path codePath = Files.createDirectory(tempDir.resolve("no-extra-hosts"));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("no-extra-hosts-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());

        launcher.launch(fn);

        assertEquals(withSandboxNames(), captureRealContainerSpec().extraHosts(),
                "no other extra hosts when the config is unset (non-Linux host in this test)");
    }

    @Test
    void launchFunction_noAwsConfigPath_noBindMount() throws Exception {
        Path codePath = Files.createDirectory(tempDir.resolve("no-aws-config"));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("no-mount-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());

        launcher.launch(fn);

        assertTrue(captureRealContainerSpec().binds().stream()
                        .noneMatch(b -> b.getVolume().getPath().equals("/opt/aws-config")),
                "no .aws bind mount when awsConfigPath is absent");
    }

    @Test
    void launchFunction_usesReadOnlyVolume_forLargeCode() throws Exception {
        Path codePath = Files.createDirectory(tempDir.resolve("large-code"));
        Files.write(codePath.resolve("bundle.bin"), new byte[8 * 1024]); // 8 KiB

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("large-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());
        fn.setCodeSha256("large-fn-sha-v1");
        when(lifecycleManager.create(any())).thenReturn("helper-123", "container-123");

        withLoweredCodeVolumeThreshold(() -> {
            launcher.launch(fn);
        });

        ContainerSpec spec = captureRealContainerSpec();
        // The real container mounts /var/task read-only from the code volume...
        Mount codeMount = varTaskVolumeMount(spec);
        assertNotNull(codeMount, "large code: /var/task should be a named-volume mount");
        assertEquals(MountType.VOLUME, codeMount.getType(), "/var/task should be a volume mount");
        assertTrue(Boolean.TRUE.equals(codeMount.getReadOnly()), "/var/task volume should be read-only");
        assertTrue(Boolean.TRUE.equals(codeMount.getVolumeOptions().getNoCopy()), "the code is in the volume already");
        assertTrue(spec.binds().isEmpty(), "large code: real container should have NO bind mounts");

        // ...and /var/task is populated ONCE via a helper container (create -> start -> copy ->
        // stopAndRemove), not copied onto the real container. The volume is populated exactly once.
        assertEquals(1, capturedRemotePaths.stream().filter("/var/task"::equals).count(),
                "/var/task should be copied exactly once (into the populate helper)");
        // Two creates: the helper + the real container. The helper is discarded.
        verify(lifecycleManager, times(2)).create(any());
        verify(lifecycleManager, atLeastOnce()).ensureVolume(any());
        verify(lifecycleManager).stopAndRemove("helper-123", null, 0);
        verify(lifecycleManager, never()).stopAndRemoveStrict(any(), any());
        InOrder order = inOrder(lifecycleManager);
        order.verify(lifecycleManager).stopAndRemove("helper-123", null, 0);
        order.verify(lifecycleManager).create(any());
        order.verify(lifecycleManager).startCreated(eq("container-123"), any());
        // A superseded code-version volume is never deleted synchronously within a single launch
        // (see the cleanupSupersededVolumes tests below for the deferred sweep; this fn has no
        // prior volume to supersede, since it's the fn's first deploy here).
        verify(lifecycleManager, never()).removeVolume(any());
    }

    @Test
    void launchFunction_failedCodeCopyImmediatelyRemovesOnlyItsHelper() throws Exception {
        Path codePath = Files.createDirectory(tempDir.resolve("failed-code-copy"));
        Files.write(codePath.resolve("bundle.bin"), new byte[8 * 1024]);
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("copy-failure");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());
        fn.setCodeSha256("copy-failure-sha");
        when(lifecycleManager.create(any())).thenReturn("helper-123");
        doThrow(new IllegalStateException("fixture copy failed"))
                .when(dockerClient).copyArchiveToContainerCmd("helper-123");

        withLoweredCodeVolumeThreshold(() -> {
            RuntimeException failure = assertThrows(RuntimeException.class, () -> launcher.launch(fn));
            assertTrue(failure.getMessage().contains("fixture copy failed"));
        });

        InOrder order = inOrder(lifecycleManager, dockerClient);
        order.verify(lifecycleManager).startCreated(eq("helper-123"), any());
        order.verify(dockerClient).copyArchiveToContainerCmd("helper-123");
        order.verify(lifecycleManager).stopAndRemove("helper-123", null, 0);
        verify(lifecycleManager, times(1)).create(any());
        verify(lifecycleManager, never()).stopAndRemoveStrict(any(), any());
        verify(lifecycleManager, never()).removeVolume(any());
        verify(runtimeApiServerFactory).release(runtimeApiServer);
        assertFalse(Files.exists(tempDir.resolve("lambda-codevol-markers")
                .resolve(ContainerLauncher.codeVolumeName(fn))));
    }

    @Test
    void launchFunction_releasesRuntimeApiServer_whenCodeVolumePopulateFails() throws Exception {
        // Regression for the runtime-api port leak: the volume path allocates a runtime-api server
        // up front (before the code-volume populate). If the populate then fails — the exact
        // cold-start-burst scenario this PR targets, where the Docker daemon rejects the helper work
        // under load — the launch must STILL release that port. Otherwise every failed attempt leaks
        // one port and the pool eventually exhausts, so launches keep failing after the daemon recovers.
        Path codePath = Files.createDirectory(tempDir.resolve("leak-code"));
        Files.write(codePath.resolve("bundle.bin"), new byte[8 * 1024]); // 8 KiB

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("leak-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());
        fn.setCodeSha256("leak-fn-sha-v1");

        // The code-volume populate fails (daemon under load), before any container is created.
        doThrow(new RuntimeException("docker daemon busy")).when(lifecycleManager).ensureVolume(any());

        withLoweredCodeVolumeThreshold(() -> {
            assertThrows(RuntimeException.class, () -> launcher.launch(fn));
        });

        // The runtime-api port allocated before the populate is released on this failure path...
        verify(runtimeApiServerFactory).release(runtimeApiServer);
        // ...and we bailed before creating or starting any container (nothing to reap).
        verify(lifecycleManager, never()).create(any());
        verify(lifecycleManager, never()).startCreated(any(), any());
    }

    @Test
    void launchFunction_reprovisionsCodeVolume_whenDockerHasNoRecordOfIt() throws Exception {
        // Regression for #2164: the "populated" bookkeeping is only ever an in-memory cache of
        // Docker's state, so a volume removed out of band (manual `docker volume rm`, or a stale
        // in-memory flag left over from a process restart racing a prune) must not be trusted.
        Path codePath = Files.createDirectory(tempDir.resolve("revalidate-code"));
        Files.write(codePath.resolve("bundle.bin"), new byte[8 * 1024]); // 8 KiB

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("revalidate-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());
        fn.setCodeSha256("revalidate-fn-sha-v1");

        // Docker never reports this volume as existing, simulating it being gone every time
        // ensureCodeVolume checks, regardless of what the in-memory flag says.
        when(lifecycleManager.volumeExists(anyString())).thenReturn(false);

        withLoweredCodeVolumeThreshold(() -> {
            launcher.launch(fn);
            launcher.launch(fn);
        });

        // Populated twice, once per launch, because the bookkeeping alone is never trusted.
        assertEquals(2, capturedRemotePaths.stream().filter("/var/task"::equals).count(),
                "each launch should repopulate since Docker never confirms the volume exists");
    }

    @Test
    void cleanupSupersededVolumes_removesPreviousVersionVolume_onceGracePeriodElapses() throws Exception {
        Path codePath = Files.createDirectory(tempDir.resolve("cleanup-code"));
        Files.write(codePath.resolve("bundle.bin"), new byte[8 * 1024]); // 8 KiB
        // No volumeExists stub needed: v1 and v2 are each a first-ever population of their own
        // distinct volume name, so populatedCodeVolumes.contains(volName) is false both times
        // ensureCodeVolume checks it, short-circuiting the volumeExists call away entirely.

        LambdaFunction v1 = new LambdaFunction();
        v1.setFunctionName("cleanup-fn");
        v1.setRuntime("nodejs20.x");
        v1.setHandler("index.handler");
        v1.setCodeLocalPath(codePath.toString());
        v1.setCodeSha256("cleanup-fn-sha-v1");
        String volumeV1 = ContainerLauncher.codeVolumeName(v1);

        LambdaFunction v2 = new LambdaFunction();
        v2.setFunctionName("cleanup-fn");
        v2.setRuntime("nodejs20.x");
        v2.setHandler("index.handler");
        v2.setCodeLocalPath(codePath.toString());
        v2.setCodeSha256("cleanup-fn-sha-v2");
        String volumeV2 = ContainerLauncher.codeVolumeName(v2);

        withLoweredCodeVolumeThreshold(() -> {
            long originalGrace = ContainerLauncher.VOLUME_CLEANUP_GRACE_MS;
            try {
                launcher.launch(v1);
                launcher.launch(v2);

                // The v1 volume is superseded but not yet cleaned up: the grace period hasn't elapsed.
                launcher.cleanupSupersededVolumes();
                verify(lifecycleManager, never()).removeVolume(volumeV1);

                // Once the grace period has (trivially) elapsed, the sweep removes exactly the
                // superseded v1 volume, not the current v2 one.
                ContainerLauncher.VOLUME_CLEANUP_GRACE_MS = -1;
                launcher.cleanupSupersededVolumes();
                verify(lifecycleManager, times(1)).removeVolume(volumeV1);
                verify(lifecycleManager, never()).removeVolume(volumeV2);
            } finally {
                ContainerLauncher.VOLUME_CLEANUP_GRACE_MS = originalGrace;
            }
        });
    }

    @Test
    void rollingBackToAPreviousCodeVersion_rescuesItsVolumeFromCleanup() throws Exception {
        // Regression: v1 -> v2 -> back to v1 (e.g. a CloudFormation rollback) resolves v1's volume
        // name again, which is already populated - a fast-path hit in ensureCodeVolume. Without
        // reconciling functionCurrentVolume/volumesPendingCleanup on that path too, v1 would stay
        // queued as superseded from the v1 -> v2 step and the next sweep would delete the volume
        // this function is actively using again.
        Path codePath = Files.createDirectory(tempDir.resolve("rollback-code"));
        Files.write(codePath.resolve("bundle.bin"), new byte[8 * 1024]); // 8 KiB

        LambdaFunction v1 = new LambdaFunction();
        v1.setFunctionName("rollback-fn");
        v1.setRuntime("nodejs20.x");
        v1.setHandler("index.handler");
        v1.setCodeLocalPath(codePath.toString());
        v1.setCodeSha256("rollback-fn-sha-v1");
        String volumeV1 = ContainerLauncher.codeVolumeName(v1);

        LambdaFunction v2 = new LambdaFunction();
        v2.setFunctionName("rollback-fn");
        v2.setRuntime("nodejs20.x");
        v2.setHandler("index.handler");
        v2.setCodeLocalPath(codePath.toString());
        v2.setCodeSha256("rollback-fn-sha-v2");
        String volumeV2 = ContainerLauncher.codeVolumeName(v2);

        // Needed for the rollback launch below: v1's volume is already populated by then, so its
        // fast path actually evaluates volumeExists instead of short-circuiting past it.
        when(lifecycleManager.volumeExists(volumeV1)).thenReturn(true);

        withLoweredCodeVolumeThreshold(() -> {
            long originalGrace = ContainerLauncher.VOLUME_CLEANUP_GRACE_MS;
            try {
                launcher.launch(v1);
                launcher.launch(v2);
                launcher.launch(v1); // roll back

                ContainerLauncher.VOLUME_CLEANUP_GRACE_MS = -1;
                launcher.cleanupSupersededVolumes();
                verify(lifecycleManager, never()).removeVolume(volumeV1);
                verify(lifecycleManager, times(1)).removeVolume(volumeV2);
            } finally {
                ContainerLauncher.VOLUME_CLEANUP_GRACE_MS = originalGrace;
            }
        });
    }

    /**
     * The sweep works from this process's own map of names, so a name it tracked can belong to
     * another resource namespace sharing the daemon: that volume is left alone, not requeued.
     */
    @Test
    void cleanupSupersededVolumes_leavesAVolumeOfAnotherResourceNamespaceAlone() throws Exception {
        Path codePath = Files.createDirectory(tempDir.resolve("cleanup-ns-code"));
        Files.write(codePath.resolve("bundle.bin"), new byte[8 * 1024]);
        LambdaFunction v1 = new LambdaFunction();
        v1.setFunctionName("cleanup-ns-fn");
        v1.setRuntime("nodejs20.x");
        v1.setHandler("index.handler");
        v1.setCodeLocalPath(codePath.toString());
        v1.setCodeSha256("cleanup-ns-fn-sha-v1");
        String volumeV1 = ContainerLauncher.codeVolumeName(v1);
        LambdaFunction v2 = new LambdaFunction();
        v2.setFunctionName("cleanup-ns-fn");
        v2.setRuntime("nodejs20.x");
        v2.setHandler("index.handler");
        v2.setCodeLocalPath(codePath.toString());
        v2.setCodeSha256("cleanup-ns-fn-sha-v2");
        when(lifecycleManager.tryVolumeLabels(volumeV1))
                .thenReturn(Optional.of(Map.of("floci_namespace", "someone-else")));

        withLoweredCodeVolumeThreshold(() -> {
            long originalGrace = ContainerLauncher.VOLUME_CLEANUP_GRACE_MS;
            try {
                ContainerLauncher.VOLUME_CLEANUP_GRACE_MS = -1;
                launcher.launch(v1);
                launcher.launch(v2);

                launcher.cleanupSupersededVolumes();
                launcher.cleanupSupersededVolumes();

                verify(lifecycleManager, never()).removeVolume(volumeV1);
                verify(lifecycleManager, times(1)).tryVolumeLabels(volumeV1);
            } finally {
                ContainerLauncher.VOLUME_CLEANUP_GRACE_MS = originalGrace;
            }
        });
    }

    @Test
    void cleanupSupersededVolumes_retriesOnALaterSweep_whenTheVolumeIsStillInUse() throws Exception {
        // Regression: removeVolume() silently no-ops when Docker refuses because the volume is
        // still in use (e.g. a slow-draining in-flight container outliving the grace period). The
        // pending-cleanup entry must not be discarded in that case, or the volume is orphaned until
        // someone manually runs `docker volume prune`- the exact problem this fix exists to avoid.
        Path codePath = Files.createDirectory(tempDir.resolve("retry-code"));
        Files.write(codePath.resolve("bundle.bin"), new byte[8 * 1024]); // 8 KiB

        LambdaFunction v1 = new LambdaFunction();
        v1.setFunctionName("retry-fn");
        v1.setRuntime("nodejs20.x");
        v1.setHandler("index.handler");
        v1.setCodeLocalPath(codePath.toString());
        v1.setCodeSha256("retry-fn-sha-v1");
        String volumeV1 = ContainerLauncher.codeVolumeName(v1);

        LambdaFunction v2 = new LambdaFunction();
        v2.setFunctionName("retry-fn");
        v2.setRuntime("nodejs20.x");
        v2.setHandler("index.handler");
        v2.setCodeLocalPath(codePath.toString());
        v2.setCodeSha256("retry-fn-sha-v2");

        // v1's volume persists (still in use) no matter how many times removal is attempted.
        when(lifecycleManager.removeVolume(volumeV1)).thenReturn(false);

        withLoweredCodeVolumeThreshold(() -> {
            long originalGrace = ContainerLauncher.VOLUME_CLEANUP_GRACE_MS;
            try {
                launcher.launch(v1);
                launcher.launch(v2);

                ContainerLauncher.VOLUME_CLEANUP_GRACE_MS = -1;
                launcher.cleanupSupersededVolumes();
                verify(lifecycleManager, times(1)).removeVolume(volumeV1);

                // A later sweep must still retry it, not have silently dropped it after the first
                // no-op'd attempt.
                launcher.cleanupSupersededVolumes();
                verify(lifecycleManager, times(2)).removeVolume(volumeV1);
            } finally {
                ContainerLauncher.VOLUME_CLEANUP_GRACE_MS = originalGrace;
            }
        });
    }

    @Test
    void cleanupAndAConcurrentRollback_areMutuallyExclusiveForTheSameVolume() throws Exception {
        // Regression: without a shared per-volume lock, a sweep that has already claimed a
        // superseded volume (removed its pending-cleanup entry) could race a concurrent rollback
        // that resolves the same volume name, marks it current, and hands it to a new container -
        // while the sweep proceeds to actually delete it underneath that launch. Proving this
        // requires real concurrency: this test forces cleanupSupersededVolumes to block mid-deletion
        // (still holding the volume's lock) and asserts a concurrent rollback blocks too, rather than
        // racing past it.
        Path codePath = Files.createDirectory(tempDir.resolve("race-code"));
        Files.write(codePath.resolve("bundle.bin"), new byte[8 * 1024]); // 8 KiB

        LambdaFunction v1 = new LambdaFunction();
        v1.setFunctionName("race-fn");
        v1.setRuntime("nodejs20.x");
        v1.setHandler("index.handler");
        v1.setCodeLocalPath(codePath.toString());
        v1.setCodeSha256("race-fn-sha-v1");
        String volumeV1 = ContainerLauncher.codeVolumeName(v1);

        LambdaFunction v2 = new LambdaFunction();
        v2.setFunctionName("race-fn");
        v2.setRuntime("nodejs20.x");
        v2.setHandler("index.handler");
        v2.setCodeLocalPath(codePath.toString());
        v2.setCodeSha256("race-fn-sha-v2");

        when(lifecycleManager.volumeExists(volumeV1)).thenReturn(true);

        CountDownLatch cleanupHoldingLock = new CountDownLatch(1);
        CountDownLatch releaseCleanup = new CountDownLatch(1);
        doAnswer(inv -> {
            cleanupHoldingLock.countDown();
            // Blocks here while still holding volumeV1's per-volume lock, simulating a slow delete.
            assertTrue(releaseCleanup.await(5, TimeUnit.SECONDS),
                    "test did not release cleanup in time");
            return null;
        }).when(lifecycleManager).removeVolume(volumeV1);

        withLoweredCodeVolumeThreshold(() -> {
            long originalGrace = ContainerLauncher.VOLUME_CLEANUP_GRACE_MS;
            try {
                launcher.launch(v1);
                launcher.launch(v2);
                ContainerLauncher.VOLUME_CLEANUP_GRACE_MS = -1;

                Thread cleanupThread = new Thread(launcher::cleanupSupersededVolumes);
                cleanupThread.start();
                assertTrue(cleanupHoldingLock.await(5, TimeUnit.SECONDS),
                        "cleanup never reached removeVolume");

                AtomicBoolean rollbackReturned =
                        new AtomicBoolean(false);
                Thread rollbackThread = new Thread(() -> {
                    launcher.launch(v1);
                    rollbackReturned.set(true);
                });
                rollbackThread.start();

                // Give the rollback every chance to (wrongly) proceed if the lock weren't shared.
                Thread.sleep(200);
                assertFalse(rollbackReturned.get(),
                        "rollback must block while cleanup holds the volume's lock, not race past it");

                releaseCleanup.countDown();
                cleanupThread.join(5000);
                rollbackThread.join(5000);
                assertTrue(rollbackReturned.get(), "rollback should complete once cleanup releases the lock");
            } finally {
                ContainerLauncher.VOLUME_CLEANUP_GRACE_MS = originalGrace;
            }
        });
    }

    @Test
    void cleanupSkipsAVolumeStillInFlight_evenPastItsGracePeriod() throws Exception {
        // Regression: a launch that has resolved its code volume (ensureCodeVolume returned, its
        // per-volume lock released) but hasn't yet reached lifecycleManager.create() has no real
        // Docker container-to-volume reference for removeVolume's own in-use check to protect - and
        // create() itself has no proven upper bound (observed ~80s under daemon load, longer than
        // the default 60s grace period). This forces a second launch of v1 to block right before
        // create() while a redeploy to v2 supersedes its volume and the grace period is made to
        // elapse instantly, then asserts cleanup does NOT delete v1's volume while that launch is
        // still in flight - only once it completes and releases its reference.
        Path codePath = Files.createDirectory(tempDir.resolve("inflight-code"));
        Files.write(codePath.resolve("bundle.bin"), new byte[8 * 1024]); // 8 KiB

        LambdaFunction v1 = new LambdaFunction();
        v1.setFunctionName("inflight-fn");
        v1.setRuntime("nodejs20.x");
        v1.setHandler("index.handler");
        v1.setCodeLocalPath(codePath.toString());
        v1.setCodeSha256("inflight-fn-sha-v1");
        String volumeV1 = ContainerLauncher.codeVolumeName(v1);

        LambdaFunction v2 = new LambdaFunction();
        v2.setFunctionName("inflight-fn");
        v2.setRuntime("nodejs20.x");
        v2.setHandler("index.handler");
        v2.setCodeLocalPath(codePath.toString());
        v2.setCodeSha256("inflight-fn-sha-v2");

        // Needed for the delayed re-launch below: v1's volume is already populated by then, so its
        // fast path actually evaluates volumeExists instead of short-circuiting past it.
        when(lifecycleManager.volumeExists(volumeV1)).thenReturn(true);

        withLoweredCodeVolumeThreshold(() -> {
            long originalGrace = ContainerLauncher.VOLUME_CLEANUP_GRACE_MS;
            try {

                // Pre-populate v1's volume with an ordinary launch, before installing the create()
                // blocking stub below - otherwise that stub would catch populateCodeVolume's own
                // helper-container create() call instead of the real container's.
                launcher.launch(v1);

                CountDownLatch launchReachedCreate = new CountDownLatch(1);
                CountDownLatch releaseLaunch = new CountDownLatch(1);
                AtomicBoolean blockedOnce = new AtomicBoolean(false);
                doAnswer(inv -> {
                    if (blockedOnce.compareAndSet(false, true)) {
                        // Only the delayed re-launch of v1 (the first caller after this stub is
                        // installed) blocks here; v2's later launch below must not, or the test would
                        // deadlock itself waiting on its own main thread to release the latch.
                        launchReachedCreate.countDown();
                        assertTrue(releaseLaunch.await(5, TimeUnit.SECONDS),
                                "test did not release the delayed launch in time");
                    }
                    return "container-123";
                }).when(lifecycleManager).create(any());

                Thread launchThread = new Thread(() -> launcher.launch(v1));
                launchThread.start();
                assertTrue(launchReachedCreate.await(5, TimeUnit.SECONDS),
                        "v1's delayed re-launch never reached create()");

                assertEquals(1, launcher.inFlightCount(volumeV1),
                        "ensureCodeVolume must mark the volume in-flight before create() confirms it");

                // A redeploy resolves v2 and supersedes v1's volume while v1's own launch is still stuck.
                launcher.launch(v2);
                ContainerLauncher.VOLUME_CLEANUP_GRACE_MS = -1; // grace period elapses instantly

                launcher.cleanupSupersededVolumes();
                verify(lifecycleManager, never()).removeVolume(volumeV1);

                // Let the delayed launch finish; it releases its in-flight reference on success.
                releaseLaunch.countDown();
                launchThread.join(5000);
                assertEquals(0, launcher.inFlightCount(volumeV1),
                        "in-flight count must be released once create() succeeds");

                // Nothing is in flight anymore, so a later sweep is free to actually delete it.
                launcher.cleanupSupersededVolumes();
                verify(lifecycleManager, times(1)).removeVolume(volumeV1);
            } finally {
                ContainerLauncher.VOLUME_CLEANUP_GRACE_MS = originalGrace;
            }
        });
    }

    @Test
    void concurrentRedeploysOfTheSameFunction_serializeTheCurrentVolumeTransition() throws Exception {
        // Regression: functionCurrentVolume/volumesPendingCleanup reconciliation ran under the
        // per-volume lock only, but two code versions of the same function resolve to two different
        // volume names and so hold two different per-volume locks - meaning that reconciliation
        // could interleave across a rapid back-to-back redeploy (v2 then v3), leaving the actually-
        // current v3 volume mistakenly queued for cleanup while stale v2 stayed recorded as current.
        // The three statements involved (remove pending-cleanup entry, swap in the new current
        // volume, queue whatever was displaced) are plain map operations with no interception point
        // inside them, so forcing that exact interleaving isn't reliably doable in a test. This
        // instead verifies the fix's actual mechanism directly - a concurrent launch for a second
        // code version of the same function must block on the same per-function lock object while
        // another is still transitioning - the same style cleanupAndAConcurrentRollback... already
        // uses to prove the per-volume lock.
        Path codePath = Files.createDirectory(tempDir.resolve("xfn-code"));
        Files.write(codePath.resolve("bundle.bin"), new byte[8 * 1024]); // 8 KiB

        LambdaFunction v1 = new LambdaFunction();
        v1.setFunctionName("xfn");
        v1.setRuntime("nodejs20.x");
        v1.setHandler("index.handler");
        v1.setCodeLocalPath(codePath.toString());
        v1.setCodeSha256("xfn-sha-v1");

        withLoweredCodeVolumeThreshold(() -> {

            Object functionLock = launcher.functionVolumeTransitionLockFor("xfn");
            CountDownLatch testHoldingLock = new CountDownLatch(1);
            CountDownLatch releaseLock = new CountDownLatch(1);
            Thread holderThread = new Thread(() -> {
                synchronized (functionLock) {
                    testHoldingLock.countDown();
                    try {
                        assertTrue(releaseLock.await(5, TimeUnit.SECONDS),
                                "test did not release the function lock in time");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            });
            holderThread.start();
            assertTrue(testHoldingLock.await(5, TimeUnit.SECONDS),
                    "test thread never acquired the function lock");

            AtomicBoolean launchReturned = new AtomicBoolean(false);
            Thread launchThread = new Thread(() -> {
                launcher.launch(v1);
                launchReturned.set(true);
            });
            launchThread.start();

            // Give the launch every chance to (wrongly) proceed if the transition weren't guarded
            // by this same lock.
            Thread.sleep(200);
            assertFalse(launchReturned.get(),
                    "launch must block on the function lock while another holder has it, not race past it");

            releaseLock.countDown();
            holderThread.join(5000);
            launchThread.join(5000);
            assertTrue(launchReturned.get(), "launch should complete once the function lock is released");
        });
    }

    @Test
    void codeVolumeLocks_isNeverPruned_evenAfterCleanupDeletesTheVolume() throws Exception {
        // Regression: pruning a volume's lock entry while a waiter still held a reference to the
        // removed entry's lock object let a third caller's computeIfAbsent create a *different* lock
        // object for the same volume name, so the waiter (once granted the old lock) and that third
        // caller (holding the new one) could run their supposedly mutually-exclusive sections
        // concurrently - defeating the whole point. The actual JVM interleaving needed to trigger
        // that is timing-dependent and not reliably forceable in a test, so this instead verifies the
        // fix's real invariant directly: the lock entry must survive a full populate-then-delete
        // cycle unchanged, which is what actually guarantees computeIfAbsent always returns the same
        // object for a given volume name for the life of the process.
        Path codePath = Files.createDirectory(tempDir.resolve("lock-persist-code"));
        Files.write(codePath.resolve("bundle.bin"), new byte[8 * 1024]); // 8 KiB

        LambdaFunction v1 = new LambdaFunction();
        v1.setFunctionName("lock-persist-fn");
        v1.setRuntime("nodejs20.x");
        v1.setHandler("index.handler");
        v1.setCodeLocalPath(codePath.toString());
        v1.setCodeSha256("lock-persist-fn-sha-v1");
        String volumeV1 = ContainerLauncher.codeVolumeName(v1);

        LambdaFunction v2 = new LambdaFunction();
        v2.setFunctionName("lock-persist-fn");
        v2.setRuntime("nodejs20.x");
        v2.setHandler("index.handler");
        v2.setCodeLocalPath(codePath.toString());
        v2.setCodeSha256("lock-persist-fn-sha-v2");

        withLoweredCodeVolumeThreshold(() -> {
            long originalGrace = ContainerLauncher.VOLUME_CLEANUP_GRACE_MS;
            try {
                launcher.launch(v1);
                assertTrue(launcher.hasCodeVolumeLock(volumeV1), "lock must exist right after populate");

                launcher.launch(v2); // supersedes v1's volume, queues it for cleanup
                ContainerLauncher.VOLUME_CLEANUP_GRACE_MS = -1;
                launcher.cleanupSupersededVolumes(); // deletes v1's volume for real

                assertTrue(launcher.hasCodeVolumeLock(volumeV1),
                        "lock must still exist even after the volume itself was deleted - "
                                + "pruning it here is exactly the bug this test guards against");
            } finally {
                ContainerLauncher.VOLUME_CLEANUP_GRACE_MS = originalGrace;
            }
        });
    }

    /** Builds a tar archive matching what {@code docker cp}/{@code copyArchiveFromContainerCmd}
     *  returns for a directory: the directory itself as a leading entry, then each name as a direct
     *  child, executable. */
    private static byte[] tarOf(String... binaryNames) throws IOException {
        LinkedHashMap<String, Boolean> entries = new LinkedHashMap<>();
        for (String name : binaryNames) {
            entries.put(name, true);
        }
        return tarOfRaw(entries);
    }

    /** Like {@link #tarOf}, but lets each entry's executable bit be controlled individually
     *  (name -> executable), so filtering logic (non-executable files, nested paths) can be
     *  exercised. Names containing "/" are written as-is (not prefixed), to model entries nested
     *  more than one level below the extensions directory. */
    private static byte[] tarOfRaw(Map<String, Boolean> nameToExecutable) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (TarArchiveOutputStream tar = new TarArchiveOutputStream(bos)) {
            TarArchiveEntry dir = new TarArchiveEntry("extensions/");
            tar.putArchiveEntry(dir);
            tar.closeArchiveEntry();
            for (Map.Entry<String, Boolean> e : nameToExecutable.entrySet()) {
                TarArchiveEntry entry = new TarArchiveEntry("extensions/" + e.getKey());
                entry.setMode(e.getValue() ? 0100755 : 0100644); // executable vs. non-executable regular file
                entry.setSize(0);
                tar.putArchiveEntry(entry);
                tar.closeArchiveEntry();
            }
        }
        return bos.toByteArray();
    }

    /** Stubs container-123's /opt/extensions listing (via the Docker archive API, not exec) to
     *  return the given binary names, and stubs exec of each resulting /opt/extensions/<name> path
     *  to succeed immediately. */
    private List<ExecCreateCmd> stubExtensionDiscovery(String... binaryNames) throws IOException {
        return stubExtensionDiscoveryFromTar(tarOf(binaryNames));
    }

    /** Same as {@link #stubExtensionDiscovery}, but takes a caller-built tar so tests can exercise
     *  {@code listExtensionBinaries}' entry filtering (non-executable files, nested paths) rather
     *  than only the convenience all-executable-direct-children shape. Returns the {@code ExecCreateCmd}
     *  mock for each launched binary, in launch order — pass it to {@link #capturedLaunchPaths} after
     *  calling {@code launch()} to assert on exactly which discovered names were (and weren't) launched. */
    private List<ExecCreateCmd> stubExtensionDiscoveryFromTar(byte[] tar) {
        CopyArchiveFromContainerCmd copyCmd = mock(CopyArchiveFromContainerCmd.class);
        when(copyCmd.exec()).thenReturn(new ByteArrayInputStream(tar));
        when(dockerClient.copyArchiveFromContainerCmd("container-123", "/opt/extensions"))
                .thenReturn(copyCmd);

        List<ExecCreateCmd> launchCmds = new ArrayList<>();
        lenient().when(dockerClient.execCreateCmd("container-123"))
                .thenAnswer(invocation -> {
                    ExecCreateCmd launchCmd = mock(ExecCreateCmd.class, withSettings().defaultAnswer(RETURNS_SELF));
                    ExecCreateCmdResponse launchResponse = mock(ExecCreateCmdResponse.class);
                    when(launchResponse.getId()).thenReturn("exec-launch-" + UUID.randomUUID());
                    when(launchCmd.exec()).thenReturn(launchResponse);
                    launchCmds.add(launchCmd);
                    return launchCmd;
                });
        lenient().when(streamingDockerClient.execStartCmd(launchedExecId()))
                .thenAnswer(invocation -> {
                    ExecStartCmd start = mock(ExecStartCmd.class);
                    when(start.exec(any())).thenAnswer(startInvocation -> {
                        @SuppressWarnings("unchecked")
                        ResultCallback<Frame> cb = startInvocation.getArgument(0);
                        cb.onComplete();
                        return cb;
                    });
                    return start;
                });
        // launcher.launch(fn) populates this list after this method returns.
        return launchCmds;
    }

    /** Matches the id of an exec {@link #stubExtensionDiscoveryFromTar} created for an extension launch. */
    private static String launchedExecId() {
        return argThat(id -> id != null && id.startsWith("exec-launch-"));
    }

    /** Overrides the default exec-start stub so the callback the launcher supplies is driven with a
     *  real STDOUT {@link Frame} carrying {@code output}, exercising the frame-to-CloudWatch path
     *  rather than only completing the callback. */
    private void stubExecStartEmittingFrame(String output) {
        lenient().when(streamingDockerClient.execStartCmd(launchedExecId()))
                .thenAnswer(invocation -> {
                    ExecStartCmd start = mock(ExecStartCmd.class);
                    when(start.exec(any())).thenAnswer(startInvocation -> {
                        @SuppressWarnings("unchecked")
                        ResultCallback<Frame> cb = startInvocation.getArgument(0);
                        cb.onNext(new Frame(StreamType.STDOUT, output.getBytes(StandardCharsets.UTF_8)));
                        cb.onComplete();
                        return cb;
                    });
                    return start;
                });
    }

    /** Extracts the single command-line argument each mock in {@code launchCmds} was called with
     *  via {@code withCmd(String...)}, in call order — the {@code /opt/extensions/<name>} path
     *  each discovered extension binary was launched with. */
    private static List<String> capturedLaunchPaths(List<ExecCreateCmd> launchCmds) {
        List<String> paths = new ArrayList<>();
        for (ExecCreateCmd cmd : launchCmds) {
            ArgumentCaptor<String[]> captor = ArgumentCaptor.forClass(String[].class);
            verify(cmd).withCmd(captor.capture());
            paths.add(captor.getValue()[0]);
        }
        return paths;
    }

    @Test
    void launchFunction_discoversAndLaunchesExtensionBinaries() throws Exception {
        stubExtensionDiscovery("lambda-adapter");

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("with-extension-fn");
        fn.setPackageType("Image");
        fn.setImageUri("123456789012.dkr.ecr.us-east-1.amazonaws.com/repo:latest");

        launcher.launch(fn);

        // The extension binary was discovered via the archive API and execed by its full
        // /opt/extensions path, after the container was started (real AWS starts extensions once
        // the container is up, alongside the runtime).
        verify(dockerClient).copyArchiveFromContainerCmd("container-123", "/opt/extensions");
        verify(dockerClient, atLeastOnce()).execCreateCmd(eq("container-123"));

        InOrder inOrder = inOrder(lifecycleManager, dockerClient);
        inOrder.verify(lifecycleManager).startCreated(eq("container-123"), any());
        inOrder.verify(dockerClient).copyArchiveFromContainerCmd("container-123", "/opt/extensions");
        inOrder.verify(dockerClient, atLeastOnce()).execCreateCmd("container-123");
    }

    // Catches: the extension exec or the exit watch running on the control-plane client, where
    // each warm container would hold a lease for its whole lifetime and starve short Docker calls.
    @Test
    void launchFunction_holdsExtensionAndExitStreamsOnTheStreamingClient() throws Exception {
        stubExtensionDiscovery("lambda-adapter");
        WaitContainerCmd wait = mock(WaitContainerCmd.class);
        when(streamingDockerClient.waitContainerCmd("container-123")).thenReturn(wait);
        when(wait.exec(any())).thenAnswer(invocation -> invocation.getArgument(0));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("streaming-pool-fn");
        fn.setPackageType("Image");
        fn.setImageUri("123456789012.dkr.ecr.us-east-1.amazonaws.com/repo:latest");

        launcher.launch(fn);

        verify(streamingDockerClient).execStartCmd(launchedExecId());
        verify(streamingDockerClient).waitContainerCmd("container-123");
        verify(dockerClient, never()).execStartCmd(anyString());
        verify(dockerClient, never()).waitContainerCmd(anyString());
    }

    /**
     * Extension stdout/stderr must reach the function's CloudWatch log group. `docker logs` — and
     * therefore ContainerLogStreamer.attach(), which uses logContainerCmd — only covers the
     * container's PID 1 output, so an exec's stream never reaches the container log. Without
     * explicit forwarding an observability extension's output is dropped entirely.
     *
     * <p>Uses a real ContainerLogStreamer over a mocked CloudWatchLogsService so the assertion
     * covers the actual frame-to-log-event path rather than just that a mock was called.
     */
    @Test
    void launchFunction_forwardsExtensionOutputToCloudWatchLogs() throws Exception {
        CloudWatchLogsService cloudWatchLogs = mock(CloudWatchLogsService.class);
        ContainerReachableEndpoint reachableEndpoint =
                new ContainerReachableEndpoint(config, dockerHostResolver, embeddedDnsServer, null, 4566);
        ContainerLauncher launcherWithRealStreamer = new ContainerLauncher(
                new ContainerBuilder(config, dockerHostResolver, embeddedDnsServer),
                lifecycleManager,
                streamingDockerClient,
                dockerHttp,
                new ContainerLogStreamer(streamingDockerClient, new CloudWatchLogsContainerLogSink(cloudWatchLogs)),
                imageResolver, runtimeApiServerFactory, dockerHostResolver, config, regionResolver,
                ecrRegistryManager,
                mock(LambdaLayerService.class),
                new LaunchedContainerAwsEnv(reachableEndpoint),
                executionRoleCredentials, ec2Service, efsService, mock(DockerExitEvents.class));

        stubExtensionDiscovery("otel-collector");
        // Feed a real stdout frame through whatever callback the launcher hands to execStartCmd.
        stubExecStartEmittingFrame("extension started on :8080\n");

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("observability-fn");
        fn.setPackageType("Image");
        fn.setFunctionArn("arn:aws:lambda:us-east-1:555555555555:function:observability-fn");
        fn.setImageUri("123456789012.dkr.ecr.us-east-1.amazonaws.com/repo:latest");

        launcherWithRealStreamer.launch(fn);

        // The frame became a CloudWatch log event in the function owner's log group even though
        // the launcher is not running inside an HTTP request scope.
        ArgumentCaptor<List<Map<String, Object>>> events = ArgumentCaptor.forClass(List.class);
        verify(cloudWatchLogs, atLeastOnce()).putLogEventsForAccount(
                eq("555555555555"), eq("/aws/lambda/observability-fn"), anyString(),
                events.capture(), anyString());
        assertTrue(events.getAllValues().stream()
                        .flatMap(List::stream)
                        .anyMatch(e -> "extension started on :8080".equals(e.get("message"))),
                "extension stdout must be forwarded to the function's CloudWatch log group");
    }

    @Test
    void launchFunction_letsTelemetryReachOnlyItsOwnContainer() {
        ContainerNetwork network = mock(ContainerNetwork.class);
        when(network.getIpAddress()).thenReturn("172.18.0.7");
        ContainerNetwork unattached = mock(ContainerNetwork.class);
        when(unattached.getIpAddress()).thenReturn("");
        when(lifecycleManager.networksOf("container-123"))
                .thenReturn(Map.of("floci", network, "none", unattached));
        LambdaFunction fn = imageFunction();
        fn.setVersion("7");
        fn.setMemorySize(512);
        fn.setLogFormat("JSON");

        launcher.launch(fn);

        ArgumentCaptor<TelemetrySource> source = ArgumentCaptor.forClass(TelemetrySource.class);
        InOrder order = inOrder(runtimeApiServer, lifecycleManager);
        order.verify(runtimeApiServer).enableTelemetry(source.capture());
        order.verify(lifecycleManager).startCreated(eq("container-123"), any());
        verify(lifecycleManager, never()).networksOf(anyString());
        assertEquals(Set.of("172.18.0.7"), source.getValue().containerAddresses().get());
        assertEquals("7", source.getValue().functionVersion());
        assertEquals(512, source.getValue().memorySizeMb());
        assertTrue(source.getValue().jsonLogs());
        assertFalse(source.getValue().provisioned());
    }

    @Test
    void launchFunction_onTheHostNetwork_doesNotOpenTelemetryListenersToIt() {
        when(config.services().lambda().dockerNetwork()).thenReturn(Optional.of("host"));

        launcher.launch(imageFunction());

        assertTrue(captureRealContainerSpec().extraHosts().stream()
                .noneMatch(entry -> entry.startsWith("sandbox")));
    }

    @Test
    void launchFunction_reportsAnExtensionAsGoneOnlyOnceItsProcessEnded() throws Exception {
        InspectExecCmd inspect = mock(InspectExecCmd.class);
        InspectExecResponse running = mock(InspectExecResponse.class);
        when(running.isRunning()).thenReturn(true);
        InspectExecResponse finished = mock(InspectExecResponse.class);
        when(finished.isRunning()).thenReturn(false);
        when(inspect.exec()).thenThrow(new DockerException("daemon is busy", 500))
                .thenReturn(running).thenReturn(finished);
        when(runtimeApiServer.awaitStopped(anyLong())).thenReturn(false);

        endOutputOfLaunchedExtension(inspect);

        verify(runtimeApiServer, timeout(5000)).extensionExited("probe-extension");
        verify(inspect, times(3)).exec();
        verify(runtimeApiServer, times(2)).awaitStopped(longThat(delayMs -> delayMs > 0));
    }

    @Test
    void launchFunction_reportsAnExtensionAsGoneWithItsContainer() throws Exception {
        InspectExecCmd inspect = mock(InspectExecCmd.class);
        when(inspect.exec()).thenThrow(new NotFoundException("No such exec instance"));

        endOutputOfLaunchedExtension(inspect);

        verify(runtimeApiServer, timeout(5000)).extensionExited("probe-extension");
    }

    @Test
    void launchFunction_stopsAskingForAnExtensionOnceTheEnvironmentStops() throws Exception {
        InspectExecCmd inspect = mock(InspectExecCmd.class);
        when(inspect.exec()).thenThrow(new DockerException("daemon is busy", 500));

        endOutputOfLaunchedExtension(inspect);

        verify(runtimeApiServer, timeout(5000)).awaitStopped(anyLong());
        verify(inspect, after(300).times(1)).exec();
        verify(runtimeApiServer, never()).extensionExited(anyString());
    }

    @Test
    void launchFunction_asksForAnExtensionOffTheThreadThatReadsItsOutput() throws Exception {
        InspectExecCmd inspect = mock(InspectExecCmd.class);
        CompletableFuture<Thread> asking = new CompletableFuture<>();
        when(inspect.exec()).thenAnswer(ignored -> {
            asking.complete(Thread.currentThread());
            throw new NotFoundException("No such exec instance");
        });

        endOutputOfLaunchedExtension(inspect);

        assertNotEquals(Thread.currentThread(), asking.get(5, TimeUnit.SECONDS));
    }

    private void endOutputOfLaunchedExtension(InspectExecCmd inspect) throws Exception {
        stubExtensionDiscovery("probe-extension");
        when(dockerClient.inspectExecCmd(launchedExecId())).thenReturn(inspect);
        launcher.launch(imageFunction());
        ArgumentCaptor<Runnable> ended = ArgumentCaptor.forClass(Runnable.class);
        verify(logStreamer).execLineCallbackForAccount(anyString(), anyString(), anyString(), anyString(),
                anyString(), any(), ended.capture());
        ended.getValue().run();
    }

    /**
     * The log group and stream must exist before extensions are launched: they can log immediately,
     * and putLogEvents against a missing stream is swallowed at debug level — silently losing
     * exactly the early startup output this forwarding exists to capture.
     */
    @Test
    void launchFunction_createsLogGroupBeforeLaunchingExtensions() throws Exception {
        stubExtensionDiscovery("lambda-adapter");

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("ordering-fn");
        fn.setPackageType("Image");
        fn.setImageUri("123456789012.dkr.ecr.us-east-1.amazonaws.com/repo:latest");

        launcher.launch(fn);

        InOrder inOrder = inOrder(logStreamer, dockerClient);
        inOrder.verify(logStreamer).ensureLogGroupAndStreamForAccount(
                eq("000000000000"), eq("/aws/lambda/ordering-fn"), anyString(), anyString());
        inOrder.verify(dockerClient, atLeastOnce()).execCreateCmd("container-123");
    }

    /**
     * The init-readiness barrier abanna asked for on PR #1773: extension processes are started as
     * detached execs, so without waiting the caller could enqueue the first invocation before an
     * extension was ready for it and the adapter would silently miss that invoke. The launch must
     * arm the barrier with the discovered binary count *before* starting any exec (so a
     * fast-starting extension can't become ready before there is a latch to count it down), and
     * must not return until the extensions are init-ready.
     */
    @Test
    void launchFunction_waitsForExtensionsToBecomeReadyBeforeReturning() throws Exception {
        stubExtensionDiscovery("lambda-adapter", "otel-collector");

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("barrier-fn");
        fn.setPackageType("Image");
        fn.setImageUri("123456789012.dkr.ecr.us-east-1.amazonaws.com/repo:latest");

        // Readiness is delayed: awaitExtensionsReady only reports success after a pause, standing
        // in for extension processes that take a moment to start up and poll for their first event.
        AtomicBoolean readinessComplete = new AtomicBoolean(false);
        when(runtimeApiServer.awaitExtensionsReady(anyLong())).thenAnswer(inv -> {
            Thread.sleep(150);
            readinessComplete.set(true);
            return true;
        });

        launcher.launch(fn);

        assertTrue(readinessComplete.get(),
                "launch() must not return before the extensions are init-ready");

        // The barrier is armed with the number of binaries actually discovered, and armed before
        // any extension process is started.
        verify(runtimeApiServer).expectExtensions(2);
        InOrder inOrder = inOrder(runtimeApiServer, dockerClient);
        inOrder.verify(runtimeApiServer).expectExtensions(2);
        inOrder.verify(dockerClient, atLeastOnce()).execCreateCmd("container-123");
        inOrder.verify(runtimeApiServer).awaitExtensionsReady(anyLong());
    }

    /**
     * A slow or crashed extension must degrade to "invocations run without it", not fail the whole
     * function launch — the same outcome as before the barrier existed.
     */
    @Test
    void launchFunction_extensionReadinessTimeout_doesNotFailLaunch() throws Exception {
        stubExtensionDiscovery("never-registers");

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("timeout-fn");
        fn.setPackageType("Image");
        fn.setImageUri("123456789012.dkr.ecr.us-east-1.amazonaws.com/repo:latest");

        when(runtimeApiServer.awaitExtensionsReady(anyLong())).thenReturn(false);

        ContainerHandle handle = launcher.launch(fn);

        assertNotNull(handle, "a readiness timeout must not fail the launch");
        assertEquals("container-123", handle.getContainerId());
    }

    /**
     * The common case — no /opt/extensions directory — must not wait at all: the barrier is armed
     * with zero and the launch proceeds immediately.
     */
    @Test
    void launchFunction_noExtensions_armsBarrierWithZeroAndDoesNotBlock() throws Exception {
        CopyArchiveFromContainerCmd copyCmd = mock(CopyArchiveFromContainerCmd.class);
        when(copyCmd.exec()).thenThrow(new NotFoundException("no such directory"));
        when(dockerClient.copyArchiveFromContainerCmd("container-123", "/opt/extensions"))
                .thenReturn(copyCmd);

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("no-extension-fn");
        fn.setPackageType("Image");
        fn.setImageUri("123456789012.dkr.ecr.us-east-1.amazonaws.com/repo:latest");

        launcher.launch(fn);

        verify(runtimeApiServer).expectExtensions(0);
    }

    @Test
    void launchFunction_noExtensionsDirectory_doesNotFailLaunch() throws Exception {
        CopyArchiveFromContainerCmd copyCmd = mock(CopyArchiveFromContainerCmd.class);
        when(copyCmd.exec()).thenThrow(new NotFoundException("no such directory"));
        when(dockerClient.copyArchiveFromContainerCmd("container-123", "/opt/extensions"))
                .thenReturn(copyCmd);

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("no-extension-fn");
        fn.setPackageType("Image");
        fn.setImageUri("123456789012.dkr.ecr.us-east-1.amazonaws.com/repo:latest");

        launcher.launch(fn);

        // The discovery probe still runs (best-effort), but nothing beyond it — no extension
        // binary path is ever execed since the directory doesn't exist.
        verify(dockerClient, never()).execCreateCmd("container-123");
    }

    @Test
    void launchFunction_extensionDiscovery_filtersNonExecutableAndNestedEntries() throws Exception {
        LinkedHashMap<String, Boolean> entries = new LinkedHashMap<>();
        entries.put("lambda-adapter", true);           // direct child, executable: launched
        entries.put("README.md", false);                // direct child, not executable: skipped
        entries.put("nested/inner-binary", true);        // nested (not a direct child): skipped
        List<ExecCreateCmd> launchCmds = stubExtensionDiscoveryFromTar(tarOfRaw(entries));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("mixed-extensions-fn");
        fn.setPackageType("Image");
        fn.setImageUri("123456789012.dkr.ecr.us-east-1.amazonaws.com/repo:latest");

        launcher.launch(fn);

        assertEquals(List.of("/opt/extensions/lambda-adapter"), capturedLaunchPaths(launchCmds),
                "only the direct, executable entry should be launched");
    }

    @Test
    void launchFunction_multipleExtensionBinaries_allDiscoveredAndLaunched() throws Exception {
        List<ExecCreateCmd> launchCmds = stubExtensionDiscoveryFromTar(tarOf("lambda-adapter", "otel-collector"));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("multi-extension-fn");
        fn.setPackageType("Image");
        fn.setImageUri("123456789012.dkr.ecr.us-east-1.amazonaws.com/repo:latest");

        launcher.launch(fn);

        assertEquals(List.of("/opt/extensions/lambda-adapter", "/opt/extensions/otel-collector"),
                capturedLaunchPaths(launchCmds));
    }
    private static void withLoweredCodeVolumeThreshold(ThrowingRunnable action) throws Exception {
        long original = ContainerLauncher.CODE_VOLUME_MIN_BYTES;
        try {
            ContainerLauncher.CODE_VOLUME_MIN_BYTES = 4 * 1024;
            action.run();
        } finally {
            ContainerLauncher.CODE_VOLUME_MIN_BYTES = original;
        }
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }
}
