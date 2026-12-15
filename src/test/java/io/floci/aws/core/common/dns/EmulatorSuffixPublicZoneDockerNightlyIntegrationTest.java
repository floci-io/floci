package io.floci.aws.core.common.dns;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.core.common.docker.DockerBridgeAddress;
import io.floci.aws.core.common.docker.DockerHostResolver;
import io.floci.aws.core.common.docker.ImageCacheService;
import io.floci.aws.services.dsql.DsqlClusterFixture;
import io.floci.aws.services.dsql.dataplane.DsqlEndpoint;
import io.floci.aws.services.route53.Route53DnsRecordSource;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.TestImages;
import io.quarkus.test.junit.QuarkusTest;
import io.vertx.core.Vertx;
import io.vertx.core.datagram.DatagramSocket;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.route53.Route53Client;
import software.amazon.awssdk.services.route53.model.ChangeAction;
import software.amazon.awssdk.services.route53.model.RRType;
import software.amazon.awssdk.services.route53.model.ResourceRecord;
import software.amazon.awssdk.services.route53.model.ResourceRecordSet;

import java.net.URI;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A public hosted zone named like Floci's own suffix, as a CDK app whose local stage domain is
 * {@code localhost.floci.io} creates, leaves the names Floci serves under it resolvable from a
 * container, the suffix itself included, which is the host of the {@code AWS_ENDPOINT_URL} every
 * container Floci launches calls it on. An address record the zone holds there answers as Floci too,
 * as AWS answers its own endpoint names whatever public zone an account names like them.
 */
@QuarkusTest
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class EmulatorSuffixPublicZoneDockerNightlyIntegrationTest {

    private static final String SUFFIX = EmbeddedDnsServer.DEFAULT_SUFFIX;
    private static final String REGION = "us-east-1";

    @Inject
    Route53DnsRecordSource records;
    @Inject
    DockerClient docker;
    @Inject
    DockerBridgeAddress bridge;
    @Inject
    ImageCacheService images;
    @Inject
    Vertx vertx;
    @Inject
    EmulatorConfig config;
    @Inject
    DockerHostResolver dockerHost;
    @Inject
    TlsCertificateManager tlsCertificates;
    @Inject
    DsqlEndpoint dsqlEndpoint;

    @ConfigProperty(name = "quarkus.http.test-port", defaultValue = "0")
    int httpPort;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void flociNamesUnderAPublicZoneNamedLikeTheSuffixResolveFromAContainer() throws Exception {
        assumeTrue(DockerAvailability.isAvailable(), "Docker is required");
        String address = bridge.resolve().orElse(null);
        assumeTrue(address != null, "A local Docker bridge is required");
        DsqlClusterFixture cluster = new DsqlClusterFixture(httpPort, dsqlEndpoint);
        cleanup.register(cluster::delete);
        cluster.create(docker);
        String clusterEndpoint = cluster.clusterEndpoint();
        assertEquals(cluster.identifier() + ".dsql." + DsqlClusterFixture.REGION + "." + SUFFIX, clusterEndpoint);

        Route53Client route53 = AwsTestClients.create(Route53Client.builder(), "test", Region.US_EAST_1);
        cleanup.register(route53::close);
        String zone = route53.createHostedZone(request -> request.name(SUFFIX)
                .callerReference(UUID.randomUUID().toString())).hostedZone().id();
        cleanup.register(() -> route53.deleteHostedZone(request -> request.id(zone)));
        String plain = "plain." + SUFFIX;
        createRecord(route53, zone, plain, RRType.A, "192.0.2.10");
        createRecord(route53, zone, SUFFIX, RRType.TXT, "\"v=spf1 include:amazonses.com ~all\"");
        createRecord(route53, zone, SUFFIX, RRType.MX, "10 inbound-smtp.us-east-1.amazonaws.com");

        EmbeddedDnsServer dns = new EmbeddedDnsServer(List.of(), List.of(records));
        DatagramSocket socket = dns.listen(vertx, address, 0).toCompletionStage().toCompletableFuture()
                .get(10, TimeUnit.SECONDS);
        cleanup.register(() -> socket.close().toCompletionStage().toCompletableFuture()
                .orTimeout(10, TimeUnit.SECONDS).join());
        String endpointHost = URI.create(new ContainerReachableEndpoint(config, dockerHost, dns, tlsCertificates, 0)
                .baseUrl()).getHost();
        assertEquals(SUFFIX, endpointHost);
        String guest = startGuest();
        int port = socket.localAddress().port();

        for (String name : List.of(endpointHost, clusterEndpoint, "uploads.s3." + SUFFIX,
                "sts." + REGION + "." + SUFFIX, plain)) {
            DnsTestQuery.assertAddress(DnsTestQuery.queryGuest(docker, guest, name, address, port), address, name);
        }
    }

    private void createRecord(Route53Client route53, String zone, String name, RRType type, String value) {
        ResourceRecordSet record = ResourceRecordSet.builder().name(name).type(type).ttl(60L)
                .resourceRecords(ResourceRecord.builder().value(value).build()).build();
        DnsTestQuery.change(route53, zone, ChangeAction.CREATE, record);
        cleanup.register(() -> DnsTestQuery.change(route53, zone, ChangeAction.DELETE, record));
    }

    private String startGuest() {
        images.ensureImageExists(TestImages.PYTHON_ALPINE);
        String id = docker.createContainerCmd(TestImages.PYTHON_ALPINE).withCmd("sleep", "300").exec().getId();
        cleanup.register(() -> docker.removeContainerCmd(id).withForce(true).exec());
        docker.startContainerCmd(id).exec();
        return id;
    }
}
