package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CopyArchiveFromContainerCmd;
import com.github.dockerjava.api.exception.NotFoundException;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.Optional;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ContainerFilesTest {

    private final DockerClient docker = mock(DockerClient.class);

    @Test
    void aFileIsWhatItsArchiveHoldsWholeOrItsFirstBytes() throws IOException {
        archives("/etc/app/settings.conf", tar("settings.conf", "name=value\n"));

        assertEquals("name=value\n", new String(ContainerFiles.read(docker, "c-1", "/etc/app/settings.conf")
                .orElseThrow(), UTF_8));
        assertEquals("name", new String(ContainerFiles.read(docker, "c-1", "/etc/app/settings.conf", 4)
                .orElseThrow(), UTF_8));
    }

    @Test
    void aPathTheContainerDoesNotHoldOrThatIsAFolderIsNoFile() throws IOException {
        CopyArchiveFromContainerCmd missing = mock(CopyArchiveFromContainerCmd.class);
        when(missing.exec()).thenThrow(new NotFoundException("Could not find the file /etc/missing in container c-1"));
        when(docker.copyArchiveFromContainerCmd("c-1", "/etc/missing")).thenReturn(missing);
        ByteArrayOutputStream folder = new ByteArrayOutputStream();
        try (TarArchiveOutputStream out = new TarArchiveOutputStream(folder)) {
            out.putArchiveEntry(new TarArchiveEntry("app/"));
            out.closeArchiveEntry();
        }
        archives("/etc/app", folder.toByteArray());

        assertEquals(Optional.empty(), ContainerFiles.read(docker, "c-1", "/etc/missing"));
        assertEquals(Optional.empty(), ContainerFiles.read(docker, "c-1", "/etc/app"));
    }

    @Test
    void anArchiveThatCannotBeReadIsAFailure() {
        // Docker's connection, gone while the archive comes.
        InputStream broken = new InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException("connection reset");
            }
        };
        CopyArchiveFromContainerCmd copy = mock(CopyArchiveFromContainerCmd.class);
        when(copy.exec()).thenReturn(broken);
        when(docker.copyArchiveFromContainerCmd("c-1", "/etc/app/settings.conf")).thenReturn(copy);

        UncheckedIOException failure = assertThrows(UncheckedIOException.class,
                () -> ContainerFiles.read(docker, "c-1", "/etc/app/settings.conf"));
        assertTrue(failure.getMessage().contains("connection reset"), failure.getMessage());
    }

    private void archives(String path, byte[] tar) {
        CopyArchiveFromContainerCmd copy = mock(CopyArchiveFromContainerCmd.class);
        when(copy.exec()).thenAnswer(reading -> new ByteArrayInputStream(tar));
        when(docker.copyArchiveFromContainerCmd("c-1", path)).thenReturn(copy);
    }

    private static byte[] tar(String name, String content) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (TarArchiveOutputStream out = new TarArchiveOutputStream(bytes)) {
            byte[] data = content.getBytes(UTF_8);
            TarArchiveEntry entry = new TarArchiveEntry(name);
            entry.setSize(data.length);
            out.putArchiveEntry(entry);
            out.write(data);
            out.closeArchiveEntry();
        }
        return bytes.toByteArray();
    }
}
