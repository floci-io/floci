package io.floci.aws.services.aps;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.exception.NotModifiedException;
import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import com.github.dockerjava.api.model.Volume;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.TestDockerClients;
import io.floci.aws.testutil.FreePorts;
import io.restassured.RestAssured;
import org.awaitility.core.ConditionTimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.parallel.ResourceLock;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.amp.AmpClient;
import software.amazon.awssdk.services.amp.model.ScraperDescription;
import software.amazon.awssdk.services.amp.model.ScraperStatusCode;
import software.amazon.awssdk.services.ec2.Ec2Client;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static io.floci.aws.services.aps.ApsSignedRequests.APS;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A scraper of an MSK cluster's open monitoring, run by Floci in a container of its own with the Docker socket, as a
 * user's Docker setup runs it. There Floci's DNS server answers the containers Floci launches, so the collector finds
 * the brokers as the AMP user guide has it find them, by a {@code dns_sd_configs} job of type {@code A} on the
 * cluster's own name and port 11002, and writes each broker's node exporter metrics to the workspace.
 *
 * <p>A nightly check: it runs the image {@code nightly.checks.floci-image} names, which the nightly workflow builds
 * from the pull request's own code, and pulls Cortex, Prometheus, Redpanda, the node exporter and socat.
 */
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
// Bounded waits: the cluster, the scraper and the samples, each of up to two minutes, past the default two.
@Timeout(value = 10, unit = TimeUnit.MINUTES)
@ResourceLock(ParallelLocks.PORTS)
class ApsScraperFlociContainerNightlyIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final Region REGION = Region.US_EAST_1;
    private static final int FLOCI_PORT = 4566;
    private static final Duration FLOCI_START = Duration.ofMinutes(3);

    private final List<Runnable> cleanup = new ArrayList<>();
    private DockerClient docker;
    private String flociContainer;
    /** Floci's resource namespace, which every container, network and volume it makes is named with. */
    private String namespace;
    private URI endpoint;

    // Floci's health check alone may take FLOCI_START, three minutes.
    @BeforeEach
    @Timeout(value = 4, unit = TimeUnit.MINUTES)
    void startFloci() throws InterruptedException, IOException {
        // Enabled, the check needs both: without either it fails rather than pass having run nothing.
        String image = System.getProperty("nightly.checks.floci-image");
        assertNotNull(image, "the nightly check needs -Dnightly.checks.floci-image naming the Floci image to run");
        assertTrue(DockerAvailability.isAvailable(), "the nightly check needs a Docker daemon");
        docker = TestDockerClients.local();
        cleanup.add(() -> {
            try {
                docker.close();
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        });

        namespace = "aps-dns-" + UUID.randomUUID().toString().substring(0, 8);
        int hostPort = FreePorts.anyInterfacePort();
        ExposedPort flociPort = ExposedPort.tcp(FLOCI_PORT);
        flociContainer = docker.createContainerCmd(image)
                .withName("floci-nightly-" + namespace)
                .withEnv("FLOCI_DOCKER_RESOURCE_NAMESPACE=" + namespace)
                .withExposedPorts(flociPort)
                .withHostConfig(HostConfig.newHostConfig()
                        .withBinds(new Bind("/var/run/docker.sock", new Volume("/var/run/docker.sock")))
                        .withPortBindings(new PortBinding(Ports.Binding.bindIpAndPort("127.0.0.1", hostPort),
                                flociPort)))
                .exec()
                .getId();
        cleanup.add(this::removeLeftovers);
        cleanup.add(this::stopFloci);
        docker.startContainerCmd(flociContainer).exec();
        awaitHealthy(hostPort);

        // A plain JUnit class has no Quarkus test setup to point RestAssured at Floci; the reset undoes it.
        endpoint = URI.create("http://localhost:" + hostPort);
        RestAssured.baseURI = "http://localhost";
        RestAssured.port = hostPort;
        RestAssuredJsonUtils.configureAwsContentTypes();
        cleanup.add(RestAssured::reset);
    }

    // Every action runs even when one before it fails: a Floci that no longer answers still has its container, and
    // the ones it made, removed. assertAll reports each failure.
    @AfterEach
    void tearDown() {
        List<Executable> actions = new ArrayList<>();
        for (int i = cleanup.size() - 1; i >= 0; i--) {
            actions.add(cleanup.get(i)::run);
        }
        assertAll("cleanup", actions);
    }

    // Catches: the brokers' names not answered by the DNS server the collector is given, the cluster's own name not
    // answering with every broker, or a name answering an address no node exporter is reached at.
    @Test
    void aScraperFindsTheBrokersByTheClustersNameAndWritesEachOnesNodeExporterMetrics() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, REGION, endpoint);
             AmpClient amp = AwsTestClients.create(AmpClient.builder(), ACCOUNT, REGION, endpoint)) {
            String vpcId = ec2.createVpc(r -> r.cidrBlock("10.186.0.0/16")).vpc().vpcId();
            List<String> subnetIds = new ArrayList<>();
            for (String cidr : List.of("10.186.1.0/24", "10.186.2.0/24")) {
                subnetIds.add(ec2.createSubnet(r -> r.vpcId(vpcId).cidrBlock(cidr)).subnet().subnetId());
            }
            String groupId = ec2.createSecurityGroup(r -> r.vpcId(vpcId).groupName("collector-" + suffix)
                    .description("AMP collector")).groupId();

            String clusterArn = given().contentType("application/json")
                    .body("{\"clusterName\": \"aps-dns-" + suffix + "\", \"kafkaVersion\": \"3.6.0\", "
                            + "\"numberOfBrokerNodes\": 2, \"brokerNodeGroupInfo\": {"
                            + "\"instanceType\": \"kafka.m5.large\", \"clientSubnets\": [\"" + subnetIds.get(0)
                            + "\", \"" + subnetIds.get(1) + "\"]}, \"openMonitoring\": {\"prometheus\": {"
                            + "\"nodeExporter\": {\"enabledInBroker\": true}}}}")
                    .when().post("/v1/clusters")
                    .then().statusCode(200)
                    .extract().path("clusterArn");
            await("MSK cluster ACTIVE").atMost(Duration.ofMinutes(2)).pollInterval(Duration.ofSeconds(2))
                    .until(() -> "ACTIVE".equals(given().get("/v1/clusters/{clusterArn}", clusterArn)
                            .then().extract().path("clusterInfo.state")));
            String firstBroker = given().get("/v1/clusters/{clusterArn}/nodes", clusterArn)
                    .then().statusCode(200)
                    .extract().path("nodeInfoList[0].brokerNodeInfo.endpoints[0]");
            String clusterName = firstBroker.substring("b-1.".length());

            String workspaceId = amp.createWorkspace(r -> r.alias("scraper-dns-nightly-" + suffix)).workspaceId();
            String workspaceArn = amp.describeWorkspace(r -> r.workspaceId(workspaceId)).workspace().arn();
            String configuration = """
                    global:
                      scrape_interval: 30s
                    scrape_configs:
                      - job_name: msk-node
                        dns_sd_configs:
                          - names: ['%s']
                            type: A
                            port: 11002
                    """.formatted(clusterName);
            String scraperId = amp.createScraper(r -> r.alias("nightly-dns-" + suffix)
                    .scrapeConfiguration(c -> c.configurationBlob(SdkBytes.fromUtf8String(configuration)))
                    .source(s -> s.vpcConfiguration(v -> v.subnetIds(subnetIds.get(0)).securityGroupIds(groupId)))
                    .destination(d -> d.ampConfiguration(a -> a.workspaceArn(workspaceArn)))).scraperId();
            await("scraper settled").atMost(Duration.ofMinutes(2)).pollInterval(Duration.ofSeconds(2))
                    .until(() -> describe(amp, scraperId).status().statusCode() != ScraperStatusCode.CREATING);
            ScraperDescription scraper = describe(amp, scraperId);
            assertEquals(ScraperStatusCode.ACTIVE, scraper.status().statusCode(), scraper.statusReason());

            try {
                await("both brokers' node exporters up").atMost(Duration.ofMinutes(2))
                        .pollInterval(Duration.ofSeconds(5))
                        .untilAsserted(() -> assertEquals(List.of("1", "1"),
                                values(workspaceId, "up{job=\"msk-node\"}")));
            } catch (ConditionTimeoutException e) {
                throw new AssertionError(e.getMessage() + "\nThe collector's newest log lines:\n"
                        + log(scraperId) + "\nFloci's newest log lines:\n" + log(flociContainer), e);
            }
            assertTrue(values(workspaceId, "node_cpu_seconds_total{job=\"msk-node\"}").size() > 1,
                    "each broker's CPU");
        }
    }

    private static ScraperDescription describe(AmpClient amp, String scraperId) {
        return amp.describeScraper(r -> r.scraperId(scraperId)).scraper();
    }

    /** The values of {@code query}'s series, as the workspace answers an instant query. */
    private static List<String> values(String workspaceId, String query) {
        return given().header("Authorization", APS).queryParam("query", query)
                .when().get("/workspaces/" + workspaceId + "/api/v1/query")
                .then().statusCode(200)
                .extract().path("data.result.collect { it.value[1] }");
    }

    private void awaitHealthy(int hostPort) {
        HttpClient http = HttpClient.newHttpClient();
        URI health = URI.create("http://localhost:" + hostPort + "/_floci/health");
        await("Floci's container to answer its health check")
                .atMost(FLOCI_START)
                .pollInterval(Duration.ofSeconds(1))
                .ignoreExceptions()
                .until(() -> http.send(HttpRequest.newBuilder(health).build(),
                        HttpResponse.BodyHandlers.discarding()).statusCode() == 200);
    }

    // Floci's container is stopped as a user stops it, which removes the containers and networks it made.
    private void stopFloci() {
        try {
            docker.stopContainerCmd(flociContainer).withTimeout(60).exec();
        } catch (NotFoundException | NotModifiedException expected) {
            // Gone, or stopped already: nothing to stop.
        } finally {
            try {
                docker.removeContainerCmd(flociContainer).withForce(true).withRemoveVolumes(true).exec();
            } catch (NotFoundException expected) {
                // Gone already.
            }
        }
    }

    // What a stop left, as one that timed out or a Floci that crashed leaves it, removed by its namespace after
    // Floci's own container: containers first, as they hold the networks and volumes.
    private void removeLeftovers() {
        for (Container container : docker.listContainersCmd().withShowAll(true)
                .withNameFilter(List.of(namespace)).exec()) {
            try {
                docker.removeContainerCmd(container.getId()).withForce(true).withRemoveVolumes(true).exec();
            } catch (NotFoundException expected) {
                // Removed meanwhile.
            }
        }
        docker.listNetworksCmd().exec().stream()
                .filter(network -> network.getName().contains(namespace))
                .forEach(network -> {
                    try {
                        docker.removeNetworkCmd(network.getId()).exec();
                    } catch (NotFoundException expected) {
                        // Removed meanwhile.
                    }
                });
        // Docker answers no list at all when it has no volume.
        Optional.ofNullable(docker.listVolumesCmd().exec().getVolumes()).orElse(List.of()).stream()
                .filter(volume -> volume.getName().contains(namespace))
                .forEach(volume -> {
                    try {
                        docker.removeVolumeCmd(volume.getName()).exec();
                    } catch (NotFoundException expected) {
                        // Removed meanwhile.
                    }
                });
    }

    /** The newest lines of the log of {@code container}, or of the containers whose name holds it. */
    private String log(String container) {
        StringBuilder out = new StringBuilder();
        List<String> ids = container.equals(flociContainer) ? List.of(container)
                : docker.listContainersCmd().withShowAll(true).withNameFilter(List.of(container)).exec().stream()
                        .map(Container::getId).toList();
        for (String id : ids) {
            try {
                docker.logContainerCmd(id).withStdOut(true).withStdErr(true).withTail(200)
                        .exec(new ResultCallback.Adapter<Frame>() {
                            @Override
                            public void onNext(Frame frame) {
                                out.append(new String(frame.getPayload(), StandardCharsets.UTF_8));
                            }
                        })
                        .awaitCompletion(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                out.append("(interrupted while reading the log)");
            }
        }
        return out.toString();
    }
}
