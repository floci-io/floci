package io.floci.aws.services.aps;

import com.google.re2j.Pattern;
import com.google.re2j.PatternSyntaxException;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.msk.model.ClusterState;
import io.floci.aws.services.msk.model.MskCluster;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.SequenceNode;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

/**
 * A scraper's managed Kafka exporter ({@code exporters[].kafkaConfiguration}), which AWS runs for the scraper as the
 * user guide's "Collect Amazon MSK consumer-group metrics" describes. Floci runs the open-source kafka_exporter
 * ({@code floci.services.aps.kafka-exporter-image}), whose metrics are the guide's by name and label
 * ({@code kafka_consumergroup_lag}, {@code _current_offset} and {@code _members}, with -1 for a partition a group has
 * not committed yet), in the collector's network namespace, against the cluster's broker, and points the scrape
 * configuration's {@code kafka-exporter} job at it.
 */
final class KafkaExporter {

    static final String JOB = "kafka-exporter";
    /** Where the exporter answers in the collector's network namespace. */
    static final String TARGET = "localhost:9308";
    /** A filter's default: "If omitted, the default is ^.*$". */
    static final String ALL = "^.*$";

    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    private static final String SERVERLESS = "SERVERLESS";
    /** The guide's "Apache Kafka version 3.6.0 or later". */
    private static final int[] MIN_KAFKA_VERSION = {3, 6, 0};

    private KafkaExporter() {
    }

    /** The Kafka exporter among a scraper's stored {@code exporters}; null when it has none. */
    static JsonNode configuration(String exporters) {
        if (exporters == null) {
            return null;
        }
        for (JsonNode exporter : JSON.readTree(exporters)) {
            JsonNode kafka = exporter.get("kafkaConfiguration");
            if (kafka != null && kafka.isObject()) {
                return kafka;
            }
        }
        return null;
    }

    /**
     * Why {@code filter}, the member {@code name}, is not one the model allows: "An anchored RE2 regular expression of
     * 1 to 256 characters used by the managed Kafka exporter. Control characters are not allowed", one that "must start
     * with ^ and end with $". The request's shape checks its length.
     */
    static Optional<String> invalidFilter(String name, String filter) {
        if (filter == null) {
            return Optional.empty();
        }
        if (!filter.startsWith("^") || !filter.endsWith("$")) {
            return Optional.of(name + " must be a regular expression that starts with ^ and ends with $.");
        }
        if (filter.chars().anyMatch(Character::isISOControl)) {
            return Optional.of(name + " must not contain control characters.");
        }
        try {
            Pattern.compile(filter);
        } catch (PatternSyntaxException e) {
            return Optional.of(name + " is not a valid RE2 regular expression: " + e.getDescription() + ".");
        }
        return Optional.empty();
    }

