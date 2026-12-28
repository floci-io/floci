package io.floci.aws.core.text;

import io.floci.aws.core.common.VendoredResources;

import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Breaks text into the terms a full-text search matches. {@link #STANDARD} splits it at Unicode word boundaries and
 * lowercases it. A European language's analyzer then removes the language's stopwords and stems what is left, both with
 * what the Snowball project publishes for the language ({@code tools/aws/fetch_snowball_stemmers.py}). The analyzer of
 * Chinese, Japanese and Korean, which seldom put a space between words, takes each two neighboring characters as a
 * term.
 */
public enum TextAnalyzer {
    STANDARD(null, false),
    ENGLISH("english", false),
    FRENCH("french", true),
    SPANISH("spanish", false),
    PORTUGUESE("portuguese", false),
    ITALIAN("italian", true),
    GERMAN("german", false),
    DUTCH("dutch", false),
    CHINESE_JAPANESE_KOREAN(null, false);

    /** A word of more bytes than this in UTF-8 is no term. */
    private static final int MAX_WORD_BYTES = 255;
    private static final String SNOWBALL = "text/snowball/";
    private static final Pattern EAST_ASIAN =
            Pattern.compile("[\\p{IsHan}\\p{IsHiragana}\\p{IsKatakana}\\p{IsHangul}\u30FC]+");

    /** A language's stopwords and its stemming algorithm. */
    private record Snowball(Set<String> stopwords, SnowballProgram program) {
    }

    private final String language;
    /** Whether the language joins a short word to the next with an apostrophe, as in {@code l'avion}. */
    private final boolean elides;
    private volatile Snowball snowball;

    TextAnalyzer(String language, boolean elides) {
        this.language = language;
        this.elides = elides;
    }

    /**
     * The terms of {@code text} in its order. {@code stems} keeps what each word became, so that a caller analyzing
     * many texts passes one map and stems each word once.
     */
    public List<String> terms(String text, Map<String, String> stems) {
        List<String> terms = new ArrayList<>();
        if (this == CHINESE_JAPANESE_KOREAN) {
            addEastAsianTerms(Normalizer.normalize(text, Normalizer.Form.NFKC), terms);
            return terms;
        }
        for (String word : words(text)) {
            if (language == null) {
                terms.add(word);
                continue;
            }
            String plain = word.replace('\u2019', '\'');
            for (String part : elides ? plain.split("'") : new String[]{plain}) {
                String stem = stems.computeIfAbsent(part, this::stem);
                if (!stem.isEmpty()) {
                    terms.add(stem);
                }
            }
        }
        return terms;
    }

    private static List<String> words(String text) {
        String lower = Normalizer.normalize(text, Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
        return UnicodeWords.of(lower).stream()
                .filter(word -> word.length() * 3 <= MAX_WORD_BYTES
                        || word.getBytes(StandardCharsets.UTF_8).length <= MAX_WORD_BYTES)
                .toList();
    }

    /** The stem of {@code word}, empty for a stopword. */
    private String stem(String word) {
        Snowball loaded = snowball();
        return loaded.stopwords().contains(word) ? "" : loaded.program().stem(word);
    }

    private Snowball snowball() {
        Snowball loaded = snowball;
        if (loaded == null) {
            // Two threads may read it at once, to the same result.
            loaded = new Snowball(stopwords(read(language + "-stopwords.txt")),
                    SnowballProgram.parse(read(language + ".sbl")));
            snowball = loaded;
        }
        return loaded;
    }

    private static String read(String file) {
        return VendoredResources.read(SNOWBALL + file, "Snowball",
                in -> new String(in.readAllBytes(), StandardCharsets.UTF_8));
    }

    /** The words of a stopword list, one a line, a vertical bar beginning a comment. */
    private static Set<String> stopwords(String list) {
        return list.lines().map(line -> line.replaceFirst("\\|.*", "").strip()).filter(word -> !word.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
    }

    private static void addEastAsianTerms(String text, List<String> terms) {
        Matcher run = EAST_ASIAN.matcher(text);
        int between = 0;
        while (run.find()) {
            terms.addAll(words(text.substring(between, run.start())));
            between = run.end();
            int[] characters = run.group().codePoints().toArray();
            if (characters.length == 1) {
                terms.add(run.group());
            }
            for (int i = 0; i + 1 < characters.length; i++) {
                terms.add(new String(characters, i, 2));
            }
        }
        terms.addAll(words(text.substring(between)));
    }
}
