package io.floci.aws.services.translate;

import io.floci.aws.services.translate.Glossary.Term;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Where a terminology's terms are replaced, and in which letter case. */
class TerminologyMatcherTest {

    @ParameterizedTest
    @CsvSource({"console, tableau de bord", "CONSOLE, TABLEAU DE BORD", "Console, Tableau De Bord",
            "coNsole, tableau de bord"})
    void theTextDecidesTheCase(String text, String expected) {
        assertEquals(expected, matcher("fr", new Term("console", "tableau de bord")).apply(text).text());
    }

    @Test
    void aPartlyCapitalizedPhraseKeepsTheCaseOfTheFile() {
        TerminologyMatcher matcher = matcher("fr", new Term("amazon family", "amazon famille"));

        assertEquals("amazon famille", matcher.apply("Amazon family").text());
        assertEquals("Amazon Famille", matcher.apply("Amazon Family").text());
    }

    @Test
    void upperCaseFollowsTheTargetLanguage() {
        assertEquals("İPTAL", matcher("tr", new Term("cancel", "iptal")).apply("CANCEL").text());
    }

    @Test
    void onlyWholeWordsMatchAndTheLongestTermWins() {
        TerminologyMatcher matcher = matcher("es", new Term("cat", "gato"), new Term("cat food", "pienso"),
                new Term("CAT", "duplicado"));

        TerminologyMatcher.Applied applied = matcher.apply("cat food, concatenate cats; cat.");

        assertEquals("pienso, concatenate cats; gato.", applied.text());
        assertEquals(List.of(new Term("cat food", "pienso"), new Term("cat", "gato")), List.copyOf(applied.terms()));
        assertEquals(List.of(), List.copyOf(matcher.apply("dog").terms()));
    }

    @Test
    void aScriptWithoutSpacesMatchesInsideTheSentence() {
        assertEquals("私はTokyoに住む", matcher("en", new Term("東京", "Tokyo")).apply("私は東京に住む").text());
    }

    @Test
    void htmlKeepsItsMarkup() {
        TerminologyMatcher matcher = matcher("fr", new Term("title", "titre & nom"));

        assertEquals("<title class=\"title\">titre &amp; nom</title><!-- title --><script>title</script>"
                        + "<span translate=\"no\">title</span>",
                matcher.applyToHtml("<title class=\"title\">title</title><!-- title --><script>title</script>"
                        + "<span translate=\"no\">title</span>").text());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "<p title=\"> term\">%s</p>",
            "<p title='> term' data-x=term>%s</p>",
            "<p translate=\"no\">term <p>term</p> term</p>%s",
            "<x-private class=term translate='NO'>term</x-private>%s",
            "<p data-translate=\"no\">%s</p>",
            "<br translate=no>%s",
            "<STYLE>term > term</STYLE>%s<!DOCTYPE term><?term?>",
            "1 < 2 %s<!-- > term",
            "%s<p title=\"term"})
    void onlyTheTextOfHtmlIsTranslated(String html) {
        TerminologyMatcher matcher = matcher("fr", new Term("term", "x\" onmouseover=\"alert(1)"));

        assertEquals(html.replace("%s", "x\" onmouseover=\"alert(1)"),
                matcher.applyToHtml(html.replace("%s", "term")).text());
    }

    private static TerminologyMatcher matcher(String target, Term... terms) {
        return new TerminologyMatcher(List.of(terms), target);
    }
}
