package io.floci.aws.config;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Guards the vendored tables {@code application.yml} leaves out of the native image.
 *
 * <p>Quarkus runs every static initializer while the native image is built, so a table parsed by one is
 * already in the image heap and its file is a second copy. Those files are dropped with
 * {@code -H:ExcludeResources} in {@code quarkus.native.additional-build-args}; Quarkus no longer passes
 * {@code quarkus.native.resources.excludes} to native-image. A listed table that something reads after
 * startup is not in the binary, and that read fails only in the native image, never in the JVM tests.
 * This test therefore requires every read of a listed table to sit in a static final field's initializer,
 * or in a static method called only from one, in a class Quarkus does not initialize at run time, and the
 * table's name to reach only a reader that parses it at once.
 */
class NativeImageResourceExcludesTest {

    private static final Path MAIN_SOURCE_ROOT = Path.of("src", "main", "java");
    private static final Path MAIN_RESOURCE_ROOT = Path.of("src", "main", "resources");
    private static final Path APPLICATION_YML = MAIN_RESOURCE_ROOT.resolve("application.yml");

    private static final String TABLE_PREFIX = "aws/";

    private static final Pattern EXCLUDE_RESOURCES = Pattern.compile("- -H:ExcludeResources=(\\S+)");

    /** One vendored table, the only pattern this test accepts among the excludes it owns. */
    private static final Pattern ONE_TABLE = Pattern.compile("aws/([\\w-]+)\\\\\\.json");

    /** snappy-java's JNI libraries, whose excludes {@code NativeImageSnappyResourcesTest} checks. */
    private static final String SNAPPY_NATIVE_PREFIX = "org/xerial/snappy/native/";

    private static final Pattern RUN_TIME_INIT = Pattern.compile("--initialize-at-run-time=([\\w.$\\\\]+)");

    /** The start of a static final field's declaration, whose initializer runs when the class initializes. */
    private static final Pattern STATIC_FINAL_FIELD = Pattern.compile(
            "^(?:(?:public|protected|private)\\s+)?static\\s+final\\s+[^=(]+=");

    /** A method declaration line, capturing whether it is static and its name. */
    private static final Pattern METHOD = Pattern.compile(
            "^\\s{4,8}(?:(?:public|protected|private|final|synchronized)\\s+)*(static\\s+)?"
                    + "(?:<[^>]+>\\s+)?[\\w.<>\\[\\], ?]+\\s+(\\w+)\\s*\\([^;]*$");

    /** Calls that only use a table's name in a message, never to read it. */
    private static final Pattern LABEL_ONLY = Pattern.compile(
            "^throw\\s|Exception\\(|VendoredResources\\.(?:worded|flag|text)\\(|ParameterWindows\\.read\\(");

    /**
     * The readers that parse a table when called. A name handed to anything else (a check that reads its
     * table on first use, such as {@code RequestShapeCheck.Operations}) may be read after startup, even
     * from a static initializer.
     */
    private static final Set<String> EAGER_READERS = Set.of("VendoredResources.read", "RequestShapeModel.load",
            "RequestConstraintCheck.load", "QueryConstraintCheck.load");

    /** Calls that take a table's name only to word a message. */
    private static final Set<String> LABEL_CALLEES = Set.of("VendoredResources.worded", "VendoredResources.flag",
            "VendoredResources.text");

    private static final Set<String> NOT_A_METHOD = Set.of("if", "for", "while", "switch", "catch", "return",
            "new", "throw", "else", "try", "synchronized");

