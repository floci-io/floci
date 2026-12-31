package io.floci.aws.services.emr;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CopyArchiveFromContainerCmd;
import com.github.dockerjava.api.command.CopyArchiveToContainerCmd;
import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.command.CreateContainerResponse;
import com.github.dockerjava.api.command.InfoCmd;
import com.github.dockerjava.api.command.InspectImageCmd;
import com.github.dockerjava.api.command.InspectImageResponse;
import com.github.dockerjava.api.command.ListImagesCmd;
import com.github.dockerjava.api.command.RemoveContainerCmd;
import com.github.dockerjava.api.command.RemoveImageCmd;
import com.github.dockerjava.api.exception.ConflictException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.ContainerConfig;
import com.github.dockerjava.api.model.Image;
import com.github.dockerjava.api.model.Info;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.ImageCacheService;
import io.floci.aws.core.common.docker.ImagePullPolicy;
import io.floci.aws.core.common.docker.LaunchImage;
import io.floci.aws.testing.ThreadStates;
import io.floci.core.docker.RetryingTarCopier;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.archivers.tar.TarConstants;
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

/** The image a release's clusters with Hive run in, made of its EMR Serverless and EMR Serverless Hive images. */
class EmrReleaseImagesTest {

    private static final String SPARK = "public.ecr.aws/emr-serverless/spark/emr-7.5.0:latest";
    private static final String HIVE = "public.ecr.aws/emr-serverless/hive/emr-7.5.0:latest";

    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final DockerClient docker = mock(DockerClient.class);
    private final ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
    private final ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
    private final ImageCacheService imageCache = mock(ImageCacheService.class);
    // The images of the made image's kind the daemon lists, and the command listing them.
    private final List<Image> listed = new ArrayList<>();
    // What is copied into the image's container, each archive read whole with the path it goes to, where a test asks.
    private List<Map.Entry<String, byte[]>> copiedInto;
    private final ListImagesCmd listImages = mock(ListImagesCmd.class, RETURNS_SELF);
    private final PigDistribution pig = mock(PigDistribution.class);
    private final SqoopDistribution sqoop = mock(SqoopDistribution.class);
    private final HbaseDistribution hbase = mock(HbaseDistribution.class);
    private final PhoenixDistribution phoenix = mock(PhoenixDistribution.class);
    private final LivyDistribution livy = mock(LivyDistribution.class);
    private final ZeppelinDistribution zeppelin = mock(ZeppelinDistribution.class);
    private final OozieDistribution oozie = mock(OozieDistribution.class);
    private final EmrReleaseImages images = new EmrReleaseImages(lifecycle, containerBuilder, imageCache, config,
            pig, sqoop, hbase, phoenix, livy, zeppelin, oozie);

    @Test
    void aCopyPutsItsSourceUnderItsNameInItsFolderAndTezsGoodiesLinksLeadToTheHiveImagesCopy() throws IOException {
        byte[] tez = tar(
                directory("tez/"),
                symlink("tez/tez-emr-serverless.jar",
                        "/usr/share/aws/emr/serverless-goodies/lib/tez-emr-serverless.jar"),
                symlink("tez/conf", "/etc/tez/conf"),
                file("tez/tez-api.jar", "api"),
                hardLink("tez/tez-api-copy.jar", "tez/tez-api.jar"));
        byte[] goodies = tar(directory("lib/"), file("lib/goodies.jar", "hive's"),
                symlink("lib/latest.jar", "goodies.jar"));
        byte[] conf = tar(directory("conf/"), file("conf/hadoop-env.sh", "TEZ"),
                hardLink("conf/env", "conf/hadoop-env.sh"));

        assertEquals(List.of("tez/ dir", "tez/tez-emr-serverless.jar -> "
                        + "/usr/share/aws/emr/serverless-goodies-hive/lib/tez-emr-serverless.jar",
                "tez/conf -> /etc/tez/conf", "tez/tez-api.jar = api", "tez/tez-api-copy.jar => tez/tez-api.jar"),
                entries(copied(tez, new EmrReleaseImages.Copy("/usr/lib/tez", "/usr/lib"))));
        // The Hive image's goodies go to a folder of their own, which the EMR Serverless image does not have.
        assertEquals(List.of("serverless-goodies-hive/ dir", "serverless-goodies-hive/lib/ dir",
                "serverless-goodies-hive/lib/goodies.jar = hive's",
                "serverless-goodies-hive/lib/latest.jar -> goodies.jar"),
                entries(copied(goodies, new EmrReleaseImages.Copy("/usr/share/aws/emr/serverless-goodies/lib",
                        "/usr/share/aws/emr", "serverless-goodies-hive/lib"))));
        assertEquals(List.of("conf.hive/ dir", "conf.hive/hadoop-env.sh = TEZ",
                "conf.hive/env => conf.hive/hadoop-env.sh"),
                entries(copied(conf, EmrReleaseImages.Copy.to("/etc/hadoop/conf", "/etc/hadoop/conf.hive"))));
    }

    @Test
    void theTezUisConfigurationStaysBehindAsEmr6140sHiveImageHasNone() {
        // Copying a path the Hive image lacks fails making the image, and every step of the release's clusters with
        // Hive with it. Only a served Tez UI reads this one, and nothing serves it.
        assertTrue(EmrReleaseImages.COPIES.stream().noneMatch(copy -> copy.from().startsWith("/etc/tez-ui")));
    }

    @Test
    void theHiveImagesHadoopConfigurationGoesWhereHiveRunsWithIt() {
        assertTrue(EmrReleaseImages.COPIES.contains(new EmrReleaseImages.Copy("/etc/hadoop/conf", "/etc/hadoop",
                "conf.hive")));
    }

    @Test
    void anImageThatIsMissingIsMadeInAContainerOfTheSparkImageNeverStartedThenCommitted() {
        String repository = ContainerStorageHelper.dockerName(config, "emr-release");
        List<String> copied = makesMissing(true);

        assertEquals(EmrReleaseImages.COPIES.stream().map(EmrReleaseImages.Copy::from).toList(), copied);
        // Named after the release and what it is made of, and labelled as Floci's EMR release image.
        verify(lifecycle).commit(eq("target"), eq(repository),
                argThat(tag -> tag.matches("emr-7\\.5\\.0-[0-9a-f]{12}")), eq("hadoop:hadoop"),
                argThat((Map<String, String> labels) ->
                        "emr-release".equals(labels.get(ContainerStorageHelper.COMPONENT_LABEL))));
        verify(docker).removeContainerCmd("target");
        verify(docker).removeContainerCmd("source");
    }

