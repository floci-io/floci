package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The templates of the emails of the sign-in: the built-in ones, and the {@code email-templates} of an app, which are
 * named {@code <flow>.html} or {@code <flow>.<locale>.html}.
 */
final class Gen3EmailTemplates {

    static final String FOLDER = "email-templates";

    private static final String RESOURCE = "amplifygen3/email-templates.json";
    // Amplify User Guide, "Quotas": the emails of the sign-in.
    private static final long MAX_BYTES = 1024 * 1024;
    private static final int MAX_FILES = 138;
    private static final long MAX_ALL_BYTES = 16 * 1024 * 1024;
    /** The white space of JavaScript, which the service trims, without the line breaks. */
    private static final String BLANKS =
            "\\t\\x0B\\f \\u00a0\\u1680\\u2000-\\u200a\\u2028\\u2029\\u202f\\u205f\\u3000\\ufeff";
    private static final String LINE_SPACE = "[" + BLANKS + "]";
    private static final String SPACE = "[" + BLANKS + "\\r\\n]";
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{([^{}]*)}}");
    private static final Pattern SUBJECT_LINE =
            Pattern.compile("^" + LINE_SPACE + "*\\{\\{!subject:([^\n]*)(?:\n|$)");
    private static final Pattern SUBJECT =
            Pattern.compile(SPACE + "*(.*?)" + SPACE + "*}}" + SPACE + "*", Pattern.DOTALL);
    private static final Pattern AROUND = Pattern.compile("^" + SPACE + "+|" + SPACE + "+$");
    private static final Pattern LINK =
            Pattern.compile("<a\\b[^>]*?\\bhref=\"([^\"]*)\"[^>]*>(.*?)</a>",
                    Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern BREAK =
            Pattern.compile("<br\\s*/?>|</(?:p|div|h[1-6]|li|tr)>", Pattern.CASE_INSENSITIVE);
    /** Of traditional Chinese, which a template in {@code zh} is not. */
    private static final Set<String> TRADITIONAL_CHINESE = Set.of("zh-tw", "zh-hk", "zh-hant");

    private Gen3EmailTemplates() {
    }

    /** An email as it is sent. */
    record Email(String subject, String text, String html) {
    }

    /** A template without the line that has its subject, which is null when no line has one. */
    private record Parts(String subject, String body) {
    }

    /** Vendored by {@code tools/aws/fetch_amplifygen3_email_templates.py}. */
    private static final class BuiltIn {

        private static final JsonNode ALL = read();
        private static final List<String> LOCALES = JsonNodes.asTexts(ALL.path("locales"));

        private static JsonNode read() {
            try (InputStream in = Thread.currentThread().getContextClassLoader().getResourceAsStream(RESOURCE)) {
                if (in == null) {
                    throw new IllegalStateException(RESOURCE + " is missing from the classpath");
                }
                return new ObjectMapper().readTree(in);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        static JsonNode flow(String name) {
            return ALL.path("flows").path(name);
        }
    }

    /** The languages a template can be written in, by their two letters. */
    static List<String> locales() {
        return BuiltIn.LOCALES;
    }

    /**
     * The templates in {@code folder} by their names without {@code .html}, or null when it has none, which leaves
     * those of the branch as they are.
     *
     * @throws IllegalArgumentException for one that Amplify cannot use, with the reason
     */
    static Map<String, String> read(Path folder) throws IOException {
        if (folder == null || !Files.isDirectory(folder)) {
            return null;
        }
        List<Path> files;
        try (Stream<Path> all = Files.list(folder)) {
            files = all.filter(file -> file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".html")
                    && Files.isRegularFile(file)).sorted().toList();
        }
        if (files.isEmpty()) {
            return null;
        }
        if (files.size() > MAX_FILES) {
            throw new IllegalArgumentException(FOLDER + " has more than " + MAX_FILES + " templates");
        }
        Map<String, String> templates = new TreeMap<>();
        long bytes = 0;
        for (Path file : files) {
            String shown = FOLDER + "/" + file.getFileName();
            String name = nameOf(file.getFileName().toString());
            if (name == null) {
                throw new IllegalArgumentException(shown + " is not named after an email and a language");
            }
            long size = Files.size(file);
            bytes += size;
            if (size > MAX_BYTES || bytes > MAX_ALL_BYTES) {
                throw new IllegalArgumentException(shown + " is too large: a template can have 1 MiB, and all 16 MiB");
            }
            String template = Files.readString(file);
            List<String> problems = problems(flowOf(name), template);
            if (!problems.isEmpty()) {
                throw new IllegalArgumentException(shown + ": " + String.join("; ", problems));
            }
            if (templates.put(name, template) != null) {
                throw new IllegalArgumentException(shown + " is there twice");
            }
        }
        return templates;
    }

    /** The name a file has as a template, with its language in lower case, or null for a file that is none. */
    private static String nameOf(String file) {
        if (!file.endsWith(".html")) {
            return null;
        }
        String[] parts = file.substring(0, file.length() - ".html".length()).split("\\.", -1);
        if (BuiltIn.flow(parts[0]).isMissingNode() || parts.length > 2) {
            return null;
        }
        if (parts.length == 1) {
            return parts[0];
        }
        String locale = parts[1].toLowerCase(Locale.ROOT);
        return locales().contains(locale) ? parts[0] + "." + locale : null;
    }

    private static String flowOf(String name) {
        return name.split("\\.")[0];
    }

    /** What keeps Amplify from using a template: a variable that is missing, or one the email does not have. */
    static List<String> problems(String flow, String template) {
        Parts parts = parts(template);
        Set<String> used = placeholders(parts.body());
        List<String> problems = new ArrayList<>();
        List<String> required = JsonNodes.asTexts(BuiltIn.flow(flow).path("required"));
        for (String variable : required) {
            if (!used.contains(variable)) {
                problems.add("the variable {{" + variable + "}} is missing");
            }
        }
        Set<String> allowed = new HashSet<>(required);
        allowed.addAll(JsonNodes.asTexts(BuiltIn.flow(flow).path("optional")));
        Set<String> all = new LinkedHashSet<>(used);
        if (parts.subject() != null) {
            all.addAll(placeholders(parts.subject()));
        }
        all.stream().filter(variable -> !allowed.contains(variable))
                .forEach(variable -> problems.add("the variable {{" + variable + "}} is unknown"));
        return problems;
    }

    /** The variables of a template, without those of its subject. */
    static Set<String> placeholdersOf(String template) {
        return placeholders(parts(template).body());
    }

    private static Set<String> placeholders(String text) {
        Set<String> found = new LinkedHashSet<>();
        Matcher matcher = PLACEHOLDER.matcher(text);
        while (matcher.find()) {
            String name = trimmed(matcher.group(1));
            if (!name.isEmpty()) {
                found.add(name);
            }
        }
        return found;
    }

    private static String trimmed(String text) {
        return AROUND.matcher(text).replaceAll("");
    }

    static String subject(String template) {
        return parts(template).subject();
    }

    private static Parts parts(String template) {
        Matcher line = SUBJECT_LINE.matcher(template);
        if (!line.find()) {
            return new Parts(null, template);
        }
        Matcher subject = SUBJECT.matcher(line.group(1));
        return new Parts(subject.matches() ? subject.group(1) : null, template.substring(line.end()));
    }

    /**
     * The email {@code flow} in the template of the app for the language, else in that for every language, else in the
     * built-in one, which is in English.
     *
     * @param own      the templates of the app, or empty
     * @param language a language tag, or null when the request names none
     */
    static Email render(String flow, Map<String, String> own, String language, Map<String, String> variables) {
        JsonNode builtIn = BuiltIn.flow(flow);
        String template = own.getOrDefault(flow, builtIn.path("template").stringValue());
        if (language != null && !TRADITIONAL_CHINESE.contains(language.toLowerCase(Locale.ROOT))) {
            template = own.getOrDefault(flow + "." + baseOf(language), template);
        }
        Parts parts = parts(template);
        String subject = parts.subject() == null
                ? subject(builtIn.path("template").stringValue()) : parts.subject();
        String html = filled(parts.body(), variables, Gen3EmailTemplates::escaped);
        // A line break would end the header.
        return new Email(filled(subject, variables, UnaryOperator.identity()).replaceAll("[\\r\\n]+", " "), text(html),
                html);
    }

    /** The language of a tag, without its region or script. */
    static String baseOf(String language) {
        return language.split("-", 2)[0].toLowerCase(Locale.ROOT);
    }

    private static String filled(String text, Map<String, String> variables, UnaryOperator<String> written) {
        return PLACEHOLDER.matcher(text).replaceAll(match -> Matcher.quoteReplacement(
                written.apply(variables.getOrDefault(trimmed(match.group(1)), ""))));
    }

    private static String escaped(String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
                .replace("'", "&#39;");
    }

    /** The email for a reader that shows no HTML, with where its links lead. */
    private static String text(String html) {
        String lines = BREAK.matcher(LINK.matcher(html).replaceAll("$2: $1")).replaceAll("\n");
        String plain = lines.replaceAll("(?is)<(style|script|head)\\b.*?</\\1>|<!--.*?-->|<[^>]*>", "")
                .replace("&nbsp;", " ").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
                .replace("&#39;", "'").replace("&amp;", "&");
        return plain.replaceAll("[ \\t]*\\R[ \\t]*", "\n").replaceAll("\n{3,}", "\n\n").strip() + "\n";
    }
}
