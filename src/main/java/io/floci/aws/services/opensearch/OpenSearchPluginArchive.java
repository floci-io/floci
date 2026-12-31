package io.floci.aws.services.opensearch;

import io.floci.aws.services.opensearch.model.OpenSearchPackage.Plugin;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.Properties;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Reads what a plugin's {@code .zip} file says about it in its {@code plugin-descriptor.properties}. */
final class OpenSearchPluginArchive {

    private static final String DESCRIPTOR = "plugin-descriptor.properties";
    /** The Developer Guide's limit on a plugin's uncompressed size. */
    private static final long MAX_UNCOMPRESSED = 1024L * 1024 * 1024;
    private static final int MAX_DESCRIPTOR = 64 * 1024;

    private OpenSearchPluginArchive() {
    }

    /** The plugin, empty when the file is no plugin for {@code engineVersion} or is too large. */
    static Optional<Plugin> read(byte[] archive, String engineVersion) {
        Properties descriptor = null;
        long size = 0;
        byte[] buffer = new byte[8192];
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(archive))) {
            for (ZipEntry entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                if (DESCRIPTOR.equals(entry.getName())) {
                    byte[] content = zip.readNBytes(MAX_DESCRIPTOR);
                    size += content.length;
                    descriptor = new Properties();
                    descriptor.load(new StringReader(new String(content, StandardCharsets.UTF_8)));
                }
                for (int read = zip.read(buffer); read >= 0; read = zip.read(buffer)) {
                    size += read;
                    if (size > MAX_UNCOMPRESSED) {
                        return Optional.empty();
                    }
                }
            }
        } catch (IOException | IllegalArgumentException e) {
            // Not a readable archive or descriptor, which is an answer about the plugin rather than a failure.
            return Optional.empty();
        }
        if (descriptor == null || descriptor.getProperty("name") == null
                || !(engineVersion.substring(engineVersion.indexOf('_') + 1) + ".0")
                        .equals(descriptor.getProperty("opensearch.version"))) {
            return Optional.empty();
        }
        return Optional.of(new Plugin(descriptor.getProperty("name"), descriptor.getProperty("description"),
                descriptor.getProperty("version"), descriptor.getProperty("classname"), size));
    }
}
