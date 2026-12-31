package io.floci.aws.services.s3vectors;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.text.TextAnalyzer;
import io.floci.aws.services.s3vectors.model.TextSearchConfiguration;
import io.floci.aws.services.s3vectors.model.VectorData;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Full-text search over the metadata of an index's vectors: BM25 for each searched key, the scores of a vector's keys
 * added up, and Reciprocal Rank Fusion of that ranking with the one by vector distance. AWS names both algorithms and
 * none of their parameters, so these are the ones they are usually run with: k1 1.2 and b 0.75, as in Apache Lucene,
 * whose form of the formula this is too, and the constant 60 of the paper that introduced the fusion.
 */
final class S3VectorsTextSearch {

    private static final double K1 = 1.2;
    private static final double B = 0.75;
    private static final int FUSION_CONSTANT = 60;
    private static final int MAX_CONFIGURATIONS = 10;
    private static final int MAX_KEY_LENGTH = 63;

    /** A vector's text under one key: how many terms it has, and how often it has each one searched for. */
    private record Field(int length, Map<String, Integer> occurrences) {
    }

    private S3VectorsTextSearch() {
    }

    private static TextAnalyzer analyzer(String language) {
        return switch (language) {
            case null -> TextAnalyzer.STANDARD;
            case "en" -> TextAnalyzer.ENGLISH;
            case "fr" -> TextAnalyzer.FRENCH;
            case "es" -> TextAnalyzer.SPANISH;
            case "pt" -> TextAnalyzer.PORTUGUESE;
            case "it" -> TextAnalyzer.ITALIAN;
            case "de" -> TextAnalyzer.GERMAN;
            case "nl" -> TextAnalyzer.DUTCH;
            case "zh", "ja", "ko" -> TextAnalyzer.CHINESE_JAPANESE_KOREAN;
            default -> throw invalid("Unsupported language: " + language);
        };
    }

    /** Refuses more configurations than an index can have, two for one key, and a key or language it can't have. */
    static void checkConfigurations(List<TextSearchConfiguration> configurations) {
        if (configurations.size() > MAX_CONFIGURATIONS) {
            throw invalid("An index can have at most " + MAX_CONFIGURATIONS + " full-text searchable metadata keys");
        }
        for (TextSearchConfiguration configuration : configurations) {
            String key = configuration.metadataKey();
            if (key == null || key.isEmpty() || key.length() > MAX_KEY_LENGTH) {
                throw invalid("A full-text searchable metadata key must have 1 to " + MAX_KEY_LENGTH + " characters");
            }
            analyzer(configuration.language());
        }
        requireDistinct(configurations, TextSearchConfiguration::metadataKey);
    }

    /** Refuses two of {@code items} for one metadata key. */
    static <T> void requireDistinct(List<T> items, Function<T, String> keyOf) {
        if (items.stream().map(keyOf).distinct().count() != items.size()) {
            throw invalid("Each metadata key can be given only once");
        }
    }

    /**
     * The BM25 score of each of {@code candidates} for each key it matches in {@code queries}, by the vector's key; a
     * vector that matches none is left out. How rare a term is and how long a text usually is are taken from every
     * vector of the index, {@code all}, whatever filter chose the candidates.
     */
    static Map<String, Map<String, Double>> scores(Collection<VectorData> all, Set<String> candidates,
                                                   List<VectorQuery.Text> queries,
                                                   List<TextSearchConfiguration> configurations) {
        requireDistinct(queries, VectorQuery.Text::metadataKey);
        Map<String, TextSearchConfiguration> searchable = configurations.stream()
                .collect(Collectors.toMap(TextSearchConfiguration::metadataKey, Function.identity()));
        Map<String, Map<String, Double>> scores = new HashMap<>();
        for (VectorQuery.Text query : queries) {
            TextSearchConfiguration configuration = searchable.get(query.metadataKey());
            if (configuration == null) {
                throw invalid("The metadata key " + query.metadataKey() + " is not full-text searchable");
            }
            scoresOf(all, query, analyzer(configuration.language())).forEach((vector, score) -> {
                if (candidates.contains(vector)) {
                    scores.computeIfAbsent(vector, ignored -> new LinkedHashMap<>()).put(query.metadataKey(), score);
                }
            });
        }
        return scores;
    }

    private static Map<String, Double> scoresOf(Collection<VectorData> all, VectorQuery.Text query,
                                                TextAnalyzer analyzer) {
        Map<String, String> stems = new HashMap<>();
        Map<String, Integer> searched = new HashMap<>();
        analyzer.terms(query.text(), stems).forEach(term -> searched.merge(term, 1, Integer::sum));
        Map<String, Field> fields = new HashMap<>();
        Map<String, Integer> found = new HashMap<>();
        long length = 0;
        for (VectorData vector : all) {
            Field field = field(vector, query.metadataKey(), analyzer, stems, searched.keySet());
            if (field.length() > 0) {
                fields.put(vector.getKey(), field);
                length += field.length();
                field.occurrences().keySet().forEach(term -> found.merge(term, 1, Integer::sum));
            }
        }
        double average = fields.isEmpty() ? 0 : (double) length / fields.size();
        Map<String, Double> scores = new HashMap<>();
        fields.forEach((vector, field) -> {
            double score = 0;
            for (Map.Entry<String, Integer> term : field.occurrences().entrySet()) {
                int holding = found.get(term.getKey());
                double rarity = Math.log(1 + (fields.size() - holding + 0.5) / (holding + 0.5));
                double often = term.getValue();
                score += searched.get(term.getKey()) * rarity * often
                        / (often + K1 * (1 - B + B * field.length() / average));
            }
            if (score > 0) {
                scores.put(vector, score);
            }
        });
        return scores;
    }

    private static Field field(VectorData vector, String metadataKey, TextAnalyzer analyzer, Map<String, String> stems,
                               Set<String> searched) {
        int length = 0;
        Map<String, Integer> occurrences = new HashMap<>();
        Object value = vector.getMetadata() == null ? null : vector.getMetadata().get(metadataKey);
        for (String text : texts(value)) {
            for (String term : analyzer.terms(text, stems)) {
                length++;
                if (searched.contains(term)) {
                    occurrences.merge(term, 1, Integer::sum);
                }
            }
        }
        return new Field(length, occurrences);
    }

    /** The strings of a metadata value, itself or its list's; any other value is not searched. */
    private static List<String> texts(Object value) {
        List<String> texts = new ArrayList<>();
        for (Object each : value instanceof List<?> values ? values : value == null ? List.of() : List.of(value)) {
            if (each instanceof String text) {
                texts.add(text);
            }
        }
        return texts;
    }

    /** What a result at {@code rank} of a ranking, the first being 0, adds to its fused score. */
    static double fusionShare(int rank) {
        return 1.0 / (FUSION_CONSTANT + rank + 1);
    }

    private static AwsException invalid(String message) {
        return new AwsException("ValidationException", message, 400);
    }
}
