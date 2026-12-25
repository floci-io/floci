package io.floci.aws.services.emr;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CreateContainerCmd;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class OozieDistributionTest {

    @TempDir
    Path folder;

    @Test
    void theImageNamesOoziesPackagesByTheirChecksumsAndHowTheyAreConverted() {
        String identity = distribution().identity();

        assertEquals("oozie " + "aa".repeat(64) + "\noozie-client " + "bb".repeat(64) + "\n"
                + OozieDistribution.CONVERT, identity);
    }

    @Test
    void ooziesServerClientTemplatesCommandAndLibextFolderAreKeptAndThePackagesOtherFilesAreNot() {
        for (String kept : List.of("usr/lib/oozie", "usr/lib/oozie/bin/oozied.sh", "usr/lib/oozie/lib-client/a.jar",
                "usr/lib/oozie/embedded-oozie-server/webapp/WEB-INF/lib/oozie-core-5.2.1.jar",
                "etc/oozie/conf.dist/oozie-site.xml", "usr/bin/oozie", "var/lib/oozie")) {
            assertTrue(OozieDistribution.kept(kept), kept);
        }
        // oozie-setup runs as an oozie user the image does not have.
        for (String left : List.of("usr/bin/oozie-setup", "usr/share/doc/oozie/README", "etc/rc.d/init.d/oozie",
                "var/log/oozie", "usr/lib/oozie-other/x", "etc/oozie/conf.dist/../x", "usr/lib/oozie/../../x")) {
            assertFalse(OozieDistribution.kept(left), left);
        }
    }

    @Test
    void itWritesWhatOozieRunsFromOwnedByRootWithTheSharelibsOwnJarsAndTheLinkToItsConfiguration()
            throws IOException {
        Path client = archive("client.tar.gz", ordered(
                "./usr/bin/oozie", "client",
                "./usr/lib/oozie/lib-client/oozie-client-5.2.1.jar", "jar",
                "./usr/share/doc/oozie/README", "doc"), Map.of());
        Path server = archive("server.tar.gz", ordered(
                "./usr/lib/oozie/bin/oozied.sh", "server",
                "./etc/oozie/conf.dist/oozie-site.xml", "<configuration/>",
                "./usr/bin/oozie-setup", "setup"), Map.of("./usr/lib/oozie/libext", "/var/lib/oozie"));
        // Bigtop's sharelib, in the server's package as an archive of its own.
        Path sharelib = archive("sharelib.tar.gz", ordered(
                "share/lib/spark/oozie-sharelib-spark-5.2.1.jar", "launcher",
                "share/lib/spark/spark-core_2.12-3.2.3.jar", "bigtop's spark",
                "share/lib/oozie/oozie-sharelib-oozie-5.2.1.jar", "oozie",
                "share/lib/oozie/commons-lang3-3.12.0.jar", "lang",
                "share/lib/git/org.eclipse.jgit-5.13.jar", "jgit",
                "share/lib/hive/hive-exec-3.1.3.jar", "bigtop's hive"), Map.of());
        server = withEntry(server, "./usr/lib/oozie/oozie-sharelib.tar.gz", Files.readAllBytes(sharelib));
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        OozieDistribution.write(client, server, out);

        Map<String, TarArchiveEntry> entries = new LinkedHashMap<>();
        Map<String, String> contents = new LinkedHashMap<>();
        try (TarArchiveInputStream in = new TarArchiveInputStream(new ByteArrayInputStream(out.toByteArray()))) {
            TarArchiveEntry entry;
            while ((entry = in.getNextEntry()) != null) {
                entries.put(entry.getName(), entry);
                contents.put(entry.getName(), new String(in.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        assertEquals(List.of("usr/bin/oozie", "usr/lib/oozie/lib-client/oozie-client-5.2.1.jar",
                "usr/lib/oozie/bin/oozied.sh", "etc/oozie/conf.dist/oozie-site.xml", "usr/lib/oozie/libext",
                "usr/lib/oozie/floci-sharelib/spark/oozie-sharelib-spark-5.2.1.jar",
                "usr/lib/oozie/floci-sharelib/oozie/oozie-sharelib-oozie-5.2.1.jar",
                "usr/lib/oozie/floci-sharelib/oozie/commons-lang3-3.12.0.jar",
                "usr/lib/oozie/floci-sharelib/git/org.eclipse.jgit-5.13.jar", "etc/oozie/conf"),
                List.copyOf(entries.keySet()));
        assertEquals("launcher", contents.get("usr/lib/oozie/floci-sharelib/spark/oozie-sharelib-spark-5.2.1.jar"));
        assertEquals("server", contents.get("usr/lib/oozie/bin/oozied.sh"));
        assertEquals("/var/lib/oozie", entries.get("usr/lib/oozie/libext").getLinkName());
        assertEquals(EmrOozie.CONF, entries.get("etc/oozie/conf").getLinkName());
        assertTrue(entries.get("etc/oozie/conf").isSymbolicLink());
        for (TarArchiveEntry entry : entries.values()) {
            assertEquals(0, entry.getLongUserId(), entry.getName());
            assertEquals("root", entry.getUserName(), entry.getName());
        }
        assertEquals(0755, entries.get("usr/lib/oozie/bin/oozied.sh").getMode() & 0777);
        assertEquals(0644, entries.get("usr/lib/oozie/floci-sharelib/git/org.eclipse.jgit-5.13.jar").getMode());
    }

    @Test
    void aPackageTheImageCannotConvertFailsItsImageAndLeavesNoArchiveBehind() throws IOException {
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        DockerClient docker = mock(DockerClient.class);
        when(lifecycleManager.getDockerClient()).thenReturn(docker);
        when(docker.createContainerCmd("sha256:spark")).thenReturn(mock(CreateContainerCmd.class, RETURNS_SELF));
        doThrow(new IllegalStateException("Converting oozie.rpm exited with status 127")).when(lifecycleManager)
                .runHelper(any(), anyString(), eq(OozieDistribution.CONVERT_TIMEOUT), any(), any());
        Path rpm = Files.writeString(folder.resolve("oozie.rpm"), "rpm");

        IOException failure = assertThrows(IOException.class,
                () -> distribution().convert(lifecycleManager, "sha256:spark", Map.of(), rpm));

        assertEquals("Could not convert oozie.rpm: Converting oozie.rpm exited with status 127", failure.getMessage());
        try (Stream<Path> files = Files.list(folder)) {
            assertEquals(List.of(rpm), files.toList());
        }
    }

    private OozieDistribution distribution() {
        EmulatorConfig.EmrOozieConfig config = mock(EmulatorConfig.EmrOozieConfig.class);
        when(config.urls()).thenReturn(List.of("https://downloads.example/oozie.rpm"));
        when(config.sha512()).thenReturn("AA".repeat(64));
        when(config.clientUrls()).thenReturn(List.of("https://downloads.example/oozie-client.rpm"));
        when(config.clientSha512()).thenReturn("BB".repeat(64));
        return new OozieDistribution(config, Duration.ofSeconds(1), Duration.ofSeconds(1), folder);
    }

    // Names and texts, in the order given.
    private static Map<String, String> ordered(String... namesAndTexts) {
        Map<String, String> ordered = new LinkedHashMap<>();
        for (int i = 0; i < namesAndTexts.length; i += 2) {
            ordered.put(namesAndTexts[i], namesAndTexts[i + 1]);
        }
        return ordered;
    }

    // A gzipped archive of these files, owned by a user other than root, and these links.
    private Path archive(String name, Map<String, String> files, Map<String, String> links) throws IOException {
        Path archive = folder.resolve(name);
        try (TarArchiveOutputStream tar = new TarArchiveOutputStream(
                new GZIPOutputStream(Files.newOutputStream(archive)))) {
            for (Map.Entry<String, String> file : files.entrySet()) {
                byte[] bytes = file.getValue().getBytes(StandardCharsets.UTF_8);
                TarArchiveEntry entry = new TarArchiveEntry(file.getKey());
                entry.setSize(bytes.length);
                entry.setMode(file.getKey().contains("/bin/") ? 0100755 : 0100644);
                entry.setIds(1000, 1000);
                entry.setNames("builder", "builder");
                tar.putArchiveEntry(entry);
                tar.write(bytes);
                tar.closeArchiveEntry();
            }
            for (Map.Entry<String, String> link : links.entrySet()) {
                TarArchiveEntry entry = new TarArchiveEntry(link.getKey(), TarArchiveEntry.LF_SYMLINK);
                entry.setLinkName(link.getValue());
                entry.setIds(1000, 1000);
                tar.putArchiveEntry(entry);
                tar.closeArchiveEntry();
            }
        }
        return archive;
    }

    // The gzipped archive with one more file at its end.
    private Path withEntry(Path archive, String name, byte[] bytes) throws IOException {
        Path more = folder.resolve("more-" + archive.getFileName());
        try (TarArchiveInputStream in = new TarArchiveInputStream(
                new GZIPInputStream(Files.newInputStream(archive)));
             TarArchiveOutputStream out = new TarArchiveOutputStream(
                     new GZIPOutputStream(Files.newOutputStream(more)))) {
            TarArchiveEntry entry;
            while ((entry = in.getNextEntry()) != null) {
                out.putArchiveEntry(entry);
                in.transferTo(out);
                out.closeArchiveEntry();
            }
            TarArchiveEntry added = new TarArchiveEntry(name);
            added.setSize(bytes.length);
            out.putArchiveEntry(added);
            out.write(bytes);
            out.closeArchiveEntry();
        }
        return more;
    }
}
