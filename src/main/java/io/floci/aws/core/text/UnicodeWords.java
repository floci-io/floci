package io.floci.aws.core.text;

import java.lang.Character.UnicodeScript;
import java.util.ArrayList;
import java.util.List;

/**
 * Splits text at the word boundaries of <a href="https://www.unicode.org/reports/tr29/#Word_Boundaries">UAX #29</a>
 * and keeps the words: runs of letters and digits, with the punctuation the annex keeps inside one ({@code can't},
 * {@code 3.14}, {@code snake_case}). A Han or Hiragana character is a word of its own, as the annex breaks around each.
 * What lies between words, spaces, punctuation and symbols, is dropped.
 */
final class UnicodeWords {

    // The annex's MidLetter, MidNum, and MidNumLet with Single_Quote: kept between letters, between digits, or both.
    private static final String BETWEEN_LETTERS = ":\u00B7\u0387\u055F\u05F4\u2027\uFE13\uFE55\uFF1A";
    private static final String BETWEEN_DIGITS =
            ",;\u037E\u0589\u060C\u060D\u066C\u07F8\u2044\uFE50\uFE54\uFF0C\uFF1B";
    private static final String BETWEEN_EITHER = "'.\u2018\u2019\u2024\uFE52\uFF07\uFF0E";

    private enum Kind {
        LETTER, DIGIT, KATAKANA, CONNECTOR, IDEOGRAPH, EXTENDING, OTHER;

        /** Whether no boundary lies between a character of this kind and one of {@code next}. */
        private boolean joins(Kind next) {
            return switch (this) {
                case LETTER, DIGIT -> next == LETTER || next == DIGIT || next == CONNECTOR;
                case KATAKANA -> next == KATAKANA || next == CONNECTOR;
                case CONNECTOR -> next == LETTER || next == DIGIT || next == KATAKANA || next == CONNECTOR;
                default -> false;
            };
        }
    }

    private UnicodeWords() {
    }

    static List<String> of(String text) {
        List<String> words = new ArrayList<>();
        int start = -1;
        boolean word = false;
        Kind before = Kind.OTHER;
        int end;
        for (int at = 0; at < text.length(); at = end) {
            int character = text.codePointAt(at);
            end = at + Character.charCount(character);
            Kind kind = kindOf(character);
            if (kind == Kind.EXTENDING && start >= 0) {
                continue;
            }
            if (start >= 0 && !before.joins(kind)) {
                if (keptBetween(character, before) && kindAfter(text, end) == before) {
                    continue;
                }
                if (word) {
                    words.add(text.substring(start, at));
                }
                start = -1;
            }
            if (kind == Kind.OTHER || kind == Kind.EXTENDING) {
                before = Kind.OTHER;
                continue;
            }
            if (start < 0) {
                start = at;
                word = false;
            }
            // Connectors alone, as in a row of underscores, are punctuation.
            word |= kind != Kind.CONNECTOR;
            before = kind;
        }
        if (start >= 0 && word) {
            words.add(text.substring(start));
        }
        return words;
    }

    private static boolean keptBetween(int character, Kind kind) {
        return switch (kind) {
            case LETTER -> BETWEEN_LETTERS.indexOf(character) >= 0 || BETWEEN_EITHER.indexOf(character) >= 0;
            case DIGIT -> BETWEEN_DIGITS.indexOf(character) >= 0 || BETWEEN_EITHER.indexOf(character) >= 0;
            default -> false;
        };
    }

    /** The kind of the first character from {@code at} on that does not extend the one before it. */
    private static Kind kindAfter(String text, int at) {
        for (int next = at; next < text.length(); next += Character.charCount(text.codePointAt(next))) {
            Kind kind = kindOf(text.codePointAt(next));
            if (kind != Kind.EXTENDING) {
                return kind;
            }
        }
        return Kind.OTHER;
    }

    private static Kind kindOf(int character) {
        // The katakana and kana-shared length mark, a letter of the common script.
        if (character == 0x30FC) {
            return Kind.KATAKANA;
        }
        return switch (Character.getType(character)) {
            case Character.NON_SPACING_MARK, Character.ENCLOSING_MARK, Character.COMBINING_SPACING_MARK,
                    Character.FORMAT -> Kind.EXTENDING;
            case Character.DECIMAL_DIGIT_NUMBER -> Kind.DIGIT;
            case Character.CONNECTOR_PUNCTUATION -> Kind.CONNECTOR;
            case Character.UPPERCASE_LETTER, Character.LOWERCASE_LETTER, Character.TITLECASE_LETTER,
                    Character.MODIFIER_LETTER, Character.OTHER_LETTER, Character.LETTER_NUMBER ->
                    switch (UnicodeScript.of(character)) {
                        case HAN, HIRAGANA -> Kind.IDEOGRAPH;
                        case KATAKANA -> Kind.KATAKANA;
                        default -> Kind.LETTER;
                    };
            default -> Kind.OTHER;
        };
    }
}