    @Test
    void anImageForAClusterWithPigHasTezThenPigAndANameOfItsOwn(@TempDir Path folder) throws IOException {
        when(pig.identity()).thenReturn("pig " + "6".repeat(64));
        Path downloaded = folder.resolve("floci-pig-1.tar.gz");
        ByteArrayOutputStream empty = new ByteArrayOutputStream();
        try (TarArchiveOutputStream tar = new TarArchiveOutputStream(new GZIPOutputStream(empty))) {
            tar.finish();
        }
        Files.write(downloaded, empty.toByteArray());
        when(pig.download()).thenReturn(downloaded);

        List<String> copied = makesMissing("emr-7.5.0", false, true);

        // Pig runs its scripts on Tez, which a cluster with Pig and without Hive gets, Hive staying out.
        assertEquals(List.of("/usr/lib/hadoop-hdfs", "/usr/lib/hadoop-mapreduce", "/usr/lib/hadoop-yarn",
                "/usr/lib/tez", "/etc/tez", "/usr/share/aws/emr/serverless-goodies/lib"), copied);
        verify(pig).download();
        // The download goes once the image is made of it.
        assertFalse(Files.exists(downloaded));
        ArgumentCaptor<String> tags = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Map<String, String>> labels = mapCaptor();
        images.image("emr-7.5.0", SPARK, HIVE, false, false);
        verify(lifecycle, times(2)).commit(eq("target"), anyString(), tags.capture(), anyString(), labels.capture());
        assertNotEquals(tags.getAllValues().get(0), tags.getAllValues().get(1));
        assertNotEquals(labels.getAllValues().get(0).get(EmrReleaseImages.KIND_LABEL),
                labels.getAllValues().get(1).get(EmrReleaseImages.KIND_LABEL));
        // A cluster with Hive has Tez already.
        List<EmrReleaseImages.Copy> withHive = EmrReleaseImages.copies("emr-7.5.0", true, true);
        assertEquals(EmrReleaseImages.COPIES, withHive);
        assertTrue(withHive.containsAll(EmrReleaseImages.TEZ_COPIES));
    }

    @Test
    void anImageForAClusterWithSqoopHasSqoopWrittenAfterItsCopiesAndANameOfItsOwn(@TempDir Path folder)
            throws IOException {
        when(sqoop.identity()).thenReturn("sqoop " + "5".repeat(128));
        Path downloaded = folder.resolve("floci-sqoop-1.tar.gz");
        ByteArrayOutputStream distribution = new ByteArrayOutputStream();
        try (TarArchiveOutputStream tar = new TarArchiveOutputStream(new GZIPOutputStream(distribution))) {
            for (String name : List.of("bin/sqoop", "sqoop-1.4.7.jar", "docs/index.html")) {
                byte[] content = name.getBytes(StandardCharsets.UTF_8);
                TarArchiveEntry entry = new TarArchiveEntry("sqoop-1.4.7.bin__hadoop-2.6.0/" + name);
                entry.setSize(content.length);
                tar.putArchiveEntry(entry);
                tar.write(content);
                tar.closeArchiveEntry();
            }
            tar.finish();
        }
        Files.write(downloaded, distribution.toByteArray());
        when(sqoop.download()).thenReturn(downloaded);
        copiedInto = new ArrayList<>();

        List<String> copied = makesMissing("emr-6.15.0", ReleaseImages.Contents.HADOOP.withSqoop(true));

        // Sqoop runs its jobs on MapReduce, which every image has, so it adds no copies of its own.
        assertEquals(EmrReleaseImages.copies("emr-6.15.0", false, false).stream().map(EmrReleaseImages.Copy::from)
                .toList(), copied);
        verify(sqoop).download();
        // Sqoop goes in /usr/lib/sqoop with Floci's sqoop-env.sh, its docs left out, and /usr/bin/sqoop runs it.
        List<String> written = new ArrayList<>();
        for (Map.Entry<String, byte[]> archive : copiedInto) {
            entries(archive.getValue()).forEach(entry -> written.add(archive.getKey() + " " + entry));
        }
        assertTrue(written.containsAll(List.of("/usr/lib sqoop/bin/sqoop = bin/sqoop",
                "/usr/lib sqoop/sqoop-1.4.7.jar = sqoop-1.4.7.jar",
                "/usr/lib sqoop/conf/sqoop-env.sh = " + SqoopDistribution.ENVIRONMENT,
                "/usr/bin sqoop = " + SqoopDistribution.COMMAND)), written.toString());
        assertTrue(written.stream().noneMatch(entry -> entry.contains("docs")), written.toString());
        byte[] launcher = copiedInto.stream().filter(archive -> archive.getKey().equals("/usr/bin")).findFirst()
                .orElseThrow().getValue();
        try (TarArchiveInputStream in = new TarArchiveInputStream(new ByteArrayInputStream(launcher))) {
            assertEquals(0755, in.getNextEntry().getMode() & 0777);
        }
        // The download goes once the image is made of it.
        assertFalse(Files.exists(downloaded));
        ArgumentCaptor<String> tags = ArgumentCaptor.forClass(String.class);
        images.image("emr-6.15.0", SPARK, HIVE, ReleaseImages.Contents.HADOOP);
        verify(lifecycle, times(2)).commit(eq("target"), anyString(), tags.capture(), anyString(), any());
        assertNotEquals(tags.getAllValues().get(0), tags.getAllValues().get(1));
    }

    @Test
    void anImageForAClusterWithHbaseDownloadsHbaseAndZookeeperThatGoOnceItIsMadeAndHasANameOfItsOwn()
            throws IOException {
        Path hbaseDownload = Files.createTempFile("floci-hbase-", ".tar.gz");
        Path zookeeperDownload = Files.createTempFile("floci-zookeeper-", ".tar.gz");
        for (Path download : List.of(hbaseDownload, zookeeperDownload)) {
            ByteArrayOutputStream empty = new ByteArrayOutputStream();
            try (TarArchiveOutputStream tar = new TarArchiveOutputStream(new GZIPOutputStream(empty))) {
                tar.finish();
            }
            Files.write(download, empty.toByteArray());
        }
        when(hbase.identity()).thenReturn("hbase " + "a".repeat(128) + "\nzookeeper " + "b".repeat(128));
        when(hbase.downloadHbase()).thenReturn(hbaseDownload);
        when(hbase.downloadZookeeper()).thenReturn(zookeeperDownload);

        makesMissing("emr-7.5.0", true, false, null, true);

        verify(hbase).downloadHbase();
        verify(hbase).downloadZookeeper();
        // Each download goes once the image is made of it.
        assertFalse(Files.exists(hbaseDownload));
        assertFalse(Files.exists(zookeeperDownload));
        // An image with HBase is another than one without.
        ArgumentCaptor<String> tags = ArgumentCaptor.forClass(String.class);
        images.image("emr-7.5.0", SPARK, HIVE, true, false);
        verify(lifecycle, times(2)).commit(eq("target"), anyString(), tags.capture(), anyString(), any());
        assertNotEquals(tags.getAllValues().get(0), tags.getAllValues().get(1));
    }

