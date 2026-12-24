package io.floci.aws.services.aps;

import io.floci.aws.core.common.JacksonConfig;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;
import org.yaml.snakeyaml.nodes.Tag;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/**
 * A scraper's managed exporter, the one member of its {@code exporters}: AWS runs it for the scraper, and the scrape
 * configuration's job of its {@link Kind#job() name} scrapes it, as the user guide's "Collect Amazon MSK
 * consumer-group metrics" and "Set up managed Prometheus collectors for Amazon OpenSearch Service" describe. Floci runs
 * it in the collector's network namespace, where that job finds it at its {@link Kind#target() target}.
 *
 * @param kind          which exporter it is
 * @param configuration its member of {@code ExporterConfiguration} as the scraper stores it
 */
record ManagedExporter(Kind kind, JsonNode configuration) {

    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    /**
     * The prefix Prometheus gives a scraped label whose name the job's target labels hold, by default: "If honor_labels
     * is set to "false", label conflicts are resolved by renaming conflicting labels in the scraped data to
     * {@code "exported_<original-label>"}" (Prometheus configuration, {@code scrape_config}).
     */
    private static final String EXPORTED = "exported_";
    /** What a relabel rule joins its source labels' values with: Prometheus's default, written out. */
    private static final String SEPARATOR = ";";
    /**
     * The prefix of the label marking, for the rules that follow, a metric whose label Prometheus moved to
     * {@link #EXPORTED}: "The __tmp prefix is guaranteed to never be used by Prometheus itself" (Prometheus
     * configuration, {@code relabel_config}). Dropped before the job's own rules.
     */
    private static final String MOVED = "__tmp_floci_moved_";

    /** The exporters a scraper can have, by their member of the model's {@code ExporterConfiguration} union. */
    enum Kind {
        /** {@link KafkaExporter}, which answers its job alone ({@link ExporterTls}). */
        KAFKA("kafkaConfiguration", "kafka-exporter", "localhost:9308", "Kafka", null, null, true),
        /**
         * {@link OpenSearchExporter}, whose metrics the guide names {@code opensearch_} where the exporter's are
         * {@code elasticsearch_}.
         */
        OPENSEARCH("openSearchConfiguration", "opensearch-exporter", "localhost:9114", "OpenSearch",
                "elasticsearch_", "opensearch_", false);

        private final String member;
        private final String job;
        private final String target;
        private final String title;
        private final String exporterPrefix;
        private final String guidePrefix;
        private final boolean answersOverTls;

        Kind(String member, String job, String target, String title, String exporterPrefix, String guidePrefix,
             boolean answersOverTls) {
            this.member = member;
            this.job = job;
            this.target = target;
            this.title = title;
            this.exporterPrefix = exporterPrefix;
            this.guidePrefix = guidePrefix;
            this.answersOverTls = answersOverTls;
        }

        /** The member of a scraper's {@code exporters} that configures it, as {@code kafkaConfiguration}. */
        String member() {
            return member;
        }

        /** The scrape configuration's job that scrapes it, the one a configuration without "is rejected". */
        String job() {
            return job;
        }

        /** Where it answers in the collector's network namespace. */
        String target() {
            return target;
        }

        /** The name of the host it answers at, which its server certificate is for. */
        String host() {
            return target.substring(0, target.lastIndexOf(':'));
        }

        /**
         * Whether it answers its job alone, over TLS asking for the client certificate only that job holds
         * ({@link ExporterTls}): one reading more than the resource's policy allows, which its job alone narrows.
         */
        boolean answersOverTls() {
            return answersOverTls;
        }

        /** Its name in a message, as in "the managed Kafka exporter". */
        String title() {
            return title;
        }
    }

    /** The managed exporter among a scraper's stored {@code exporters}; null when it has none. */
    static ManagedExporter of(String exporters) {
        if (exporters == null) {
            return null;
        }
        for (JsonNode exporter : JSON.readTree(exporters)) {
            for (Kind kind : Kind.values()) {
                JsonNode configuration = exporter.get(kind.member);
                if (configuration != null && configuration.isObject()) {
                    return new ManagedExporter(kind, configuration);
                }
            }
        }
        return null;
    }

    /** Whether the configuration, base64 as stored, has a {@code scrape_configs} job named {@code job}. */
    static boolean hasJob(String configurationBlob, String job) {
        Node root;
        try {
            root = CortexYaml.compose(Base64.getDecoder().decode(configurationBlob));
        } catch (IllegalArgumentException expected) {
            // Not base64 or not YAML: it has no job, and its other faults are the collector's to report.
            return false;
        }
        return root instanceof MappingNode configuration && !jobs(configuration, job).isEmpty();
    }

