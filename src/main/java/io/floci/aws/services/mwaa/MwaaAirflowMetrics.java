package io.floci.aws.services.mwaa;

import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import io.floci.aws.services.mwaa.model.Environment;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Airflow's own metrics as Amazon MWAA names them in CloudWatch: the user guide's "Apache Airflow environment metrics
 * in CloudWatch" tables, by the names the Airflow versions Amazon MWAA offers send them under. A metric the guide
 * does not list is not published.
 */
final class MwaaAirflowMetrics {

    static final String NAMESPACE = "AmazonMWAA";
    private static final String RESOURCE = "/mwaa/airflow-metrics.tsv";
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{([a-z_]+)}");
    /**
     * The placeholders whose names can hold dots, as a task in a task group and a file name do. A DAG's can too, but
     * where its task follows nothing tells them apart, and the DAG ends at the first dot.
     */
    private static final List<String> DOTTED = List.of("task_id", "dag_filename", "pool_name", "hostname");
    private static final List<Rule> RULES = load();

    /** One row of the table: what an Airflow metric's name looks like, and what it is in CloudWatch. */
    private record Rule(Pattern pattern, List<String> placeholders, String metric, String unit,
                        Map<String, String> dimensions) {
    }

    private MwaaAirflowMetrics() {
    }

    /** The datum of an Airflow metric of {@code environment}, or empty for one Amazon MWAA does not publish. */
    static Optional<MetricDatum> datum(MwaaStatsdCollector.Sample sample, Environment environment) {
        for (Rule rule : RULES) {
            Matcher matcher = rule.pattern().matcher(sample.name());
            if (matcher.matches()) {
                // Airflow 2 sends every timer in milliseconds, and Airflow 3 the ones the guide has in seconds as such.
                boolean inMilliseconds = sample.kind() == MwaaStatsdCollector.Kind.TIMER
                        && "Seconds".equals(rule.unit())
                        && !MwaaEnvironmentManager.isAirflow3(environment.getAirflowVersion());
                return Optional.of(datum(inMilliseconds ? sample.dividedBy(1000) : sample, environment.getName(), rule,
                        matcher));
            }
        }
        return Optional.empty();
    }

    private static MetricDatum datum(MwaaStatsdCollector.Sample sample, String environment, Rule rule,
                                     Matcher matcher) {
        List<Dimension> dimensions = new ArrayList<>();
        for (Map.Entry<String, String> dimension : rule.dimensions().entrySet()) {
            String value = dimension.getValue();
            for (String placeholder : rule.placeholders()) {
                value = value.equals("{" + placeholder + "}") ? matcher.group(group(placeholder)) : value;
            }
            dimensions.add(new Dimension(dimension.getKey(), value));
        }
        dimensions.add(new Dimension("Environment", environment));
        MetricDatum datum = MetricDatum.of(rule.metric(), rule.unit(), sample.sum(), dimensions, sample.minute());
        if (sample.kind() != MwaaStatsdCollector.Kind.COUNTER) {
            datum.setSampleCount(sample.count());
            datum.setSum(sample.sum());
            datum.setMinimum(sample.min());
            datum.setMaximum(sample.max());
            datum.setValue(sample.sum() / sample.count());
        }
        return datum;
    }

    /**
     * Whether the environment's options let the metric through: {@code metrics_allow_list}, or without one
     * {@code metrics_block_list}, each the prefixes of names, and before Airflow 2.6 under their older names.
     */
    static boolean allowed(String name, Map<String, String> options) {
        if (options == null) {
            return true;
        }
        if ("false".equalsIgnoreCase(options.getOrDefault("metrics.statsd_on", "true").strip())) {
            return false;
        }
        List<String> allow = prefixes(options, "allow");
        return allow.isEmpty() ? prefixes(options, "block").stream().noneMatch(name::startsWith)
                : allow.stream().anyMatch(name::startsWith);
    }

    private static List<String> prefixes(Map<String, String> options, String list) {
        String value = options.getOrDefault("metrics.metrics_" + list + "_list",
                options.getOrDefault("metrics.statsd_" + list + "_list", ""));
        return Arrays.stream(value.split(",")).map(String::strip).filter(prefix -> !prefix.isEmpty()).toList();
    }

    private static List<Rule> load() {
        try (InputStream in = MwaaAirflowMetrics.class.getResourceAsStream(RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException("Missing resource " + RESOURCE);
            }
            BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            return reader.lines().filter(line -> !line.isBlank() && !line.startsWith("#"))
                    .map(line -> rule(line.split("\t"))).toList();
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read " + RESOURCE, e);
        }
    }

    private static Rule rule(String[] columns) {
        List<String> placeholders = new ArrayList<>();
        StringBuilder pattern = new StringBuilder();
        Matcher matcher = PLACEHOLDER.matcher(columns[0]);
        int end = 0;
        boolean dagOnly = !columns[0].contains("{task_id}");
        while (matcher.find()) {
            String placeholder = matcher.group(1);
            placeholders.add(placeholder);
            pattern.append(Pattern.quote(columns[0].substring(end, matcher.start())))
                    .append("(?<").append(group(placeholder)).append('>')
                    .append(DOTTED.contains(placeholder) || placeholder.equals("dag_id") && dagOnly ? ".+" : "[^.]+")
                    .append(')');
            end = matcher.end();
        }
        pattern.append(Pattern.quote(columns[0].substring(end)));
        Map<String, String> dimensions = new LinkedHashMap<>();
        for (String dimension : columns[3].split("; ")) {
            int equals = dimension.indexOf('=');
            dimensions.put(dimension.substring(0, equals), dimension.substring(equals + 1));
        }
        return new Rule(Pattern.compile(pattern.toString()), placeholders, columns[1], columns[2], dimensions);
    }

    /** A named group's name takes letters and digits only. */
    private static String group(String placeholder) {
        return placeholder.replace("_", "");
    }
}
