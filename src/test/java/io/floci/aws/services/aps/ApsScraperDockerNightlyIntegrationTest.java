package io.floci.aws.services.aps;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.Frame;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.msk.MskDnsRecordSource;
import io.floci.aws.services.msk.MskService;
import io.floci.aws.services.msk.RedpandaManager;
import io.floci.aws.services.msk.model.MskCluster;
import io.floci.aws.services.opensearch.OpenSearchVersions;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.EksVpcNetworksProfile;
import io.floci.aws.testing.LogsRequests;
import io.floci.aws.testing.SidecarContainersProfile;
import io.floci.aws.testutil.AwsRequestSigner;
import io.floci.core.docker.ContainerExec;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.json.JsonPath;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.awaitility.core.ConditionTimeoutException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.amp.AmpClient;
import software.amazon.awssdk.services.amp.model.ScraperComponent;
import software.amazon.awssdk.services.amp.model.ScraperComponentType;
import software.amazon.awssdk.services.amp.model.ScraperDescription;
import software.amazon.awssdk.services.amp.model.ScraperStatusCode;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.eks.EksClient;
import software.amazon.awssdk.services.eks.model.ClusterStatus;
import software.amazon.awssdk.services.opensearch.OpenSearchClient;
import software.amazon.awssdk.services.opensearch.model.CreateDomainRequest;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static io.floci.aws.services.aps.ApsSignedRequests.APS;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A scraper of a real cluster, as AWS runs one: a k3s cluster with private endpoint access in a VPC, a workspace on a
 * real Cortex, and a scraper whose collector, a Prometheus agent in the cluster's VPC, discovers the cluster's API
 * server through {@code kubernetes.default.svc}, scrapes it with the scraper's EKS token, and writes the samples to
 * the workspace signed as the scraper's service-linked role. A second job scrapes the API server over plain http,
 * which the API server refuses each time, so its failed scrapes reach the scraper's log group as AMP's
 * {@code COLLECTOR} events. Deleting the scraper removes its collector. A scraper of such a cluster writing to the
 * CloudWatch dataset runs AWS's OpenTelemetry collector instead, whose samples CloudWatch's PromQL answers under their
 * scraped names. A scraper of a VPC source with a managed Kafka exporter runs kafka_exporter beside its collector
 * against an MSK cluster's Redpanda broker, and writes the guide's consumer group metrics; one scraping an open
 * monitoring cluster's brokers at their addresses in their subnets writes each broker's node exporter metrics; one
 * with a managed OpenSearch exporter runs elasticsearch_exporter against an OpenSearch domain's node, and writes its
 * metrics under the guide's {@code opensearch_} names; one of a domain with fine-grained access control stays ACTIVE
 * while the domain's Security plugin refuses the exporter's unsigned reads. It pulls k3s, Cortex, Prometheus, the
 * collector, kafka_exporter, Redpanda, the node exporter, socat, elasticsearch_exporter and OpenSearch, so it runs
 * with the nightly checks.
 */