    /**
     * Points the configuration's job of this exporter at it: its targets, service discovery and proxy give way to the
     * exporter's address, which it scrapes directly over http at {@code /metrics}, and rules after its own relabel
     * rules set the address, scheme and path back, as "you cannot use relabel rules to change how the collector
     * connects to the exporter". Its other settings, its interval and relabel rules among them, stay. An exporter
     * whose metrics the guide names otherwise has them renamed before the job's own metric relabel rules, which see
     * the guide's names; a job whose {@code metric_relabel_configs} is no list keeps it as it is, for the collector to
     * refuse as Prometheus does, and has nothing renamed.
     */
    void pointJob(MappingNode configuration) {
        pointJob(configuration, Map.of(), null);
    }

    /**
     * As {@link #pointJob(MappingNode)}, keeping, before the job's own metric relabel rules and after any renaming,
     * only the metrics naming what the resource's policy allows the exporter to read: those whose label, a key of
     * {@code kept}, is empty or holds a value its regex matches (a relabel regex, which Prometheus anchors), as the
     * exporter wrote it. Prometheus moves the exporter's label to {@link #EXPORTED} when the job's target labels hold
     * one of its name, so the exporter's value is in that label where it is set and in the label itself otherwise: a
     * target label the job's relabel rules set neither carries another value past the rules nor drops what the
     * exporter read under an allowed one. The target labels the job's relabel rules give {@link #EXPORTED} names of
     * those labels, at any depth, are dropped after them, as one would pass for the exporter's moved aside and leave
     * its own unread, or push it further aside. A metric with no such label of its own that the target gives a value
     * the policy does not allow is dropped too, as nothing in its labels tells it from one the exporter wrote so.
     * With {@code tls}, the job reaches the exporter over https, presenting the client certificate only it holds, its
     * own TLS settings giving way as its other connection settings do; without, over http.
     */
    void pointJob(MappingNode configuration, Map<String, String> kept, ExporterTls tls) {
        for (MappingNode job : jobs(configuration, kind.job)) {
            List<NodeTuple> members = new ArrayList<>();
            SequenceNode relabeling = null;
            SequenceNode metricRelabeling = null;
            boolean prepends = kind.exporterPrefix != null || !kept.isEmpty();
            boolean prepending = prepends;
            for (NodeTuple member : job.getValue()) {
                String key = CortexYaml.text(member.getKeyNode());
                if ("relabel_configs".equals(key) && member.getValueNode() instanceof SequenceNode rules) {
                    relabeling = rules;
                } else if (prepending && "metric_relabel_configs".equals(key)) {
                    // Renamed and kept first, below; an empty value has no rules.
                    if (member.getValueNode() instanceof SequenceNode rules) {
                        metricRelabeling = rules;
                    } else if (!CortexYaml.isNull(member.getValueNode())) {
                        members.add(member);
                        prepends = false;
                    }
                } else if (key == null || !connects(key)) {
                    members.add(member);
                }
            }
            String scheme = tls == null ? "http" : "https";
            MappingNode connection = (MappingNode) CortexYaml.compose("""
                    scheme: %s
                    metrics_path: /metrics
                    static_configs:
                      - targets: ["%s"]
                    relabel_configs:
                      - target_label: __address__
                        replacement: "%s"
                      - target_label: __scheme__
                        replacement: %s
                      - target_label: __metrics_path__
                        replacement: /metrics
                    """.formatted(scheme, kind.target, kind.target, scheme));
            if (tls != null) {
                // Inline, where no other job's settings can name them, unlike a file in the collector.
                connection.getValue().add(new NodeTuple(plain("tls_config"), new MappingNode(Tag.MAP, List.of(
                        new NodeTuple(plain("ca"), quoted(tls.authorityPem())),
                        new NodeTuple(plain("cert"), quoted(tls.clientCertificatePem())),
                        new NodeTuple(plain("key"), quoted(tls.clientKeyPem())),
                        new NodeTuple(plain("server_name"), quoted(tls.host()))), DumperOptions.FlowStyle.BLOCK)));
            }
            for (NodeTuple member : connection.getValue()) {
                if ("relabel_configs".equals(CortexYaml.text(member.getKeyNode()))
                        && member.getValueNode() instanceof SequenceNode resets) {
                    List<Node> after = new ArrayList<>(resets.getValue());
                    if (!kept.isEmpty()) {
                        // No target label passes for the exporter's own moved aside, below.
                        after.add(rule(List.of(), "(?:" + EXPORTED + ")+(?:" + String.join("|", kept.keySet()) + ")",
                                "labeldrop", null));
                    }
                    // A list of the job's own: an anchor may share its rules with other jobs, which keep their
                    // targets.
                    members.add(new NodeTuple(member.getKeyNode(), relabeling == null
                            ? new SequenceNode(Tag.SEQ, after, DumperOptions.FlowStyle.BLOCK)
                            : joined(relabeling, after, false)));
                } else {
                    members.add(member);
                }
            }
            if (prepends) {
                List<Node> rules = new ArrayList<>();
                if (kind.exporterPrefix != null) {
                    rules.add(((SequenceNode) CortexYaml.compose("""
                            - source_labels: [__name__]
                              regex: "%s(.*)"
                              target_label: __name__
                              replacement: "%s$1"
                            """.formatted(kind.exporterPrefix, kind.guidePrefix))).getValue().getFirst());
                }
                kept.forEach((label, regex) -> {
                    String moved = MOVED + label;
                    String emptyOr = "|(?:" + regex + ")";
                    rules.add(rule(List.of(EXPORTED + label), emptyOr, "keep", null));
                    rules.add(rule(List.of(EXPORTED + label), ".+", "replace", moved));
                    // The label itself only where Prometheus moved nothing to exported_<label>: the mark is empty.
                    rules.add(rule(List.of(moved, label), "1" + SEPARATOR + ".*|" + SEPARATOR + "(?:" + emptyOr + ")",
                            "keep", null));
                    rules.add(rule(List.of(), moved, "labeldrop", null));
                });
                ScalarNode key = plain("metric_relabel_configs");
                members.add(new NodeTuple(key, metricRelabeling == null
                        ? new SequenceNode(Tag.SEQ, rules, DumperOptions.FlowStyle.BLOCK)
                        : joined(metricRelabeling, rules, true)));
            }
            job.setValue(members);
        }
    }