    @Test
    void anImageForAClusterWithPhoenixDownloadsPhoenixAndItsQueryServerToo() throws IOException {
        when(hbase.identity()).thenReturn("hbase a\nzookeeper b");
        when(hbase.downloadHbase()).thenReturn(emptyDownload("floci-hbase-"), emptyDownload("floci-hbase-"));
        when(hbase.downloadZookeeper()).thenReturn(emptyDownload("floci-zookeeper-"),
                emptyDownload("floci-zookeeper-"));
        Path phoenixDownload = emptyDownload("floci-phoenix-");
        Path queryServerDownload = emptyDownload("floci-phoenix-");
        when(phoenix.identity()).thenReturn("phoenix c\nphoenix d");
        when(phoenix.downloadPhoenix()).thenReturn(phoenixDownload);
        when(phoenix.downloadQueryServer()).thenReturn(queryServerDownload);

        makesMissing("emr-7.5.0", true, false, null, true, true);

        verify(phoenix).downloadPhoenix();
        verify(phoenix).downloadQueryServer();
        // Each download goes once the image is made of it.
        assertFalse(Files.exists(phoenixDownload));
        assertFalse(Files.exists(queryServerDownload));
        // An image with Phoenix is another than one with HBase alone.
        ArgumentCaptor<String> tags = ArgumentCaptor.forClass(String.class);
        images.image("emr-7.5.0", SPARK, HIVE, ReleaseImages.Contents.HADOOP.withHive(true).withHbase(true));
        verify(lifecycle, times(2)).commit(eq("target"), anyString(), tags.capture(), anyString(), any());
        assertNotEquals(tags.getAllValues().get(0), tags.getAllValues().get(1));
        verify(phoenix).identity();
    }

    @Test
    void anImageForAClusterWithLivyDownloadsLivysServer() throws IOException {
        Path livyDownload = emptyZip();
        when(livy.identity()).thenReturn("livy e");
        when(livy.download()).thenReturn(livyDownload);

        makesMissing("emr-7.5.0", true, false, null, false, false, true);

        verify(livy).download();
        // The download goes once the image is made of it.
        assertFalse(Files.exists(livyDownload));
        // An image with Livy is another than one without.
        ArgumentCaptor<String> tags = ArgumentCaptor.forClass(String.class);
        images.image("emr-7.5.0", SPARK, HIVE, true, false);
        verify(lifecycle, times(2)).commit(eq("target"), anyString(), tags.capture(), anyString(), any());
        assertNotEquals(tags.getAllValues().get(0), tags.getAllValues().get(1));
        verify(livy).identity();
    }

    @Test
    void livyIsNotDownloadedForAReleaseOfTheRuntimeForApacheSpark() {
        makesMissing("emr-spark-8.2.0", false, false, null, false, false, true);

        verifyNoInteractions(livy);
    }

    @Test
    void anImageForAClusterWithZeppelinDownloadsZeppelinsServerWithFlocisCommand() throws IOException {
        Path zeppelinDownload = emptyDownload("floci-zeppelin-");
        when(zeppelin.identity()).thenReturn("zeppelin z");
        when(zeppelin.download()).thenReturn(zeppelinDownload);
        copiedInto = new ArrayList<>();

        makesMissing("emr-7.5.0", ReleaseImages.Contents.HADOOP.withZeppelin(true));

        verify(zeppelin).download();
        // The download goes once the image is made of it.
        assertFalse(Files.exists(zeppelinDownload));
        // Floci's command for the server goes beside Zeppelin's launchers, and runs.
        byte[] command = copiedInto.stream().filter(archive -> archive.getKey().equals(EmrZeppelin.COMMAND_FOLDER))
                .findFirst().orElseThrow().getValue();
        assertEquals(List.of(EmrZeppelin.COMMAND_NAME + " = " + EmrZeppelin.SERVER_COMMAND), entries(command));
        try (TarArchiveInputStream in = new TarArchiveInputStream(new ByteArrayInputStream(command))) {
            assertEquals(0755, in.getNextEntry().getMode() & 0777);
        }
        // An image with Zeppelin is another than one without.
        ArgumentCaptor<String> tags = ArgumentCaptor.forClass(String.class);
        images.image("emr-7.5.0", SPARK, HIVE, ReleaseImages.Contents.HADOOP);
        verify(lifecycle, times(2)).commit(eq("target"), anyString(), tags.capture(), anyString(), any());
        assertNotEquals(tags.getAllValues().get(0), tags.getAllValues().get(1));
        verify(zeppelin).identity();
    }

    @Test
    void zeppelinIsNotDownloadedForAReleaseOfTheRuntimeForApacheSpark() {
        makesMissing("emr-spark-8.2.0", ReleaseImages.Contents.HADOOP.withZeppelin(true));

        verifyNoInteractions(zeppelin);
    }

    @Test
    void anImageForAClusterWithOozieConvertsBigtopsPackagesInTheReleasesImageAndAddsFlocisCommand()
            throws IOException {
        Path clientPackage = emptyDownload("floci-oozie-client-");
        Path serverPackage = emptyDownload("floci-oozie-");
        Path clientArchive = emptyDownload("floci-oozie-client-archive-");
        Path serverArchive = emptyDownload("floci-oozie-archive-");
        when(oozie.identity()).thenReturn("oozie o\noozie-client c");
        when(oozie.downloadClient()).thenReturn(clientPackage);
        when(oozie.downloadServer()).thenReturn(serverPackage);
        // Each converted in a container of the release's EMR Serverless image, labelled as the image's own are.
        when(oozie.convert(eq(lifecycle), eq("sha256:spark"), argThat(labels -> labels.containsValue("emr")),
                eq(clientPackage))).thenReturn(clientArchive);
        when(oozie.convert(eq(lifecycle), eq("sha256:spark"), argThat(labels -> labels.containsValue("emr")),
                eq(serverPackage))).thenReturn(serverArchive);
        copiedInto = new ArrayList<>();

        makesMissing("emr-7.5.0", ReleaseImages.Contents.HADOOP.withOozie(true));

        // The packages and their archives go once the image is made of them.
        for (Path download : List.of(clientPackage, serverPackage, clientArchive, serverArchive)) {
            assertFalse(Files.exists(download), download.toString());
        }
        // What Oozie runs from goes in at the image's root, with the link to the configuration its command writes.
        byte[] root = copiedInto.stream().filter(archive -> archive.getKey().equals("/")).findFirst().orElseThrow()
                .getValue();
        assertEquals(List.of("etc/oozie/conf -> " + EmrOozie.CONF), entries(root));
        // Floci's command for the server goes beside Oozie's launchers, and runs.
        byte[] command = copiedInto.stream().filter(archive -> archive.getKey().equals(EmrOozie.COMMAND_FOLDER))
                .findFirst().orElseThrow().getValue();
        assertEquals(List.of(EmrOozie.COMMAND_NAME + " = " + EmrOozie.SERVER_COMMAND), entries(command));
        try (TarArchiveInputStream in = new TarArchiveInputStream(new ByteArrayInputStream(command))) {
            assertEquals(0755, in.getNextEntry().getMode() & 0777);
        }
        // An image with Oozie is another than one without.
        ArgumentCaptor<String> tags = ArgumentCaptor.forClass(String.class);
        images.image("emr-7.5.0", SPARK, HIVE, ReleaseImages.Contents.HADOOP);
        verify(lifecycle, times(2)).commit(eq("target"), anyString(), tags.capture(), anyString(), any());
        assertNotEquals(tags.getAllValues().get(0), tags.getAllValues().get(1));
        verify(oozie).identity();
    }

