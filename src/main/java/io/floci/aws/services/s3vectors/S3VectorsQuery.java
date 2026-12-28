package io.floci.aws.services.s3vectors;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.SignedMarkers;
import io.floci.aws.services.s3vectors.model.VectorData;
import io.floci.aws.services.s3vectors.model.VectorIndex;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Runs a {@link VectorQuery} on an index: ranks the vectors its filter keeps by distance, by full-text relevance or by
 * both, and answers a page of the best {@code topK}.
 */
final class S3VectorsQuery {

    private static final int MAX_TOP_K = 10_000;
    private static final int PAGE_SIZE = 100;
    /** What the results are ordered by, those as good as each other by their keys. */
    private static final Comparator<Match> BEST_FIRST =
            Comparator.comparingDouble(Match::order).thenComparing(match -> match.vector().getKey());

    /**
     * A vector a query answers.
     *
     * @param distance how far it is from the query vector, null when the vector search did not find it
     * @param fused its Reciprocal Rank Fusion score, null unless the query is by vector and by text
     * @param textScores its BM25 score for each metadata key it matches
     */
    record Match(VectorData vector, Double distance, Double fused, Map<String, Double> textScores) {

        private double textScore() {
            return textScores.values().stream().mapToDouble(Double::doubleValue).sum();
        }

        /** What the results are in the ascending order of: the distance, or the score they are ranked by, negated. */
        private double order() {
            return fused != null ? -fused : distance != null ? distance : -textScore();
        }
    }

    /** One page of a query's results, and the token of the next when there is one. */
    record Page(List<Match> matches, String nextToken) {
    }

    /** Where a page ended: how many results were answered so far, and the order and the key of the last. */
    private record Position(int answered, double order, String key) {
    }

    private S3VectorsQuery() {
    }

    static Page run(VectorIndex index, VectorQuery query, String nextToken, SignedMarkers markers) {
        String mode = query.mode() == null ? index.getIndexMode() : query.mode();
        boolean enhancedIndex = S3VectorsService.ENHANCED.equals(index.getIndexMode());
        if (S3VectorsService.CLASSIC.equals(mode) && enhancedIndex) {
            throw invalid("The CLASSIC query mode can't be used on an ENHANCED index");
        }
        if (query.vector() == null && query.texts().isEmpty()) {
            throw invalid("Must specify queryVector, queryTexts, or both");
        }
        if (query.vector() != null && query.vector().size() != index.getDimension()) {
            throw invalid("Query vector dimension " + query.vector().size() + " does not match index dimension "
                    + index.getDimension());
        }
        if (!query.texts().isEmpty()) {
            S3VectorsService.requireTextSearchMode(index);
        }
        if (query.topK() > MAX_TOP_K) {
            throw invalid("topK must be at most " + MAX_TOP_K);
        }
        S3VectorsMetadataFilter filter = S3VectorsMetadataFilter.compile(query.filter(),
                S3VectorsService.ENHANCED.equals(mode));
        validateFilterKeys(query.filter(), index.getNonFilterableMetadataKeys());
        String request = requestDigest(index, query, mode);
        Position after = nextToken == null || nextToken.isEmpty() ? null : position(nextToken, request, markers);
        List<VectorData> all = List.copyOf(index.getVectors().values());
        return page(ranked(index, query, all, all.stream().filter(v -> filter.matches(v.getMetadata())).toList()),
                query.topK(), after, request, markers);
    }

    /** At most {@code topK} of {@code candidates}, the best first and those as good in the order of their keys. */
    private static List<Match> ranked(VectorIndex index, VectorQuery query, List<VectorData> all,
                                      List<VectorData> candidates) {
        List<Match> byDistance = query.vector() == null ? List.of() : best(candidates.stream()
                .map(v -> new Match(v, distance(index, query.vector(), v.getData()), null, Map.of())), query.topK());
        if (query.texts().isEmpty()) {
            return byDistance;
        }
        Map<String, VectorData> byKey = candidates.stream().collect(Collectors.toMap(VectorData::getKey, v -> v));
        Map<String, Map<String, Double>> scores = S3VectorsTextSearch.scores(all, byKey.keySet(), query.texts(),
                index.getTextSearchConfigurations());
        List<Match> byText = best(scores.entrySet().stream()
                .map(e -> new Match(byKey.get(e.getKey()), null, null, e.getValue())), query.topK());
        return query.vector() == null ? byText : fused(byDistance, byText, scores, query.topK());
    }

