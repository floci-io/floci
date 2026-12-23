package io.floci.aws.services.aps;

import io.floci.aws.core.common.JacksonConfig;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.SequenceNode;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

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

    /** The exporters a scraper can have, by their member of the model's {@code ExporterConfiguration} union. */
    enum Kind {
        /** {@link KafkaExporter}. */
        KAFKA("kafkaConfiguration", "kafka-exporter", "localhost:9308", "Kafka", null, null),
        /**
         * {@link OpenSearchExporter}, whose metrics the guide names {@code opensearch_} where the exporter's are
         * {@code elasticsearch_}.
         */
        OPENSEARCH("openSearchConfiguration", "opensearch-exporter", "localhost:9114", "OpenSearch",
                "elasticsearch_", "opensearch_");

        private final String member;
        private final String job;
        private final String target;
        private final String title;
        private final String exporterPrefix;
        private final String guidePrefix;

        Kind(String member, String job, String target, String title, String exporterPrefix, String guidePrefix) {
            this.member = member;
            this.job = job;
            this.target = target;
            this.title = title;
            this.exporterPrefix = exporterPrefix;
            this.guidePrefix = guidePrefix;
        }

        /** The scrape configuration's job that scrapes it, the one a configuration without "is rejected". */
        String job() {
            return job;
        }

        /** Where it answers in the collector's network namespace. */
        String target() {
            return target;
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
        for (MappingNode job : jobs(configuration, kind.job)) {
            List<NodeTuple> members = new ArrayList<>();
            SequenceNode relabeling = null;
            SequenceNode metricRelabeling = null;
            boolean renames = kind.exporterPrefix != null;
            for (NodeTuple member : job.getValue()) {
                String key = CortexYaml.text(member.getKeyNode());
                if ("relabel_configs".equals(key) && member.getValueNode() instanceof SequenceNode rules) {
                    relabeling = rules;
                } else if (kind.exporterPrefix != null && "metric_relabel_configs".equals(key)) {
                    // Renamed first, below; an empty value has no rules.
                    if (member.getValueNode() instanceof SequenceNode rules) {
                        metricRelabeling = rules;
                    } else if (!CortexYaml.isNull(member.getValueNode())) {
                        members.add(member);
                        renames = false;
                    }
                } else if (key == null || !connects(key)) {
                    members.add(member);
                }
            }
            MappingNode connection = (MappingNode) CortexYaml.compose("""
                    scheme: http
                    metrics_path: /metrics
                    static_configs:
                      - targets: ["%s"]
                    relabel_configs:
                      - target_label: __address__
                        replacement: "%s"
                      - target_label: __scheme__
                        replacement: http
                      - target_label: __metrics_path__
                        replacement: /metrics
                    """.formatted(kind.target, kind.target));
            for (NodeTuple member : connection.getValue()) {
                if ("relabel_configs".equals(CortexYaml.text(member.getKeyNode())) && relabeling != null
                        && member.getValueNode() instanceof SequenceNode resets) {
                    // A list of the job's own: an anchor may share its rules with other jobs, which keep their
                    // targets.
                    members.add(new NodeTuple(member.getKeyNode(), joined(relabeling, resets.getValue(), false)));
                } else {
                    members.add(member);
                }
            }
            if (renames) {
                NodeTuple renaming = ((MappingNode) CortexYaml.compose("""
                        metric_relabel_configs:
                          - source_labels: [__name__]
                            regex: "%s(.*)"
                            target_label: __name__
                            replacement: "%s$1"
                        """.formatted(kind.exporterPrefix, kind.guidePrefix))).getValue().getFirst();
                SequenceNode rename = (SequenceNode) renaming.getValueNode();
                members.add(metricRelabeling == null ? renaming
                        : new NodeTuple(renaming.getKeyNode(), joined(metricRelabeling, rename.getValue(), true)));
            }
            job.setValue(members);
        }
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

    /** Whether a job's setting {@code key} says where or through what it scrapes: its targets, discovery or proxy. */
    private static boolean connects(String key) {
        return key.equals("static_configs") || key.endsWith("_sd_configs") || key.equals("scheme")
                || key.equals("metrics_path") || key.startsWith("proxy_") || key.equals("no_proxy");
    }
}