    @Test
    void oozieIsNotDownloadedForAReleaseOfTheRuntimeForApacheSpark() {
        makesMissing("emr-spark-8.2.0", ReleaseImages.Contents.HADOOP.withOozie(true));

        verifyNoInteractions(oozie);
    }

    @Test
    void anOoziePackageTheImageCannotConvertTakesTheOtherDownloadsWithIt() throws IOException {
        Path clientPackage = emptyDownload("floci-oozie-client-");
        Path serverPackage = emptyDownload("floci-oozie-");
        Path clientArchive = emptyDownload("floci-oozie-client-archive-");
        when(oozie.identity()).thenReturn("oozie o\noozie-client c");
        when(oozie.downloadClient()).thenReturn(clientPackage);
        when(oozie.downloadServer()).thenReturn(serverPackage);
        when(oozie.convert(any(), anyString(), any(), eq(clientPackage))).thenReturn(clientArchive);
        when(oozie.convert(any(), anyString(), any(), eq(serverPackage)))
                .thenThrow(new IOException("Could not convert oozie.rpm: rpm2cpio: not found"));

        UncheckedIOException failed = assertThrows(UncheckedIOException.class,
                () -> makesMissing("emr-7.5.0", ReleaseImages.Contents.HADOOP.withOozie(true)));

        assertEquals("Could not convert oozie.rpm: rpm2cpio: not found", failed.getMessage());
        for (Path download : List.of(clientPackage, serverPackage, clientArchive)) {
            assertFalse(Files.exists(download), download.toString());
        }
        verify(lifecycle, never()).commit(anyString(), anyString(), anyString(), anyString(), any());
    }

    @Test
    void phoenixWithoutHbaseInTheImageIsNotDownloaded() {
        makesMissing("emr-7.5.0", true, false, null, false, true);

        verifyNoInteractions(phoenix);
    }

    @Test
    void aZookeeperDownloadThatFailsTakesTheHbaseDownloadWithIt() throws IOException {
        Path hbaseDownload = Files.createTempFile("floci-hbase-", ".tar.gz");
        when(hbase.identity()).thenReturn("hbase a\nzookeeper b");
        when(hbase.downloadHbase()).thenReturn(hbaseDownload);
        when(hbase.downloadZookeeper())
                .thenThrow(new IOException("Could not download Apache ZooKeeper: no URL is set"));

        UncheckedIOException failed = assertThrows(UncheckedIOException.class,
                () -> makesMissing("emr-7.5.0", true, false, null, true));

        assertEquals("Could not download Apache ZooKeeper: no URL is set", failed.getMessage());
        assertFalse(Files.exists(hbaseDownload));
        verify(lifecycle, never()).commit(anyString(), anyString(), anyString(), anyString(), any());
    }

    @Test
    void anImageForAClusterWithFlocisTrinoHasTrinosCliFromItsImageAndANameOfItsOwn() {
        List<String> copied = makesMissing("emr-7.5.0", true, false, "trinodb/trino:446");

        // Hive's, then the CLI, from a container of the Trino image the coordinator runs, never started.
        List<String> expected = new ArrayList<>(EmrReleaseImages.COPIES.stream().map(EmrReleaseImages.Copy::from)
                .toList());
        expected.add("cli:/usr/bin/trino");
        assertEquals(expected, copied);
        assertEquals("/usr/lib", EmrReleaseImages.engineCli(EmrTrino.ENGINE).into());
        assertEquals("trino/trino-cli", EmrReleaseImages.engineCli(EmrTrino.ENGINE).as());
        verify(docker).removeContainerCmd("cli");
        ArgumentCaptor<String> tags = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Map<String, String>> labels = mapCaptor();
        images.image("emr-7.5.0", SPARK, HIVE, true, false);
        verify(lifecycle, times(2)).commit(eq("target"), anyString(), tags.capture(), anyString(), labels.capture());
        assertNotEquals(tags.getAllValues().get(0), tags.getAllValues().get(1));
        assertNotEquals(labels.getAllValues().get(0).get(EmrReleaseImages.KIND_LABEL),
                labels.getAllValues().get(1).get(EmrReleaseImages.KIND_LABEL));
    }

    @Test
    void anImageForAClusterWithFlocisFlinkHasEmrsFlinkFromItsImageAndANameOfItsOwn() {
        String flink = "public.ecr.aws/emr-on-eks/flink/emr-7.5.0-flink:latest";
        List<String> copied = makesMissing("emr-7.5.0", false, false, null, false, false, false, flink);

        // EMR's Flink, its configuration, its commands and its log folders, from a container of the EMR on EKS image,
        // never started, which then goes.
        assertEquals(List.of("flink:/usr/lib/flink", "flink:/etc/flink", "flink:/usr/bin/flink",
                "flink:/usr/bin/flink-yarn-session", "flink:/var/log/flink", "flink:/var/log/flink-cli"),
                copied.stream().filter(path -> path.startsWith("flink:")).toList());
        verify(docker).removeContainerCmd("flink");
        // Its /etc/default/flink, which /usr/bin/flink sources, keeps a FLINK_CONF_DIR or HADOOP_CONF_DIR already set.
        assertTrue(EmrFlink.DEFAULTS.contains("export FLINK_CONF_DIR=\"${FLINK_CONF_DIR:-/etc/flink/conf}\""));
        ArgumentCaptor<String> tags = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Map<String, String>> labels = mapCaptor();
        images.image("emr-7.5.0", SPARK, HIVE, false, false);
        verify(lifecycle, times(2)).commit(eq("target"), anyString(), tags.capture(), anyString(), labels.capture());
        assertNotEquals(tags.getAllValues().get(0), tags.getAllValues().get(1));
        assertNotEquals(labels.getAllValues().get(0).get(EmrReleaseImages.KIND_LABEL),
                labels.getAllValues().get(1).get(EmrReleaseImages.KIND_LABEL));
    }

    @Test
    void aReleaseOfTheAwsRuntimeForSparkGetsNoPig() throws IOException {
        // "Pig and Oozie are not included."
        List<String> copied = makesMissing("emr-spark-8.1.0", false, true);

        assertEquals(EmrReleaseImages.HADOOP_APART_COPIES.stream().map(EmrReleaseImages.Copy::from).toList(), copied);
        verify(pig, never()).download();
        verify(pig, never()).identity();
    }

    @Test
    void anImageForAClusterWithoutHiveHasHadoopsServicesAloneAndANameOfItsOwn() {
        List<String> copied = makesMissing(false);

        // No Hive, so a Hive step there finds no hive, as EMR's hive-script does without it.
        assertEquals(List.of("/usr/lib/hadoop-hdfs", "/usr/lib/hadoop-mapreduce", "/usr/lib/hadoop-yarn"), copied);
        assertTrue(EmrReleaseImages.COPIES.containsAll(EmrReleaseImages.HADOOP_COPIES));
        ArgumentCaptor<String> tags = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Map<String, String>> labels = mapCaptor();
        images.image("emr-7.5.0", SPARK, HIVE, true, false);
        verify(lifecycle, times(2)).commit(eq("target"), anyString(), tags.capture(), anyString(), labels.capture());
        assertNotEquals(tags.getAllValues().get(0), tags.getAllValues().get(1));
        // Nor does either replace the other: they are of two kinds.
        assertNotEquals(labels.getAllValues().get(0).get(EmrReleaseImages.KIND_LABEL),
                labels.getAllValues().get(1).get(EmrReleaseImages.KIND_LABEL));
    }

