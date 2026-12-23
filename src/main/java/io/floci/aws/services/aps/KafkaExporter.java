package io.floci.aws.services.aps;

import com.google.re2j.Pattern;
import com.google.re2j.PatternSyntaxException;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.msk.MskBrokerAddresses;
import io.floci.aws.services.msk.model.ClusterState;
import io.floci.aws.services.msk.model.MskCluster;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Optional;

/**
 * A scraper's managed Kafka exporter ({@code exporters[].kafkaConfiguration}), which AWS runs for the scraper as the
 * user guide's "Collect Amazon MSK consumer-group metrics" describes. Floci runs the open-source kafka_exporter
 * ({@code floci.services.aps.kafka-exporter-image}), whose metrics are the guide's by name and label
 * ({@code kafka_consumergroup_lag}, {@code _current_offset} and {@code _members}, with -1 for a partition a group has
 * not committed yet), as its {@link ManagedExporter.Kind#KAFKA}, against the cluster's broker.
 */
final class KafkaExporter {

    /** A filter's default: "If omitted, the default is ^.*$". */
    static final String ALL = "^.*$";

    private static final String SERVERLESS = "SERVERLESS";
    /** The guide's "Apache Kafka version 3.6.0 or later". */
    private static final int[] MIN_KAFKA_VERSION = {3, 6, 0};

    private KafkaExporter() {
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
        if (MskBrokerAddresses.expressBrokers(cluster)) {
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
