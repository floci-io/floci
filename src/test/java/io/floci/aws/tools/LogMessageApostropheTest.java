package io.floci.aws.tools;

import io.floci.aws.testing.MainSources;
import io.floci.aws.testutil.LogCapture;
import org.jboss.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Keeps an apostrophe from hiding a log message's values. JBoss Logging formats {@code warnv} and its siblings with
 * {@link java.text.MessageFormat}, where a lone apostrophe quotes what follows it: {@code "can't start {0}"} logs
 * <code>cant start {0}</code>. With parameters, an apostrophe is written twice. Without any, the message is logged as
 * it stands, so there it is written once.
 */
class LogMessageApostropheTest {

    private static final Pattern CALL =
            Pattern.compile("\\b(?i:log|logger)\\s*\\.\\s*(?:trace|debug|info|warn|error|fatal|log)v\\s*\\(");
    /** A string or character literal, or a comment: what may hold a comma or parenthesis that separates nothing. */
    private static final Pattern OPAQUE = Pattern.compile("(?s)\"\"\".*?\"\"\"|\"(?:\\\\.|[^\"\\\\\\n])*\""
            + "|'(?:\\\\.|[^'\\\\\\n])+'|/\\*.*?\\*/|//[^\\n]*");
    private static final Pattern LONE_APOSTROPHE = Pattern.compile("(?<!')'(?:'')*(?!')");

    @Test
    void messagesWithParametersDoubleTheirApostrophes() throws IOException {
        List<Path> files;
        try (Stream<Path> walked = Files.walk(MainSources.BASE_DIR)) {
            files = walked.filter(path -> path.toString().endsWith(".java")).sorted().toList();
        }
        assertFalse(files.isEmpty(), "No sources under " + MainSources.BASE_DIR.toAbsolutePath());
        List<String> wrong = new ArrayList<>();
        for (Path file : files) {
            wrongMessages(Files.readString(file)).forEach(found -> wrong.add(file.getFileName() + ":" + found));
        }
        assertEquals(List.of(), wrong, "Write an apostrophe twice in a message with parameters, once in one without");
    }

    /** Why a message without parameters keeps its single apostrophe: JBoss Logging formats only one that has some. */
    @Test
    void onlyAMessageWithParametersIsFormatted() {
        Logger logger = Logger.getLogger(LogMessageApostropheTest.class);
        List<String> logged = LogCapture.formattedFromThisThread(LogMessageApostropheTest.class, () -> {
            logger.warnv("the scrapers' collectors");
            logger.warnv(new IOException("refused"), "the scrapers' collectors");
            logger.warnv("the scraper''s {0}", "collector");
            logger.warnv("the scraper's {0}", "collector");
        });

        assertEquals(List.of("the scrapers' collectors", "the scrapers' collectors",
                "the scraper's collector", "the scrapers {0}"), logged);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "LOG.warnv(\"can't start {0}\", id);",
        "LOG.warnv(e, \"can't start {0}\", id);",
        "LOG.infov(\"started {0}, \"\n        + \"which can't stop\", id);",
        "LOG.infov(on ? \"it''s on: {0}\" : \"it's off: {0}\", id);",
        "LOG.debugv(\"it''s off\");",
        "LOG.debugv(e, \"it''s off\");"})
    void findsAWrongApostrophe(String source) {
        assertEquals(1, wrongMessages(source).size());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "LOG.warnv(\"can''t start {0}\", id);",
        "LOG.warnv(e.get(1, 2), \"can''t start {0} (now)\", id);",
        "LOG.warnv(\"started {0}\", \"it's\");",
        "LOG.debugv(\"it's off\");",
        "LOG.debugv(e, \"it's off\");",
        "LOG.warnf(\"can't start %s\", id);"})
    void leavesOtherMessagesAlone(String source) {
        assertEquals(List.of(), wrongMessages(source));
    }

    /** The line and message of each call in {@code source} whose apostrophes are not written as its form needs. */
    private static List<String> wrongMessages(String source) {
        List<String> wrong = new ArrayList<>();
        Matcher call = CALL.matcher(source);
        while (call.find()) {
            List<List<String>> arguments = literalsByArgument(source, call.end());
            int message = 0;
            while (message < arguments.size() && arguments.get(message).isEmpty()) {
                message++;
            }
            if (message > 1 || message == arguments.size()) {
                continue;
            }
            boolean parameters = message < arguments.size() - 1;
            String text = String.join(" ", arguments.get(message));
            if (parameters ? LONE_APOSTROPHE.matcher(text).find() : text.contains("''")) {
                wrong.add(source.substring(0, call.start()).lines().count() + " " + text);
            }
        }
        return wrong;
    }

    /** The string literals in each argument of the call whose arguments start at {@code start}. */
    private static List<List<String>> literalsByArgument(String source, int start) {
        List<List<String>> arguments = new ArrayList<>(List.of(new ArrayList<>()));
        Matcher opaque = OPAQUE.matcher(source);
        int depth = 1;
        int at = start;
        while (at < source.length()) {
            if (opaque.region(at, source.length()).lookingAt()) {
                if (opaque.group().startsWith("\"")) {
                    arguments.getLast().add(opaque.group());
                }
                at = opaque.end();
                continue;
            }
            char character = source.charAt(at++);
            if (character == '(' || character == '{' || character == '[') {
                depth++;
            } else if (character == ')' || character == '}' || character == ']') {
                if (--depth == 0) {
                    break;
                }
            } else if (character == ',' && depth == 1) {
                arguments.add(new ArrayList<>());
            }
        }
        return arguments;
    }
}
