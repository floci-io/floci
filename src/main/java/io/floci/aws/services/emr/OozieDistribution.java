package io.floci.aws.services.emr;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.core.docker.RetryingTarCopier;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.GZIPInputStream;

/**
 * Apache Oozie's server and client for the image of a cluster that installs Oozie, when {@code
 * floci.services.emr.oozie.enabled} is on. No AWS image carries Oozie, and Apache publishes its source alone, Oozie
 * having gone to Apache's attic, so Floci downloads Apache Bigtop's packages of Oozie 5.2.1, the Oozie of EMR's 6.x and
 * 7.x releases, built for Hadoop 3, each from the first of its URLs that gives it with its SHA-512. Each package is an
 * RPM whose payload is xz-compressed, which Floci does not read, so a container of the release's EMR Serverless image
 * turns it into a gzipped archive with the image's own tools ({@link #CONVERT}). Floci then writes what Oozie runs from
 * into the image at the paths Bigtop's packages keep it, which are EMR's too ({@link #write}).
 */
@ApplicationScoped
public class OozieDistribution {

    // The packages, by the names their downloads and the image's name give them; Floci writes their folders itself
    // (write), as they spread over /usr, /etc and /var.
    static final ApacheDistribution.Layout SERVER = new ApacheDistribution.Layout("/usr/lib", "oozie", Set.of(),
            Set.of(), Set.of(), List.of(), Map.of());
    static final ApacheDistribution.Layout CLIENT = new ApacheDistribution.Layout("/usr/lib", "oozie-client",
            Set.of(), Set.of(), Set.of(), List.of(), Map.of());
    /** Where a package and its archive go in the container that converts it. */
    static final String PACKAGE = "/tmp/floci-oozie-package.rpm";
    static final String ARCHIVE = "/tmp/floci-oozie-package.tar.gz";
    /**
     * The command that turns {@link #PACKAGE} into the gzipped archive {@link #ARCHIVE}: the image's {@code
     * rpm2archive}, which the emr-7.x images have, or, where it is missing, as on the emr-6.x images, {@code rpm2cpio}
     * and {@code cpio}, which those have, and {@code tar}.
     */
    static final String CONVERT = """
            set -o pipefail
            if command -v rpm2archive > /dev/null; then
              rpm2archive - < %1$s > %2$s
            else
              mkdir -p /tmp/floci-oozie-package && cd /tmp/floci-oozie-package \\
                && rpm2cpio %1$s | cpio -idm --quiet && tar -czf %2$s .
            fi
            """.formatted(PACKAGE, ARCHIVE);
    /** How long converting a package may take, a gigabyte read and written. */
    static final Duration CONVERT_TIMEOUT = Duration.ofMinutes(15);
    // What of the packages Oozie runs from, by the paths their archives give: its server, client and launchers, its
    // configuration's templates, the oozie command, and the folder its libext link leads to. The packages' docs, man
    // pages and service script stay out, and so does oozie-setup, which runs Oozie's setup as an oozie user the image
    // does not have.
    static final List<String> KEPT = List.of(EmrOozie.HOME.substring(1) + "/", "etc/oozie/conf.dist/",
            "usr/bin/oozie", "var/lib/oozie/");
    // Bigtop's sharelib, which holds its own Spark's, Hive's and Pig's jars along with Oozie's, the cluster's own
    // taking their place (EmrOozie#SHARELIB_SOURCES).
    private static final String SHARELIB_ARCHIVE = EmrOozie.HOME.substring(1) + "/oozie-sharelib.tar.gz";
    // The sharelib's folders kept whole, as the cluster has no jars of theirs: Oozie's own, which every action's
    // launcher takes, and the git action's.
    private static final Set<String> WHOLE_SHARELIBS = Set.of("oozie", "git");

    private final ApacheDistribution server;
    private final ApacheDistribution client;
    private final Path downloads;

    @Inject
    public OozieDistribution(EmulatorConfig config) {
        this(config.services().emr().oozie(), ApacheDistribution.CONNECT_TIMEOUT, ApacheDistribution.READ_TIMEOUT,
                ApacheDistribution.downloads());
    }

    OozieDistribution(EmulatorConfig.EmrOozieConfig config, Duration connectTimeout, Duration readTimeout,
                      Path downloads) {
        this.server = new ApacheDistribution("Apache Bigtop's Oozie", SERVER, config.urls(), "SHA-512",
                config.sha512(), "floci.services.emr.oozie.sha512", connectTimeout, readTimeout, downloads);
        this.client = new ApacheDistribution("Apache Bigtop's Oozie client", CLIENT, config.clientUrls(), "SHA-512",
                config.clientSha512(), "floci.services.emr.oozie.client-sha512", connectTimeout, readTimeout,
                downloads);
        this.downloads = downloads;
    }

    /** What the image's name says it holds: both packages, by their checksums, and how they are converted. */
    String identity() {
        return server.identity() + "\n" + client.identity() + "\n" + CONVERT;
    }

    /** Downloads the server's package to a temporary file, which the caller deletes ({@link ApacheDistribution}). */
    Path downloadServer() throws IOException {
        return server.download();
    }

    /** Downloads the client's package to a temporary file, which the caller deletes. */
    Path downloadClient() throws IOException {
        return client.download();
    }

