package io.floci.aws.services.emr;

import io.floci.aws.core.common.docker.RetryingTarCopier;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * An Apache project's binary distribution, for the image of a cluster that installs an application no AWS image
 * carries: downloaded from the first of its URLs that gives it whole with its checksum, and written as the archive of
 * the folder the cluster's image keeps it in, as its {@link Layout} says. Pig's is one ({@link PigDistribution}).
 */
final class ApacheDistribution {

    private static final int BUFFER_BYTES = 64 * 1024;

    /**
     * Where an application's distribution goes in a cluster's image, and what of it: under {@code name} in
     * {@code folder}, in place of the distribution's own top folder, its {@code folders}, but the paths under them that
     * start with one of {@code leftOut}, and of its top level the {@code files} named so and, where {@code topJars},
     * its jars; then {@code written}, files of Floci's own by their path under {@code name}, each readable by everyone.
     * Each file of the distribution {@code edited} names by its path under {@code name} goes in with that edit made.
     */
    record Layout(String folder, String name, Set<String> folders, Set<String> files, boolean topJars,
                  List<String> leftOut, Map<String, String> written, Map<String, Edit> edited) {

        /** A layout that edits none of the distribution's files. */
        Layout(String folder, String name, Set<String> folders, Set<String> files, boolean topJars,
               List<String> leftOut, Map<String, String> written) {
            this(folder, name, folders, files, topJars, leftOut, written, Map.of());
        }

        /** The folder the application runs from. */
        String home() {
            return folder + "/" + name;
        }

        /**
         * A path of the distribution, its own folder first, under {@link #name}, or null for one the application does
         * not run from, or that leaves the folder.
         */
        String kept(String path) {
            if (path == null || path.startsWith("/")) {
                return null;
            }
            int slash = path.indexOf('/');
            if (slash < 0) {
                return null;
            }
            String rest = path.substring(slash + 1);
            for (String segment : rest.split("/")) {
                if (segment.equals("..")) {
                    return null;
                }
            }
            if (rest.isEmpty()) {
                return name + "/";
            }
            int folderEnd = rest.indexOf('/');
            boolean kept = folderEnd < 0
                    ? files.contains(rest) || topJars && rest.endsWith(".jar")
                    : folders.contains(rest.substring(0, folderEnd)) && leftOut.stream().noneMatch(rest::startsWith);
            return kept ? name + "/" + rest : null;
        }
    }

    /**
     * An edit of a text file of a distribution: each match of the regular expression {@code pattern} replaced with
     * {@code replacement}, in which {@code $n} is the match's group n, as {@link Matcher#replaceAll(String)} reads it.
     */
    record Edit(String pattern, String replacement) {

        /** {@code text} with the edit made. */
        String apply(String text) {
            return Pattern.compile(pattern).matcher(text).replaceAll(replacement);
        }
    }

    private final String application;
    private final Layout layout;
    private final List<URI> urls;
    private final String algorithm;
    private final String checksum;
    private final String checksumSetting;
    private final Duration connectTimeout;
    private final Duration readTimeout;
    private final Path downloads;

    /**
     * The distribution of {@code application}, as messages name it, laid out as {@code layout}, from {@code urls}, the
     * download's {@code algorithm} digest {@code checksum}, which the setting named {@code checksumSetting} gives;
     * downloads that connect within {@code connectTimeout}, stall for no longer than {@code readTimeout}, and go into
     * {@code downloads}.
     */
    ApacheDistribution(String application, Layout layout, List<String> urls, String algorithm, String checksum,
                       String checksumSetting, Duration connectTimeout, Duration readTimeout, Path downloads) {
        this.application = application;
        this.layout = layout;
        this.urls = urls.stream().map(String::trim).filter(url -> !url.isEmpty()).map(URI::create).toList();
        this.algorithm = algorithm;
        this.checksum = checksum.trim();
        this.checksumSetting = checksumSetting;
        this.connectTimeout = connectTimeout;
        this.readTimeout = readTimeout;
        this.downloads = downloads;
    }

    /** What the image's name says it holds: the distribution, by its checksum, and the edits made to its files. */
    String identity() {
        return layout.name() + " " + checksum.toLowerCase()
                + (layout.edited().isEmpty() ? "" : " " + new TreeMap<>(layout.edited()));
    }

