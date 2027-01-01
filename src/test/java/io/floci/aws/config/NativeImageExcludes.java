package io.floci.aws.config;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The {@code -H:ExcludeResources} entries of {@code quarkus.native.additional-build-args} in {@code application.yml}. */
final class NativeImageExcludes {

    static final Path APPLICATION_YML = Path.of("src", "main", "resources", "application.yml");

    private static final Pattern EXCLUDE_RESOURCES = Pattern.compile("- -H:ExcludeResources=(\\S+)");

    private NativeImageExcludes() {
    }

    /** One entry: the pattern as the file writes it, {@code ${name:default}} unresolved, and its line, from 1. */
    record Entry(int line, String pattern) {
    }

    /** Every entry in the order of the file, which has at least one. */
    static List<Entry> entries() {
        List<String> lines;
        try {
            lines = Files.readAllLines(APPLICATION_YML);
        } catch (IOException e) {
            throw new UncheckedIOException("Unable to read " + APPLICATION_YML, e);
        }
        List<Entry> entries = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i).strip();
            if (line.startsWith("#") || !line.contains("-H:ExcludeResources")) {
                continue;
            }
            Matcher option = EXCLUDE_RESOURCES.matcher(line);
            assertTrue(option.matches(), APPLICATION_YML + ":" + (i + 1) + " must be written as "
                    + "- -H:ExcludeResources=<pattern>, unquoted and with nothing after it, for these tests to read it: "
                    + line);
            entries.add(new Entry(i + 1, option.group(1)));
        }
        assertFalse(entries.isEmpty(), "Found no -H:ExcludeResources entries in " + APPLICATION_YML);
        return entries;
    }
}
