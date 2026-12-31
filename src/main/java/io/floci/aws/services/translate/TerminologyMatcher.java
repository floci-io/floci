package io.floci.aws.services.translate;

import io.floci.aws.services.translate.Glossary.Term;

import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Replaces the terms of a terminology in a text. A term matches whatever its letter case, as whole words, and the
 * longest one wins where several do. The case of the text decides the case of the translation, by the rules of
 * <a href="https://docs.aws.amazon.com/translate/latest/dg/how-custom-terminology.html">custom terminology</a>.
 */
final class TerminologyMatcher {

    /** A text with its terms replaced, and those terms in the order they first appear. */
    record Applied(String text, Set<Term> terms) {
    }

    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{M}\\p{N}]+");

    private final Map<String, Term> terms = new HashMap<>();
    private final List<Integer> lengths;
    private final Locale target;

    /** Of terms that differ only in case, which AWS takes for the same term, the first one counts. */
    TerminologyMatcher(List<Term> terms, String targetLanguage) {
        terms.forEach(term -> this.terms.putIfAbsent(folded(term.source()), term));
        this.lengths = this.terms.keySet().stream().map(String::length).distinct()
                .sorted(Comparator.reverseOrder()).toList();
        this.target = Locale.forLanguageTag(targetLanguage);
    }

    Applied apply(String text) {
        Set<Term> applied = new LinkedHashSet<>();
        return new Applied(replaced(text, UnaryOperator.identity(), applied), applied);
    }

    /** As {@link #apply}, for the text of an HTML document that {@link HtmlText} gives. */
    Applied applyToHtml(String html) {
        Set<Term> applied = new LinkedHashSet<>();
        String result = HtmlText.replaced(html, text -> replaced(text, TerminologyMatcher::escaped, applied));
        return new Applied(result, applied);
    }

    private String replaced(String text, UnaryOperator<String> written, Set<Term> applied) {
        String folded = folded(text);
        StringBuilder result = new StringBuilder();
        int at = 0;
        while (at < text.length()) {
            Term term = termAt(folded, at);
            if (term == null) {
                result.append(text.charAt(at++));
                continue;
            }
            int end = at + term.source().length();
            result.append(written.apply(inCaseOf(text.substring(at, end), term.target())));
            applied.add(term);
            at = end;
        }
        return result.toString();
    }

    private Term termAt(String folded, int start) {
        for (int length : lengths) {
            int end = start + length;
            if (end <= folded.length() && isWordEdge(folded, start) && isWordEdge(folded, end)) {
                Term term = terms.get(folded.substring(start, end));
                if (term != null) {
                    return term;
                }
            }
        }
        return null;
    }

    /** Whether no word runs across {@code index}. Scripts written without spaces have an edge at every character. */
    private static boolean isWordEdge(String text, int index) {
        if (index == 0 || index == text.length()) {
            return true;
        }
        int before = text.codePointBefore(index);
        int after = text.codePointAt(index);
        return !isWordPart(before) || !isWordPart(after) || isUnspaced(before) || isUnspaced(after);
    }

    private static boolean isWordPart(int character) {
        return Character.isLetterOrDigit(character) || Character.getType(character) == Character.NON_SPACING_MARK
                || Character.getType(character) == Character.COMBINING_SPACING_MARK;
    }

    private static boolean isUnspaced(int character) {
        return switch (Character.UnicodeScript.of(character)) {
            case HAN, HIRAGANA, KATAKANA, THAI, LAO, KHMER, MYANMAR -> true;
            default -> false;
        };
    }

    private String inCaseOf(String matched, String translation) {
        if (matched.toLowerCase(Locale.ROOT).equals(matched)) {
            return translation;
        }
        if (matched.toUpperCase(Locale.ROOT).equals(matched)) {
            return translation.toUpperCase(target);
        }
        boolean titled = WORD.matcher(matched).results()
                .noneMatch(word -> Character.isLowerCase(word.group().codePointAt(0)));
        return titled ? WORD.matcher(translation)
                .replaceAll(word -> Matcher.quoteReplacement(capitalized(word.group()))) : translation;
    }

    private String capitalized(String word) {
        int first = word.offsetByCodePoints(0, 1);
        return word.substring(0, first).toUpperCase(target) + word.substring(first);
    }

    /** Lower case one character at a time, so an index means the same in both texts. */
    private static String folded(String text) {
        StringBuilder folded = new StringBuilder(text.length());
        for (int index = 0; index < text.length(); index++) {
            folded.append(Character.toLowerCase(Character.toUpperCase(text.charAt(index))));
        }
        return folded.toString();
    }

    /** Text put between tags, where quotes mean nothing. */
    private static String escaped(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
