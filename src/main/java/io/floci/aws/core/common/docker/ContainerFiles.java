package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.exception.NotFoundException;
import io.floci.core.docker.RetryingTarCopier;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

/**
 * A file read out of a container, running or not, through Docker's archive API, which needs no shell in it: Docker
 * sends a path as a tar whose first entry is the path itself. It is read into memory, or copied into another
 * container without being held there.
 */
public final class ContainerFiles {

    private static final Logger LOG = Logger.getLogger(ContainerFiles.class);
    private static final String SPOOL_PREFIX = "floci-container-file";

    private ContainerFiles() {
    }

    /** What the file at {@code path} in container {@code containerId} holds, or empty where it holds no file there. */
    public static Optional<byte[]> read(DockerClient docker, String containerId, String path) {
        return read(docker, containerId, path, Integer.MAX_VALUE);
    }

    /** As {@link #read(DockerClient, String, String)}: at most the first {@code maxBytes} of it. */
    public static Optional<byte[]> read(DockerClient docker, String containerId, String path, int maxBytes) {
        try (InputStream archive = docker.copyArchiveFromContainerCmd(containerId, path).exec();
             TarArchiveInputStream entries = new TarArchiveInputStream(archive)) {
            TarArchiveEntry entry = entries.getNextEntry();
            return entry != null && entry.isFile() ? Optional.of(entries.readNBytes(maxBytes)) : Optional.empty();
        } catch (NotFoundException expected) {
            // Docker's answer for a path the container does not hold: no file there, which callers ask about.
            return Optional.empty();
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read " + path + " from container " + containerId + ": "
                    + e.getMessage(), e);
        }
    }

    /**
     * Copies the file at {@code path}, an absolute one, in container {@code from} to the same path in container
     * {@code to}, the folders it is in made where missing, with {@code mode}. Whether {@code from} held a file there;
     * where it holds none, nothing is copied. A file of more than {@code maxBytes} is refused, by the size its archive
     * gives before any of it is read, so neither memory nor disk holds it. The file goes through a temporary file of
     * this process's, readable by it alone, so no more of it is in memory than a copy's buffer, and the two requests to
     * Docker run one after the other, as a pool of one connection lets them.
     */
    public static boolean copy(DockerClient docker, String from, String path, String to, int mode, long maxBytes) {
        return copy(docker, from, path, to, mode, maxBytes, null);
    }

    // As copy above, its temporary file in spoolFolder, or in the default temporary folder where that is null.
    static boolean copy(DockerClient docker, String from, String path, String to, int mode, long maxBytes,
                        Path spoolFolder) {
        Path spool;
        try {
            spool = spoolFolder == null ? Files.createTempFile(SPOOL_PREFIX, null)
                    : Files.createTempFile(spoolFolder, SPOOL_PREFIX, null);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not make a file to copy " + path + " through: " + e.getMessage(), e);
        }
        try {
            try (InputStream archive = docker.copyArchiveFromContainerCmd(from, path).exec();
                 TarArchiveInputStream entries = new TarArchiveInputStream(archive)) {
                TarArchiveEntry entry = entries.getNextEntry();
                if (entry == null || !entry.isFile()) {
                    return false;
                }
                if (entry.getSize() > maxBytes) {
                    throw new IllegalArgumentException(path + " in container " + from + " is " + entry.getSize()
                            + " bytes, more than the " + maxBytes + " it may be");
                }
                // Into the file made for it, which keeps the owner-only permissions it was made with.
                try (OutputStream out = Files.newOutputStream(spool)) {
                    entries.transferTo(out);
                }
            } catch (NotFoundException expected) {
                // Docker's answer for a path the container does not hold: no file there to copy.
                return false;
            }
            RetryingTarCopier.copyFile(docker, to, "/", path.substring(1), spool, mode);
            return true;
        } catch (IOException e) {
            throw new UncheckedIOException("Could not copy " + path + " from container " + from + ": "
                    + e.getMessage(), e);
        } finally {
            try {
                Files.deleteIfExists(spool);
            } catch (IOException e) {
                LOG.warnv("Could not remove {0}, a copy of {1}: {2}", spool, path, e.getMessage());
            }
        }
    }
}
