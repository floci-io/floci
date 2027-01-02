package io.floci.aws.services.translate;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.translate.Glossary.Term;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** What a terminology file gives in each format, and what is refused or left out of it. */
class GlossaryTest {

    private static final String TMX = """
            <?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE tmx SYSTEM "tmx14.dtd">
            <tmx version="1.4"><header srclang="en"/><body>
              <tu><tuv xml:lang="fr"><seg>Amazon &amp; <ph>Famille</ph></seg></tuv>
                  <tuv xml:lang="en"><seg>Amazon &amp; Family</seg></tuv></tu>
            </body></tmx>""";

    @Test
    void theFirstColumnIsTheSourceUnlessTheFileWorksBothWays() {
        String csv = "\uFEFFen,fr,es\r\n\"Family, home\",Famille,\nPhotos,Photos FR,Fotos\n";

        Glossary glossary = parse("CSV", csv, false);

        assertEquals(List.of("en", "fr", "es"), glossary.languages());
        assertEquals(List.of(new Term("Family, home", "Famille"), new Term("Photos", "Photos FR")),
                glossary.terms("en", "fr", false));
        assertEquals(List.of(new Term("Photos", "Fotos")), glossary.terms("en", "es", false));
        assertEquals(List.of(), glossary.terms("fr", "en", false));
        assertEquals(List.of(), glossary.terms("en", "de", false));
        assertEquals(List.of(new Term("Photos FR", "Fotos")), glossary.terms("fr", "es", true));
    }

    @Test
    void aTmxFileNamesItsSourceLanguage() {
        Glossary glossary = parse("TMX", TMX, false);

        assertEquals(List.of("en", "fr"), glossary.languages());
        assertEquals(List.of(new Term("Amazon & Family", "Amazon & Famille")), glossary.terms("en", "fr", false));
    }

    @ParameterizedTest
    @ValueSource(strings = {"CSV", "TSV", "TMX"})
    void aFileWrittenInAnotherFormatHoldsTheSameTerms(String format) {
        Glossary glossary = parse("CSV", "en,fr,es\n\"a \"\"b\"\", c\",d,\n<x> & y,z,w\n", false);

        assertEquals(glossary, Glossary.parse(format, glossary.write(format), false));
    }

    @Test
    void aTermThatCannotBeUsedIsSkipped() {
        String longest = "x".repeat(200);

        Glossary glossary = parse("CSV", "en,fr\n,vide\nempty,\n" + longest + "y,long\n" + longest + ",kept\n", false);

        assertEquals(List.of(new Term(longest, "kept")), glossary.terms("en", "fr", false));
        assertEquals(3, glossary.skipped());
        assertEquals(1, parse("CSV", "en,fr,es\n,un,uno\n", true).rows().size());
        assertEquals(0, parse("CSV", "en,fr,es\n,un,uno\n", false).rows().size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "en\nhello\n", "en,en\na,b\n", "en,f\na,b\n", "en,french\na,b\n"})
    void aHeaderWithoutTwoLanguagesIsRefused(String csv) {
        assertRefused("InvalidParameterValueException", "CSV", csv.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void brokenAndOversizedFilesAreRefused() {
        assertRefused("InvalidParameterValueException", "TMX", "<tmx><body>".getBytes(StandardCharsets.UTF_8));
        assertRefused("InvalidParameterValueException", "CSV", new byte[] {(byte) 0xC3, 0x28});
        String languages = IntStream.range(0, 32).mapToObj(index -> "l" + (char) ('a' + index / 26) + (char) ('a'
                + index % 26)).collect(Collectors.joining(","));
        assertRefused("LimitExceededException", "CSV", (languages + "\n").getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void aQuotedFieldThatIsNotClosedIsRefused() {
        for (String format : List.of("CSV", "TSV")) {
            String separator = "CSV".equals(format) ? "," : "\t";
            assertRefused("InvalidParameterValueException", format,
                    ("en" + separator + "fr\n\"a" + separator + "b\nc" + separator + "d")
                            .getBytes(StandardCharsets.UTF_8));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "<not-tmx><header srclang='en'/><body>%s</body></not-tmx>",
            "<tmx><body>%s</body></tmx>",
            "<tmx><header srclang='en'/>%s</tmx>",
            "<tmx><header srclang='en'/><body><group>%s</group></body></tmx>"})
    void aFileThatIsNotBuiltAsTmxIsRefused(String file) {
        String unit = "<tu><tuv xml:lang='en'><seg>a</seg></tuv><tuv xml:lang='fr'><seg>b</seg></tuv></tu>";
        assertRefused("InvalidParameterValueException", "TMX",
                file.replace("%s", unit).getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void aCharacterXmlCannotHoldIsReplacedInTmx() {
        Glossary glossary = parse("CSV", "en,fr\na\u0001b,c\n", false);

        assertEquals(List.of(new Term("a\uFFFDb", "c")),
                Glossary.parse("TMX", glossary.write("TMX"), false).terms("en", "fr", false));
        assertEquals(glossary, Glossary.parse("TSV", glossary.write("TSV"), false));
    }

    private static Glossary parse(String format, String file, boolean multiDirectional) {
        return Glossary.parse(format, file.getBytes(StandardCharsets.UTF_8), multiDirectional);
    }

    private static void assertRefused(String code, String format, byte[] file) {
        assertEquals(code, assertThrows(AwsException.class, () -> Glossary.parse(format, file, false)).getErrorCode());
    }
}
