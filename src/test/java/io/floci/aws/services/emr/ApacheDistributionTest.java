package io.floci.aws.services.emr;

import com.sun.net.httpserver.HttpServer;
import io.floci.aws.testing.ParallelLocks;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

// It serves its downloads on a loopback port of its own.
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class ApacheDistributionTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    // A layout that keeps no top-level jar and writes two files of its own, as ZooKeeper's and HBase's will.
    private static final ApacheDistribution.Layout LAYOUT = new ApacheDistribution.Layout("/usr/lib", "zookeeper",
            Set.of("bin", "lib"), Set.of("LICENSE.txt"), Set.of(), List.of("lib/skipped/"), written());

    @TempDir
    Path downloads;
    private HttpServer server;
    private byte[] distribution;

    @BeforeEach
    void serve() throws IOException {
        distribution = gzippedTar(Map.of("zookeeper-3.9.3/bin/zkServer.sh", "#!/bin/sh",
                "zookeeper-3.9.3/lib/zookeeper.jar", "classes", "zookeeper-3.9.3/lib/skipped/old.jar", "old",
                "zookeeper-3.9.3/top.jar", "jar", "zookeeper-3.9.3/docs/index.html", "docs",
                "zookeeper-3.9.3/LICENSE.txt", "licence"));
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/zookeeper.tar.gz", exchange -> {
            exchange.sendResponseHeaders(200, distribution.length);
            try (OutputStream body = exchange.getResponseBody()) {
                body.write(distribution);
            }
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void aDistributionIsCheckedWithTheDigestItsProjectPublishes() throws Exception {
        Path downloaded = distribution(sha512(distribution)).download();

        try {
            assertArrayEquals(distribution, Files.readAllBytes(downloaded));
        } finally {
            Files.deleteIfExists(downloaded);
        }
    }

    @Test
    void anotherDigestFailsTheDownloadNamingItsAlgorithmAndSetting() {
        String expected = "0".repeat(128);

        IOException failed = assertThrows(IOException.class, () -> distribution(expected).download());

        assertEquals("Could not download Apache ZooKeeper: " + url() + ": has the SHA-512 " + sha512(distribution)
                + ", not the " + expected + " example.sha512 names", failed.getMessage());
    }

    @Test
    void theImageNamesItByItsChecksumAndTheFilesItsLayoutWrites() {
        assertEquals("zookeeper " + "ab".repeat(64) + " {conf/java.env=export JVMFLAGS=-Xmx512m\n, "
                + "conf/zoo.cfg=tickTime=2000\n}", distribution("AB".repeat(64)).identity());
    }

    @Test
    void anotherFileItsLayoutWritesMakesAnotherImage() {
        ApacheDistribution.Layout other = new ApacheDistribution.Layout(LAYOUT.folder(), LAYOUT.name(),
                LAYOUT.folders(), LAYOUT.files(), Set.of(), LAYOUT.leftOut(),
                Map.of("conf/zoo.cfg", "tickTime=3000\n"));

        assertNotEquals(distribution("AB".repeat(64)).identity(), new ApacheDistribution("Apache ZooKeeper", other,
                List.of(url()), "SHA-512", "AB".repeat(64), "example.sha512", TIMEOUT, TIMEOUT, downloads).identity());
    }

    @Test
    void aLayoutKeepsItsFoldersAndFilesAloneThenWritesItsOwnFiles(@TempDir Path folder) throws Exception {
        Path download = folder.resolve("zookeeper.tar.gz");
        Files.write(download, distribution);
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        ApacheDistribution.write(LAYOUT, download, out);

        // No top-level jar, no docs and nothing under a folder left out; Floci's files after the distribution's.
        Map<String, String> entries = entries(out.toByteArray());
        assertEquals(List.of("zookeeper/LICENSE.txt", "zookeeper/bin/zkServer.sh", "zookeeper/lib/zookeeper.jar",
                "zookeeper/conf/zoo.cfg", "zookeeper/conf/java.env"), List.copyOf(entries.keySet()));
        assertEquals("tickTime=2000\n", entries.get("zookeeper/conf/zoo.cfg"));
        assertEquals("/usr/lib/zookeeper", LAYOUT.home());
    }

    @Test
    void aLayoutKeepsTheTopLevelFilesOfItsSuffixesAndNoAppleDoubleFileNorExtendedAttribute(@TempDir Path folder)
            throws Exception {
        // As Zeppelin's, made on a Mac: a ._ file beside each file, each entry with the Mac's extended attributes, its
        // web archives named by its version.
        Path download = folder.resolve("zeppelin.tgz");
        Files.write(download, gzippedTar(Map.of("zeppelin-0.11.1/bin/zeppelin.sh", "#!/bin/bash",
                "zeppelin-0.11.1/bin/._zeppelin.sh", "metadata", "zeppelin-0.11.1/lib/server.jar", "classes",
                "zeppelin-0.11.1/lib/._server.jar", "metadata", "zeppelin-0.11.1/zeppelin-web-0.11.1.war", "web",
                "zeppelin-0.11.1/._zeppelin-web-0.11.1.war", "metadata", "zeppelin-0.11.1/top.jar", "jar",
                "zeppelin-0.11.1/._bin", "metadata"), Map.of("LIBARCHIVE.xattr.com.apple.provenance", "AQIA")));
        ApacheDistribution.Layout wars = new ApacheDistribution.Layout("/usr/lib", "zeppelin", Set.of("bin", "lib"),
                Set.of(), Set.of(".war"), List.of(), Map.of());
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        ApacheDistribution.write(wars, download, out);

        assertEquals(List.of("zeppelin/bin/zeppelin.sh", "zeppelin/lib/server.jar", "zeppelin/zeppelin-web-0.11.1.war"),
                List.copyOf(modes(out.toByteArray()).keySet()));
        try (TarArchiveInputStream in = new TarArchiveInputStream(new ByteArrayInputStream(out.toByteArray()))) {
            TarArchiveEntry entry;
            while ((entry = in.getNextEntry()) != null) {
                assertEquals(Map.of(), entry.getExtraPaxHeaders(), entry.getName());
            }
        }
    }

    @Test
    void aZipIsWrittenAsTheLayoutKeepsItStoredOrDeflatedWithItsModesAndWithoutItsLinks(@TempDir Path folder)
            throws Exception {
        Path download = folder.resolve("zookeeper.zip");
        try (ZipArchiveOutputStream zip = new ZipArchiveOutputStream(download)) {
            zipEntry(zip, "zookeeper-3.9.3/bin/zkServer.sh", "#!/bin/sh", 0100755, ZipEntry.DEFLATED);
            zipEntry(zip, "zookeeper-3.9.3/lib/zookeeper.jar", "classes", 0100640, ZipEntry.STORED);
            zipEntry(zip, "zookeeper-3.9.3/lib/latest.jar", "zookeeper.jar", 0120777, ZipEntry.DEFLATED);
            zipEntry(zip, "zookeeper-3.9.3/docs/index.html", "docs", 0100644, ZipEntry.DEFLATED);
            // A zip made elsewhere than on Unix has no mode.
            zipEntry(zip, "zookeeper-3.9.3/LICENSE.txt", "licence", 0, ZipEntry.DEFLATED);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        ApacheDistribution.writeZip(LAYOUT, download, out);

        Map<String, String> entries = entries(out.toByteArray());
        assertEquals(List.of("zookeeper/bin/zkServer.sh", "zookeeper/lib/zookeeper.jar", "zookeeper/LICENSE.txt",
                "zookeeper/conf/zoo.cfg", "zookeeper/conf/java.env"), List.copyOf(entries.keySet()));
        assertEquals("#!/bin/sh", entries.get("zookeeper/bin/zkServer.sh"));
        assertEquals("classes", entries.get("zookeeper/lib/zookeeper.jar"));
        Map<String, Integer> modes = modes(out.toByteArray());
        assertEquals(0755, modes.get("zookeeper/bin/zkServer.sh"));
        assertEquals(0640, modes.get("zookeeper/lib/zookeeper.jar"));
        assertEquals(0644, modes.get("zookeeper/LICENSE.txt"));
    }

    @Test
    void aLayoutWritesTheFilesItEditsWithTheirEditMadeAndTheRestAsTheyAre(@TempDir Path folder) throws Exception {
        Path download = folder.resolve("zookeeper.tar.gz");
        Files.write(download, distribution);
        ApacheDistribution.Layout edited = new ApacheDistribution.Layout(LAYOUT.folder(), LAYOUT.name(),
                LAYOUT.folders(), LAYOUT.files(), Set.of(), List.of(), Map.of(),
                Map.of("bin/zkServer.sh",
                        new ApacheDistribution.Edit("(?m)^#!/bin/(\\w+)$", "#!/usr/bin/env $1\necho")));
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        ApacheDistribution.write(edited, download, out);

        // The edited file's whole new text, its size the edited one's, and the files it does not name untouched.
        Map<String, String> entries = entries(out.toByteArray());
        assertEquals("#!/usr/bin/env sh\necho", entries.get("zookeeper/bin/zkServer.sh"));
        assertEquals("classes", entries.get("zookeeper/lib/zookeeper.jar"));
        assertEquals("licence", entries.get("zookeeper/LICENSE.txt"));
    }

    @Test
    void theImageNamesTheEditsItsLayoutMakesSoAnotherEditMakesAnotherImage() {
        ApacheDistribution.Layout edited = new ApacheDistribution.Layout(LAYOUT.folder(), LAYOUT.name(),
                LAYOUT.folders(), LAYOUT.files(), Set.of(), List.of(), Map.of(),
                Map.of("bin/zkServer.sh", new ApacheDistribution.Edit("sh", "bash")));
        ApacheDistribution.Layout other = new ApacheDistribution.Layout(LAYOUT.folder(), LAYOUT.name(),
                LAYOUT.folders(), LAYOUT.files(), Set.of(), List.of(), Map.of(),
                Map.of("bin/zkServer.sh", new ApacheDistribution.Edit("sh", "dash")));

        String identity = new ApacheDistribution("Apache ZooKeeper", edited, List.of(url()), "SHA-512",
                "AB".repeat(64), "example.sha512", TIMEOUT, TIMEOUT, downloads).identity();

        assertTrue(identity.startsWith("zookeeper " + "ab".repeat(64) + " {bin/zkServer.sh="), identity);
        assertNotEquals(identity, new ApacheDistribution("Apache ZooKeeper", other, List.of(url()), "SHA-512",
                "AB".repeat(64), "example.sha512", TIMEOUT, TIMEOUT, downloads).identity());
    }

    private ApacheDistribution distribution(String sha512) {
        return new ApacheDistribution("Apache ZooKeeper", LAYOUT, List.of(url()), "SHA-512", sha512,
                "example.sha512", TIMEOUT, TIMEOUT, downloads);
    }

    private String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/zookeeper.tar.gz";
    }

    private static Map<String, String> written() {
        Map<String, String> written = new LinkedHashMap<>();
        written.put("conf/zoo.cfg", "tickTime=2000\n");
        written.put("conf/java.env", "export JVMFLAGS=-Xmx512m\n");
        return written;
    }

    private static String sha512(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-512").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // A gzipped tar of files, by path, in a stable order.
    private static byte[] gzippedTar(Map<String, String> files) throws IOException {
        return gzippedTar(files, Map.of());
    }

    // A gzipped tar of files, each entry with the PAX headers of paxHeaders.
    private static byte[] gzippedTar(Map<String, String> files, Map<String, String> paxHeaders) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (TarArchiveOutputStream tar = new TarArchiveOutputStream(new GZIPOutputStream(bytes))) {
            for (String path : files.keySet().stream().sorted().toList()) {
                byte[] content = files.get(path).getBytes(StandardCharsets.UTF_8);
                TarArchiveEntry entry = new TarArchiveEntry(path);
                entry.setSize(content.length);
                paxHeaders.forEach(entry::addPaxHeader);
                tar.putArchiveEntry(entry);
                tar.write(content);
                tar.closeArchiveEntry();
            }
        }
        return bytes.toByteArray();
    }

    // An entry of a zip, its content compressed with method, its Unix mode where mode is not 0.
    private static void zipEntry(ZipArchiveOutputStream zip, String name, String content, int mode, int method)
            throws IOException {
        ZipArchiveEntry entry = new ZipArchiveEntry(name);
        if (mode != 0) {
            entry.setUnixMode(mode);
        }
        entry.setMethod(method);
        zip.putArchiveEntry(entry);
        zip.write(content.getBytes(StandardCharsets.UTF_8));
        zip.closeArchiveEntry();
    }

    // The permissions of each entry of an archive, by path.
    private static Map<String, Integer> modes(byte[] archive) throws IOException {
        Map<String, Integer> modes = new LinkedHashMap<>();
        try (TarArchiveInputStream in = new TarArchiveInputStream(new ByteArrayInputStream(archive))) {
            TarArchiveEntry entry;
            while ((entry = in.getNextEntry()) != null) {
                modes.put(entry.getName(), entry.getMode() & 07777);
            }
        }
        return modes;
    }

    // What an archive holds, by path, in its order, each entry owned by root and Floci's readable by everyone.
    private static Map<String, String> entries(byte[] archive) throws IOException {
        Map<String, String> entries = new LinkedHashMap<>();
        try (TarArchiveInputStream in = new TarArchiveInputStream(new ByteArrayInputStream(archive))) {
            TarArchiveEntry entry;
            while ((entry = in.getNextEntry()) != null) {
                assertEquals("root", entry.getUserName());
                if (entry.getName().startsWith("zookeeper/conf/")) {
                    assertEquals(0644, entry.getMode() & 0777);
                }
                assertTrue(entry.getName().startsWith("zookeeper/"), entry.getName());
                entries.put(entry.getName(), new String(in.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        return entries;
    }
}
