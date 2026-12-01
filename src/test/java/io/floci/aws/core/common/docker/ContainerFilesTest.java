package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CopyArchiveFromContainerCmd;
import com.github.dockerjava.api.command.CopyArchiveToContainerCmd;
import com.github.dockerjava.api.exception.NotFoundException;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_SELF;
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

    @Test
    void aFileIsCopiedToTheSamePathInAnotherContainerWithTheModeGiven() throws IOException {
        archives("/etc/app/settings.conf", tar("settings.conf", "name=value\n"));
        List<byte[]> copied = copiedInto("c-2");

        assertTrue(ContainerFiles.copy(docker, "c-1", "/etc/app/settings.conf", "c-2", 0644, 1024));

        assertEquals(1, copied.size());
        try (TarArchiveInputStream entries = new TarArchiveInputStream(new ByteArrayInputStream(copied.get(0)))) {
            TarArchiveEntry entry = entries.getNextEntry();
            assertEquals("etc/app/settings.conf", entry.getName());
            assertEquals(0644, entry.getMode() & 0777);
            assertEquals("name=value\n", new String(entries.readAllBytes(), UTF_8));
            assertNull(entries.getNextEntry());
        }
    }

    @Test
    void aPathTheContainerDoesNotHoldCopiesNothing() throws IOException {
        CopyArchiveFromContainerCmd missing = mock(CopyArchiveFromContainerCmd.class);
        when(missing.exec()).thenThrow(new NotFoundException("Could not find the file /etc/missing in container c-1"));
        when(docker.copyArchiveFromContainerCmd("c-1", "/etc/missing")).thenReturn(missing);
        List<byte[]> copied = copiedInto("c-2");

        assertFalse(ContainerFiles.copy(docker, "c-1", "/etc/missing", "c-2", 0644, 1024));

        assertEquals(List.of(), copied);
    }

    @Test
    void aCopyHasReadTheWholeFileBeforeItSendsItSoOneDockerConnectionServesBoth() throws IOException {
        // The order of the two requests: the source's archive closed, then the copy into the other container.
        List<String> events = new ArrayList<>();
        byte[] archive = tar("settings.conf", "name=value\n");
        CopyArchiveFromContainerCmd read = mock(CopyArchiveFromContainerCmd.class);
        // Closed by the tar reader and by its own try, so recorded the first time alone.
        when(read.exec()).thenAnswer(reading -> new ByteArrayInputStream(archive) {
            @Override
            public void close() throws IOException {
                if (!events.contains("read")) {
                    events.add("read");
                }
                super.close();
            }
        });
        when(docker.copyArchiveFromContainerCmd("c-1", "/etc/app/settings.conf")).thenReturn(read);
        CopyArchiveToContainerCmd copy = mock(CopyArchiveToContainerCmd.class, RETURNS_SELF);
        when(copy.withTarInputStream(any())).thenAnswer(streaming -> {
            events.add("sent");
            streaming.<InputStream>getArgument(0).readAllBytes();
            return copy;
        });
        when(docker.copyArchiveToContainerCmd("c-2")).thenReturn(copy);

        assertTrue(ContainerFiles.copy(docker, "c-1", "/etc/app/settings.conf", "c-2", 0644, 1024));

        assertEquals(List.of("read", "sent"), events);
    }

    @Test
    void aFileLargerThanTheCopyTakesIsRefusedBeforeAnyOfItIsWritten(@TempDir Path spool) throws IOException {
        archives("/etc/app/settings.conf", tar("settings.conf", "name=value\n"));
        List<byte[]> copied = copiedInto("c-2");

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> ContainerFiles.copy(
                docker, "c-1", "/etc/app/settings.conf", "c-2", 0644, 4, spool));

        assertEquals("/etc/app/settings.conf in container c-1 is 11 bytes, more than the 4 it may be",
                refused.getMessage());
        assertEquals(List.of(), copied);
        try (Stream<Path> left = Files.list(spool)) {
            assertEquals(List.of(), left.toList());
        }
    }

    @Test
    void theFileACopyGoesThroughIsReadableByThisProcessAloneAndGoesWithIt(@TempDir Path spool) throws IOException {
        archives("/etc/app/settings.conf", tar("settings.conf", "name=value\n"));
        List<Set<PosixFilePermission>> seen = new ArrayList<>();
        CopyArchiveToContainerCmd copy = mock(CopyArchiveToContainerCmd.class, RETURNS_SELF);
        when(copy.withTarInputStream(any())).thenAnswer(streaming -> {
            try (Stream<Path> files = Files.list(spool)) {
                for (Path file : files.toList()) {
                    seen.add(Files.getPosixFilePermissions(file));
                }
            }
            streaming.<InputStream>getArgument(0).readAllBytes();
            return copy;
        });
        when(docker.copyArchiveToContainerCmd("c-2")).thenReturn(copy);

        assertTrue(ContainerFiles.copy(docker, "c-1", "/etc/app/settings.conf", "c-2", 0644, 1024, spool));

        // Owner-only while it holds the file, which may be a password file or a private key, and gone after.
        assertEquals(List.of(Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)), seen);
        try (Stream<Path> left = Files.list(spool)) {
            assertEquals(List.of(), left.toList());
        }
    }

    // What each archive copied into container holds, read as Docker would read it while it streams.
    private List<byte[]> copiedInto(String container) {
        List<byte[]> copied = new ArrayList<>();
        CopyArchiveToContainerCmd copy = mock(CopyArchiveToContainerCmd.class, RETURNS_SELF);
        when(copy.withTarInputStream(any())).thenAnswer(streaming -> {
            copied.add(streaming.<InputStream>getArgument(0).readAllBytes());
            return copy;
        });
        when(docker.copyArchiveToContainerCmd(container)).thenReturn(copy);
        return copied;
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