    /**
     * A metric relabel rule of {@code action} on the values of {@code labels}, joined with {@link #SEPARATOR}, matched
     * by {@code regex}: keeping the metrics they match, marking those they match with {@code target} set to 1
     * ({@code replace}), or, with no labels, dropping the label {@code regex} names ({@code labeldrop}). Kept as it is
     * written, in lists a later pass may change in place, as the CloudWatch collector's escaping of {@code $} does.
     */
    private static MappingNode rule(List<String> labels, String regex, String action, String target) {
        List<NodeTuple> members = new ArrayList<>();
        if (!labels.isEmpty()) {
            List<Node> names = new ArrayList<>(labels.stream().<Node>map(ManagedExporter::plain).toList());
            members.add(new NodeTuple(plain("source_labels"),
                    new SequenceNode(Tag.SEQ, names, DumperOptions.FlowStyle.FLOW)));
        }
        if (labels.size() > 1) {
            members.add(new NodeTuple(plain("separator"), quoted(SEPARATOR)));
        }
        members.add(new NodeTuple(plain("regex"), quoted(regex)));
        if (target != null) {
            members.add(new NodeTuple(plain("target_label"), plain(target)));
            members.add(new NodeTuple(plain("replacement"), quoted("1")));
        }
        members.add(new NodeTuple(plain("action"), plain(action)));
        return new MappingNode(Tag.MAP, members, DumperOptions.FlowStyle.BLOCK);
    }

    private static ScalarNode quoted(String value) {
        return new ScalarNode(Tag.STR, value, null, null, DumperOptions.ScalarStyle.DOUBLE_QUOTED);
    }

    private static ScalarNode plain(String value) {
        return new ScalarNode(Tag.STR, value, null, null, DumperOptions.ScalarStyle.PLAIN);
    }

    /** A copy of {@code rules} with {@code added} before or after them, in a list of its own. */
    private static SequenceNode joined(SequenceNode rules, List<Node> added, boolean before) {
        List<Node> joined = new ArrayList<>(before ? added : rules.getValue());
        joined.addAll(before ? rules.getValue() : added);
        return new SequenceNode(rules.getTag(), joined, rules.getFlowStyle());
    }

    /** The configuration's {@code scrape_configs} jobs named {@code name}. */
    private static List<MappingNode> jobs(MappingNode configuration, String name) {
        List<MappingNode> jobs = new ArrayList<>();
        if (CortexYaml.member(configuration, "scrape_configs") instanceof SequenceNode scrapeConfigs) {
            for (Node job : scrapeConfigs.getValue()) {
                if (job instanceof MappingNode mapping && name.equals(CortexYaml.scalar(mapping, "job_name"))) {
                    jobs.add(mapping);
                }
            }
        }
        return jobs;
    }

    /**
     * Whether a job's setting {@code key} says where or through what it scrapes: its targets, discovery, proxy or TLS
     * settings.
     */
    private static boolean connects(String key) {
        return key.equals("static_configs") || key.endsWith("_sd_configs") || key.equals("scheme")
                || key.equals("metrics_path") || key.startsWith("proxy_") || key.equals("no_proxy")
                || key.equals("tls_config");
    }
}
