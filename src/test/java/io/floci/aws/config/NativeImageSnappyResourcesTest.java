package io.floci.aws.config;

import org.junit.jupiter.api.Test;
import org.xerial.snappy.Snappy;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Guards which of snappy-java's JNI libraries the native image keeps.
 *
 * <p>snappy-java ships one library per platform and the binary needs only its own, so
 * {@code application.yml} drops the others with {@code -H:ExcludeResources}. A pattern that drops
 * too much leaves Firehose's Snappy delivery failing only in the native image, and one that drops too
 * little ships megabytes nothing loads, as {@code quarkus.native.resources.excludes} did once Quarkus
 * stopped passing it to native-image. Both are invisible to the JVM tests, so this test applies the
 * patterns to the snappy-java jar on the classpath.
 */
class NativeImageSnappyResourcesTest {

    private static final Path APPLICATION_YML = Path.of("src", "main", "resources", "application.yml");

    private static final String NATIVE_PREFIX = "org/xerial/snappy/native/";

    private static final Pattern EXCLUDE_RESOURCES = Pattern.compile("^\\s*- -H:ExcludeResources=(\\S+)\\s*$");

    /** {@code ${name:default}} in a build argument, resolved to the given value or its default. */
    private static final Pattern PROPERTY = Pattern.compile("\\$\\{([\\w.-]+):([^}]*)}");

    private static final String WINDOWS_SWITCH = "floci.native.windows-jni-exclude";

    /** What cmd.exe reads in an unquoted argument; the JDK quotes a native-image.cmd argument only for whitespace. */
    private static final String CMD_SPECIAL = "|&<>^";

    /** The published images (Linux x86_64 and aarch64) and the macOS binaries. */
    private static final Set<String> SHIPPED = Set.of("Linux/aarch64", "Linux/x86_64", "Mac/aarch64", "Mac/x86",
            "Mac/x86_64");

    @Test
    void everyBuildKeepsOnlyTheLibrariesOfThePlatformsItShips() {
        assertEquals(SHIPPED, keptPlatforms(null));
    }

    @Test
    void theWindowsBuildAlsoKeepsTheWindowsLibrary() {
        Set<String> expected = new TreeSet<>(SHIPPED);
        expected.add("Windows/x86_64");
        assertEquals(expected, keptPlatforms("none"));
    }

    @Test
    void noResourceIsExcludedThroughTheQuarkusPropertyNativeImageNeverSees() throws IOException {
        List<String> lines = Files.readAllLines(APPLICATION_YML);
        for (int i = 0; i < lines.size(); i++) {
            assertFalse(lines.get(i).matches("^\\s+excludes:\\s*$") && underNativeResources(lines, i),
                    APPLICATION_YML + ":" + (i + 1) + " sets quarkus.native.resources.excludes, which Quarkus no "
                            + "longer passes to native-image. Drop the resources with -H:ExcludeResources in "
                            + "quarkus.native.additional-build-args instead.");
        }
    }

    @Test
    void noExcludePatternNeedsQuotingOnWindows() throws IOException {
        List<String> lines = Files.readAllLines(APPLICATION_YML);
        for (int i = 0; i < lines.size(); i++) {
            Matcher option = EXCLUDE_RESOURCES.matcher(lines.get(i));
            assertFalse(option.matches() && option.group(1).chars().anyMatch(ch -> CMD_SPECIAL.indexOf(ch) >= 0),
                    APPLICATION_YML + ":" + (i + 1) + " has one of " + CMD_SPECIAL + " in a pattern. The Windows "
                            + "build runs native-image.cmd and the JDK quotes only whitespace there, so cmd.exe "
                            + "would read it: use one pattern per directory instead of an alternation.");
        }
    }

    private static boolean underNativeResources(List<String> lines, int line) {
        int indent = indentOf(lines.get(line));
        for (int i = line - 1; i >= 0; i--) {
            String text = lines.get(i);
            if (text.isBlank() || text.strip().startsWith("#") || indentOf(text) >= indent) {
                continue;
            }
            return text.strip().equals("resources:");
        }
        return false;
    }

    private static int indentOf(String line) {
        return line.length() - line.stripLeading().length();
    }

    /**
     * The platform directories whose library no pattern excludes, with the Windows switch set to
     * {@code windowsSwitch} (null for its default).
     */
    private static Set<String> keptPlatforms(String windowsSwitch) {
        List<Pattern> excludes = excludePatterns(windowsSwitch);
        assertFalse(excludes.isEmpty(), "Found no -H:ExcludeResources entries in " + APPLICATION_YML);
        Set<String> kept = new TreeSet<>();
        for (String library : snappyLibraries()) {
            if (excludes.stream().noneMatch(exclude -> exclude.matcher(library).matches())) {
                String platform = library.substring(NATIVE_PREFIX.length());
                kept.add(platform.substring(0, platform.lastIndexOf('/')));
            }
        }
        return kept;
    }

    private static List<Pattern> excludePatterns(String windowsSwitch) {
        List<String> lines;
        try {
            lines = Files.readAllLines(APPLICATION_YML);
        } catch (IOException e) {
            throw new UncheckedIOException("Unable to read " + APPLICATION_YML, e);
        }
        List<Pattern> patterns = new ArrayList<>();
        for (String line : lines) {
            Matcher option = EXCLUDE_RESOURCES.matcher(line);
            if (option.matches()) {
                patterns.add(Pattern.compile(resolve(option.group(1), windowsSwitch)));
            }
        }
        return patterns;
    }

    private static String resolve(String argument, String windowsSwitch) {
        Matcher property = PROPERTY.matcher(argument);
        StringBuilder resolved = new StringBuilder();
        while (property.find()) {
            String value = WINDOWS_SWITCH.equals(property.group(1)) && windowsSwitch != null
                    ? windowsSwitch : property.group(2);
            property.appendReplacement(resolved, Matcher.quoteReplacement(value));
        }
        property.appendTail(resolved);
        return resolved.toString();
    }

    /** Every JNI library in the snappy-java jar the build packages. */
    private static List<String> snappyLibraries() {
        Path jar;
        try {
            jar = Path.of(Snappy.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        } catch (URISyntaxException e) {
            throw new IllegalStateException("Unable to locate the snappy-java jar", e);
        }
        List<String> libraries = new ArrayList<>();
        try (JarFile file = new JarFile(jar.toFile())) {
            Enumeration<JarEntry> entries = file.entries();
            while (entries.hasMoreElements()) {
                String name = entries.nextElement().getName();
                if (name.startsWith(NATIVE_PREFIX) && !name.endsWith("/")
                        && name.indexOf('/', NATIVE_PREFIX.length()) > 0) {
                    libraries.add(name);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Unable to read " + jar, e);
        }
        assertFalse(libraries.isEmpty(), "Found no JNI libraries under " + NATIVE_PREFIX + " in " + jar);
        return libraries;
    }
}
