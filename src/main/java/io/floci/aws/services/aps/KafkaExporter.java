package io.floci.aws.services.aps;

import com.google.re2j.Pattern;
import com.google.re2j.PatternSyntaxException;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.RequestResources;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamAuthorizedActions.ExporterGrant;
import io.floci.aws.services.msk.MskBrokerAddresses;
import io.floci.aws.services.msk.RedpandaManager;
import io.floci.aws.services.msk.model.ClusterState;
import io.floci.aws.services.msk.model.MskCluster;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.stream.Collectors;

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
    /** A filter no name matches: RE2's empty character class, which kafka_exporter's Go regexp reads alike. */
    static final String NONE = "[^\\x00-\\x{10FFFF}]";
    /** The configuration's members selecting the topics and the consumer groups the exporter reads. */
    static final String TOPIC_FILTER = "topicFilter";
    static final String GROUP_FILTER = "consumerGroupFilter";
    /** The exporter's flag each selecting member is passed in. */
    private static final Map<String, String> FLAGS = Map.of(TOPIC_FILTER, "--topic.filter",
            GROUP_FILTER, "--group.filter");
    /**
     * The label of the exporter's metrics that names what each selecting member selects, as the guide's metrics carry
     * them ("Keep the metric names and the clusterArn, consumergroup, topic, and partition labels").
     */
    private static final Map<String, String> LABELS = Map.of(TOPIC_FILTER, "topic", GROUP_FILTER, "consumergroup");
    /** The characters Go's regexp.QuoteMeta escapes, so a name stands for itself in a filter. */
    private static final String META = "\\.+*?()|[]{}^$";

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
     * What the exporter may read of the cluster at {@code clusterArn} and with what filters, or empty when the
     * cluster's policy lets it read none of it. {@code grants} are what the AMP user guide says the cluster's policy
     * must allow the scraper's service-linked role ({@link IamAuthorizedActions#exporterGrants}), each decided by
     * {@code allowed}, given the action and the ARN of the resource it is decided on.
     *
     * <p>Refused on the cluster itself, the exporter reads nothing: "Without this policy, the scraper is ACTIVE but
     * does not collect Kafka metrics". Otherwise each member selecting what it reads is decided on each resource the
     * broker lists for it ({@code listed}, empty while the broker cannot answer: {@link Unlisted}), its ARN the
     * action's format filled with the cluster's own values and the resource's name, and the access holds the ones the
     * policy allows: "If the policy grants fewer topics or groups than the filters select, the scraper reports fewer
     * topics and offsets". The exporter reads with the configuration's filters as written, and the collector keeps
     * only the metrics naming what the policy allows ({@link Access#keptByLabel}): a selected group's offsets can name
     * a topic the topic filter does not select, a resource the broker did not list yet is decided by nothing, and the
     * names allowed, any number of them, need not fit in the exporter's arguments, of which Linux caps each.
     */
    static Optional<Access> access(List<ExporterGrant> grants, String clusterArn, JsonNode configuration,
                                   Function<String, Optional<List<String>>> listed,
                                   BiPredicate<String, String> allowed) {
        ExporterGrant onCluster = grants.stream().filter(ExporterGrant::onNamed).findFirst()
                .orElseThrow(() -> new IllegalStateException("No action of the managed Kafka exporter is decided on "
                        + "its cluster: " + grants));
        if (!allowed.test(onCluster.action(), clusterArn)) {
            return Optional.empty();
        }
        Map<String, String> values = RequestResources.variablesOf(onCluster.arnFormat(), clusterArn)
                .orElseThrow(() -> new IllegalStateException("The cluster ARN " + clusterArn + " is not one "
                        + onCluster.arnFormat() + " describes"));
        AwsArnUtils.Arn cluster = AwsArnUtils.parse(clusterArn);
        Map<String, List<String>> allowedByMember = new LinkedHashMap<>();
        for (ExporterGrant grant : grants) {
            if (grant.onNamed()) {
                continue;
            }
            List<String> names = listed.apply(grant.member()).orElseThrow(() -> new Unlisted(grant.member()));
            Set<String> allowedNames = new TreeSet<>();
            for (String name : names) {
                Map<String, String> filling = new HashMap<>(values);
                filling.put(grant.name(), name);
                String arn = RequestResources.namedArn(grant.arnFormat(), filling, cluster.partition(),
                        cluster.region(), cluster.accountId()).orElseThrow(() -> new IllegalStateException(
                                grant.arnFormat() + " holds a variable the cluster's ARN and a name do not give"));
                if (allowed.test(grant.action(), arn)) {
                    allowedNames.add(name);
                }
            }
            allowedByMember.put(grant.member(), List.copyOf(allowedNames));
        }
        return Optional.of(new Access(unchecked(grants, configuration).filters(), allowedByMember));
    }

    /**
     * The broker could not list what a member selects, as while it starts or when its rpk fails: what the policy lets
     * the exporter read of it is not known until it does.
     */
    static final class Unlisted extends RuntimeException {

        Unlisted(String member) {
            super("The broker did not list what " + member + " selects", null, false, false);
        }
    }

    /**
     * What the exporter may read: the filter it reads with for each member selecting what it reads, and, by each
     * member the cluster's policy decided, the resources it allows of those the broker listed; no member when nothing
     * was decided.
     */
    record Access(Map<String, String> filters, Map<String, List<String>> allowed) {

        /**
         * The allowed resources by the label of the exporter's metrics naming them, each label's for every member
         * decided, none allowed included; empty when nothing was decided, so every metric is kept.
         */
        Map<String, List<String>> keptByLabel() {
            Map<String, List<String>> byLabel = new LinkedHashMap<>();
            allowed.forEach((member, names) -> byLabel.put(label(member), names));
            return byLabel;
        }
    }

    /** What the configuration's own filters give, IAM deciding nothing: each member's, or {@value #ALL}. */
    static Access unchecked(List<ExporterGrant> grants, JsonNode configuration) {
        Map<String, String> filters = new LinkedHashMap<>();
        for (ExporterGrant grant : grants) {
            if (!grant.onNamed()) {
                filters.put(grant.member(), configuration.path(grant.member()).asString(ALL));
            }
        }
        return new Access(filters, Map.of());
    }

    /** What the broker lists for each member selecting what the exporter reads of {@code cluster}. */
    static Function<String, Optional<List<String>>> listing(RedpandaManager redpanda, MskCluster cluster) {
        return member -> switch (member) {
            case TOPIC_FILTER -> redpanda.listTopics(cluster);
            case GROUP_FILTER -> redpanda.listGroups(cluster);
            default -> throw new IllegalStateException("The managed Kafka exporter lists nothing " + member
                    + " selects");
        };
    }

    /**
     * A regex matching any of {@code names} and nothing else once anchored, unanchored itself, as a relabel rule's
     * regex is written, which Prometheus anchors at both ends, so another regex can hold it; {@link #NONE} for no name.
     */
    static String anyOf(Set<String> names) {
        if (names.isEmpty()) {
            return NONE;
        }
        return names.stream().map(KafkaExporter::quoted).collect(Collectors.joining("|", "(?:", ")"));
    }

    private static String quoted(String name) {
        StringBuilder quoted = new StringBuilder(name.length());
        for (char each : name.toCharArray()) {
            if (META.indexOf(each) >= 0) {
                quoted.append('\\');
            }
            quoted.append(each);
        }
        return quoted.toString();
    }

    private static String label(String member) {
        String label = LABELS.get(member);
        if (label == null) {
            throw new IllegalStateException("The managed Kafka exporter labels nothing " + member + " selects");
        }
        return label;
    }

    /**
     * The exporter's arguments: the cluster's broker, each selecting member's filter as {@code access} gives it, in its
     * order, group offsets read from what each group's members are assigned, the mode in which consumer-group
     * metrics "can also include other topics that a selected consumer group consumes", as the guide says they can, and
     * its server answering its job alone ({@link ExporterTls#serverFlags}).
     */
    static List<String> command(String bootstrap, Access access) {
        List<String> command = new ArrayList<>();
        command.add("--kafka.server=" + bootstrap);
        access.filters().forEach((member, filter) -> {
            String flag = FLAGS.get(member);
            if (flag == null) {
                throw new IllegalStateException("The managed Kafka exporter takes no filter for " + member);
            }
            command.add(flag + "=" + filter);
        });
        // kingpin's negation of the boolean flag, which refuses a value after it.
        command.add("--no-offset.show-all");
        command.addAll(ExporterTls.serverFlags(ManagedExporter.Kind.KAFKA.target()));
        return List.copyOf(command);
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