    /**
     * Why the exporter cannot collect from {@code cluster}, the one {@code clusterArn} names in the scraper's account,
     * or null when there is none: the model's "The cluster must be active, have IAM authentication enabled, and be in
     * the same account and Region as the scraper. Provisioned clusters with Standard brokers are supported. MSK
     * Serverless clusters are not supported", and the guide's "Apache Kafka version 3.6.0 or later".
     */
    static Optional<String> unmetPrerequisite(String clusterArn, MskCluster cluster, String accountId,
                                              String region) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(clusterArn);
        if (!arn.accountId().equals(accountId) || !arn.region().equals(region)) {
            return unmet(clusterArn, "must be in the same account and Region as the scraper.");
        }
        if (cluster == null) {
            return unmet(clusterArn, "does not exist.");
        }
        if (SERVERLESS.equals(cluster.getClusterType())) {
            return unmet(clusterArn,
                    "is an MSK Serverless cluster, which the managed Kafka exporter does not support.");
        }
        if (cluster.getState() != ClusterState.ACTIVE) {
            return unmet(clusterArn, "must be active.");
        }
        if (!iamEnabled(cluster)) {
            return unmet(clusterArn, "must have IAM authentication enabled.");
        }
        String instanceType = cluster.getBrokerNodeGroupInfo() == null
                ? null : cluster.getBrokerNodeGroupInfo().getInstanceType();
        if (instanceType != null && instanceType.startsWith("express.")) {
            return unmet(clusterArn, "has Express brokers; the managed Kafka exporter supports Standard brokers.");
        }
        String version = cluster.getCurrentBrokerSoftwareInfo() == null
                ? null : cluster.getCurrentBrokerSoftwareInfo().getKafkaVersion();
        if (version != null && olderThanMinimum(version)) {
            return unmet(clusterArn, "runs Apache Kafka " + version
                    + "; the managed Kafka exporter needs version 3.6.0 or later.");
        }
        return Optional.empty();
    }

    private static Optional<String> unmet(String clusterArn, String why) {
        return Optional.of("The Amazon MSK cluster " + clusterArn + " " + why);
    }

    /** Whether the configuration, base64 as stored, has a {@code scrape_configs} job named {@value #JOB}. */
    static boolean hasJob(String configurationBlob) {
        Node root;
        try {
            root = CortexYaml.compose(Base64.getDecoder().decode(configurationBlob));
        } catch (IllegalArgumentException expected) {
            // Not base64 or not YAML: it has no job, and its other faults are the collector's to report.
            return false;
        }
        return root instanceof MappingNode configuration && !jobs(configuration).isEmpty();
    }

    /**
     * Points the configuration's {@value #JOB} job at the exporter: its targets, service discovery and proxy give way
     * to the exporter's address, which it scrapes directly over http at {@code /metrics}, and rules after its own
     * relabel rules set the address, scheme and path back, as "you cannot use relabel rules to change how the
     * collector connects to the exporter". Its other settings, its interval and relabel rules among them, stay.
     */
    static void pointJob(MappingNode configuration) {
        for (MappingNode job : jobs(configuration)) {
            List<NodeTuple> members = new ArrayList<>();
            SequenceNode relabeling = null;
            for (NodeTuple member : job.getValue()) {
                String key = CortexYaml.text(member.getKeyNode());
                if ("relabel_configs".equals(key) && member.getValueNode() instanceof SequenceNode rules) {
                    relabeling = rules;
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
                    """.formatted(TARGET, TARGET));
            for (NodeTuple member : connection.getValue()) {
                if ("relabel_configs".equals(CortexYaml.text(member.getKeyNode())) && relabeling != null
                        && member.getValueNode() instanceof SequenceNode resets) {
                    // A list of the job's own: an anchor may share its rules with other jobs, which keep their
                    // targets.
                    List<Node> rules = new ArrayList<>(relabeling.getValue());
                    rules.addAll(resets.getValue());
                    members.add(new NodeTuple(member.getKeyNode(),
                            new SequenceNode(relabeling.getTag(), rules, relabeling.getFlowStyle())));
                } else {
                    members.add(member);
                }
            }
            job.setValue(members);
        }
    }

    /**
     * The exporter's arguments: the cluster's broker, the filters, default {@value #ALL}, and group offsets read from
     * what each group's members are assigned, the mode in which consumer-group metrics "can also include other topics
     * that a selected consumer group consumes", as the guide says they can.
     */
    static List<String> command(String bootstrap, JsonNode kafka) {
        return List.of("--kafka.server=" + bootstrap,
                "--topic.filter=" + kafka.path("topicFilter").asString(ALL),
                "--group.filter=" + kafka.path("consumerGroupFilter").asString(ALL),
                // kingpin's negation of the boolean flag, which refuses a value after it.
                "--no-offset.show-all");
    }

    /** The configuration's {@code scrape_configs} jobs named {@value #JOB}. */
    private static List<MappingNode> jobs(MappingNode configuration) {
        List<MappingNode> jobs = new ArrayList<>();
        if (CortexYaml.member(configuration, "scrape_configs") instanceof SequenceNode scrapeConfigs) {
            for (Node job : scrapeConfigs.getValue()) {
                if (job instanceof MappingNode mapping && JOB.equals(CortexYaml.scalar(mapping, "job_name"))) {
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

    private static boolean iamEnabled(MskCluster cluster) {
        return cluster.getClientAuthentication() != null && cluster.getClientAuthentication().getSasl() != null
                && cluster.getClientAuthentication().getSasl().getIam() != null
                && Boolean.TRUE.equals(cluster.getClientAuthentication().getSasl().getIam().getEnabled());
    }

    /**
     * Whether MSK's {@code version}, such as {@code 3.6.0}, {@code 3.7.x} or {@code 3.8.x.kraft}, is older than
     * {@link #MIN_KAFKA_VERSION}; an {@code x} stands for any patch. One that does not read as a version is not.
     */
    private static boolean olderThanMinimum(String version) {
        String[] parts = version.split("\\.");
        for (int i = 0; i < MIN_KAFKA_VERSION.length && i < parts.length; i++) {
            if (parts[i].equals("x")) {
                return false;
            }
            int part;
            try {
                part = Integer.parseInt(parts[i]);
            } catch (NumberFormatException expected) {
                // Not a version number: nothing to compare.
                return false;
            }
            if (part != MIN_KAFKA_VERSION[i]) {
                return part < MIN_KAFKA_VERSION[i];
            }
        }
        return false;
    }
}
