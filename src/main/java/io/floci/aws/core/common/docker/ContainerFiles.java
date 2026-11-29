package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.exception.NotFoundException;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.Optional;

/**
 * A file read out of a container, running or not, through Docker's archive API, which needs no shell in it: Docker
 * sends a path as a tar whose first entry is the path itself.
 */
public final class ContainerFiles {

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
}