    private static List<Match> fused(List<Match> byDistance, List<Match> byText,
                                     Map<String, Map<String, Double>> scores, int topK) {
        Map<String, Double> fused = new HashMap<>();
        for (List<Match> ranking : List.of(byDistance, byText)) {
            for (int rank = 0; rank < ranking.size(); rank++) {
                fused.merge(ranking.get(rank).vector().getKey(), S3VectorsTextSearch.fusionShare(rank), Double::sum);
            }
        }
        List<Match> matches = new ArrayList<>();
        Set<String> near = new HashSet<>();
        for (Match match : byDistance) {
            String key = match.vector().getKey();
            near.add(key);
            matches.add(new Match(match.vector(), match.distance(), fused.get(key),
                    scores.getOrDefault(key, Map.of())));
        }
        byText.stream().filter(match -> !near.contains(match.vector().getKey())).forEach(match -> matches.add(
                new Match(match.vector(), null, fused.get(match.vector().getKey()), match.textScores())));
        return best(matches.stream(), topK);
    }

    private static List<Match> best(Stream<Match> matches, int topK) {
        return matches.sorted(BEST_FIRST).limit(topK).toList();
    }

    private static Page page(List<Match> ranked, int topK, Position after, String request,
                             SignedMarkers markers) {
        int from = after == null ? 0 : resume(ranked, after);
        int answered = after == null ? 0 : after.answered();
        int to = Math.min(ranked.size(), from + Math.min(PAGE_SIZE, topK - answered));
        List<Match> page = ranked.subList(from, to);
        answered += page.size();
        return new Page(page, to < ranked.size() && answered < topK
                ? markers.issue(request, answered + ":" + Double.doubleToLongBits(page.getLast().order()) + ":"
                        + page.getLast().vector().getKey()) : null);
    }

    /** Where the results after {@code after} start: after its vector, or its place in the order when that is gone. */
    private static int resume(List<Match> ranked, Position after) {
        for (int i = 0; i < ranked.size(); i++) {
            if (ranked.get(i).vector().getKey().equals(after.key())) {
                return i + 1;
            }
        }
        return (int) ranked.stream().takeWhile(match -> match.order() < after.order()
                || match.order() == after.order() && match.vector().getKey().compareTo(after.key()) < 0).count();
    }

    /** What a token goes on with, so one given with another query is refused. */
    private static String requestDigest(VectorIndex index, VectorQuery query, String mode) {
        List<Object> texts = query.texts().stream().<Object>map(t -> List.of(t.metadataKey(), t.text())).toList();
        return Digests.sha256Hex(JacksonConfig.jsonMapper().writeValueAsBytes(
                Arrays.asList(index.getIndexArn(), query.vector(), texts, query.filter(), mode, query.topK())));
    }

    private static Position position(String token, String request, SignedMarkers markers) {
        String cursor = markers.cursorOf(request, token);
        if (cursor == null) {
            throw invalid("Invalid nextToken");
        }
        String[] parts = cursor.split(":", 3);
        return new Position(Integer.parseInt(parts[0]), Double.longBitsToDouble(Long.parseLong(parts[1])), parts[2]);
    }

    private static void validateFilterKeys(Object filter, List<String> nonFilterableKeys) {
        if (!(filter instanceof Map<?, ?> clauses)) {
            return;
        }
        for (Map.Entry<?, ?> clause : clauses.entrySet()) {
            if ("$and".equals(clause.getKey()) || "$or".equals(clause.getKey())) {
                if (clause.getValue() instanceof List<?> children) {
                    children.forEach(child -> validateFilterKeys(child, nonFilterableKeys));
                }
            } else if (nonFilterableKeys.contains(clause.getKey())) {
                throw invalid("Cannot filter on non-filterable metadata key: " + clause.getKey());
            }
        }
    }

    private static double distance(VectorIndex index, List<Float> query, List<Float> vector) {
        return "euclidean".equalsIgnoreCase(index.getDistanceMetric()) ? euclideanDistance(query, vector)
                : cosineDistance(query, vector);
    }

    private static double cosineDistance(List<Float> v1, List<Float> v2) {
        return 1.0 - Math.max(-1.0, Math.min(1.0, cosineSimilarity(v1, v2)));
    }

    private static double cosineSimilarity(List<Float> v1, List<Float> v2) {
        if (v2 == null || v1.size() != v2.size()) {
            return 0.0;
        }
        double dotProduct = 0.0;
        double normA = 0.0;
        double normB = 0.0;
        for (int i = 0; i < v1.size(); i++) {
            float a = v1.get(i);
            float b = v2.get(i);
            dotProduct += a * b;
            normA += a * a;
            normB += b * b;
        }
        return normA == 0.0 || normB == 0.0 ? 0.0 : dotProduct / (Math.sqrt(normA) * Math.sqrt(normB));
    }

    private static double euclideanDistance(List<Float> v1, List<Float> v2) {
        if (v2 == null || v1.size() != v2.size()) {
            return Double.MAX_VALUE;
        }
        double sum = 0.0;
        for (int i = 0; i < v1.size(); i++) {
            double diff = v1.get(i) - v2.get(i);
            sum += diff * diff;
        }
        return Math.sqrt(sum);
    }

    private static AwsException invalid(String message) {
        return new AwsException("ValidationException", message, 400);
    }
}