    /**
     * Downloads the distribution to a temporary file, which the caller deletes, from the first URL that gives it whole
     * with its checksum: one that cannot be reached, answers otherwise, stalls for the read timeout or gives another
     * checksum passes to the next, so nothing goes into an image before it has been checked.
     */
    Path download() throws IOException {
        List<String> failures = new ArrayList<>();
        for (URI url : urls) {
            Path file = Files.createTempFile(downloads, "floci-" + layout.name() + "-", ".tar.gz");
            try {
                fetch(url, file);
                return file;
            } catch (IOException e) {
                Files.deleteIfExists(file);
                failures.add(url + ": " + e.getMessage());
            }
        }
        throw new IOException("Could not download " + application + ": " + (failures.isEmpty() ? "no URL is set"
                : String.join("; ", failures)));
    }

    private void fetch(URI url, Path file) throws IOException {
        MessageDigest digest = digest();
        HttpURLConnection connection = (HttpURLConnection) url.toURL().openConnection();
        connection.setConnectTimeout((int) connectTimeout.toMillis());
        connection.setReadTimeout((int) readTimeout.toMillis());
        try {
            int status = connection.getResponseCode();
            if (status != HttpURLConnection.HTTP_OK) {
                throw new IOException("answered " + status);
            }
            try (InputStream in = new DigestInputStream(connection.getInputStream(), digest);
                 OutputStream out = Files.newOutputStream(file)) {
                in.transferTo(out);
            }
        } finally {
            connection.disconnect();
        }
        String found = HexFormat.of().formatHex(digest.digest());
        if (!found.equalsIgnoreCase(checksum)) {
            throw new IOException("has the " + algorithm + " " + found + ", not the " + checksum + " "
                    + checksumSetting + " names");
        }
    }

    private MessageDigest digest() {
        try {
            return MessageDigest.getInstance(algorithm);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Writes the folders and files {@code layout} keeps of the gzipped archive {@code download} to {@code out}, as an
     * archive of the layout's folder, under its name in place of the distribution's own folder, owned by root, those
     * it edits with their edit made, and the files it writes of its own after them.
     */
    static void write(Layout layout, Path download, OutputStream out) throws IOException {
        try (InputStream raw = Files.newInputStream(download);
             GZIPInputStream gzip = new GZIPInputStream(raw, BUFFER_BYTES);
             TarArchiveInputStream in = new TarArchiveInputStream(gzip);
             TarArchiveOutputStream tar = RetryingTarCopier.newTarStream(out)) {
            TarArchiveEntry entry;
            while ((entry = in.getNextEntry()) != null) {
                String path = layout.kept(entry.getName());
                if (path == null || entry.isLink() && layout.kept(entry.getLinkName()) == null) {
                    continue;
                }
                entry.setName(path);
                if (entry.isLink()) {
                    entry.setLinkName(layout.kept(entry.getLinkName()));
                }
                entry.setIds(0, 0);
                entry.setNames("root", "root");
                Edit edit = entry.isFile() ? layout.edited().get(path.substring(layout.name().length() + 1)) : null;
                if (edit == null) {
                    tar.putArchiveEntry(entry);
                    in.transferTo(tar);
                } else {
                    // A new entry, as the archive being read goes by its entry's size to find the next one.
                    byte[] content = edit.apply(new String(in.readAllBytes(), StandardCharsets.UTF_8))
                            .getBytes(StandardCharsets.UTF_8);
                    TarArchiveEntry edited = new TarArchiveEntry(path);
                    edited.setMode(entry.getMode());
                    edited.setModTime(entry.getModTime());
                    edited.setIds(0, 0);
                    edited.setNames("root", "root");
                    edited.setSize(content.length);
                    tar.putArchiveEntry(edited);
                    tar.write(content);
                }
                tar.closeArchiveEntry();
            }
            for (Map.Entry<String, String> written : layout.written().entrySet()) {
                TarArchiveEntry file = new TarArchiveEntry(layout.name() + "/" + written.getKey());
                byte[] content = written.getValue().getBytes(StandardCharsets.UTF_8);
                file.setSize(content.length);
                file.setMode(0644);
                file.setIds(0, 0);
                file.setNames("root", "root");
                tar.putArchiveEntry(file);
                tar.write(content);
                tar.closeArchiveEntry();
            }
        }
    }
}
