package io.floci.aws.services.transcribe;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The text of a custom vocabulary or vocabulary filter: a table with the columns {@code Phrase}, {@code SoundsLike},
 * {@code IPA} and {@code DisplayAs}, or a list of entries. The rules are the Transcribe Developer Guide's, but for the
 * character set of each language, which is not checked.
 */
final class VocabularyText {

    private static final String PHRASE = "Phrase";
    private static final List<String> COLUMNS = List.of(PHRASE, "SoundsLike", "IPA", "DisplayAs");
    private static final Set<String> COLUMNS_WITH_SPACES = Set.of("IPA", "DisplayAs");
    private static final int MAX_ENTRY_LENGTH = 256;

    private VocabularyText() {
    }

    /** The table AWS offers for download for a vocabulary made from phrases. */
    static String table(List<String> phrases) {
        return String.join("\t", COLUMNS) + "\n"
                + phrases.stream().map(phrase -> phrase + "\t\t\t\n").collect(Collectors.joining());
    }

    /** Why the text cannot be a vocabulary, if it cannot. A medical vocabulary has to be a table. */
    static Optional<String> refusal(String text, boolean tableOnly) {
        List<String> lines = text.lines().filter(line -> !line.isBlank()).toList();
        if (lines.isEmpty()) {
            return Optional.of("The vocabulary file has no entries.");
        }
        String delimiter = lines.getFirst().indexOf('\t') >= 0 ? "\t" : ",";
        List<String> header = cells(lines.getFirst(), delimiter);
        if (!tableOnly && (header.size() == 1 || !COLUMNS.containsAll(header))) {
            return listRefusal(lines.stream().flatMap(line -> Arrays.stream(line.split(","))));
        }
        if (header.size() != COLUMNS.size() || !Set.copyOf(header).equals(Set.copyOf(COLUMNS))) {
            return Optional.of("The first line of the vocabulary file must name the columns " + COLUMNS + ".");
        }
        if (lines.size() == 1) {
            return Optional.of("The vocabulary file has no entries.");
        }
        for (int row = 1; row < lines.size(); row++) {
            Optional<String> refusal = rowRefusal(header, cells(lines.get(row), delimiter));
            if (refusal.isPresent()) {
                return Optional.of("Row " + row + " of the vocabulary file is invalid: " + refusal.get());
            }
        }
        return Optional.empty();
    }

    /** Why the text, a word on each line, cannot be a filter, if it cannot: "Each entry can only contain one word". */
    static Optional<String> filterRefusal(String text) {
        List<String> lines = text.lines().filter(line -> !line.isBlank()).toList();
        if (lines.isEmpty()) {
            return Optional.of("The vocabulary filter has no words.");
        }
        return lines.stream().filter(line -> line.contains(",")).findFirst()
                .map(line -> "The entry '" + line.strip() + "' contains a comma.")
                .or(() -> listRefusal(lines.stream()));
    }

    private static Optional<String> listRefusal(Stream<String> entries) {
        return entries.map(String::strip).filter(entry -> !entry.isEmpty()).map(VocabularyText::entryRefusal)
                .flatMap(Optional::stream).findFirst();
    }

    private static Optional<String> entryRefusal(String entry) {
        if (isTooLong(entry)) {
            return Optional.of("An entry can have at most " + MAX_ENTRY_LENGTH + " characters.");
        }
        return entry.chars().anyMatch(Character::isWhitespace)
                ? Optional.of("The entry '" + entry + "' contains a space.") : Optional.empty();
    }

    private static boolean isTooLong(String text) {
        return text.codePointCount(0, text.length()) > MAX_ENTRY_LENGTH;
    }

    private static Optional<String> rowRefusal(List<String> header, List<String> cells) {
        if (cells.size() != header.size()) {
            return Optional.of("it has " + cells.size() + " columns instead of " + header.size() + ".");
        }
        for (int column = 0; column < header.size(); column++) {
            String name = header.get(column);
            String value = cells.get(column);
            if (isTooLong(value)) {
                return Optional.of(name + " has more than " + MAX_ENTRY_LENGTH + " characters.");
            }
            if (!COLUMNS_WITH_SPACES.contains(name) && value.indexOf(' ') >= 0) {
                return Optional.of(name + " contains a space.");
            }
        }
        return phraseRefusal(cells.get(header.indexOf(PHRASE)));
    }

    private static Optional<String> phraseRefusal(String phrase) {
        if (phrase.isEmpty()) {
            return Optional.of("Phrase is empty.");
        }
        if (".'-".indexOf(phrase.charAt(0)) >= 0) {
            return Optional.of("Phrase starts with a period, an apostrophe or a hyphen.");
        }
        if ("'-".indexOf(phrase.charAt(phrase.length() - 1)) >= 0) {
            return Optional.of("Phrase ends with an apostrophe or a hyphen.");
        }
        if (phrase.contains("--") || phrase.contains("..") || phrase.contains("''")) {
            return Optional.of("Phrase repeats a hyphen, a period or an apostrophe.");
        }
        if (phrase.chars().anyMatch(character -> character >= '0' && character <= '9')) {
            return Optional.of("Phrase contains a digit, which only DisplayAs can.");
        }
        return Optional.empty();
    }

    private static List<String> cells(String line, String delimiter) {
        return List.of(line.split(delimiter, -1));
    }
}