    @Test
    void anImageOfTheAwsRuntimeForSparkKeepsAnotherReleasesWholeHadoopApart() {
        List<String> copied = makesMissing("emr-spark-8.0.0", false);

        // Another release's services do not run on its newer Hadoop, so Spark's stays where it is.
        assertEquals(List.of("/usr/lib/hadoop", "/usr/lib/hadoop-hdfs", "/usr/lib/hadoop-mapreduce",
                "/usr/lib/hadoop-yarn"), copied);
        assertEquals("/opt", EmrReleaseImages.hadoopFolder("emr-spark-8.0.0"));
        assertTrue(EmrReleaseImages.HADOOP_APART_COPIES.stream().allMatch(copy -> "/opt".equals(copy.into())));
        verify(lifecycle).commit(eq("target"), anyString(),
                argThat(tag -> tag.matches("emr-spark-8\\.0\\.0-[0-9a-f]{12}")), eq("hadoop:hadoop"), any());
    }

    @Test
    void theImageANewerPullMakesReplacesTheOlderOnesOfItsKindButOneAContainerStillUses() {
        String repository = ContainerStorageHelper.dockerName(config, "emr-release");
        String name = repository + ":emr-7.5.0-"
                + Digests.sha256Hex("sha256:spark\nsha256:hive\n" + EmrReleaseImages.COPIES).substring(0, 12);
        // The one just made by its id, as an untagged image is listed, and one under its name.
        listed.addAll(List.of(image("sha256:made", "<none>:<none>"), image("sha256:same-name", name),
                image("sha256:older", repository + ":emr-7.5.0-000000000000"),
                image("sha256:used", repository + ":emr-7.5.0-111111111111")));
        RemoveImageCmd removed = mock(RemoveImageCmd.class, RETURNS_SELF);
        when(docker.removeImageCmd("sha256:older")).thenReturn(removed);
        RemoveImageCmd refused = mock(RemoveImageCmd.class, RETURNS_SELF);
        when(refused.exec()).thenThrow(new ConflictException("image is being used by running container"));
        when(docker.removeImageCmd("sha256:used")).thenReturn(refused);

        makesMissing(true);

        // Only images of its kind are listed: its release, the names of the two it is made of, and what is copied.
        ArgumentCaptor<Map<String, String>> committed = mapCaptor();
        verify(lifecycle).commit(eq("target"), eq(repository), anyString(), anyString(), committed.capture());
        verify(listImages).withLabelFilter(committed.getValue());
        assertTrue(committed.getValue().get(EmrReleaseImages.KIND_LABEL).matches("[0-9a-f]{12}"));
        // Without force, so Docker keeps one a container uses.
        verify(removed, never()).withForce(true);
        verify(docker).removeImageCmd("sha256:used");
        verify(docker, never()).removeImageCmd("sha256:made");
        verify(docker, never()).removeImageCmd("sha256:same-name");
    }

    @Test
    void anImageAStepOrABootstrapHoldsStaysUntilItIsReleased() {
        String repository = ContainerStorageHelper.dockerName(config, "emr-release");
        when(lifecycle.getDockerClient()).thenReturn(docker);
        when(containerBuilder.resolveImage(anyString()))
                .thenAnswer(invocation -> "mirror/" + invocation.getArgument(0));
        resolves("mirror/" + SPARK, "sha256:spark");
        resolves("mirror/" + HIVE, "sha256:hive");
        InspectImageCmd there = mock(InspectImageCmd.class);
        InspectImageResponse given = mock(InspectImageResponse.class);
        when(given.getId()).thenReturn("sha256:given");
        when(there.exec()).thenReturn(given);
        when(docker.inspectImageCmd(argThat((String image) -> image != null && image.startsWith(repository + ":"))))
                .thenReturn(there);
        // A step is given the image there, and has no container of it yet when a newer pull makes another.
        assertEquals("sha256:given", images.image("emr-7.5.0", SPARK, HIVE, true, false));
        listed.add(image("sha256:given", repository + ":emr-7.5.0-000000000000"));
        when(docker.removeImageCmd("sha256:given")).thenReturn(mock(RemoveImageCmd.class, RETURNS_SELF));

        makesMissing(true);

        verify(docker, never()).removeImageCmd("sha256:given");

        images.released("sha256:given");
        makesMissing(true);

        verify(docker).removeImageCmd("sha256:given");
    }

    @Test
    void anImageMadeOfOlderImagesIsNeverMadeAfterANewerOneOfItsKindToRemoveIt() throws InterruptedException {
        when(lifecycle.getDockerClient()).thenReturn(docker);
        when(containerBuilder.resolveImage(anyString())).thenAnswer(invocation -> invocation.getArgument(0));
        String repository = ContainerStorageHelper.dockerName(config, "emr-release");
        resolves(SPARK, "sha256:spark");
        // The Hive image's name leads to a newer id once a newer image is pulled under it.
        when(imageCache.resolveForLaunch(HIVE, ImagePullPolicy.PREFER_CACHED, null)).thenReturn(
                new LaunchImage("sha256:hive", null), new LaunchImage("sha256:newer-hive", null));
        when(docker.inspectImageCmd(anyString())).thenAnswer(invocation -> {
            InspectImageCmd inspect = mock(InspectImageCmd.class);
            if (invocation.<String>getArgument(0).startsWith(repository + ":")) {
                when(inspect.exec()).thenThrow(new NotFoundException("missing"));
            } else {
                when(inspect.exec()).thenReturn(mock(InspectImageResponse.class, RETURNS_DEEP_STUBS));
            }
            return inspect;
        });
        CreateContainerCmd create = mock(CreateContainerCmd.class, RETURNS_SELF);
        when(create.exec()).thenReturn(mock(CreateContainerResponse.class));
        when(docker.createContainerCmd(anyString())).thenReturn(create);
        when(docker.copyArchiveFromContainerCmd(any(), anyString())).thenAnswer(invocation -> {
            CopyArchiveFromContainerCmd from = mock(CopyArchiveFromContainerCmd.class);
            when(from.exec()).thenAnswer(read -> new ByteArrayInputStream(new byte[0]));
            return from;
        });
        when(docker.copyArchiveToContainerCmd(any())).thenReturn(copyCommand());
        when(docker.removeContainerCmd(any())).thenReturn(mock(RemoveContainerCmd.class, RETURNS_SELF));
        when(docker.removeImageCmd(anyString())).thenReturn(mock(RemoveImageCmd.class, RETURNS_SELF));
        when(listImages.exec()).thenAnswer(invocation -> List.copyOf(listed));
        when(docker.listImagesCmd()).thenReturn(listImages);
        CountDownLatch committing = new CountDownLatch(1);
        CountDownLatch committed = new CountDownLatch(1);
        AtomicInteger commits = new AtomicInteger();
        when(lifecycle.commit(any(), anyString(), anyString(), any(), any())).thenAnswer(invocation -> {
            String tag = invocation.getArgument(2);
            if (commits.getAndIncrement() == 0) {
                committing.countDown();
                assertTrue(committed.await(10, TimeUnit.SECONDS));
                listed.add(image("sha256:older", repository + ":" + tag));
                return "sha256:older";
            }
            listed.add(image("sha256:newer", repository + ":" + tag));
            return "sha256:newer";
        });
        AtomicReference<String> first = new AtomicReference<>();
        Thread older = Thread.ofPlatform().start(() -> first.set(images.image("emr-7.5.0", SPARK, HIVE, true, false)));
        assertTrue(committing.await(10, TimeUnit.SECONDS));

        AtomicReference<String> second = new AtomicReference<>();
        Thread newer = Thread.ofPlatform().start(() -> second.set(images.image("emr-7.5.0", SPARK, HIVE, true, false)));
        ThreadStates.awaitBlockedOrDone(newer);
        // It waits for the image of its kind being made before it reads where the two names lead.
        verify(imageCache, times(1)).resolveForLaunch(HIVE, ImagePullPolicy.PREFER_CACHED, null);
        committed.countDown();
        older.join(10_000);
        newer.join(10_000);

        assertEquals("sha256:older", first.get());
        assertEquals("sha256:newer", second.get());
        // The newer one is made last, and the older one, which the first caller still holds, stays too.
        verify(docker, never()).removeImageCmd("sha256:newer");
        verify(docker, never()).removeImageCmd("sha256:older");
    }

