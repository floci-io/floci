package io.floci.aws.testing;

import io.floci.core.docker.RetryingTarCopier;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.archivers.tar.TarConstants;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/** Tar archives as Docker sends them for a path of a container. */
public final class TarFixtures {

    private TarFixtures() {
    }

    public record Entry(TarArchiveEntry header, byte[] content) {
    }

    public static byte[] tar(Entry... entries) throws IOException {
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

    /** What each path of a tar archive holds, in the archive's order. */
    public static Map<String, byte[]> untar(byte[] archive) throws IOException {
        Map<String, byte[]> files = new LinkedHashMap<>();
        try (TarArchiveInputStream tar = new TarArchiveInputStream(new ByteArrayInputStream(archive))) {
            for (TarArchiveEntry entry = tar.getNextEntry(); entry != null; entry = tar.getNextEntry()) {
                files.put(entry.getName(), tar.readAllBytes());
            }
        }
        return files;
    }

    public static Entry directory(String name) {
        return new Entry(new TarArchiveEntry(name), new byte[0]);
    }

    public static Entry file(String name, String text) {
        return file(name, text.getBytes(StandardCharsets.UTF_8));
    }

    public static Entry file(String name, byte[] content) {
        TarArchiveEntry header = new TarArchiveEntry(name);
        header.setSize(content.length);
        return new Entry(header, content);
    }

    public static Entry symlink(String name, String target) {
        return link(name, TarConstants.LF_SYMLINK, target);
    }

    public static Entry hardLink(String name, String target) {
        return link(name, TarConstants.LF_LINK, target);
    }

    private static Entry link(String name, byte type, String target) {
        TarArchiveEntry header = new TarArchiveEntry(name, type);
        header.setLinkName(target);
        return new Entry(header, new byte[0]);
    }
}