    /**
     * Converts the downloaded {@code rpm} into a gzipped archive, a temporary file the caller deletes, in a container
     * of the image {@code imageId}, labelled {@code labels}, which goes once it has ended.
     */
    Path convert(ContainerLifecycleManager lifecycleManager, String imageId, Map<String, String> labels, Path rpm)
            throws IOException {
        Path archive = Files.createTempFile(downloads, "floci-oozie-", ".tar.gz");
        try {
            lifecycleManager.runHelper(lifecycleManager.getDockerClient().createContainerCmd(imageId)
                            .withLabels(labels).withUser("0").withEntrypoint("/bin/bash", "-c").withCmd(CONVERT),
                    "Converting " + rpm.getFileName(), CONVERT_TIMEOUT,
                    helper -> RetryingTarCopier.copyFile(lifecycleManager.getDockerClient(), helper, "/tmp",
                            PACKAGE.substring("/tmp/".length()), rpm, 0644),
                    helper -> copyOut(lifecycleManager, helper, archive));
            return archive;
        } catch (RuntimeException e) {
            Files.deleteIfExists(archive);
            throw new IOException("Could not convert " + rpm.getFileName() + ": " + e.getMessage(), e);
        }
    }

    // Writes the one file of the archive Docker gives of the converting container's ARCHIVE to archive.
    private static void copyOut(ContainerLifecycleManager lifecycleManager, String helper, Path archive) {
        try (InputStream raw = lifecycleManager.getDockerClient().copyArchiveFromContainerCmd(helper, ARCHIVE).exec();
             TarArchiveInputStream in = new TarArchiveInputStream(raw)) {
            TarArchiveEntry entry = in.getNextEntry();
            if (entry == null || !entry.isFile()) {
                throw new IOException("the container wrote no " + ARCHIVE);
            }
            Files.copy(in, archive, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Writes what Oozie runs from, of the converted archives of its {@code clientArchive} and {@code serverArchive}, to
     * {@code out}, as an archive of the image's root: the paths {@link #KEPT} names, owned by root, the server's
     * sharelib cut to the jars of Oozie's own in {@link EmrOozie#SHARELIB}, and the link from {@code /etc/oozie/conf}
     * to the configuration the server's command writes ({@link EmrOozie#CONF}), which Bigtop's launchers read.
     */
    static void write(Path clientArchive, Path serverArchive, OutputStream out) throws IOException {
        try (TarArchiveOutputStream tar = RetryingTarCopier.newTarStream(out)) {
            copyKept(clientArchive, tar);
            copyKept(serverArchive, tar);
            TarArchiveEntry conf = new TarArchiveEntry("etc/oozie/conf", TarArchiveEntry.LF_SYMLINK);
            conf.setLinkName(EmrOozie.CONF);
            conf.setIds(0, 0);
            conf.setNames("root", "root");
            tar.putArchiveEntry(conf);
            tar.closeArchiveEntry();
        }
    }

    // Copies the kept entries of a converted archive to tar, the sharelib's archive in it as EmrOozie.SHARELIB.
    private static void copyKept(Path archive, TarArchiveOutputStream tar) throws IOException {
        try (InputStream raw = Files.newInputStream(archive);
             GZIPInputStream gzip = new GZIPInputStream(raw, 64 * 1024);
             TarArchiveInputStream in = new TarArchiveInputStream(gzip)) {
            TarArchiveEntry entry;
            while ((entry = in.getNextEntry()) != null) {
                String path = path(entry.getName());
                if (path.equals(SHARELIB_ARCHIVE)) {
                    copySharelib(in, tar);
                } else if (kept(path)) {
                    entry.setName(path);
                    if (entry.isLink()) {
                        // A hard link names the entry it links to as the archive does, ./ first.
                        entry.setLinkName(path(entry.getLinkName()));
                    }
                    entry.setIds(0, 0);
                    entry.setNames("root", "root");
                    entry.clearExtraPaxHeaders();
                    tar.putArchiveEntry(entry);
                    in.transferTo(tar);
                    tar.closeArchiveEntry();
                }
            }
        }
    }

    // Copies, of the sharelib's gzipped archive in, the folders WHOLE_SHARELIBS names whole, and of each other folder
    // its jars of Oozie's own, the oozie-sharelib-* ones, to tar under EmrOozie.SHARELIB.
    private static void copySharelib(InputStream in, TarArchiveOutputStream tar) throws IOException {
        // Not closed, as closing it would close the archive it is read from.
        TarArchiveInputStream sharelib = new TarArchiveInputStream(new GZIPInputStream(in, 64 * 1024));
        TarArchiveEntry entry;
        while ((entry = sharelib.getNextEntry()) != null) {
            String[] parts = path(entry.getName()).split("/");
            // share/lib/<action>/<jar>
            if (!entry.isFile() || parts.length != 4 || !parts[0].equals("share") || !parts[1].equals("lib")) {
                continue;
            }
            if (WHOLE_SHARELIBS.contains(parts[2]) || parts[3].startsWith("oozie-sharelib-")) {
                TarArchiveEntry jar = new TarArchiveEntry(EmrOozie.SHARELIB.substring(1) + "/" + parts[2] + "/"
                        + parts[3]);
                jar.setSize(entry.getSize());
                jar.setMode(0644);
                jar.setModTime(entry.getModTime());
                jar.setIds(0, 0);
                jar.setNames("root", "root");
                tar.putArchiveEntry(jar);
                sharelib.transferTo(tar);
                tar.closeArchiveEntry();
            }
        }
    }

    // An archive's path without the ./ a converted archive starts it with.
    private static String path(String name) {
        return name.startsWith("./") ? name.substring(2) : name;
    }

    // Whether a path is one Oozie runs from (KEPT), the folders above them left to Docker.
    static boolean kept(String path) {
        for (String kept : KEPT) {
            if (kept.endsWith("/") ? path.startsWith(kept) || path.equals(kept.substring(0, kept.length() - 1))
                    : path.equals(kept)) {
                return !List.of(path.split("/")).contains("..");
            }
        }
        return false;
    }
}