    @Test
    void anImageOfAReleaseWithAHiveImageRunsItsOwnHadoop() {
        assertNull(EmrReleaseImages.hadoopFolder("emr-7.5.0"));
    }

    @Test
    void aSecondThreadAskingWhileTheImageIsMadeWaitsThenFindsItThere() throws InterruptedException {
        when(lifecycle.getDockerClient()).thenReturn(docker);
        when(containerBuilder.resolveImage(anyString())).thenAnswer(invocation -> invocation.getArgument(0));
        resolvesEachToItself();
        String repository = ContainerStorageHelper.dockerName(config, "emr-release");
        AtomicBoolean made = new AtomicBoolean();
        when(docker.inspectImageCmd(anyString())).thenAnswer(invocation -> {
            String image = invocation.getArgument(0);
            InspectImageCmd inspect = mock(InspectImageCmd.class);
            InspectImageResponse response = mock(InspectImageResponse.class, RETURNS_DEEP_STUBS);
            when(response.getId()).thenReturn("sha256:made");
            if (image.startsWith(repository + ":") && !made.get()) {
                when(inspect.exec()).thenThrow(new NotFoundException("missing"));
            } else {
                when(inspect.exec()).thenReturn(response);
            }
            return inspect;
        });
        CreateContainerCmd create = mock(CreateContainerCmd.class, RETURNS_SELF);
        when(create.exec()).thenReturn(mock(CreateContainerResponse.class));
        when(docker.createContainerCmd(anyString())).thenReturn(create);
        when(docker.copyArchiveFromContainerCmd(any(), anyString())).thenAnswer(invocation -> {
            CopyArchiveFromContainerCmd from = mock(CopyArchiveFromContainerCmd.class);
            when(from.exec()).thenAnswer(read -> new ByteArrayInputStream(new byte[0]));
            return from;
        });
        when(docker.copyArchiveToContainerCmd(any())).thenReturn(copyCommand());
        when(docker.removeContainerCmd(any())).thenReturn(mock(RemoveContainerCmd.class, RETURNS_SELF));
        when(listImages.exec()).thenAnswer(invocation -> listed);
        when(docker.listImagesCmd()).thenReturn(listImages);
        CountDownLatch committing = new CountDownLatch(1);
        CountDownLatch committed = new CountDownLatch(1);
        when(lifecycle.commit(any(), anyString(), anyString(), any(), any())).thenAnswer(invocation -> {
            committing.countDown();
            assertTrue(committed.await(10, TimeUnit.SECONDS));
            made.set(true);
            return "sha256:made";
        });
        Thread first = Thread.ofPlatform().start(() -> images.image("emr-7.5.0", SPARK, HIVE, true, false));
        assertTrue(committing.await(10, TimeUnit.SECONDS));

        AtomicReference<String> found = new AtomicReference<>();
        Thread second = Thread.ofPlatform().start(() -> found.set(images.image("emr-7.5.0", SPARK, HIVE, true, false)));
        ThreadStates.awaitBlockedOrDone(second);
        committed.countDown();
        first.join(10_000);
        second.join(10_000);

        // One container of each image, one commit: the second found the image the first made.
        verify(docker, times(2)).createContainerCmd(anyString());
        verify(lifecycle, times(1)).commit(any(), anyString(), anyString(), any(), any());
        assertEquals("sha256:made", found.get());
    }

    @Test
    void anImageThatIsThereIsUsedAsItIs() {
        when(lifecycle.getDockerClient()).thenReturn(docker);
        when(containerBuilder.resolveImage(anyString())).thenAnswer(invocation -> invocation.getArgument(0));
        InspectImageCmd there = mock(InspectImageCmd.class);
        InspectImageResponse made = mock(InspectImageResponse.class);
        when(made.getId()).thenReturn("sha256:made");
        when(there.exec()).thenReturn(made);
        when(docker.inspectImageCmd(anyString())).thenReturn(there);
        resolvesEachToItself();

        assertEquals("sha256:made", images.image("emr-7.5.0", SPARK, HIVE, true, false));

        verify(docker, never()).createContainerCmd(anyString());
        verify(lifecycle, never()).commit(any(), anyString(), anyString(), any(), any());
    }

    @Test
    void anImageIsNamedAfterTheIdsOfTheImagesItIsMadeOfSoANewerPullMakesAnother() {
        when(lifecycle.getDockerClient()).thenReturn(docker);
        when(containerBuilder.resolveImage(anyString())).thenAnswer(invocation -> invocation.getArgument(0));
        resolves(SPARK, "sha256:spark");
        // The Hive image's name leads to another id once a newer image is pulled under it.
        when(imageCache.resolveForLaunch(HIVE, ImagePullPolicy.PREFER_CACHED, null)).thenReturn(
                new LaunchImage("sha256:hive", null), new LaunchImage("sha256:hive", null),
                new LaunchImage("sha256:newer-hive", null));
        List<String> asked = new ArrayList<>();
        when(docker.inspectImageCmd(anyString())).thenAnswer(invocation -> {
            asked.add(invocation.getArgument(0));
            InspectImageCmd there = mock(InspectImageCmd.class);
            when(there.exec()).thenReturn(new InspectImageResponse().withId("sha256:made"));
            return there;
        });

        images.image("emr-7.5.0", SPARK, HIVE, true, false);
        images.image("emr-7.5.0", SPARK, HIVE, true, false);
        images.image("emr-7.5.0", SPARK, HIVE, true, false);

        assertEquals(asked.get(0), asked.get(1));
        assertNotEquals(asked.get(0), asked.get(2));
    }

