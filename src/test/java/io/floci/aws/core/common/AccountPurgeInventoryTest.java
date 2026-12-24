package io.floci.aws.core.common;

import io.floci.aws.testing.MainSources;
import io.floci.core.docker.ContainerTeardown;
import io.floci.core.lifecycle.Resettable;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A class that a reset or a shutdown has to clean up keeps something outside its storage, and permanently closing an
 * account has to clean up the account's part of it. Every such class either implements {@link AccountPurgeable} or is
 * listed, with a reason, in {@code account-purge/exemptions.tsv}, so a new one makes that choice visibly.
 */
class AccountPurgeInventoryTest {

    private static final Path EXEMPTIONS = Path.of("src/test/resources/account-purge/exemptions.tsv");
    private static final Pattern ROW = Pattern.compile("[\\w.]+\t(?:storage only|no account state: .+|to do: .+)");

    @Test
    void everyClassThatCleansUpPurgesAnAccountOrIsExempted() throws Exception {
        Set<String> missing = classesThatCleanUpButDoNotPurge();
        missing.removeAll(exemptedClasses());

        assertTrue(missing.isEmpty(), "Classes that clean up on a reset or a shutdown but not when an account is "
                + "permanently closed: " + missing + ". Implement AccountPurgeable, or add a row with a reason to "
                + EXEMPTIONS + ".");
    }

    @Test
    void exemptionsAreNotStale() throws Exception {
        Set<String> stale = new TreeSet<>(exemptedClasses());
        stale.removeAll(classesThatCleanUpButDoNotPurge());

        assertTrue(stale.isEmpty(), "Rows in " + EXEMPTIONS + " whose class is gone, no longer cleans up, or now "
                + "implements AccountPurgeable: " + stale + ". Remove them.");
    }

    @Test
    void exemptionFileIsSortedAndEveryRowHasAReason() throws IOException {
        List<String> rows = exemptionRows();

        assertEquals(List.of(), rows.stream().filter(row -> !ROW.matcher(row).matches()).toList(),
                "Rows in " + EXEMPTIONS + " that are not class<TAB>reason with one of the reasons its header lists");
        assertEquals(rows.stream().map(AccountPurgeInventoryTest::className).distinct().sorted().toList(),
                rows.stream().map(AccountPurgeInventoryTest::className).toList(),
                "Keep " + EXEMPTIONS + " sorted by class, one row each.");
    }

    private static Set<String> classesThatCleanUpButDoNotPurge() throws Exception {
        Set<String> names = new TreeSet<>();
        try (Stream<Path> files = Files.walk(MainSources.BASE_DIR)) {
            for (Path file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                String name = MainSources.BASE_DIR.relativize(file).toString()
                        .replaceAll("\\.java$", "").replaceAll("[/\\\\]", ".");
                if (name.endsWith("package-info")) {
                    continue;
                }
                Class<?> type = Class.forName(MainSources.BASE_PACKAGE + "." + name, false,
                        AccountPurgeInventoryTest.class.getClassLoader());
                if (!Modifier.isAbstract(type.getModifiers()) && !AccountPurgeable.class.isAssignableFrom(type)
                        && (Resettable.class.isAssignableFrom(type) || ContainerTeardown.class.isAssignableFrom(type))) {
                    names.add(name);
                }
            }
        }
        assertTrue(names.size() > 20, "the scan found almost no classes; is " + MainSources.BASE_DIR
                + " the right path?");
        return names;
    }

    private static Set<String> exemptedClasses() throws IOException {
        return exemptionRows().stream().map(AccountPurgeInventoryTest::className).collect(Collectors.toSet());
    }

    private static String className(String row) {
        return row.split("\t", 2)[0];
    }

    private static List<String> exemptionRows() throws IOException {
        return Files.readAllLines(EXEMPTIONS, StandardCharsets.UTF_8).stream()
                .filter(line -> !line.isBlank() && !line.startsWith("#"))
                .toList();
    }
}
