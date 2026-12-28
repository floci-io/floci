package io.floci.aws.services.s3vectors;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.SignedMarkers;
import io.floci.aws.services.s3vectors.model.TextSearchConfiguration;
import io.floci.aws.services.s3vectors.model.VectorData;
import io.floci.aws.services.s3vectors.model.VectorIndex;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class S3VectorsTextSearchTest {

    private static final VectorQuery.Text FOX = new VectorQuery.Text("body", "fox");

    private final SignedMarkers markers = new SignedMarkers();
    private final VectorIndex index = new VectorIndex("index",
            "arn:aws:s3vectors:us-east-1:000000000000:bucket/b/index/index", "b", 2, "float32", "euclidean");

    @BeforeEach
    void configure() {
        index.setIndexMode("ENHANCED");
        index.setNonFilterableMetadataKeys(List.of("body"));
        index.setTextSearchConfigurations(List.of(new TextSearchConfiguration("body", "en"),
                new TextSearchConfiguration("title", null)));
    }

    @Test
    void ranksByBm25WithTheStatisticsOfTheWholeIndex() {
        put("a", 0, 0, Map.of("body", "fox", "team", "x"));
        put("b", 1, 0, Map.of("body", "a fox and foxes met another animal", "team", "x"));
        put("c", 2, 0, Map.of("body", "dogs only", "team", "x"));
        put("d", 3, 0, Map.of("body", List.of("the fox", 7), "team", "y"));
        put("e", 4, 0, Map.of("body", 12, "team", "x"));

        // Terms: a [fox]; b [fox, fox, met, anoth, anim]; c [dog]; d [fox]. Three of four hold "fox".
        double rarity = Math.log(1 + (4 - 3 + 0.5) / (3 + 0.5));
        double average = 8 / 4.0;
        List<S3VectorsQuery.Match> matches = query(null, List.of(FOX), Map.of("team", "x"), 10, null).matches();
        assertEquals(List.of("a", "b"), keys(matches));
        assertEquals(rarity / (1 + 1.2 * (0.25 + 0.75 / average)), matches.get(0).textScores().get("body"), 1e-9);
        assertEquals(rarity * 2 / (2 + 1.2 * (0.25 + 0.75 * 5 / average)), matches.get(1).textScores().get("body"),
                1e-9);
        assertNull(matches.get(0).distance());
        assertNull(matches.get(0).fused());
    }

    @Test
    void addsUpTheScoresOfTheKeysSearched() {
        put("both", 0, 0, Map.of("body", "red fox", "title", "Fox"));
        put("title", 0, 0, Map.of("body", "red dog", "title", "Fox"));
        put("neither", 0, 0, Map.of("body", "red dog", "title", "Dog"));
        List<S3VectorsQuery.Match> matches =
                query(null, List.of(FOX, new VectorQuery.Text("title", "FOX")), null, 10, null).matches();
        assertEquals(List.of("both", "title"), keys(matches));
        assertEquals(List.of("body", "title"), List.copyOf(matches.get(0).textScores().keySet()));
        assertEquals(List.of("title"), List.copyOf(matches.get(1).textScores().keySet()));
    }

    @Test
    void fusesTheTwoRankingsByRank() {
        put("near", 0, 0, Map.of("body", "dog"));
        put("next", 1, 0, Map.of("body", "fox"));
        put("far", 9, 0, Map.of("body", "fox fox"));
        List<S3VectorsQuery.Match> matches = query(List.of(0f, 0f), List.of(FOX), null, 2, null).matches();
        // By distance: near, next. By text: far, next.
        assertEquals(List.of("next", "far"), keys(matches));
        assertEquals(1.0 / 62 + 1.0 / 62, matches.get(0).fused(), 1e-12);
        assertEquals(1.0 / 61, matches.get(1).fused(), 1e-12);
        assertEquals(1.0, matches.get(0).distance());
        assertNull(matches.get(1).distance());
        assertTrue(matches.get(1).textScores().get("body") > matches.get(0).textScores().get("body"));
    }

    @Test
    void answersAHundredResultsAPageAndGoesOnAfterTheLast() {
        IntStream.range(0, 250).forEach(i -> put("v%03d".formatted(i), i / 2, 0, Map.of("body", "fox")));
        for (List<Float> vector : Arrays.asList(List.of(0f, 0f), null)) {
            List<VectorQuery.Text> texts = vector == null ? List.of(FOX) : List.of();
            List<String> all = new ArrayList<>();
            String token = null;
            List<Integer> sizes = new ArrayList<>();
            do {
                S3VectorsQuery.Page page = query(vector, texts, null, 230, token);
                sizes.add(page.matches().size());
                all.addAll(keys(page.matches()));
                token = page.nextToken();
            } while (token != null);
            assertEquals(List.of(100, 100, 30), sizes);
            assertEquals(IntStream.range(0, 230).mapToObj("v%03d"::formatted).toList(), all);
        }

        String token = query(List.of(0f, 0f), List.of(), null, 230, null).nextToken();
        assertNotNull(token);
        index.getVectors().remove("v099");
        assertEquals("v100",
                query(List.of(0f, 0f), List.of(), null, 230, token).matches().getFirst().vector().getKey());
        assertInvalid(() -> query(List.of(0f, 0f), List.of(), null, 231, token));
        assertInvalid(() -> query(List.of(0f, 1f), List.of(), null, 230, token));
        assertInvalid(() -> query(List.of(0f, 0f), List.of(), null, 230, "not a token"));
        assertNull(query(List.of(0f, 0f), List.of(), null, 100, null).nextToken());
    }

    @Test
    void goesOnWithTheResultsAsGoodAsTheLastOneAfterThatIsDeleted() {
        IntStream.range(0, 150).forEach(i -> put("v%03d".formatted(i), 1, 0, Map.of()));
        String token = query(List.of(0f, 0f), List.of(), null, 150, null).nextToken();
        index.getVectors().remove("v099");
        assertEquals(IntStream.range(100, 150).mapToObj("v%03d"::formatted).toList(),
                keys(query(List.of(0f, 0f), List.of(), null, 150, token).matches()));
    }

    @Test
    void refusesATokenItDidNotIssue() {
        IntStream.range(0, 150).forEach(i -> put("v%03d".formatted(i), i, 0, Map.of()));
        String token = Base64Url.decode(query(List.of(0f, 0f), List.of(), null, 120, null).nextToken());
        String changed = Base64Url.encode("500" + token.substring(token.indexOf(':')));
        assertInvalid(() -> query(List.of(0f, 0f), List.of(), null, 120, changed));
    }

    @Test
    void refusesAQueryItCannotRun() {
        assertInvalid(() -> query(null, List.of(), null, 1, null));
        assertInvalid(() -> query(null, List.of(new VectorQuery.Text("other", "fox")), null, 1, null));
        assertInvalid(() -> query(null, List.of(FOX, FOX), null, 1, null));
        assertInvalid(() -> query(null, List.of(FOX), Map.of("body", "fox"), 1, null));
        assertInvalid(() -> query(null, List.of(FOX), null, 10_001, null));
        assertEquals(List.of(), query(null, List.of(new VectorQuery.Text("body", "the")), null, 1, null).matches());
        index.setIndexMode("CLASSIC");
        assertInvalid(() -> query(null, List.of(FOX), null, 1, null));
    }

    private void put(String key, float x, float y, Map<String, Object> metadata) {
        index.getVectors().put(key, new VectorData(key, List.of(x, y), metadata));
    }

    private S3VectorsQuery.Page query(List<Float> vector, List<VectorQuery.Text> texts, Object filter, int topK,
                                      String token) {
        return S3VectorsQuery.run(index, new VectorQuery(vector, texts, filter, topK, null), token, markers);
    }

    private static List<String> keys(List<S3VectorsQuery.Match> matches) {
        return matches.stream().map(match -> match.vector().getKey()).toList();
    }

    private static void assertInvalid(Executable call) {
        assertEquals("ValidationException", assertThrows(AwsException.class, call).getErrorCode());
    }
}