    @Test
    void aNewerPullOfAnImageItIsMadeOfMakesAnotherThroughTheImageCache() {
        // A daemon whose local tags a test moves, as a docker pull would, keeping the image a tag leaves, behind a real
        // image cache.
        Map<String, String> tags = new HashMap<>(Map.of(SPARK, "sha256:spark", HIVE, "sha256:hive"));
        Set<String> images = new HashSet<>(tags.values());
        String repository = ContainerStorageHelper.dockerName(config, "emr-release");
        List<String> asked = new ArrayList<>();
        DockerClient daemon = mock(DockerClient.class);
        InfoCmd info = mock(InfoCmd.class);
        when(info.exec()).thenReturn(new Info().withOsType("linux").withArchitecture("amd64"));
        when(daemon.infoCmd()).thenReturn(info);
        when(daemon.inspectImageCmd(anyString())).thenAnswer(invocation -> {
            String reference = invocation.getArgument(0);
            InspectImageCmd inspect = mock(InspectImageCmd.class);
            if (reference.startsWith(repository + ":")) {
                // The image made of them, there whatever its name.
                asked.add(reference);
                when(inspect.exec()).thenReturn(new InspectImageResponse().withId("sha256:made"));
            } else if (tags.containsKey(reference) || images.contains(reference)) {
                when(inspect.exec()).thenReturn(new InspectImageResponse()
                        .withId(tags.getOrDefault(reference, reference)).withOs("linux").withArch("amd64")
                        .withRepoDigests(List.of()));
            } else {
                when(inspect.exec()).thenThrow(new NotFoundException("No such image: " + reference));
            }
            return inspect;
        });
        EmulatorConfig cacheConfig = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(cacheConfig.docker().registryCredentials()).thenReturn(List.of());
        when(cacheConfig.docker().imagePullTimeoutSeconds()).thenReturn(300);
        when(lifecycle.getDockerClient()).thenReturn(daemon);
        when(containerBuilder.resolveImage(anyString())).thenAnswer(invocation -> invocation.getArgument(0));
        EmrReleaseImages cached = new EmrReleaseImages(lifecycle, containerBuilder,
                new ImageCacheService(daemon, cacheConfig), config, pig, sqoop, hbase, phoenix, livy,
                zeppelin, oozie);

        cached.image("emr-7.5.0", SPARK, HIVE, true, false);
        tags.put(HIVE, "sha256:newer-hive");
        images.add("sha256:newer-hive");
        cached.image("emr-7.5.0", SPARK, HIVE, true, false);

        assertNotEquals(asked.get(0), asked.get(1));
    }

    // The two images are resolved as a launch would, their names read again each time, pulled only when missing.
    // Makes a missing image, with Hive or without, from containers whose copies are recorded, and returns the paths
    // copied from the Hive image's.
    private List<String> makesMissing(boolean withHive) {
        return makesMissing("emr-7.5.0", withHive);
    }

    private List<String> makesMissing(String release, boolean withHive) {
        return makesMissing(release, withHive, false);
    }

    private List<String> makesMissing(String release, boolean withHive, boolean withPig) {
        return makesMissing(release, withHive, withPig, null);
    }

    private List<String> makesMissing(String release, boolean withHive, boolean withPig, String trino) {
        return makesMissing(release, withHive, withPig, trino, false);
    }

    private List<String> makesMissing(String release, boolean withHive, boolean withPig, String trino,
                                      boolean withHbase) {
        return makesMissing(release, withHive, withPig, trino, withHbase, false);
    }

    private List<String> makesMissing(String release, boolean withHive, boolean withPig, String trino,
                                      boolean withHbase, boolean withPhoenix) {
        return makesMissing(release, withHive, withPig, trino, withHbase, withPhoenix, false);
    }

    private List<String> makesMissing(String release, boolean withHive, boolean withPig, String trino,
                                      boolean withHbase, boolean withPhoenix, boolean withLivy) {
        return makesMissing(release, withHive, withPig, trino, withHbase, withPhoenix, withLivy, null);
    }

    // What the image made copies, a path of the Trino image's container as cli:<path>, with Trino's CLI of trino, with
    // HBase and ZooKeeper where withHbase, with Phoenix and its Query Server where withPhoenix, with Livy's server
    // where withLivy, and with EMR's Flink of flink, a path of that image's container as flink:<path>.
    private List<String> makesMissing(String release, boolean withHive, boolean withPig, String trino,
                                      boolean withHbase, boolean withPhoenix, boolean withLivy, String flink) {
        return makesMissing(release, ReleaseImages.Contents.HADOOP.withHive(withHive).withPig(withPig)
                .withHbase(withHbase).withPhoenix(withPhoenix).withLivy(withLivy)
                .withEngine(trino != null ? EmrTrino.ENGINE : null, trino).withFlink(flink));
    }

    // What the image of a release with those contents copies from the Hive image, and from the engine's and Flink's.
    private List<String> makesMissing(String release, ReleaseImages.Contents contents) {
        String trino = contents.engineImage();
        String flink = contents.flinkImage();
        when(lifecycle.getDockerClient()).thenReturn(docker);
        String repository = ContainerStorageHelper.dockerName(config, "emr-release");
        // The two are pulled as a container's image would be, from the image-registry-base it names.
        when(containerBuilder.resolveImage(anyString()))
                .thenAnswer(invocation -> "mirror/" + invocation.getArgument(0));
        resolves("mirror/" + SPARK, "sha256:spark");
        resolves("mirror/" + HIVE, "sha256:hive");
        InspectImageCmd missing = mock(InspectImageCmd.class);
        when(missing.exec()).thenThrow(new NotFoundException("missing"));
        when(docker.inspectImageCmd(argThat((String image) -> image != null && image.startsWith(repository + ":"))))
                .thenReturn(missing);
        InspectImageCmd spark = mock(InspectImageCmd.class);
        InspectImageResponse sparkImage = mock(InspectImageResponse.class);
        ContainerConfig sparkConfig = mock(ContainerConfig.class);
        when(sparkConfig.getUser()).thenReturn("hadoop:hadoop");
        when(sparkImage.getConfig()).thenReturn(sparkConfig);
        when(spark.exec()).thenReturn(sparkImage);
        when(docker.inspectImageCmd("sha256:spark")).thenReturn(spark);
        container("sha256:spark", "target");
        container("sha256:hive", "source");
        List<String> copied = new ArrayList<>();
        when(docker.copyArchiveFromContainerCmd(eq("source"), anyString())).thenAnswer(invocation -> {
            copied.add(invocation.getArgument(1));
            CopyArchiveFromContainerCmd from = mock(CopyArchiveFromContainerCmd.class);
            when(from.exec()).thenAnswer(read -> new ByteArrayInputStream(new byte[0]));
            return from;
        });
        if (trino != null) {
            resolves("mirror/" + trino, "sha256:trino");
            container("sha256:trino", "cli");
            when(docker.copyArchiveFromContainerCmd(eq("cli"), anyString())).thenAnswer(invocation -> {
                copied.add("cli:" + invocation.getArgument(1));
                CopyArchiveFromContainerCmd from = mock(CopyArchiveFromContainerCmd.class);
                when(from.exec()).thenAnswer(read -> new ByteArrayInputStream(new byte[0]));
                return from;
            });
        }
        if (flink != null) {
            resolves("mirror/" + flink, "sha256:flink");
            container("sha256:flink", "flink");
            when(docker.copyArchiveFromContainerCmd(eq("flink"), anyString())).thenAnswer(invocation -> {
                copied.add("flink:" + invocation.getArgument(1));
                CopyArchiveFromContainerCmd from = mock(CopyArchiveFromContainerCmd.class);
                when(from.exec()).thenAnswer(read -> new ByteArrayInputStream(new byte[0]));
                return from;
            });
        }
        if (copiedInto != null) {
            when(docker.copyArchiveToContainerCmd("target")).thenAnswer(invocation -> recording(copiedInto));
        } else {
            when(docker.copyArchiveToContainerCmd("target")).thenReturn(copyCommand());
        }
        when(lifecycle.commit(eq("target"), eq(repository), anyString(), eq("hadoop:hadoop"), any()))
                .thenReturn("sha256:made");
        when(docker.removeContainerCmd(anyString())).thenReturn(mock(RemoveContainerCmd.class, RETURNS_SELF));
        when(listImages.exec()).thenAnswer(invocation -> listed);
        when(docker.listImagesCmd()).thenReturn(listImages);

        assertEquals("sha256:made", images.image(release, SPARK, HIVE, contents));
        return copied;
    }

