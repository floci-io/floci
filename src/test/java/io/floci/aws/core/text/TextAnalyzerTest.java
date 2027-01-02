package io.floci.aws.core.text;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class TextAnalyzerTest {

    /** Words of the vocabulary the Snowball project publishes for each language, with the stem it gives each. */
    @ParameterizedTest
    @ValueSource(strings = {"dutch", "english", "french", "german", "italian", "portuguese", "spanish"})
    void stemsTheWordsOfTheLanguagesPublishedVocabulary(String language) throws IOException {
        SnowballProgram program = SnowballProgram.parse(resource("/text/snowball/" + language + ".sbl"));
        List<String> wrong = resource("/text/snowball/" + language + ".tsv").lines().map(line -> line.split("\t", -1))
                .filter(line -> !program.stem(line[0]).equals(line[1]))
                .map(line -> line[0] + " is " + program.stem(line[0]) + ", not " + line[1]).toList();
        assertEquals(List.of(), wrong);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            STANDARD | The quick (brown) FOX jumped! | the quick brown fox jumped
            STANDARD | can't stop 3.14 1,000 E1234 a_b x.y | can't stop 3.14 1,000 e1234 a_b x.y
            STANDARD | Straße, naïve; über-cool | straße naïve über cool
            ENGLISH | The runners were running to the stores | runner run store
            FRENCH | L’avion des étudiants | avion étudi
            SPANISH | Las bibliotecas de la ciudad | bibliotec ciud
            PORTUGUESE | As bibliotecas da cidade | bibliotec cidad
            ITALIAN | L'albero dei giardini | alber giardin
            GERMAN | Die Häuser und die Straßen | haus strass
            DUTCH | De huizen en de straten | huis straat
            CHINESE_JAPANESE_KOREAN | 東京都の天気 AWS | 東京 京都 都の の天 天気 aws
            CHINESE_JAPANESE_KOREAN | 한국어 ＡＢＣ 水 | 한국 국어 abc 水
            """)
    void breaksTextIntoTerms(TextAnalyzer analyzer, String text, String terms) {
        assertEquals(List.of(terms.split(" ")), analyzer.terms(text, new HashMap<>()));
    }

    @Test
    void leavesOutAWordOfMoreThan255Bytes() {
        assertEquals(List.of("a".repeat(255), "end"),
                TextAnalyzer.STANDARD.terms("a".repeat(255) + " " + "b".repeat(256) + " "
                        + "é".repeat(128) + " end", new HashMap<>()));
        assertEquals(List.of(), TextAnalyzer.ENGLISH.terms(" ... ", new HashMap<>()));
    }

    private static String resource(String name) throws IOException {
        try (InputStream in = TextAnalyzerTest.class.getResourceAsStream(name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