@QuarkusTest
@TestProfile(EksVpcNetworksProfile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
@Timeout(value = 10, unit = TimeUnit.MINUTES)
class ApsScraperDockerNightlyIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final AwsRequestSigner MONITORING = AwsRequestSigner.signedAs("test", "test", "monitoring")
            .inRegion(REGION);

    /**
     * The API server's endpoints, found as the user guide's sample configuration finds them: once over https with the
     * service account token, and once over plain http.
     */
    private static final String CONFIGURATION = """
            global:
              scrape_interval: 30s
            scrape_configs:
              - job_name: apiserver
                scheme: https
                authorization:
                  type: Bearer
                  credentials_file: /var/run/secrets/kubernetes.io/serviceaccount/token
                kubernetes_sd_configs:
                  - role: endpoints
                relabel_configs:
                  - source_labels: [__meta_kubernetes_namespace, __meta_kubernetes_service_name]
                    action: keep
                    regex: default;kubernetes
              - job_name: apiserver_http
                scheme: http
                kubernetes_sd_configs:
                  - role: endpoints
                relabel_configs:
                  - source_labels: [__meta_kubernetes_namespace, __meta_kubernetes_service_name]
                    action: keep
                    regex: default;kubernetes
            """;

    /**
     * The managed Kafka exporter's job, which Floci points at the exporter whatever its own targets, and another job
     * aimed at the exporter, which it refuses: at the loopback address it listens on, as a static target must be an IP
     * address.
     */
    private static final String KAFKA_CONFIGURATION = """
            global:
              scrape_interval: 30s
            scrape_configs:
              - job_name: kafka-exporter
              - job_name: kafka-exporter-again
                scheme: https
                tls_config:
                  insecure_skip_verify: true
                static_configs:
                  - targets: ["127.0.0.1:%s"]
            """.formatted(ManagedExporter.Kind.KAFKA.target().substring(
            ManagedExporter.Kind.KAFKA.target().lastIndexOf(':') + 1));

    /** The managed OpenSearch exporter's job, which has no targets of its own: "you do not specify scrape targets". */
    private static final String OPENSEARCH_CONFIGURATION = """
            global:
              scrape_interval: 30s
            scrape_configs:
              - job_name: opensearch-exporter
            """;

    @TestHTTPResource("/")
    URI endpoint;
    @Inject DockerClient docker;
    @Inject MskDnsRecordSource dnsRecordSource;
    @Inject MskService msk;
    @Inject RedpandaManager redpanda;

    @BeforeEach
    void requireImages() {
        DockerAvailability.assumeLinuxDocker(docker);
        SidecarContainersProfile.requireDockerAndImage("floci.services.eks.default-image");
        SidecarContainersProfile.requireDockerAndImage("floci.services.aps.cortex-image");
        SidecarContainersProfile.requireDockerAndImage("floci.services.aps.scraper-image");
        SidecarContainersProfile.requireDockerAndImage("floci.services.aps.cloudwatch-collector-image");
        SidecarContainersProfile.requireDockerAndImage("floci.services.aps.kafka-exporter-image");
        SidecarContainersProfile.requireDockerAndImage("floci.services.msk.default-image");
        SidecarContainersProfile.requireDockerAndImage("floci.services.msk.node-exporter-image");
        SidecarContainersProfile.requireDockerAndImage("floci.services.ec2.socat-image");
    }

    @Test
    void aScraperWritesTheClustersMetricsToTheWorkspaceAndLogsItsFailedScrapes() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        List<Runnable> cleanup = new ArrayList<>();
        Region region = Region.of(REGION);
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, region, endpoint);
             EksClient eks = AwsTestClients.create(EksClient.builder(), ACCOUNT, region, endpoint);
             AmpClient amp = AwsTestClients.create(AmpClient.builder(), ACCOUNT, region, endpoint)) {
            try {
                ClusterInVpc cluster = clusterInVpc(ec2, eks, "aps-scraper-" + suffix, "10.182", cleanup);
                String subnetId = cluster.subnetId();
                String clusterArn = cluster.arn();

                String workspaceId = amp.createWorkspace(r -> r.alias("scraper-nightly-" + suffix)).workspaceId();
                cleanup.add(() -> amp.deleteWorkspace(r -> r.workspaceId(workspaceId)));
                String workspaceArn = amp.describeWorkspace(r -> r.workspaceId(workspaceId)).workspace().arn();
                String logGroup = "/aws/vendedlogs/aps-scraper-nightly-" + suffix;
                LogsRequests.logs("CreateLogGroup", "{\"logGroupName\": \"" + logGroup + "\"}").then()
                        .statusCode(200);
                cleanup.add(() -> LogsRequests.logs("DeleteLogGroup", "{\"logGroupName\": \"" + logGroup + "\"}"));

                String scraperId = amp.createScraper(r -> r.alias("nightly-" + suffix)
                        .scrapeConfiguration(c -> c.configurationBlob(SdkBytes.fromUtf8String(CONFIGURATION)))
                        .source(s -> s.eksConfiguration(e -> e.clusterArn(clusterArn).subnetIds(subnetId)))
                        .destination(d -> d.ampConfiguration(a -> a.workspaceArn(workspaceArn)))).scraperId();
                cleanup.add(() -> amp.deleteScraper(r -> r.scraperId(scraperId)));
                amp.updateScraperLoggingConfiguration(r -> r.scraperId(scraperId)
                        .loggingDestination(d -> d.cloudWatchLogs(c -> c.logGroupArn(AwsArnUtils.Arn.of("logs",
                                REGION, ACCOUNT, "log-group:" + logGroup + ":*").toString())))
                        .scraperComponents(ScraperComponent.builder().type(ScraperComponentType.COLLECTOR).build()));

                await("scraper settled").atMost(Duration.ofMinutes(2)).pollInterval(Duration.ofSeconds(2))
                        .until(() -> describe(amp, scraperId).status().statusCode() != ScraperStatusCode.CREATING);
                ScraperDescription scraper = describe(amp, scraperId);
                assertEquals(ScraperStatusCode.ACTIVE, scraper.status().statusCode(), scraper.statusReason());
                assertThat(collectors(scraperId), hasSize(1));

                showingTheCollectorsLog(scraperId, () -> {
                    await("the API server's samples in the workspace").atMost(Duration.ofMinutes(2))
                            .pollInterval(Duration.ofSeconds(5))
                            .untilAsserted(() -> assertThat(up(workspaceId, "apiserver"), hasItem("1")));
                    await("the refused scrapes' samples").atMost(Duration.ofMinutes(1))
                            .pollInterval(Duration.ofSeconds(5))
                            .untilAsserted(() -> assertThat(up(workspaceId, "apiserver_http"), hasItem("0")));
                    await("a failed scrape's event").atMost(Duration.ofMinutes(1)).pollInterval(Duration.ofSeconds(5))
                            .untilAsserted(() -> assertThat(logEvents(logGroup, scraperId), hasItem(allOf(
                                    containsString("\"component\":\"COLLECTOR\""),
                                    containsString("\"message\":\"Scrape failed\""),
                                    containsString("\"scrape_pool\":\"apiserver_http\""),
                                    containsString("\"scrapeConfigId\":\"" + scraperId + "\"")))));
                });

                amp.deleteScraper(r -> r.scraperId(scraperId));
                amp.waiter().waitUntilScraperDeleted(r -> r.scraperId(scraperId));
                assertThat(collectors(scraperId), empty());
            } finally {
                // Each step runs whatever an earlier one threw; what is left is in the profile's resource namespace.
                for (Runnable step : cleanup.reversed()) {
                    try {
                        step.run();
                    } catch (RuntimeException ignored) {
                        // Best effort, as the deletions before it may have taken it already.
                    }
                }
            }
        }
    }

    @Test
    void aScraperWritesTheClustersMetricsToTheCloudWatchDatasetUnderTheirScrapedNames() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        List<Runnable> cleanup = new ArrayList<>();
        Region region = Region.of(REGION);
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, region, endpoint);
             EksClient eks = AwsTestClients.create(EksClient.builder(), ACCOUNT, region, endpoint);
             AmpClient amp = AwsTestClients.create(AmpClient.builder(), ACCOUNT, region, endpoint)) {
            try {
                ClusterInVpc cluster = clusterInVpc(ec2, eks, "aps-scraper-cw-" + suffix, "10.183", cleanup);
                String logGroup = "/aws/vendedlogs/aps-scraper-cw-nightly-" + suffix;
                LogsRequests.logs("CreateLogGroup", "{\"logGroupName\": \"" + logGroup + "\"}").then()
                        .statusCode(200);
                cleanup.add(() -> LogsRequests.logs("DeleteLogGroup", "{\"logGroupName\": \"" + logGroup + "\"}"));

                String scraperId = amp.createScraper(r -> r.alias("nightly-cw-" + suffix)
                        .scrapeConfiguration(c -> c.configurationBlob(SdkBytes.fromUtf8String(CONFIGURATION)))
                        .source(s -> s.eksConfiguration(e -> e.clusterArn(cluster.arn()).subnetIds(cluster.subnetId())))
                        .destination(d -> d.cloudWatchConfiguration(c -> c.datasetArn(AwsArnUtils.Arn.of("cloudwatch",
                                REGION, ACCOUNT, "dataset/default").toString())))).scraperId();
                cleanup.add(() -> amp.deleteScraper(r -> r.scraperId(scraperId)));
                amp.updateScraperLoggingConfiguration(r -> r.scraperId(scraperId)
                        .loggingDestination(d -> d.cloudWatchLogs(c -> c.logGroupArn(AwsArnUtils.Arn.of("logs",
                                REGION, ACCOUNT, "log-group:" + logGroup + ":*").toString())))
                        .scraperComponents(ScraperComponent.builder().type(ScraperComponentType.COLLECTOR).build()));

                await("scraper settled").atMost(Duration.ofMinutes(2)).pollInterval(Duration.ofSeconds(2))
                        .until(() -> describe(amp, scraperId).status().statusCode() != ScraperStatusCode.CREATING);
                ScraperDescription scraper = describe(amp, scraperId);
                assertEquals(ScraperStatusCode.ACTIVE, scraper.status().statusCode(), scraper.statusReason());
                assertThat(collectors(scraperId), hasSize(1));

                showingTheCollectorsLog(scraperId, () -> {
                    await("the API server's samples in CloudWatch").atMost(Duration.ofMinutes(2))
                            .pollInterval(Duration.ofSeconds(5))
                            .untilAsserted(() -> assertThat(cloudWatchValues("{\"up\", \"@resource.service.name\"="
                                    + "\"apiserver\"}"), hasItem("1")));
                    await("the refused scrapes' samples").atMost(Duration.ofMinutes(1))
                            .pollInterval(Duration.ofSeconds(5))
                            .untilAsserted(() -> assertThat(cloudWatchValues("{\"up\", \"@resource.service.name\"="
                                    + "\"apiserver_http\"}"), hasItem("0")));
                    // A counter keeps its _total, and its series carry the scraper's account as a resource attribute.
                    await("a counter under its scraped name").atMost(Duration.ofMinutes(1))
                            .pollInterval(Duration.ofSeconds(5))
                            .untilAsserted(() -> assertThat(cloudWatchValues("{\"apiserver_request_total\", "
                                    + "\"@resource.service.name\"=\"apiserver\", \"@resource.cloud.account.id\"=\""
                                    + ACCOUNT + "\"}"), not(empty())));
                    await("a failed scrape's event").atMost(Duration.ofMinutes(1)).pollInterval(Duration.ofSeconds(5))
                            .untilAsserted(() -> assertThat(logEvents(logGroup, scraperId), hasItem(allOf(
                                    containsString("\"component\":\"COLLECTOR\""),
                                    containsString("\"message\":\"Scrape failed\""),
                                    containsString("\"scrape_pool\":\"apiserver_http\""),
                                    containsString("\"scrapeConfigId\":\"" + scraperId + "\"")))));
                });

                amp.deleteScraper(r -> r.scraperId(scraperId));
                amp.waiter().waitUntilScraperDeleted(r -> r.scraperId(scraperId));
                assertThat(collectors(scraperId), empty());
            } finally {
                for (Runnable step : cleanup.reversed()) {
                    try {
                        step.run();
                    } catch (RuntimeException ignored) {
                        // Best effort, as the deletions before it may have taken it already.
                    }
                }
            }
        }
    }

    @Test
    void aScraperOfAVpcSourceWritesTheKafkaExportersConsumerGroupMetricsToTheWorkspace() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        List<Runnable> cleanup = new ArrayList<>();
        Region region = Region.of(REGION);
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, region, endpoint);
             AmpClient amp = AwsTestClients.create(AmpClient.builder(), ACCOUNT, region, endpoint)) {
            try {
                String vpcId = ec2.createVpc(r -> r.cidrBlock("10.184.0.0/16")).vpc().vpcId();
                cleanup.add(() -> ec2.deleteVpc(r -> r.vpcId(vpcId)));
                String subnetId = ec2.createSubnet(r -> r.vpcId(vpcId).cidrBlock("10.184.1.0/24")).subnet()
                        .subnetId();
                cleanup.add(() -> ec2.deleteSubnet(r -> r.subnetId(subnetId)));
                String groupId = ec2.createSecurityGroup(r -> r.vpcId(vpcId).groupName("collector-" + suffix)
                        .description("AMP collector")).groupId();
                cleanup.add(() -> ec2.deleteSecurityGroup(r -> r.groupId(groupId)));

                String clusterName = "aps-kafka-" + suffix;
                String clusterArn = given().contentType("application/json")
                        .body("{\"clusterName\": \"" + clusterName + "\", \"provisioned\": {"
                                + "\"kafkaVersion\": \"3.6.0\", \"brokerNodeGroupInfo\": {"
                                + "\"instanceType\": \"kafka.m5.large\", \"clientSubnets\": [\"" + subnetId + "\"]}, "
                                + "\"clientAuthentication\": {\"sasl\": {\"iam\": {\"enabled\": true}}}}}")
                        .when().post("/api/v2/clusters")
                        .then().statusCode(200)
                        .extract().path("clusterArn");
                cleanup.add(() -> given().delete("/v1/clusters/{clusterArn}", clusterArn));
                await("MSK cluster ACTIVE").atMost(Duration.ofMinutes(2)).pollInterval(Duration.ofSeconds(2))
                        .until(() -> "ACTIVE".equals(given().get("/api/v2/clusters/{clusterArn}", clusterArn)
                                .then().extract().path("clusterInfo.state")));
                String broker = docker.listContainersCmd().withLabelFilter(ContainerStorageHelper
                        .resourceIdentityLabels("msk", clusterName, ACCOUNT, REGION)).exec().getFirst().getId();
                await("topic created").atMost(Duration.ofMinutes(1)).pollInterval(Duration.ofSeconds(2))
                        .until(() -> rpk(broker, "rpk topic create orders -p 1").exitCode() == 0);
                assertEquals(0, rpk(broker, "printf 'a\\nb\\nc\\n' | rpk topic produce orders").exitCode());
                // A live member, as a group with none reports no offsets for the topics it consumes.
                String consumer = docker.execCreateCmd(broker).withCmd("rpk", "topic", "consume", "orders", "-g",
                        "payments").exec().getId();
                docker.execStartCmd(consumer).withDetach(true).exec(new ResultCallback.Adapter<>());
                // What the cluster's policy is decided on under IAM enforcement: the broker's own listing.
                MskCluster kafka = msk.getClusterForAccount(ACCOUNT, clusterArn).orElseThrow();
                assertThat(redpanda.listTopics(kafka).orElseThrow(), hasItem("orders"));
                await("the group listed").atMost(Duration.ofMinutes(1)).pollInterval(Duration.ofSeconds(2))
                        .until(() -> redpanda.listGroups(kafka).orElse(List.of()).contains("payments"));

                String workspaceId = amp.createWorkspace(r -> r.alias("scraper-kafka-nightly-" + suffix))
                        .workspaceId();
                cleanup.add(() -> amp.deleteWorkspace(r -> r.workspaceId(workspaceId)));
                String workspaceArn = amp.describeWorkspace(r -> r.workspaceId(workspaceId)).workspace().arn();
                String scraperId = amp.createScraper(r -> r.alias("nightly-kafka-" + suffix)
                        .scrapeConfiguration(c -> c.configurationBlob(SdkBytes.fromUtf8String(KAFKA_CONFIGURATION)))
                        .source(s -> s.vpcConfiguration(v -> v.subnetIds(subnetId).securityGroupIds(groupId)))
                        .exporters(e -> e.kafkaConfiguration(k -> k.clusterArn(clusterArn).topicFilter("^orders$")))
                        .destination(d -> d.ampConfiguration(a -> a.workspaceArn(workspaceArn)))).scraperId();
                cleanup.add(() -> amp.deleteScraper(r -> r.scraperId(scraperId)));

                await("scraper settled").atMost(Duration.ofMinutes(2)).pollInterval(Duration.ofSeconds(2))
                        .until(() -> describe(amp, scraperId).status().statusCode() != ScraperStatusCode.CREATING);
                ScraperDescription scraper = describe(amp, scraperId);
                assertEquals(ScraperStatusCode.ACTIVE, scraper.status().statusCode(), scraper.statusReason());
                assertThat("the collector and its exporter", collectors(scraperId), hasSize(2));

                showingTheCollectorsLog(scraperId, () -> {
                    await("the exporter's samples in the workspace").atMost(Duration.ofMinutes(2))
                            .pollInterval(Duration.ofSeconds(5))
                            .untilAsserted(() -> assertThat(up(workspaceId, ManagedExporter.Kind.KAFKA.job()),
                                    hasItem("1")));
                    // Catches: another job of the configuration reading the exporter, which reads more of the
                    // broker than the cluster's policy allows and keeps less only for its own job.
                    await("another job refused by the exporter").atMost(Duration.ofMinutes(1))
                            .pollInterval(Duration.ofSeconds(5))
                            .untilAsserted(() -> assertThat(up(workspaceId, "kafka-exporter-again"), hasItem("0")));
                    await("the group's live member").atMost(Duration.ofMinutes(1)).pollInterval(Duration.ofSeconds(5))
                            .untilAsserted(() -> assertThat(values(given().header("Authorization", APS),
                                    "/workspaces/" + workspaceId,
                                    "kafka_consumergroup_members{consumergroup=\"payments\"}"), hasItem("1")));
                    await("the group's lag on the topic").atMost(Duration.ofMinutes(1))
                            .pollInterval(Duration.ofSeconds(5))
                            .untilAsserted(() -> assertThat(values(given().header("Authorization", APS),
                                    "/workspaces/" + workspaceId,
                                    "kafka_consumergroup_lag{consumergroup=\"payments\", topic=\"orders\"}"),
                                    not(empty())));
                    await("the topic's partitions").atMost(Duration.ofMinutes(1)).pollInterval(Duration.ofSeconds(5))
                            .untilAsserted(() -> assertThat(values(given().header("Authorization", APS),
                                    "/workspaces/" + workspaceId, "kafka_topic_partitions{topic=\"orders\"}"),
                                    hasItem("1")));
                });

                amp.deleteScraper(r -> r.scraperId(scraperId));
                amp.waiter().waitUntilScraperDeleted(r -> r.scraperId(scraperId));
                assertThat(collectors(scraperId), empty());
            } finally {
                for (Runnable step : cleanup.reversed()) {
                    try {
                        step.run();
                    } catch (RuntimeException ignored) {
                        // Best effort, as the deletions before it may have taken it already.
                    }
                }
            }
        }
    }

    // Catches: open monitoring's node exporter not served at the brokers' addresses in their subnets, so a scraper in
    // the VPC reaches no broker, the names ListNodes reports not answering those addresses, or a deleted cluster
    // leaving its relays holding the subnets.
    @Test
    void aScraperOfAVpcSourceWritesTheNodeExporterMetricsOfEachBrokerOfAnOpenMonitoringCluster() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        List<Runnable> cleanup = new ArrayList<>();
        Region region = Region.of(REGION);
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, region, endpoint);
             AmpClient amp = AwsTestClients.create(AmpClient.builder(), ACCOUNT, region, endpoint)) {
            try {
                String vpcId = ec2.createVpc(r -> r.cidrBlock("10.185.0.0/16")).vpc().vpcId();
                cleanup.add(() -> ec2.deleteVpc(r -> r.vpcId(vpcId)));
                List<String> subnetIds = new ArrayList<>();
                for (String cidr : List.of("10.185.1.0/24", "10.185.2.0/24")) {
                    String subnetId = ec2.createSubnet(r -> r.vpcId(vpcId).cidrBlock(cidr)).subnet().subnetId();
                    cleanup.add(() -> ec2.deleteSubnet(r -> r.subnetId(subnetId)));
                    subnetIds.add(subnetId);
                }
                String groupId = ec2.createSecurityGroup(r -> r.vpcId(vpcId).groupName("collector-" + suffix)
                        .description("AMP collector")).groupId();
                cleanup.add(() -> ec2.deleteSecurityGroup(r -> r.groupId(groupId)));

                String clusterArn = given().contentType("application/json")
                        .body("{\"clusterName\": \"aps-node-" + suffix + "\", \"kafkaVersion\": \"3.6.0\", "
                                + "\"numberOfBrokerNodes\": 2, \"brokerNodeGroupInfo\": {"
                                + "\"instanceType\": \"kafka.m5.large\", \"clientSubnets\": [\"" + subnetIds.get(0)
                                + "\", \"" + subnetIds.get(1) + "\"]}, \"openMonitoring\": {\"prometheus\": {"
                                + "\"nodeExporter\": {\"enabledInBroker\": true}}}}")
                        .when().post("/v1/clusters")
                        .then().statusCode(200)
                        .extract().path("clusterArn");
                cleanup.add(() -> given().delete("/v1/clusters/{clusterArn}", clusterArn));
                await("MSK cluster ACTIVE").atMost(Duration.ofMinutes(2)).pollInterval(Duration.ofSeconds(2))
                        .until(() -> "ACTIVE".equals(given().get("/v1/clusters/{clusterArn}", clusterArn)
                                .then().extract().path("clusterInfo.state")));

                JsonPath nodes = given().get("/v1/clusters/{clusterArn}/nodes", clusterArn)
                        .then().statusCode(200).extract().jsonPath();
                assertEquals(subnetIds, nodes.getList("nodeInfoList.brokerNodeInfo.clientSubnet"));
                List<String> addresses = nodes.getList("nodeInfoList.brokerNodeInfo.clientVpcIpAddress");
                assertThat(addresses.get(0), startsWith("10.185.1."));
                assertThat(addresses.get(1), startsWith("10.185.2."));
                String secondBroker = nodes.getString("nodeInfoList[1].brokerNodeInfo.endpoints[0]");
                // Containers resolve these names through Floci's DNS server, which tests run natively do not serve
                // them, so the names are asked of the record source it consults.
                assertEquals(List.of(addresses.get(1)),
                        dnsRecordSource.resolveAuthoritative(secondBroker, 1).orElseThrow().addresses());
                assertEquals(addresses, dnsRecordSource.resolveAuthoritative(
                        secondBroker.substring("b-2.".length()), 1).orElseThrow().addresses());
                assertThrows(Ec2Exception.class, () -> ec2.deleteSubnet(r -> r.subnetId(subnetIds.get(1))),
                        "a broker's address holds its subnet");

                String workspaceId = amp.createWorkspace(r -> r.alias("scraper-node-nightly-" + suffix))
                        .workspaceId();
                cleanup.add(() -> amp.deleteWorkspace(r -> r.workspaceId(workspaceId)));
                String workspaceArn = amp.describeWorkspace(r -> r.workspaceId(workspaceId)).workspace().arn();
                String configuration = """
                        global:
                          scrape_interval: 30s
                        scrape_configs:
                          - job_name: msk-node
                            static_configs:
                              - targets: ['%s:11002', '%s:11002']
                        """.formatted(addresses.get(0), addresses.get(1));
                String scraperId = amp.createScraper(r -> r.alias("nightly-node-" + suffix)
                        .scrapeConfiguration(c -> c.configurationBlob(SdkBytes.fromUtf8String(configuration)))
                        .source(s -> s.vpcConfiguration(v -> v.subnetIds(subnetIds.get(0)).securityGroupIds(groupId)))
                        .destination(d -> d.ampConfiguration(a -> a.workspaceArn(workspaceArn)))).scraperId();
                cleanup.add(() -> amp.deleteScraper(r -> r.scraperId(scraperId)));
                await("scraper settled").atMost(Duration.ofMinutes(2)).pollInterval(Duration.ofSeconds(2))
                        .until(() -> describe(amp, scraperId).status().statusCode() != ScraperStatusCode.CREATING);
                ScraperDescription scraper = describe(amp, scraperId);
                assertEquals(ScraperStatusCode.ACTIVE, scraper.status().statusCode(), scraper.statusReason());

                showingTheCollectorsLog(scraperId, () -> {
                    await("both brokers' node exporters up").atMost(Duration.ofMinutes(2))
                            .pollInterval(Duration.ofSeconds(5))
                            .untilAsserted(() -> assertEquals(List.of("1", "1"), up(workspaceId, "msk-node")));
                    await("the brokers' CPU").atMost(Duration.ofMinutes(1)).pollInterval(Duration.ofSeconds(5))
                            .untilAsserted(() -> assertThat(values(given().header("Authorization", APS),
                                    "/workspaces/" + workspaceId, "node_cpu_seconds_total{job=\"msk-node\"}"),
                                    not(empty())));
                });

                amp.deleteScraper(r -> r.scraperId(scraperId));
                amp.waiter().waitUntilScraperDeleted(r -> r.scraperId(scraperId));
                given().delete("/v1/clusters/{clusterArn}", clusterArn).then().statusCode(200);
                assertTrue(dnsRecordSource.resolveAuthoritative(secondBroker, 1).isEmpty(),
                        "a deleted cluster's names are forgotten");
                ec2.deleteSubnet(r -> r.subnetId(subnetIds.get(1)));
            } finally {
                for (Runnable step : cleanup.reversed()) {
                    try {
                        step.run();
                    } catch (RuntimeException ignored) {
                        // Best effort, as the deletions before it may have taken it already.
                    }
                }
            }
        }
    }

    @Test
    void aScraperOfAVpcSourceWritesTheOpenSearchExportersMetricsUnderTheGuidesNames() {
        withAnOpenSearchScraper("10.185", domain -> { }, workspaceId -> {
            await("the exporter's samples in the workspace").atMost(Duration.ofMinutes(2))
                    .pollInterval(Duration.ofSeconds(5))
                    .untilAsserted(() -> assertThat(up(workspaceId, ManagedExporter.Kind.OPENSEARCH.job()),
                            hasItem("1")));
            await("the domain's node, under the guide's name").atMost(Duration.ofMinutes(1))
                    .pollInterval(Duration.ofSeconds(5))
                    .untilAsserted(() -> assertThat(values(given().header("Authorization", APS),
                            "/workspaces/" + workspaceId, "opensearch_cluster_health_number_of_nodes"), hasItem("1")));
            assertThat("no metric keeps the exporter's own name", values(given().header("Authorization", APS),
                    "/workspaces/" + workspaceId, "{__name__=~\"elasticsearch_.+\"}"), empty());
        });
    }

    @Test
    void aScraperOfADomainWithFineGrainedAccessControlStaysActiveWhileItsUnsignedReadsAreRefused() {
        withAnOpenSearchScraper("10.186", domain -> domain.advancedSecurityOptions(options -> options.enabled(true)
                .internalUserDatabaseEnabled(true)
                .masterUserOptions(user -> user.masterUserName("master").masterUserPassword("Master-Pass1!"))),
                workspaceId -> {
                    await("the exporter's samples in the workspace").atMost(Duration.ofMinutes(2))
                            .pollInterval(Duration.ofSeconds(5))
                            .untilAsserted(() -> assertThat(up(workspaceId, ManagedExporter.Kind.OPENSEARCH.job()),
                                    hasItem("1")));
                    await("the domain refusing the exporter's cluster info call").atMost(Duration.ofMinutes(1))
                            .pollInterval(Duration.ofSeconds(5))
                            .untilAsserted(() -> assertThat(values(given().header("Authorization", APS),
                                    "/workspaces/" + workspaceId, "opensearch_clusterinfo_up"), hasItem("0")));
                    assertThat("none of the domain's metrics", values(given().header("Authorization", APS),
                            "/workspaces/" + workspaceId, "opensearch_cluster_health_number_of_nodes"), empty());
                });
    }

    /**
     * Creates an OpenSearch domain with VPC access, in a VPC of its own ({@code prefix}.0.0/16), with what
     * {@code domain} adds to its request, and a scraper of that VPC whose managed OpenSearch exporter reads it, writing
     * to a new workspace. Once the scraper is ACTIVE with its collector and exporter running, runs {@code checks} on
     * the workspace's ID, then deletes the scraper and finds both gone.
     */
    private void withAnOpenSearchScraper(String prefix, Consumer<CreateDomainRequest.Builder> domain,
                                         Consumer<String> checks) {
        SidecarContainersProfile.requireDockerAndImage("floci.services.aps.opensearch-exporter-image");
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        List<Runnable> cleanup = new ArrayList<>();
        Region region = Region.of(REGION);
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, region, endpoint);
             AmpClient amp = AwsTestClients.create(AmpClient.builder(), ACCOUNT, region, endpoint);
             OpenSearchClient openSearch = AwsTestClients.create(OpenSearchClient.builder(), ACCOUNT, region,
                     endpoint)) {
            Throwable failure = null;
            try {
                String vpcId = ec2.createVpc(r -> r.cidrBlock(prefix + ".0.0/16")).vpc().vpcId();
                cleanup.add(() -> ec2.deleteVpc(r -> r.vpcId(vpcId)));
                String subnetId = ec2.createSubnet(r -> r.vpcId(vpcId).cidrBlock(prefix + ".1.0/24")).subnet()
                        .subnetId();
                cleanup.add(() -> ec2.deleteSubnet(r -> r.subnetId(subnetId)));
                String groupId = ec2.createSecurityGroup(r -> r.vpcId(vpcId).groupName("collector-" + suffix)
                        .description("AMP collector")).groupId();
                cleanup.add(() -> ec2.deleteSecurityGroup(r -> r.groupId(groupId)));

                String domainName = "aps-os-" + suffix;
                String domainArn = openSearch.createDomain(r -> {
                    r.domainName(domainName).engineVersion(OpenSearchVersions.DEFAULT_VERSION)
                            .vpcOptions(v -> v.subnetIds(subnetId).securityGroupIds(groupId));
                    domain.accept(r);
                }).domainStatus().arn();
                cleanup.add(() -> openSearch.deleteDomain(r -> r.domainName(domainName)));
                await("OpenSearch domain ready").atMost(Duration.ofMinutes(4)).pollInterval(Duration.ofSeconds(2))
                        .until(() -> !openSearch.describeDomain(r -> r.domainName(domainName)).domainStatus()
                                .processing());

                String workspaceId = amp.createWorkspace(r -> r.alias("scraper-opensearch-nightly-" + suffix))
                        .workspaceId();
                cleanup.add(() -> amp.deleteWorkspace(r -> r.workspaceId(workspaceId)));
                String workspaceArn = amp.describeWorkspace(r -> r.workspaceId(workspaceId)).workspace().arn();
                String scraperId = amp.createScraper(r -> r.alias("nightly-opensearch-" + suffix)
                        .scrapeConfiguration(c -> c.configurationBlob(
                                SdkBytes.fromUtf8String(OPENSEARCH_CONFIGURATION)))
                        .source(s -> s.vpcConfiguration(v -> v.subnetIds(subnetId).securityGroupIds(groupId)))
                        .exporters(e -> e.openSearchConfiguration(o -> o.domainArn(domainArn)))
                        .destination(d -> d.ampConfiguration(a -> a.workspaceArn(workspaceArn)))).scraperId();
                cleanup.add(() -> amp.deleteScraper(r -> r.scraperId(scraperId)));

                await("scraper settled").atMost(Duration.ofMinutes(2)).pollInterval(Duration.ofSeconds(2))
                        .until(() -> describe(amp, scraperId).status().statusCode() != ScraperStatusCode.CREATING);
                ScraperDescription scraper = describe(amp, scraperId);
                assertEquals(ScraperStatusCode.ACTIVE, scraper.status().statusCode(), scraper.statusReason());
                assertThat("the collector and its exporter", collectors(scraperId), hasSize(2));

                showingTheCollectorsLog(scraperId, () -> checks.accept(workspaceId));

                amp.deleteScraper(r -> r.scraperId(scraperId));
                cleanup.removeLast(); // The scraper's own step, which would find nothing left to delete.
                amp.waiter().waitUntilScraperDeleted(r -> r.scraperId(scraperId));
                assertThat(collectors(scraperId), empty());
            } catch (RuntimeException | Error e) {
                failure = e;
                throw e;
            } finally {
                cleanUp(cleanup, failure);
            }
        }
    }

    /**
     * Runs the cleanup {@code steps} in reverse, each whatever the ones before it did. A step that fails fails the test
     * once all have run, or, when the test failed already ({@code failure}), is added to that failure, which stays the
     * one reported.
     */
    private static void cleanUp(List<Runnable> steps, Throwable failure) {
        RuntimeException failed = null;
        for (Runnable step : steps.reversed()) {
            try {
                step.run();
            } catch (RuntimeException e) {
                if (failure != null) {
                    failure.addSuppressed(e);
                } else if (failed == null) {
                    failed = e;
                } else {
                    failed.addSuppressed(e);
                }
            }
        }
        if (failed != null) {
            throw failed;
        }
    }

    /** Runs {@code command} in a shell in the broker's container, where rpk reaches the broker. */
    private ContainerExec.Result rpk(String broker, String command) {
        return ContainerExec.run(docker, broker, new String[] {"sh", "-c", command}, 30);
    }

    /**
     * A VPC of {@code /16} at {@code prefix} with one subnet, and a cluster in it whose endpoint access includes
     * private, the user guide's prerequisite, once ACTIVE.
     */
    private static ClusterInVpc clusterInVpc(Ec2Client ec2, EksClient eks, String clusterName, String prefix,
                                             List<Runnable> cleanup) {
        String vpcId = ec2.createVpc(r -> r.cidrBlock(prefix + ".0.0/16")).vpc().vpcId();
        cleanup.add(() -> ec2.deleteVpc(r -> r.vpcId(vpcId)));
        String subnetId = ec2.createSubnet(r -> r.vpcId(vpcId).cidrBlock(prefix + ".1.0/24")).subnet().subnetId();
        cleanup.add(() -> ec2.deleteSubnet(r -> r.subnetId(subnetId)));
        String clusterArn = eks.createCluster(r -> r.name(clusterName)
                .roleArn(AwsArnUtils.Arn.global("aws", "iam", ACCOUNT, "role/eks-service-role").toString())
                .resourcesVpcConfig(v -> v.subnetIds(subnetId).endpointPrivateAccess(true)
                        .endpointPublicAccess(true))).cluster().arn();
        cleanup.add(() -> eks.deleteCluster(r -> r.name(clusterName)));
        await("cluster ACTIVE").atMost(Duration.ofMinutes(3)).pollInterval(Duration.ofSeconds(2))
                .until(() -> eks.describeCluster(r -> r.name(clusterName)).cluster().status() == ClusterStatus.ACTIVE);
        return new ClusterInVpc(subnetId, clusterArn);
    }

    private record ClusterInVpc(String subnetId, String arn) {
    }

    private static ScraperDescription describe(AmpClient amp, String scraperId) {
        return amp.describeScraper(r -> r.scraperId(scraperId)).scraper();
    }

    /**
     * Runs {@code steps}, failing with the collector's newest log lines when one times out: the run keeps no other
     * trace of what the agent saw.
     */
    private void showingTheCollectorsLog(String scraperId, Runnable steps) {
        try {
            steps.run();
        } catch (ConditionTimeoutException e) {
            throw new AssertionError(e.getMessage() + "\nThe collector's newest log lines:\n" + collectorLog(scraperId),
                    e);
        }
    }

    private String collectorLog(String scraperId) {
        StringBuffer out = new StringBuffer();
        for (String containerId : collectors(scraperId)) {
            try {
                docker.logContainerCmd(containerId).withStdOut(true).withStdErr(true).withTail(300)
                        .exec(new ResultCallback.Adapter<Frame>() {
                            @Override
                            public void onNext(Frame frame) {
                                out.append(new String(frame.getPayload(), StandardCharsets.UTF_8));
                            }
                        }).awaitCompletion(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                out.append("(interrupted while reading the log)");
            }
        }
        return out.toString();
    }

    /** The containers, running or not, whose name holds {@code scraperId}: its collector's and its exporter's. */
    private List<String> collectors(String scraperId) {
        return docker.listContainersCmd().withShowAll(true).withNameFilter(List.of(scraperId)).exec().stream()
                .map(Container::getId)
                .toList();
    }

    /** The values of {@code up} for {@code job}'s targets, as the workspace answers an instant query. */
    private static List<String> up(String workspaceId, String job) {
        return values(given().header("Authorization", APS), "/workspaces/" + workspaceId,
                "up{job=\"" + job + "\"}");
    }

    /** The values of {@code query}'s series, as CloudWatch's PromQL answers an instant query. */
    private static List<String> cloudWatchValues(String query) {
        return values(given().filter(MONITORING), "", query);
    }

    /** The values of {@code query}'s series, as the Prometheus-compatible API under {@code base} answers it. */
    private static List<String> values(RequestSpecification signed, String base, String query) {
        return signed.queryParam("query", query)
                .when().get(base + "/api/v1/query")
                .then().statusCode(200)
                .extract().path("data.result.collect { it.value[1] }");
    }

    /** The messages of the events in {@code logStream}; a stream that does not exist yet fails the assertion. */
    private static List<String> logEvents(String logGroup, String logStream) {
        return LogsRequests.logs("GetLogEvents", "{\"logGroupName\": \"" + logGroup + "\", \"logStreamName\": \""
                        + logStream + "\", \"startFromHead\": true}")
                .then().statusCode(200)
                .extract().path("events.message");
    }
}