    /**
     * A stub-only command: Mockito verification on it is unsupported. Tests that verify copy calls
     * must create a recording mock and account for the tar streams retained by its invocation history.
     */
    private static CopyArchiveToContainerCmd copyCommand() {
        // These fixtures verify source paths, not copy-command calls. Recording every call
        // would retain each closed tar pipe's 16 MiB buffer for the lifetime of this mock.
        return mock(CopyArchiveToContainerCmd.class, withSettings().defaultAnswer(RETURNS_SELF).stubOnly());
    }

    // A stub-only command that keeps each archive it is given, read whole, with the path it goes to.
    private static CopyArchiveToContainerCmd recording(List<Map.Entry<String, byte[]>> archives) {
        CopyArchiveToContainerCmd copy = copyCommand();
        AtomicReference<String> path = new AtomicReference<>();
        when(copy.withRemotePath(anyString())).thenAnswer(invocation -> {
            path.set(invocation.getArgument(0));
            return copy;
        });
        when(copy.withTarInputStream(any())).thenAnswer(invocation -> {
            archives.add(Map.entry(path.get(), invocation.<InputStream>getArgument(0).readAllBytes()));
            return copy;
        });
        return copy;
    }

    // A download of an empty distribution, a gzipped tar with nothing in it.
    private static Path emptyZip() throws IOException {
        Path download = Files.createTempFile("floci-livy-", ".zip");
        try (ZipArchiveOutputStream zip = new ZipArchiveOutputStream(Files.newOutputStream(download))) {
            zip.finish();
        }
        return download;
    }

    private static Path emptyDownload(String prefix) throws IOException {
        Path download = Files.createTempFile(prefix, ".tar.gz");
        ByteArrayOutputStream empty = new ByteArrayOutputStream();
        try (TarArchiveOutputStream tar = new TarArchiveOutputStream(new GZIPOutputStream(empty))) {
            tar.finish();
        }
        return Files.write(download, empty.toByteArray());
    }

    private void resolves(String image, String id) {
        when(imageCache.resolveForLaunch(image, ImagePullPolicy.PREFER_CACHED, null))
                .thenReturn(new LaunchImage(id, null));
    }

    private void resolvesEachToItself() {
        when(imageCache.resolveForLaunch(anyString(), eq(ImagePullPolicy.PREFER_CACHED), isNull()))
                .thenAnswer(invocation -> new LaunchImage(invocation.getArgument(0), null));
    }

    private static Image image(String id, String tag) {
        Image image = mock(Image.class);
        when(image.getId()).thenReturn(id);
        when(image.getRepoTags()).thenReturn(new String[] {tag});
        return image;
    }

    @SuppressWarnings("unchecked")
    private static ArgumentCaptor<Map<String, String>> mapCaptor() {
        return ArgumentCaptor.forClass(Map.class);
    }

    private void container(String image, String id) {
        CreateContainerCmd create = mock(CreateContainerCmd.class, RETURNS_SELF);
        CreateContainerResponse created = mock(CreateContainerResponse.class);
        when(created.getId()).thenReturn(id);
        when(create.exec()).thenReturn(created);
        when(docker.createContainerCmd(image)).thenReturn(create);
    }

    private static byte[] copied(byte[] archive, EmrReleaseImages.Copy copy) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        EmrReleaseImages.copy(new ByteArrayInputStream(archive), out, copy);
        return out.toByteArray();
    }

    // Each entry as one line: a folder, a file and its text, a symbolic link and where it leads, or a hard link.
    private static List<String> entries(byte[] archive) throws IOException {
        List<String> entries = new ArrayList<>();
        try (TarArchiveInputStream in = new TarArchiveInputStream(new ByteArrayInputStream(archive))) {
            TarArchiveEntry entry;
            while ((entry = in.getNextEntry()) != null) {
                if (entry.isDirectory()) {
                    entries.add(entry.getName() + " dir");
                } else if (entry.isSymbolicLink()) {
                    entries.add(entry.getName() + " -> " + entry.getLinkName());
                } else if (entry.isLink()) {
                    entries.add(entry.getName() + " => " + entry.getLinkName());
                } else {
                    entries.add(entry.getName() + " = " + new String(in.readAllBytes(), StandardCharsets.UTF_8));
                }
            }
        }
        return entries;
    }

    private static byte[] tar(Entry... entries) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (TarArchiveOutputStream tar = RetryingTarCopier.newTarStream(out)) {
            for (Entry entry : entries) {
                tar.putArchiveEntry(entry.header());
                tar.write(entry.content());
                tar.closeArchiveEntry();
            }
        }
        return out.toByteArray();
    }

    private static Entry directory(String name) {
        return new Entry(new TarArchiveEntry(name), new byte[0]);
    }

    private static Entry file(String name, String text) {
        byte[] content = text.getBytes(StandardCharsets.UTF_8);
        TarArchiveEntry header = new TarArchiveEntry(name);
        header.setSize(content.length);
        return new Entry(header, content);
    }

    private static Entry symlink(String name, String target) {
        TarArchiveEntry header = new TarArchiveEntry(name, TarConstants.LF_SYMLINK);
        header.setLinkName(target);
        return new Entry(header, new byte[0]);
    }

    private static Entry hardLink(String name, String target) {
        TarArchiveEntry header = new TarArchiveEntry(name, TarConstants.LF_LINK);
        header.setLinkName(target);
        return new Entry(header, new byte[0]);
    }

    private record Entry(TarArchiveEntry header, byte[] content) {
    }
}
