package io.floci.aws.services.transcribe;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VocabularyTextTest {

    private static final String HEADER = "Phrase\tSoundsLike\tIPA\tDisplayAs\n";

    @ParameterizedTest
    @ValueSource(strings = {
        "Phrase\tSoundsLike\tIPA\tDisplayAs\r\nLos-Angeles\t\t\tLos Angeles\r\nEva-Maria\t\t\t\r\nA.B.C.-s\t\t\tABCs",
        "DisplayAs\tSoundsLike\tIPA\tPhrase\nALL\t\teɪ ɛ l ɛ l\tA.L.L.\n",
        "Phrase,SoundsLike,IPA,DisplayAs\nV.X.-zero-two,,,VX02\n"})
    void theGuidesTablesAreAccepted(String table) {
        assertEquals(Optional.empty(), VocabularyText.refusal(table, true));
        assertEquals(Optional.empty(), VocabularyText.refusal(table, false));
    }

    @ParameterizedTest
    @ValueSource(strings = {"-hello\t\t\t", ".test\t\t\t", "'s\t\t\t", "hello-\t\t\t", "world'\t\t\t",
        "well--known\t\t\t", "can''t\t\t\t", "A..B\t\t\t", "VX02\t\t\t", "\t\t\tempty", "Los Angeles\t\t\t",
        "two\tsounds like\t\t", "short\t\t", "long\t\t\t\t"})
    void aRowThatBreaksARuleIsRefused(String row) {
        String refusal = VocabularyText.refusal(HEADER + "fine\t\t\t\n" + row + "\n", false).orElseThrow();
        assertTrue(refusal.startsWith("Row 2 of the vocabulary file is invalid: "), refusal);
    }

    @Test
    void aListIsOnlyForAVocabularyThatIsNotMedical() {
        assertEquals(Optional.empty(), VocabularyText.refusal("Los-Angeles,CLI\nEva-Maria\n", false));
        assertEquals("The first line of the vocabulary file must name the columns [Phrase, SoundsLike, IPA,"
                        + " DisplayAs].",
                VocabularyText.refusal("Los-Angeles,CLI\nEva-Maria\n", true).orElseThrow());
        assertTrue(VocabularyText.refusal("Phrase\tDisplayAs\nfine\tFine\n", false).isPresent());
        assertTrue(VocabularyText.refusal(HEADER, false).isPresent());
        assertTrue(VocabularyText.refusal("\n \n", false).isPresent());
    }

    @Test
    void aFilterEntryIsOneWord() {
        assertEquals(Optional.empty(), VocabularyText.filterRefusal("curse\n\nSWEAR\n"));
        assertEquals("The entry 'two words' contains a space.",
                VocabularyText.filterRefusal("curse\ntwo words\n").orElseThrow());
        assertTrue(VocabularyText.filterRefusal("a".repeat(257)).isPresent());
        assertTrue(VocabularyText.filterRefusal("\n").isPresent());
        assertEquals("The entry 'curse,,SWEAR' contains a comma.",
                VocabularyText.filterRefusal("fine\ncurse,,SWEAR\n").orElseThrow());
    }

    @Test
    void anEntryIsMeasuredInCharactersNotInCodeUnits() {
        String longest = Character.toString(0x20BB7).repeat(256);
        assertEquals(Optional.empty(), VocabularyText.filterRefusal(longest));
        assertEquals(Optional.empty(), VocabularyText.refusal(HEADER + longest + "\t\t\t\n", true));
        assertTrue(VocabularyText.refusal(HEADER + longest + "a\t\t\t\n", true).isPresent());
    }

    @ParameterizedTest
    @ValueSource(strings = {"Phrase", "Phrase\nCLI\n", "Phrase,CLI\n"})
    void aListCanHaveTheEntryPhrase(String list) {
        assertEquals(Optional.empty(), VocabularyText.refusal(list, false));
    }

    @Test
    void phrasesMakeATable() {
        assertEquals(HEADER + "CLI\t\t\t\nEva-Maria\t\t\t\n", VocabularyText.table(List.of("CLI", "Eva-Maria")));
    }
}
