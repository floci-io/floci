package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CopyArchiveToContainerCmd;
import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.command.CreateContainerResponse;
import com.github.dockerjava.api.command.InspectImageCmd;
import com.github.dockerjava.api.command.InspectImageResponse;
import com.github.dockerjava.api.command.InspectVolumeResponse;
import com.github.dockerjava.api.command.ListContainersCmd;
import com.github.dockerjava.api.command.ListVolumesCmd;
import com.github.dockerjava.api.command.ListVolumesResponse;
import com.github.dockerjava.api.command.RemoveContainerCmd;
import com.github.dockerjava.api.command.RemoveVolumeCmd;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerConfig;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Mount;
import io.floci.aws.config.ContainerCaBundle;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsConfigSource;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.docker.ContainerDetector;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Every emulator-created container passes through {@link ContainerLifecycleManager#create}, so
 * asserting the CA trust here covers Lambda, ECS, MWAA, Flink, RDS and the rest by construction.
 */
@ExtendWith(MockitoExtension.class)
@ResourceLock(ParallelLocks.TLS_CONFIG)
class ContainerLifecycleManagerCaBundleTest {

    private static final String BUNDLE_PEM = "-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----\n";
    private static final String HTTPS_FLOCI = "https://localhost.floci.io:4566";
    private static final List<String> SDK_ENV = List.of("FLOCI_HOSTNAME=localhost.floci.io",
            "FLOCI_ENDPOINT=http://localhost.floci.io:4566", "AWS_ENDPOINT_URL=http://localhost.floci.io:4566");

    @Mock DockerClient dockerClient;
    @Mock ImageCacheService imageCacheService;
    @Mock ContainerDetector containerDetector;
    @Mock EmulatorConfig config;
    @Mock EmulatorConfig.DockerConfig dockerConfig;
    @Mock EmulatorConfig.TlsConfig tlsConfig;
    @Mock EmulatorConfig.StorageConfig storageConfig;

    @TempDir Path tempDir;

    @BeforeEach
    void setUp() {
        forgetBootstrapTlsDir();
        lenient().when(config.docker()).thenReturn(dockerConfig);
        lenient().when(dockerConfig.resourceNamespace()).thenReturn(Optional.empty());
        lenient().when(config.tls()).thenReturn(tlsConfig);
        lenient().when(config.storage()).thenReturn(storageConfig);
        lenient().when(storageConfig.persistentPath()).thenReturn(tempDir.toString());
        lenient().when(imageCacheService.ensureImageExists(any())).thenAnswer(invocation -> invocation.getArgument(0));
    }

    @AfterEach
    void forgetBootstrapTlsDir() {
        // TlsConfigSource.resolvedTlsDir is static: a TLS-on bootstrap run by another test class
        // in this JVM would otherwise steer the bundle lookup at that test's directory.
        System.setProperty("floci.tls.enabled", "false");
        new TlsConfigSource();
        System.clearProperty("floci.tls.enabled");
    }

    @Test
    void tlsOnCopiesTheBundleAndAppendsTheTrustEnvAfterTheSpecEnv() throws Exception {
        when(tlsConfig.enabled()).thenReturn(true);
        writeBundle();
        CreateContainerCmd createCmd = stubCreateContainer();
        CopyArchiveToContainerCmd copyCmd = mock(CopyArchiveToContainerCmd.class, RETURNS_SELF);
        when(dockerClient.copyArchiveToContainerCmd("container-id")).thenReturn(copyCmd);
        List<InputStream> streams = new ArrayList<>();
        when(copyCmd.withTarInputStream(any(InputStream.class))).thenAnswer(invocation -> {
            streams.add(invocation.getArgument(0));
            return copyCmd;
        });
        when(copyCmd.exec()).thenAnswer(invocation -> {
            assertBundleArchive(streams.getLast());
            return null;
        });

        assertEquals("container-id", manager().create(specWithEnv(List.of("FOO=bar"))));

        List<String> env = capturedEnv(createCmd);
        assertEquals(List.of("FOO=bar",
                "SSL_CERT_FILE=/etc/floci-ca-bundle.pem",
                "CURL_CA_BUNDLE=/etc/floci-ca-bundle.pem",
                "REQUESTS_CA_BUNDLE=/etc/floci-ca-bundle.pem",
                "NODE_EXTRA_CA_CERTS=/etc/floci-ca-bundle.pem",
                "AWS_CA_BUNDLE=/etc/floci-ca-bundle.pem"), env);

        verify(copyCmd).withRemotePath("/etc");
        assertEquals(1, streams.size());
        verify(copyCmd).exec();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void transientCopyFailurePreservesTheContainerAndTrustWithAFreshTar(boolean consumeCompletely) throws Exception {
        when(tlsConfig.enabled()).thenReturn(true);
        writeBundle();
        CreateContainerCmd createCmd = stubCreateContainer();
        CopyArchiveToContainerCmd copyCmd = mock(CopyArchiveToContainerCmd.class, RETURNS_SELF);
        when(dockerClient.copyArchiveToContainerCmd("container-id")).thenReturn(copyCmd);
        List<InputStream> streams = new ArrayList<>();
        when(copyCmd.withTarInputStream(any(InputStream.class))).thenAnswer(invocation -> {
            streams.add(invocation.getArgument(0));
            return copyCmd;
        });
        AtomicInteger attempts = new AtomicInteger();
        when(copyCmd.exec()).thenAnswer(invocation -> {
            int attempt = attempts.incrementAndGet();
            InputStream stream = streams.getLast();
            if (attempt == 1 && !consumeCompletely) {
                assertEquals(513, stream.readNBytes(513).length, "consume the tar header and part of the CA bundle");
            } else {
                assertBundleArchive(stream);
            }
            if (attempt == 1) {
                throw new RuntimeException(new IOException("Connection reset"));
            }
            return null;
        });
        lenient().when(dockerClient.removeContainerCmd("container-id"))
                .thenReturn(mock(RemoveContainerCmd.class, RETURNS_SELF));

        assertEquals("container-id", manager().create(specWithEnv(List.of("FOO=bar"))));

        assertEquals(2, attempts.get());
        assertEquals(2, streams.size());
        assertNotSame(streams.getFirst(), streams.get(1), "a consumed tar stream cannot be replayed");
        assertTrue(capturedEnv(createCmd).contains("AWS_CA_BUNDLE=/etc/floci-ca-bundle.pem"));
        verify(copyCmd, times(2)).withRemotePath("/etc");
        verify(createCmd).exec();
        verify(dockerClient, never()).removeContainerCmd(anyString());
    }

    @Test
    void specValuesWinOverTheInjectedEnv() throws Exception {
        when(tlsConfig.enabled()).thenReturn(true);
        writeBundle();
        CreateContainerCmd createCmd = stubCreateContainer();
        when(dockerClient.copyArchiveToContainerCmd("container-id"))
                .thenReturn(mock(CopyArchiveToContainerCmd.class, RETURNS_SELF));

        manager().create(specWithEnv(List.of("SSL_CERT_FILE=/my/own.pem", "NODE_EXTRA_CA_CERTS=")));

        List<String> env = capturedEnv(createCmd);
        assertEquals(1, env.stream().filter(e -> e.startsWith("SSL_CERT_FILE=")).count());
        assertEquals(1, env.stream().filter(e -> e.startsWith("NODE_EXTRA_CA_CERTS=")).count());
        assertTrue(env.contains("SSL_CERT_FILE=/my/own.pem"));
        assertTrue(env.contains("NODE_EXTRA_CA_CERTS="));
        assertTrue(env.contains("AWS_CA_BUNDLE=/etc/floci-ca-bundle.pem"));
    }

    @Test
    void anEmptySpecEnvStillGetsTheTrustEnv() throws Exception {
        when(tlsConfig.enabled()).thenReturn(true);
        writeBundle();
        CreateContainerCmd createCmd = stubCreateContainer();
        when(dockerClient.copyArchiveToContainerCmd("container-id"))
                .thenReturn(mock(CopyArchiveToContainerCmd.class, RETURNS_SELF));

        manager().create(new ContainerSpec("busybox:stable"));

        assertEquals(5, capturedEnv(createCmd).size());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void recoveredSeedKeepsTaskTrustAndRetriesCleanupAfterLostRemoval(boolean targetRemoved) throws Exception {
        when(tlsConfig.enabled()).thenReturn(true);
        writeBundle();
        Map<String, String> ownership = Map.of(ContainerStorageHelper.SERVICE_LABEL, "ecs",
                ContainerStorageHelper.OWNER_LABEL, "test-owner");
        ContainerSpec spec = new ContainerBuilder(config, null, null).newContainer("busybox:stable")
                .withName("task").withReadonlyRootfs().withLabels(ownership).build();
        CreateContainerCmd task = stubCreateContainer();
        CreateContainerCmd seed = mock(CreateContainerCmd.class, RETURNS_SELF);
        when(dockerClient.createContainerCmd("busybox:stable")).thenReturn(task, seed);
        ArgumentCaptor<HostConfig> host = ArgumentCaptor.forClass(HostConfig.class);
        String volumeName = ContainerLifecycleManager.trustVolumeName("task");
        Container helper = mock(Container.class);
        when(seed.withName(anyString())).thenAnswer(inv -> {
            when(helper.getNames()).thenReturn(new String[]{"/" + inv.getArgument(0)});
            return seed;
        });
        when(seed.withLabels(any())).thenAnswer(inv -> {
            Map<String, String> labels = inv.getArgument(0);
            assertTrue(labels.entrySet().containsAll(ownership.entrySet()));
            when(helper.getLabels()).thenReturn(labels);
            return seed;
        });
        when(helper.getId()).thenReturn("helper-id");
        when(seed.exec()).thenThrow(new RuntimeException(new IOException("Connection reset")));
        ListContainersCmd list = mock(ListContainersCmd.class, RETURNS_SELF);
        when(dockerClient.listContainersCmd()).thenReturn(list);
        when(list.exec()).thenReturn(List.of(helper));
        CopyArchiveToContainerCmd copy = mock(CopyArchiveToContainerCmd.class, RETURNS_SELF);
        when(dockerClient.copyArchiveToContainerCmd("helper-id")).thenReturn(copy);
        RemoveContainerCmd remove = mock(RemoveContainerCmd.class, RETURNS_SELF);
        when(dockerClient.removeContainerCmd("helper-id")).thenReturn(remove);
        when(remove.exec()).thenThrow(new RuntimeException("Docker unavailable")).thenAnswer(inv -> null);

        ContainerLifecycleManager lifecycle = manager();
        assertEquals("container-id", lifecycle.create(spec));
        verify(copy).exec();
        verify(task).exec();
        verify(task).withHostConfig(host.capture());
        Mount mount = host.getValue().getMounts().getFirst();
        assertEquals(volumeName, mount.getSource());
        assertTrue(mount.getReadOnly());
        assertTrue(mount.getVolumeOptions().getLabels().entrySet().containsAll(ownership.entrySet()));
        verify(dockerClient, never()).removeContainerCmd("container-id");
        ListVolumesCmd volumes = mock(ListVolumesCmd.class, RETURNS_SELF);
        when(dockerClient.listVolumesCmd()).thenReturn(volumes);
        ListVolumesResponse inventory = mock(ListVolumesResponse.class);
        when(volumes.exec()).thenReturn(inventory);
        if (targetRemoved) {
            when(dockerClient.removeVolumeCmd(volumeName)).thenReturn(mock(RemoveVolumeCmd.class));
        } else {
            InspectVolumeResponse active = mock(InspectVolumeResponse.class);
            when(active.getName()).thenReturn(volumeName);
            when(inventory.getVolumes()).thenReturn(List.of(active));
        }
        lifecycle.retryTrustSeedCleanup();
        lifecycle.retryTrustSeedCleanup();
        verify(remove, times(2)).exec();
        verify(dockerClient, times(targetRemoved ? 1 : 0)).removeVolumeCmd(volumeName);
    }

    @Test
    void tlsOffLeavesTheContainerAlone() {
        when(tlsConfig.enabled()).thenReturn(false);
        CreateContainerCmd createCmd = stubCreateContainer();

        manager().create(specWithEnv(List.of("FOO=bar")));

        assertEquals(List.of("FOO=bar"), capturedEnv(createCmd));
        verify(dockerClient, never()).copyArchiveToContainerCmd(anyString());
    }

    @Test
    void tlsOffWithNoEnvSetsNoEnvAtAll() {
        when(tlsConfig.enabled()).thenReturn(false);
        CreateContainerCmd createCmd = stubCreateContainer();

        manager().create(new ContainerSpec("busybox:stable"));

        verify(createCmd, never()).withEnv(any(List.class));
        verify(dockerClient, never()).copyArchiveToContainerCmd(anyString());
    }

    @Test
    void aMissingBundleMeansNoEnvAndNoCopy() {
        when(tlsConfig.enabled()).thenReturn(true);
        CreateContainerCmd createCmd = stubCreateContainer();

        manager().create(specWithEnv(List.of("FOO=bar")));

        assertEquals(List.of("FOO=bar"), capturedEnv(createCmd));
        verify(dockerClient, never()).copyArchiveToContainerCmd(anyString());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aFailedCopyRecreatesTheContainerWithoutTheTrustVariables(boolean ephemeral) throws Exception {
        // SSL_CERT_FILE and friends replace the image's trust store, so they must never name a
        // file that is not there: an image without /etc keeps its own trust instead.
        when(tlsConfig.enabled()).thenReturn(true);
        writeBundle();
        CreateContainerCmd createCmd = mock(CreateContainerCmd.class, RETURNS_SELF);
        when(dockerClient.createContainerCmd("busybox:stable")).thenReturn(createCmd);
        CreateContainerResponse first = mock(CreateContainerResponse.class);
        when(first.getId()).thenReturn("container-id");
        CreateContainerResponse second = mock(CreateContainerResponse.class);
        when(second.getId()).thenReturn("container-id-2");
        when(createCmd.exec()).thenReturn(first, second);
        CopyArchiveToContainerCmd copyCmd = mock(CopyArchiveToContainerCmd.class, RETURNS_SELF);
        when(dockerClient.copyArchiveToContainerCmd("container-id")).thenReturn(copyCmd);
        when(copyCmd.exec()).thenThrow(new NotFoundException("Could not find the file /etc in container"));
        RemoveContainerCmd removeCmd = mock(RemoveContainerCmd.class, RETURNS_SELF);
        when(dockerClient.removeContainerCmd("container-id")).thenReturn(removeCmd);

        ContainerSpec spec = specWithEnv(List.of("FOO=bar"));
        if (ephemeral) {
            ContainerLifecycleManager lifecycle = spy(manager());
            ContainerLifecycleManager.ContainerInfo info =
                    new ContainerLifecycleManager.ContainerInfo("container-id-2", Map.of());
            doReturn(info).when(lifecycle).startCreated("container-id-2", spec);
            assertEquals(info, lifecycle.createAndStartEphemeral(spec));
        } else {
            assertEquals("container-id-2", manager().create(spec));
        }
        verify(removeCmd, ephemeral ? times(1) : never()).withRemoveVolumes(true);

        verify(removeCmd).withForce(true);
        verify(removeCmd).exec();
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> env = ArgumentCaptor.forClass((Class<List<String>>) (Class<?>) List.class);
        verify(createCmd, times(2)).withEnv(env.capture());
        assertEquals(6, env.getAllValues().get(0).size(), "the first attempt carried the trust variables");
        assertEquals(List.of("FOO=bar"), env.getAllValues().get(1), "the retry carries only the spec's own");
        verify(dockerClient, times(1)).copyArchiveToContainerCmd(anyString());
    }

    @Test
    void theJavaTrustStoreIsCopiedBesideTheBundleWhenALauncherAsks() throws Exception {
        when(tlsConfig.enabled()).thenReturn(true);
        byte[] trustStore = {0x30, (byte) 0x82, 0x01, 0x02};
        Files.write(Files.createDirectories(tempDir.resolve("tls")).resolve("floci-ca-bundle.p12"), trustStore);
        CopyArchiveToContainerCmd copyCmd = mock(CopyArchiveToContainerCmd.class, RETURNS_SELF);
        when(dockerClient.copyArchiveToContainerCmd("container-id")).thenReturn(copyCmd);
        List<InputStream> streams = new ArrayList<>();
        when(copyCmd.withTarInputStream(any(InputStream.class))).thenAnswer(invocation -> {
            streams.add(invocation.getArgument(0));
            return copyCmd;
        });
        when(copyCmd.exec()).thenAnswer(invocation -> {
            assertSingleFileArchive(streams.getLast(), "floci-ca-bundle.p12", trustStore);
            return null;
        });

        assertTrue(manager().copyJavaTrustStore("container-id"));

        verify(copyCmd).withRemotePath("/etc");
        verify(copyCmd).exec();
    }

    @Test
    void noJavaTrustStoreIsCopiedWithTlsOffOrWithoutOneFromTheBoot() throws Exception {
        when(tlsConfig.enabled()).thenReturn(true);
        writeBundle();

        assertFalse(manager().copyJavaTrustStore("container-id"), "the boot wrote no trust store");
        Files.write(tempDir.resolve("tls").resolve("floci-ca-bundle.p12"), new byte[] {1});
        when(tlsConfig.enabled()).thenReturn(false);
        assertFalse(manager().copyJavaTrustStore("container-id"), "TLS is off");
        verify(dockerClient, never()).copyArchiveToContainerCmd(anyString());
    }

    @Test
    void aJavaTrustStoreThatCannotBeCopiedIsReportedMissing() throws Exception {
        when(tlsConfig.enabled()).thenReturn(true);
        Files.write(Files.createDirectories(tempDir.resolve("tls")).resolve("floci-ca-bundle.p12"), new byte[] {1});
        CopyArchiveToContainerCmd copyCmd = mock(CopyArchiveToContainerCmd.class, RETURNS_SELF);
        when(dockerClient.copyArchiveToContainerCmd("container-id")).thenReturn(copyCmd);
        when(copyCmd.exec()).thenThrow(new NotFoundException("Could not find the file /etc in container"));

        assertFalse(manager().copyJavaTrustStore("container-id"));
    }

    @Test
    void aSpecAskingForTheJavaTrustStoreGetsItBesideTheBundleWithJavaToolOptionsAheadOfTheImages() throws Exception {
        when(tlsConfig.enabled()).thenReturn(true);
        writeBundle();
        byte[] trustStore = writeJavaTrustStore();
        CreateContainerCmd createCmd = stubCreateContainer();
        stubImageEnv("PATH=/usr/bin", "JAVA_TOOL_OPTIONS=-Dimage=1");
        List<byte[]> archives = stubCopies();

        assertEquals("container-id", manager().create(javaSpecWithEnv(List.of("FOO=bar"))));

        List<String> expected = new ArrayList<>(List.of("FOO=bar"));
        expected.addAll(ContainerCaBundle.env());
        expected.add("JAVA_TOOL_OPTIONS=-Djavax.net.ssl.trustStore=/etc/floci-ca-bundle.p12 -Dimage=1");
        assertEquals(expected, capturedEnv(createCmd));
        assertEquals(2, archives.size());
        assertBundleArchive(new ByteArrayInputStream(archives.get(0)));
        assertSingleFileArchive(new ByteArrayInputStream(archives.get(1)), "floci-ca-bundle.p12", trustStore);
    }

    @Test
    void aSpecThatDoesNotAskLeavesItsJvmsOnTheImagesTrustStore() throws Exception {
        when(tlsConfig.enabled()).thenReturn(true);
        writeBundle();
        writeJavaTrustStore();
        CreateContainerCmd createCmd = stubCreateContainer();
        List<byte[]> archives = stubCopies();

        manager().create(specWithEnv(List.of("FOO=bar")));

        assertTrue(capturedEnv(createCmd).stream().noneMatch(entry -> entry.startsWith("JAVA_TOOL_OPTIONS")));
        assertEquals(1, archives.size());
        verify(dockerClient, never()).inspectImageCmd(anyString());
    }

    @Test
    void withoutATrustStoreFromTheBootASpecAskingForOneGetsTheBundleAlone() throws Exception {
        when(tlsConfig.enabled()).thenReturn(true);
        writeBundle();
        CreateContainerCmd createCmd = stubCreateContainer();
        List<byte[]> archives = stubCopies();

        manager().create(javaSpecWithEnv(List.of("FOO=bar")));

        assertEquals(6, capturedEnv(createCmd).size());
        assertEquals(1, archives.size());
        verify(dockerClient, never()).inspectImageCmd(anyString());
    }

    @Test
    void anImageWhoseEnvironmentCannotBeReadKeepsItsJvmsOnItsOwnTrustStore() throws Exception {
        // Floci's JAVA_TOOL_OPTIONS would replace the image's, which it could not read to keep.
        when(tlsConfig.enabled()).thenReturn(true);
        writeBundle();
        writeJavaTrustStore();
        CreateContainerCmd createCmd = stubCreateContainer();
        InspectImageCmd inspectCmd = mock(InspectImageCmd.class);
        when(dockerClient.inspectImageCmd("busybox:stable")).thenReturn(inspectCmd);
        when(inspectCmd.exec()).thenThrow(new NotFoundException("No such image"));
        List<byte[]> archives = stubCopies();

        manager().create(javaSpecWithEnv(List.of("FOO=bar")));

        List<String> env = capturedEnv(createCmd);
        assertEquals(6, env.size());
        assertTrue(env.containsAll(ContainerCaBundle.env()));
        assertEquals(1, archives.size());
    }

    @Test
    void aTrustStoreThatCannotBeCopiedRecreatesTheContainerWithoutAnyTrustVariables() throws Exception {
        // JAVA_TOOL_OPTIONS must never name a trust store that is not there: the JVM would trust nothing.
        when(tlsConfig.enabled()).thenReturn(true);
        writeBundle();
        writeJavaTrustStore();
        CreateContainerCmd createCmd = mock(CreateContainerCmd.class, RETURNS_SELF);
        when(dockerClient.createContainerCmd("busybox:stable")).thenReturn(createCmd);
        CreateContainerResponse first = mock(CreateContainerResponse.class);
        when(first.getId()).thenReturn("container-id");
        CreateContainerResponse second = mock(CreateContainerResponse.class);
        when(second.getId()).thenReturn("container-id-2");
        when(createCmd.exec()).thenReturn(first, second);
        stubImageEnv();
        CopyArchiveToContainerCmd copyCmd = mock(CopyArchiveToContainerCmd.class, RETURNS_SELF);
        when(dockerClient.copyArchiveToContainerCmd("container-id")).thenReturn(copyCmd);
        // The bundle goes in; its trust store does not.
        when(copyCmd.exec()).thenAnswer(copied -> null)
                .thenThrow(new NotFoundException("Could not find the file /etc"));
        RemoveContainerCmd removeCmd = mock(RemoveContainerCmd.class, RETURNS_SELF);
        when(dockerClient.removeContainerCmd("container-id")).thenReturn(removeCmd);

        assertEquals("container-id-2", manager().create(javaSpecWithEnv(List.of("FOO=bar"))));

        verify(removeCmd).exec();
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> env = ArgumentCaptor.forClass((Class<List<String>>) (Class<?>) List.class);
        verify(createCmd, times(2)).withEnv(env.capture());
        assertEquals(7, env.getAllValues().get(0).size(), "the first attempt carried the trust variables");
        assertEquals(List.of("FOO=bar"), env.getAllValues().get(1), "the retry carries only the spec's own");
        verify(dockerClient, never()).copyArchiveToContainerCmd("container-id-2");
    }

    @Test
    void aContainerThatTrustsTheBundleNamesFlociOverHttps() throws Exception {
        when(tlsConfig.enabled()).thenReturn(true);
        writeBundle();
        CreateContainerCmd createCmd = stubCreateContainer();
        stubCopies();
        List<String> env = new ArrayList<>(SDK_ENV);
        env.add("CALLBACK_URL=http://localhost.floci.io:4566");

        manager().create(httpsSpecWithEnv(env, false));

        List<String> expected = new ArrayList<>(List.of("FLOCI_HOSTNAME=localhost.floci.io",
                "FLOCI_ENDPOINT=" + HTTPS_FLOCI, "AWS_ENDPOINT_URL=" + HTTPS_FLOCI,
                "CALLBACK_URL=http://localhost.floci.io:4566"));
        expected.addAll(ContainerCaBundle.env());
        assertEquals(expected, capturedEnv(createCmd));
    }

    @Test
    void anEndpointTheWorkloadSetItselfIsKept() {
        List<String> env = List.of("AWS_ENDPOINT_URL=http://localhost.floci.io:4566/custom",
                "FLOCI_ENDPOINT=http://other.example:4566");

        assertEquals(env, ContainerLifecycleManager.withHttpsFlociEndpoint(env, HTTPS_FLOCI));
    }

    @Test
    void anEndpointTheWorkloadSetToFlocisHttpEndpointIsKept() {
        List<String> env = new ArrayList<>(SDK_ENV);
        env.add("AWS_ENDPOINT_URL=http://localhost.floci.io:4566");

        assertEquals(List.of("FLOCI_HOSTNAME=localhost.floci.io", "FLOCI_ENDPOINT=" + HTTPS_FLOCI,
                "AWS_ENDPOINT_URL=" + HTTPS_FLOCI, "AWS_ENDPOINT_URL=http://localhost.floci.io:4566"),
                ContainerLifecycleManager.withHttpsFlociEndpoint(env, HTTPS_FLOCI),
                "the workload's entry comes last, so the container gets it as the workload set it");
    }

    @ParameterizedTest
    @ValueSource(strings = {"AWS_CA_BUNDLE=/var/task/corporate.pem", "SSL_CERT_FILE",
            "JAVA_TOOL_OPTIONS=-Djavax.net.ssl.trustStore=/var/task/own.p12",
            "JDK_JAVA_OPTIONS=-Djavax.net.ssl.trustStore=/var/task/own.p12",
            "_JAVA_OPTIONS=-Djavax.net.ssl.trustStore=/var/task/own.p12"})
    void aContainerThatNamesItsOwnTrustStoreKeepsFlociOverHttp(String own) throws Exception {
        when(tlsConfig.enabled()).thenReturn(true);
        writeBundle();
        writeJavaTrustStore();
        CreateContainerCmd createCmd = stubCreateContainer();
        stubImageEnv();
        stubCopies();
        List<String> env = new ArrayList<>(SDK_ENV);
        env.add(own);

        manager().create(httpsSpecWithEnv(env, true));

        assertTrue(capturedEnv(createCmd).containsAll(SDK_ENV));
    }

    @Test
    void aJvmImageThatNamesItsOwnTrustStoreKeepsFlociOverHttp() throws Exception {
        when(tlsConfig.enabled()).thenReturn(true);
        writeBundle();
        writeJavaTrustStore();
        CreateContainerCmd createCmd = stubCreateContainer();
        stubImageEnv("JAVA_TOOL_OPTIONS=-Djavax.net.ssl.trustStore=/opt/own.p12");
        stubCopies();

        manager().create(httpsSpecWithEnv(SDK_ENV, true));

        assertTrue(capturedEnv(createCmd).containsAll(SDK_ENV));
    }

    @Test
    void aJvmContainerWithoutTheJavaTrustStoreKeepsFlociOverHttp() throws Exception {
        when(tlsConfig.enabled()).thenReturn(true);
        writeBundle();
        CreateContainerCmd createCmd = stubCreateContainer();
        stubCopies();

        manager().create(httpsSpecWithEnv(SDK_ENV, true));

        List<String> env = capturedEnv(createCmd);
        assertTrue(env.containsAll(SDK_ENV));
        assertTrue(env.containsAll(ContainerCaBundle.env()));
    }

    @Test
    void aJvmContainerWithTheJavaTrustStoreNamesFlociOverHttps() throws Exception {
        when(tlsConfig.enabled()).thenReturn(true);
        writeBundle();
        writeJavaTrustStore();
        CreateContainerCmd createCmd = stubCreateContainer();
        stubImageEnv();
        stubCopies();

        manager().create(httpsSpecWithEnv(SDK_ENV, true));

        assertTrue(capturedEnv(createCmd).contains("AWS_ENDPOINT_URL=" + HTTPS_FLOCI));
    }

    @Test
    void aBundleThatCannotBeCopiedLeavesFlociOverHttp() throws Exception {
        when(tlsConfig.enabled()).thenReturn(true);
        writeBundle();
        CreateContainerCmd createCmd = mock(CreateContainerCmd.class, RETURNS_SELF);
        when(dockerClient.createContainerCmd("busybox:stable")).thenReturn(createCmd);
        CreateContainerResponse first = mock(CreateContainerResponse.class);
        when(first.getId()).thenReturn("container-id");
        CreateContainerResponse second = mock(CreateContainerResponse.class);
        when(second.getId()).thenReturn("container-id-2");
        when(createCmd.exec()).thenReturn(first, second);
        CopyArchiveToContainerCmd copyCmd = mock(CopyArchiveToContainerCmd.class, RETURNS_SELF);
        when(dockerClient.copyArchiveToContainerCmd("container-id")).thenReturn(copyCmd);
        when(copyCmd.exec()).thenThrow(new NotFoundException("Could not find the file /etc in container"));
        RemoveContainerCmd removeCmd = mock(RemoveContainerCmd.class, RETURNS_SELF);
        when(dockerClient.removeContainerCmd("container-id")).thenReturn(removeCmd);

        assertEquals("container-id-2", manager().create(httpsSpecWithEnv(SDK_ENV, false)));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> env = ArgumentCaptor.forClass((Class<List<String>>) (Class<?>) List.class);
        verify(createCmd, times(2)).withEnv(env.capture());
        assertTrue(env.getAllValues().get(0).contains("AWS_ENDPOINT_URL=" + HTTPS_FLOCI));
        assertEquals(SDK_ENV, env.getAllValues().get(1), "the retry trusts nothing of Floci's, so it names http");
    }

    @Test
    void withTlsOffFlociStaysOverHttp() throws Exception {
        when(tlsConfig.enabled()).thenReturn(false);
        CreateContainerCmd createCmd = stubCreateContainer();

        manager().create(httpsSpecWithEnv(SDK_ENV, false));

        assertEquals(SDK_ENV, capturedEnv(createCmd));
    }

    private Path writeBundle() throws Exception {
        Path tlsDir = Files.createDirectories(tempDir.resolve("tls"));
        return Files.writeString(tlsDir.resolve("floci-ca-bundle.pem"), BUNDLE_PEM);
    }

    private byte[] writeJavaTrustStore() throws Exception {
        byte[] trustStore = {0x30, (byte) 0x82, 0x01, 0x02};
        Files.write(Files.createDirectories(tempDir.resolve("tls")).resolve("floci-ca-bundle.p12"), trustStore);
        return trustStore;
    }

    private void stubImageEnv(String... env) {
        InspectImageCmd inspectCmd = mock(InspectImageCmd.class);
        when(dockerClient.inspectImageCmd("busybox:stable")).thenReturn(inspectCmd);
        InspectImageResponse image = mock(InspectImageResponse.class);
        when(inspectCmd.exec()).thenReturn(image);
        ContainerConfig imageConfig = mock(ContainerConfig.class);
        when(image.getConfig()).thenReturn(imageConfig);
        when(imageConfig.getEnv()).thenReturn(env);
    }

    // Every archive copied into "container-id", in the order they went in.
    private List<byte[]> stubCopies() {
        CopyArchiveToContainerCmd copyCmd = mock(CopyArchiveToContainerCmd.class, RETURNS_SELF);
        when(dockerClient.copyArchiveToContainerCmd("container-id")).thenReturn(copyCmd);
        List<InputStream> streams = new ArrayList<>();
        when(copyCmd.withTarInputStream(any(InputStream.class))).thenAnswer(invocation -> {
            streams.add(invocation.getArgument(0));
            return copyCmd;
        });
        List<byte[]> archives = new ArrayList<>();
        when(copyCmd.exec()).thenAnswer(invocation -> {
            archives.add(streams.getLast().readAllBytes());
            return null;
        });
        return archives;
    }

    private static void assertBundleArchive(InputStream stream) throws IOException {
        assertSingleFileArchive(stream, "floci-ca-bundle.pem", BUNDLE_PEM.getBytes(StandardCharsets.UTF_8));
    }

    private static void assertSingleFileArchive(InputStream stream, String name, byte[] content) throws IOException {
        byte[] archive = stream.readAllBytes();
        try (TarArchiveInputStream in = new TarArchiveInputStream(new ByteArrayInputStream(archive))) {
            TarArchiveEntry entry = in.getNextEntry();
            assertNotNull(entry, "every attempt must begin with a complete tar header");
            assertEquals(name, entry.getName());
            assertEquals(0644, entry.getMode() & 0777, "world-readable, so a non-root USER can read it");
            assertArrayEquals(content, in.readAllBytes());
            assertNull(in.getNextEntry(), "the archive holds only " + name);
        }
    }

    private ContainerLifecycleManager manager() {
        return new ContainerLifecycleManager(dockerClient, imageCacheService, containerDetector, config, 0L);
    }

    private static ContainerSpec specWithEnv(List<String> env) {
        return new ContainerSpec("busybox:stable", null, env, null, null, null, Map.of(), List.of(), null,
                List.of(), List.of(), List.of(), Map.of(), null, false, null, List.of(), null, null, List.of());
    }

    // As ContainerBuilder.Builder.withJavaTrustStore() builds it.
    private static ContainerSpec javaSpecWithEnv(List<String> env) {
        return new ContainerSpec("busybox:stable", null, env, null, null, null, Map.of(), List.of(), List.of(), null,
                List.of(), List.of(), List.of(), List.of(), Map.of(), null, false, null, List.of(), null, null,
                List.of(), List.of(), null, null, false, List.of(), Map.of(), false, LinuxOptions.NONE, true);
    }

    // As ContainerBuilder.Builder.withHttpsFlociEndpoint(HTTPS_FLOCI) builds it.
    private static ContainerSpec httpsSpecWithEnv(List<String> env, boolean javaTrustStore) {
        return new ContainerSpec("busybox:stable", null, env, null, null, null, Map.of(), List.of(), List.of(), null,
                List.of(), List.of(), List.of(), List.of(), Map.of(), null, false, null, List.of(), null, null,
                List.of(), List.of(), null, null, false, List.of(), Map.of(), false, LinuxOptions.NONE, javaTrustStore,
                null, List.of(), null, HTTPS_FLOCI);
    }

    private CreateContainerCmd stubCreateContainer() {
        CreateContainerCmd createCmd = mock(CreateContainerCmd.class, RETURNS_SELF);
        when(dockerClient.createContainerCmd("busybox:stable")).thenReturn(createCmd);
        CreateContainerResponse response = mock(CreateContainerResponse.class);
        when(response.getId()).thenReturn("container-id");
        when(createCmd.exec()).thenReturn(response);
        return createCmd;
    }

    @SuppressWarnings("unchecked")
    private static List<String> capturedEnv(CreateContainerCmd createCmd) {
        ArgumentCaptor<List<String>> env = ArgumentCaptor.forClass((Class<List<String>>) (Class<?>) List.class);
        verify(createCmd).withEnv(env.capture());
        return env.getValue();
    }
}