    @Test
    void everyExcludedTableIsOnlyReadWhileTheImageIsBuilt() throws IOException {
        String yml = Files.readString(APPLICATION_YML);
        List<String> excluded = excludedTables();
        assertFalse(excluded.isEmpty(), "Found no -H:ExcludeResources entries in " + APPLICATION_YML);
        Set<String> runTimeInit = new TreeSet<>();
        Matcher option = RUN_TIME_INIT.matcher(yml);
        while (option.find()) {
            runTimeInit.add(option.group(1).replace("\\", ""));
        }
        Map<Path, List<String>> sources = new LinkedHashMap<>();
        try (Stream<Path> files = Files.walk(MAIN_SOURCE_ROOT)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).sorted().toList()) {
                sources.put(file, Files.readAllLines(file));
            }
        }

        List<String> offenders = new ArrayList<>();
        for (String table : excluded) {
            if (!table.startsWith(TABLE_PREFIX) || !table.endsWith(".json") || table.contains("\\")) {
                offenders.add(table + " is not one vendored table; write each as aws/<name>\\\\.json");
                continue;
            }
            if (!Files.exists(MAIN_RESOURCE_ROOT.resolve(table))) {
                offenders.add(table + " does not exist under " + MAIN_RESOURCE_ROOT);
                continue;
            }
            offenders.addAll(readsOutsideClassInitialization(table, sources, runTimeInit));
        }

        assertTrue(offenders.isEmpty(), "These tables are left out of the native image by -H:ExcludeResources, "
                + "but may be read after startup, where the native image has no copy of them. Read each in a "
                + "static initializer, or remove its -H:ExcludeResources entry:\n  "
                + String.join("\n  ", offenders));
    }

    @Test
    void aReadInAnInstanceMethodIsCaught() {
        Map<Path, List<String>> sources = Map.of(Path.of("src/main/java/x/Lazy.java"), List.of(
                "package x;",
                "final class Lazy {",
                "    private static final String RESOURCE = \"aws/table.json\";",
                "    private Table table;",
                "    Table table() {",
                "        return VendoredResources.read(RESOURCE, \"table\", Lazy::parse);",
                "    }",
                "}"));
        assertFalse(readsOutsideClassInitialization("aws/table.json", sources, Set.of()).isEmpty());
    }

    @Test
    void aReadInAHolderOrAStaticLoaderIsAccepted() {
        Map<Path, List<String>> sources = Map.of(Path.of("src/main/java/x/Eager.java"), List.of(
                "package x;",
                "final class Eager {",
                "    private static final String RESOURCE = \"aws/table.json\";",
                "    private static final class Holder {",
                "        static final Table TABLE = VendoredResources.read(RESOURCE, \"table\",",
                "                Eager::parse);",
                "    }",
                "    private static final Table OTHER = load();",
                "    private static Table load() {",
                "        if (missing()) {",
                "            throw new IllegalStateException(RESOURCE + \" is missing\");",
                "        }",
                "        return VendoredResources.read(RESOURCE, \"table\", Eager::parse);",
                "    }",
                "}"));
        assertTrue(readsOutsideClassInitialization("aws/table.json", sources, Set.of()).isEmpty());
    }

    @Test
    void aTableHandedToALazyCheckIsCaught() {
        Map<Path, List<String>> sources = Map.of(Path.of("src/main/java/x/Shapes.java"), List.of(
                "package x;",
                "final class Shapes {",
                "    private static final RequestShapeCheck.Operations SHAPES = new RequestShapeCheck.Operations(",
                "            \"aws/table.json\", \"shapes\", MESSAGES);",
                "}"));
        assertFalse(readsOutsideClassInitialization("aws/table.json", sources, Set.of()).isEmpty());
    }

    @Test
    void aTableOfAClassInitializedAtRunTimeIsCaught() {
        Map<Path, List<String>> sources = Map.of(Path.of("src/main/java/x/Late.java"), List.of(
                "package x;",
                "final class Late {",
                "    private static final Table TABLE = VendoredResources.read(\"aws/table.json\", \"t\", Late::p);",
                "}"));
        assertFalse(readsOutsideClassInitialization("aws/table.json", sources, Set.of("x.Late")).isEmpty());
    }

    @Test
    void aTableOfANestedHolderInitializedAtRunTimeIsCaught() {
        Map<Path, List<String>> sources = Map.of(Path.of("src/main/java/x/Late.java"), List.of(
                "package x;",
                "final class Late {",
                "    private static final class Holder {",
                "        static final Table TABLE = VendoredResources.read(\"aws/table.json\", \"t\", Late::p);",
                "    }",
                "}"));
        assertTrue(readsOutsideClassInitialization("aws/table.json", sources, Set.of()).isEmpty());
        assertFalse(readsOutsideClassInitialization("aws/table.json", sources, Set.of("x.Late$Holder")).isEmpty());
    }

    @Test
    void aTableOfAPackageInitializedAtRunTimeIsCaught() {
        Map<Path, List<String>> sources = Map.of(Path.of("src/main/java/x/y/Late.java"), List.of(
                "package x.y;",
                "final class Late {",
                "    private static final Table TABLE = VendoredResources.read(\"aws/table.json\", \"t\", Late::p);",
                "}"));
        assertFalse(readsOutsideClassInitialization("aws/table.json", sources, Set.of("x")).isEmpty());
        assertTrue(readsOutsideClassInitialization("aws/table.json", sources, Set.of("x.yz")).isEmpty());
    }

    /** Every use of {@code table} that may read it after startup, one line each; empty when there is none. */
    static List<String> readsOutsideClassInitialization(String table, Map<Path, List<String>> sources,
                                                         Set<String> runTimeInit) {
        String literal = "\"" + table + "\"";
        List<String> offenders = new ArrayList<>();
        boolean named = false;
        for (Map.Entry<Path, List<String>> source : sources.entrySet()) {
            List<String> lines = source.getValue();
            if (lines.stream().noneMatch(line -> line.contains(literal))) {
                continue;
            }
            named = true;
            String className = className(source.getKey(), lines);
            if (initializedAtRunTime(className, runTimeInit)) {
                offenders.add(table + ": " + className
                        + ", a class nested in it or its package is initialized at run time");
            }
            List<Pattern> tokens = new ArrayList<>();
            tokens.add(Pattern.compile(Pattern.quote(literal)));
            Pattern constant = Pattern.compile("\\b(\\w+)\\s*=\\s*" + Pattern.quote(literal));
            for (String line : lines) {
                Matcher declared = constant.matcher(line);
                if (declared.find()) {
                    tokens.add(Pattern.compile("\\b" + declared.group(1) + "\\b"));
                    if (!line.contains("private ")) {
                        String qualified = className.substring(className.lastIndexOf('.') + 1) + "."
                                + declared.group(1);
                        sources.forEach((other, otherLines) -> {
                            if (other.equals(source.getKey())) {
                                return;
                            }
                            for (int i = 0; i < otherLines.size(); i++) {
                                if (otherLines.get(i).contains(qualified)
                                        && !otherLines.get(i).strip().startsWith("*")) {
                                    String problem = classifyUse(other, otherLines, i,
                                            Pattern.compile(Pattern.quote(qualified)), sources);
                                    if (problem != null) {
                                        offenders.add(table + ": " + other + ":" + (i + 1) + " " + problem);
                                    }
                                }
                            }
                        });
                    }
                }
            }
            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i);
                String code = line.strip();
                if (code.startsWith("*") || code.startsWith("//") || code.startsWith("/*")
                        || constant.matcher(line).find() && !line.contains("(")) {
                    continue;
                }
                int at = i;
                if (tokens.stream().noneMatch(token -> token.matcher(lines.get(at)).find())) {
                    continue;
                }
                Pattern used = tokens.stream().filter(token -> token.matcher(lines.get(at)).find())
                        .findFirst().orElseThrow();
                String problem = classifyUse(source.getKey(), lines, i, used, sources);
                if (problem != null) {
                    offenders.add(table + ": " + source.getKey() + ":" + (i + 1) + " " + problem);
                }
            }
        }
        if (!named) {
            offenders.add(table + " is named by no class under " + MAIN_SOURCE_ROOT
                    + "; if it is read through a computed name, it must stay shipped");
        }
        return offenders;
    }

    /** Null when the use on {@code line} runs only while classes initialize, otherwise why it may not. */
    private static String classifyUse(Path file, List<String> lines, int line, Pattern token,
                                      Map<Path, List<String>> sources) {
        int start = statementStart(lines, line);
        String statement = statement(lines, start, line);
        Matcher handed = Pattern.compile("(new\\s+)?([\\w.]+)\\(\\s*(?:" + token.pattern() + ")").matcher(statement);
        while (handed.find()) {
            String callee = handed.group(2).replaceFirst("^\\.", "");
            boolean eager = handed.group(1) == null && (EAGER_READERS.contains(callee)
                    || callee.endsWith(".getResourceAsStream") || callee.equals("getResourceAsStream"));
            if (eager || callee.endsWith("Exception") || LABEL_CALLEES.contains(callee)) {
                continue;
            }
            return "is passed to " + (handed.group(1) == null ? "" : "new ") + callee
                    + "(), which may read it after startup";
        }
        if (STATIC_FINAL_FIELD.matcher(statement).find()) {
            return null;
        }
        if (LABEL_ONLY.matcher(statement).find() && !statement.contains("VendoredResources.read(")) {
            return null;
        }
        for (int i = start; i >= 0; i--) {
            Matcher method = METHOD.matcher(lines.get(i));
            if (method.find() && !NOT_A_METHOD.contains(method.group(2))) {
                if (method.group(1) == null) {
                    return "is read in the instance method " + method.group(2) + "()";
                }
                List<String> callers = callersOutsideClassInitialization(method.group(2), lines.get(i), file,
                        sources);
                return callers.isEmpty() ? null
                        : "is read in " + method.group(2) + "(), which runs after startup from " + callers;
            }
            if (STATIC_FINAL_FIELD.matcher(lines.get(i).strip()).find()) {
                return null;
            }
        }
        return "is read outside any method or static field";
    }

    /** The call sites of the static method {@code name} that are not static field initializers. */
    private static List<String> callersOutsideClassInitialization(String name, String declaration, Path declaring,
                                                                  Map<Path, List<String>> sources) {
        String simpleName = declaring.getFileName().toString().replace(".java", "");
        Pattern bare = Pattern.compile("(?<![\\w.])" + name + "\\(");
        Pattern qualified = Pattern.compile("(?<![\\w.])" + simpleName + "\\." + name + "\\(");
        List<String> callers = new ArrayList<>();
        sources.forEach((file, lines) -> {
            Pattern call = file.equals(declaring) ? bare : qualified;
            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i);
                if (line.equals(declaration) || line.strip().startsWith("*") || !call.matcher(line).find()) {
                    continue;
                }
                String statement = statement(lines, statementStart(lines, i), i);
                if (!STATIC_FINAL_FIELD.matcher(statement).find()) {
                    callers.add(file.getFileName() + ":" + (i + 1));
                }
            }
        });
        return callers;
    }

    private static int statementStart(List<String> lines, int line) {
        int start = line;
        while (start > 0 && !lines.get(start - 1).strip().matches(".*[;{}]$|.*\\*/$|^$|^@.*|^//.*")) {
            start--;
        }
        return start;
    }

    private static String statement(List<String> lines, int start, int line) {
        return lines.subList(start, line + 1).stream().map(String::strip).collect(Collectors.joining(" "));
    }

    /**
     * Whether {@code --initialize-at-run-time} covers the class of a source file: the class itself, a class
     * nested in it (the file's read may sit in that holder), or a package that contains it.
     */
    private static boolean initializedAtRunTime(String className, Set<String> runTimeInit) {
        for (String entry : runTimeInit) {
            if (entry.equals(className) || entry.startsWith(className + "$") || className.startsWith(entry + ".")) {
                return true;
            }
        }
        return false;
    }

    private static String className(Path file, List<String> lines) {
        String name = file.getFileName().toString().replace(".java", "");
        return lines.stream().filter(line -> line.startsWith("package "))
                .map(line -> line.substring("package ".length(), line.indexOf(';')) + "." + name)
                .findFirst().orElse(name);
    }

    /**
     * The tables named by {@code -H:ExcludeResources} under {@code quarkus.native.additional-build-args}, each
     * written as one escaped path ({@code aws/name\\.json}). The snappy-java patterns are left to
     * {@code NativeImageSnappyResourcesTest}; any other pattern is returned as is, so the test reports it.
     */
    private static List<String> excludedTables() {
        List<String> lines;
        try {
            lines = Files.readAllLines(APPLICATION_YML);
        } catch (IOException e) {
            throw new UncheckedIOException("Unable to read " + APPLICATION_YML, e);
        }
        List<String> tables = new ArrayList<>();
        for (String raw : lines) {
            Matcher option = EXCLUDE_RESOURCES.matcher(raw.strip());
            if (option.matches() && !option.group(1).startsWith(SNAPPY_NATIVE_PREFIX)) {
                Matcher table = ONE_TABLE.matcher(option.group(1));
                tables.add(table.matches() ? TABLE_PREFIX + table.group(1) + ".json" : option.group(1));
            }
        }
        return tables;
    }
}
