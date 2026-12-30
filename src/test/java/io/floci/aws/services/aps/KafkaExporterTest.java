package io.floci.aws.services.aps;

import com.google.re2j.Pattern;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamAuthorizedActions.ExporterGrant;
import io.floci.aws.services.msk.model.BrokerNodeGroupInfo;
import io.floci.aws.services.msk.model.BrokerSoftwareInfo;
import io.floci.aws.services.msk.model.ClientAuthentication;
import io.floci.aws.services.msk.model.ClusterState;
import io.floci.aws.services.msk.model.Iam;
import io.floci.aws.services.msk.model.MskCluster;
import io.floci.aws.services.msk.model.Sasl;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KafkaExporterTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-west-2";
    private static final String CLUSTER = "arn:aws:kafka:us-west-2:000000000000:cluster/my-cluster/abcd-1";
    private static final String TOPIC = "arn:aws:kafka:us-west-2:000000000000:topic/my-cluster/abcd-1/";
    private static final String GROUP = "arn:aws:kafka:us-west-2:000000000000:group/my-cluster/abcd-1/";
    private static final List<ExporterGrant> GRANTS = IamAuthorizedActions.exporterGrants("kafkaConfiguration");

    // Catches: a filter the managed exporter would read unanchored, or fail to compile as Go's RE2 after the
    // scraper was accepted.
    @Test
    void aFilterIsAnAnchoredRe2ExpressionWithoutControlCharacters() {
        assertEquals(Optional.empty(), KafkaExporter.invalidFilter("topicFilter", null));
        assertEquals(Optional.empty(), KafkaExporter.invalidFilter("topicFilter", "^orders.*$"));
        assertTrue(KafkaExporter.invalidFilter("topicFilter", "orders.*").orElseThrow()
                .contains("starts with ^ and ends with $"));
        assertTrue(KafkaExporter.invalidFilter("topicFilter", "^orders.*").isPresent());
        assertTrue(KafkaExporter.invalidFilter("topicFilter", "^a\tb$").orElseThrow()
                .contains("control characters"));
        // A lookahead is Java's but not RE2's.
        assertTrue(KafkaExporter.invalidFilter("consumerGroupFilter", "^(?=pay).*$").orElseThrow()
                .startsWith("consumerGroupFilter is not a valid RE2 regular expression"));
    }

    @Test
    void anActiveProvisionedClusterWithIamOnAndKafkaFromThreeSixMeetsThePrerequisites() {
        assertEquals(Optional.empty(), unmet(cluster()));
        for (String version : List.of("3.6.0", "3.7.x", "3.8.x.kraft", "4.0.x.kraft")) {
            MskCluster cluster = cluster();
            cluster.getCurrentBrokerSoftwareInfo().setKafkaVersion(version);
            assertEquals(Optional.empty(), unmet(cluster), version);
        }
    }

    // Catches: a scraper accepted for a cluster its exporter can never collect from, which AWS refuses when it
    // validates the cluster.
    @Test
    void aClusterThatMissesAPrerequisiteIsRefusedWithWhy() {
        assertTrue(KafkaExporter.unmetPrerequisite("arn:aws:kafka:us-east-1:000000000000:cluster/my-cluster/abcd-1",
                cluster(), ACCOUNT, REGION).orElseThrow().contains("same account and Region"));
        assertTrue(KafkaExporter.unmetPrerequisite("arn:aws:kafka:us-west-2:111111111111:cluster/my-cluster/abcd-1",
                cluster(), ACCOUNT, REGION).orElseThrow().contains("same account and Region"));
        assertTrue(unmet(null).orElseThrow().endsWith("does not exist."));

        MskCluster serverless = cluster();
        serverless.setClusterType("SERVERLESS");
        assertTrue(unmet(serverless).orElseThrow().contains("MSK Serverless"));
        MskCluster creating = cluster();
        creating.setState(ClusterState.CREATING);
        assertTrue(unmet(creating).orElseThrow().endsWith("must be active."));
        MskCluster withoutIam = cluster();
        withoutIam.getClientAuthentication().getSasl().getIam().setEnabled(false);
        assertTrue(unmet(withoutIam).orElseThrow().contains("IAM authentication"));
        MskCluster unauthenticated = cluster();
        unauthenticated.setClientAuthentication(null);
        assertTrue(unmet(unauthenticated).orElseThrow().contains("IAM authentication"));
        MskCluster express = cluster();
        express.getBrokerNodeGroupInfo().setInstanceType("express.m7g.large");
        assertTrue(unmet(express).orElseThrow().contains("Express brokers"));
        for (String version : List.of("3.5.1", "2.8.2.tiered")) {
            MskCluster old = cluster();
            old.getCurrentBrokerSoftwareInfo().setKafkaVersion(version);
            assertTrue(unmet(old).orElseThrow().contains("3.6.0 or later"), version);
        }
    }

    // Catches: the default filters or the offset mode drifting from the guide's, which says consumer-group metrics
    // can include other topics a selected group consumes.
    @Test
    void theExporterReadsTheBrokerWithTheFiltersOrSelectsEverything() {
        JsonNode filtered = JacksonConfig.jsonMapper().readTree(
                "{\"clusterArn\":\"" + CLUSTER + "\",\"topicFilter\":\"^orders.*$\",\"consumerGroupFilter\":\"^pay$\"}");
        JsonNode unfiltered = JacksonConfig.jsonMapper().readTree("{\"clusterArn\":\"" + CLUSTER + "\"}");

        assertEquals(served("--kafka.server=broker:9092", "--topic.filter=^orders.*$", "--group.filter=^pay$",
                "--no-offset.show-all"), KafkaExporter.command("broker:9092",
                KafkaExporter.unchecked(GRANTS, filtered)));
        assertEquals(served("--kafka.server=broker:9092", "--topic.filter=^.*$", "--group.filter=^.*$",
                "--no-offset.show-all"), KafkaExporter.command("broker:9092",
                KafkaExporter.unchecked(GRANTS, unfiltered)));
    }

    // Catches: an exporter run for a cluster whose policy does not let the scraper's role connect, which the guide
    // says leaves the scraper ACTIVE without Kafka metrics, or topics decided before the cluster.
    @Test
    void aClusterThePolicyDoesNotLetTheRoleConnectToIsNotRead() {
        List<String> decided = new ArrayList<>();

        Optional<KafkaExporter.Access> access = KafkaExporter.access(GRANTS, CLUSTER, configuration(""),
                member -> Optional.of(List.of("orders")), (action, arn) -> {
                    decided.add(action + " " + arn);
                    return false;
                });

        assertEquals(Optional.empty(), access);
        assertEquals(List.of("kafka-cluster:Connect " + CLUSTER), decided);
    }

    // Catches: a topic or group decided on another ARN than the Service Reference's format gives with the cluster's
    // own name and UUID, one the filter does not select left undecided (a selected group's offsets can name it), or
    // the names kept as a filter the exporter takes in one argument, which Linux caps.
    @Test
    void aPolicyAllowingEverythingKeepsAllTheBrokerListsAndTheFiltersAsWritten() {
        Set<String> decided = new TreeSet<>();

        KafkaExporter.Access access = KafkaExporter.access(GRANTS, CLUSTER,
                configuration(",\"topicFilter\":\"^orders.*$\""), KafkaExporterTest::listed, (action, arn) -> {
                    decided.add(action + " " + arn);
                    return true;
                }).orElseThrow();

        assertEquals(Map.of("topicFilter", "^orders.*$", "consumerGroupFilter", KafkaExporter.ALL), access.filters());
        assertEquals(Map.of("topic", List.of("orders-us", "orders.eu", "payments"), "consumergroup",
                List.of("g1", "g2")), access.keptByLabel());
        assertEquals(Set.of("kafka-cluster:Connect " + CLUSTER, "kafka-cluster:DescribeTopic " + TOPIC + "orders.eu",
                "kafka-cluster:DescribeTopic " + TOPIC + "orders-us",
                "kafka-cluster:DescribeTopic " + TOPIC + "payments", "kafka-cluster:DescribeGroup " + GROUP + "g1",
                "kafka-cluster:DescribeGroup " + GROUP + "g2"), decided);
    }

    // Catches: a topic or group the policy refuses kept, which AWS's broker does not answer for one the role may not
    // describe, or the exporter's filters narrowed instead of the collector's rules.
    @Test
    void aPolicyAllowingLessKeepsOnlyWhatItAllows() {
        KafkaExporter.Access access = KafkaExporter.access(GRANTS, CLUSTER,
                configuration(",\"topicFilter\":\"^orders.*$\""), KafkaExporterTest::listed,
                (action, arn) -> !arn.equals(TOPIC + "orders-us") && !arn.equals(GROUP + "g2")).orElseThrow();

        assertEquals(Map.of("topic", List.of("orders.eu", "payments"), "consumergroup", List.of("g1")),
                access.keptByLabel());
        assertEquals(served("--kafka.server=broker:9092", "--topic.filter=^orders.*$", "--group.filter=^.*$",
                "--no-offset.show-all"), KafkaExporter.command("broker:9092", access));
    }

    // Catches: a label the policy allows nothing of left without its rule, which would keep every value of it, or
    // nothing decided taken for nothing allowed.
    @Test
    void aPolicyAllowingNoTopicKeepsNoneWhileNothingDecidedKeepsAll() {
        KafkaExporter.Access access = KafkaExporter.access(GRANTS, CLUSTER, configuration(""),
                KafkaExporterTest::listed, (action, arn) -> !arn.startsWith(TOPIC)).orElseThrow();

        assertEquals(Map.of("topic", List.of(), "consumergroup", List.of("g1", "g2")), access.keptByLabel());
        assertEquals(Map.of(), KafkaExporter.unchecked(GRANTS, configuration("")).keptByLabel());
    }

    // Catches: the exporter started before the broker can list what its filters select, so before what the policy
    // allows of it can be decided, or a broker that cannot list taken for a policy refusing the cluster.
    @Test
    void aBrokerThatCannotListLeavesWhatIsReadUndecided() {
        assertThrows(KafkaExporter.Unlisted.class, () -> KafkaExporter.access(GRANTS, CLUSTER, configuration(""),
                member -> member.equals("topicFilter") ? Optional.of(List.of("orders")) : Optional.empty(),
                (action, arn) -> true));
        assertEquals(Optional.empty(), KafkaExporter.access(GRANTS, CLUSTER, configuration(""),
                member -> Optional.empty(), (action, arn) -> false));
    }

    // Catches: a name with a regular expression's metacharacters matching more than itself, a relabel regex carrying
    // anchors, which match nowhere once another regex holds it, or the regex for none matching a name.
    @Test
    void anyOfTheNamesIsUnanchoredAndMatchesOnlyThemOnceAnchored() {
        String any = KafkaExporter.anyOf(new TreeSet<>(Set.of("a.b", "c+d", "e[1]")));

        assertEquals("(?:a\\.b|c\\+d|e\\[1\\])", any);
        Pattern anchored = Pattern.compile("^(?:" + any + ")$");
        for (String name : List.of("a.b", "c+d", "e[1]")) {
            assertTrue(anchored.matcher(name).matches(), name);
        }
        for (String name : List.of("aXb", "a.bc", "cd", "e1")) {
            assertFalse(anchored.matcher(name).find(), name);
        }
        assertTrue(Pattern.compile("^(?:;(?:" + any + "))$").matcher(";a.b").matches());
        assertEquals(KafkaExporter.NONE, KafkaExporter.anyOf(new TreeSet<>()));
        Pattern none = Pattern.compile("^(?:" + KafkaExporter.NONE + ")$");
        for (String name : List.of("", "orders", "payments")) {
            assertFalse(none.matcher(name).find(), name);
        }
    }

    /** What the broker lists: three topics and two groups. */
    private static Optional<List<String>> listed(String member) {
        return Optional.of(member.equals("topicFilter") ? List.of("orders.eu", "orders-us", "payments")
                : List.of("g1", "g2"));
    }

    /** A Kafka configuration of {@link #CLUSTER} with {@code members} after its {@code clusterArn}. */
    private static JsonNode configuration(String members) {
        return JacksonConfig.jsonMapper().readTree("{\"clusterArn\":\"" + CLUSTER + "\"" + members + "}");
    }

    private static Optional<String> unmet(MskCluster cluster) {
        return KafkaExporter.unmetPrerequisite(CLUSTER, cluster, ACCOUNT, REGION);
    }

    /** An active provisioned cluster with IAM authentication on, Standard brokers and Kafka 3.6.0. */
    static MskCluster cluster() {
        MskCluster cluster = new MskCluster();
        cluster.setClusterArn(CLUSTER);
        cluster.setClusterType("PROVISIONED");
        cluster.setState(ClusterState.ACTIVE);
        Iam iam = new Iam();
        iam.setEnabled(true);
        Sasl sasl = new Sasl();
        sasl.setIam(iam);
        ClientAuthentication authentication = new ClientAuthentication();
        authentication.setSasl(sasl);
        cluster.setClientAuthentication(authentication);
        BrokerNodeGroupInfo brokers = new BrokerNodeGroupInfo();
        brokers.setInstanceType("kafka.m5.large");
        cluster.setBrokerNodeGroupInfo(brokers);
        BrokerSoftwareInfo software = new BrokerSoftwareInfo();
        software.setKafkaVersion("3.6.0");
        cluster.setCurrentBrokerSoftwareInfo(software);
        return cluster;
    }

    /** {@code flags}, then the server's ({@link ExporterTls#serverFlags}). */
    private static List<String> served(String... flags) {
        List<String> command = new ArrayList<>(List.of(flags));
        command.addAll(ExporterTls.serverFlags(ManagedExporter.Kind.KAFKA.target()));
        return command;
    }
}
