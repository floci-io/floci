package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;

/**
 * IMDS answers a source only for the instance that source is registered to: an unregistered source gets neither a
 * token nor metadata, with or without a valid token, and every relay that serves an instance is registered as the
 * source it calls from.
 */
@ResourceLock(ParallelLocks.PORTS)
class Ec2MetadataRegistrationTest {

    private static final String INSTANCE_ID = "i-0123456789abcdef0";
    private static final String INSTANCE_ID_PATH = "/latest/meta-data/instance-id";

    private Ec2MetadataTestFixture fixture = new Ec2MetadataTestFixture();

    @AfterEach
    void close() throws Exception {
        fixture.close();
    }

    @Test
    void anUnregisteredSourceGetsNoToken() throws Exception {
        fixture.startUnregistered(mock(EmulatorConfig.class, RETURNS_DEEP_STUBS));

        HttpResponse<String> token = fixture.putToken("60");

        assertEquals(404, token.statusCode());
        assertTrue(token.body().startsWith("Instance not found"), token.body());
        assertTrue(token.headers().firstValue(Ec2MetadataTestFixture.TTL_HEADER).isEmpty());
    }

    @Test
    void anUnregisteredSourceGetsNoMetadataWithOrWithoutAToken() throws Exception {
        fixture.start();
        String token = fixture.putToken("60").body();
        assertEquals(INSTANCE_ID, fixture.get(INSTANCE_ID_PATH, token).body());
        fixture.server().unregisterContainer(Ec2MetadataTestFixture.CALLER_IP, fixture.instance());

        for (String presented : new String[]{null, token, "not-a-token"}) {
            HttpResponse<String> response = fixture.get(INSTANCE_ID_PATH, presented);
            assertEquals(404, response.statusCode(), "token " + presented);
            assertFalse(response.body().contains(INSTANCE_ID), response.body());
        }
        HttpResponse<String> credentials = fixture.get("/latest/meta-data/iam/security-credentials/", token);
        assertEquals(404, credentials.statusCode());
        assertEquals(404, fixture.putToken("60").statusCode());
    }

    @Test
    void aRegisteredSourceIsServedOverImdsV1AndV2() throws Exception {
        fixture.start();

        HttpResponse<String> v1 = fixture.get(INSTANCE_ID_PATH, null);
        HttpResponse<String> token = fixture.putToken("60");
        HttpResponse<String> v2 = fixture.get(INSTANCE_ID_PATH, token.body());

        assertEquals(200, v1.statusCode());
        assertEquals(INSTANCE_ID, v1.body());
        assertEquals(200, token.statusCode());
        assertEquals(200, v2.statusCode());
        assertEquals(INSTANCE_ID, v2.body());
    }

    /** A helper namespace's private and transport addresses, as {@code Ec2ContainerManager} registers both. */
    @Test
    void eachProtectedNamespaceAddressServesItsInstance() throws Exception {
        fixture.startUnregistered(mock(EmulatorConfig.class, RETURNS_DEEP_STUBS));
        Instance instance = Ec2MetadataTestFixture.instance(INSTANCE_ID);
        fixture.server().registerContainer("10.0.1.10", INSTANCE_ID, instance);
        fixture.server().registerContainer(Ec2MetadataTestFixture.CALLER_IP, INSTANCE_ID, instance);

        assertServedOverV2(INSTANCE_ID);
    }

    /** A cluster node's pods reach IMDS through node NAT, from the node container's addresses. */
    @Test
    void aClusterNodeIsServedFromTheAddressesItsRegistrarReconciles() throws Exception {
        fixture.startUnregistered(mock(EmulatorConfig.class, RETURNS_DEEP_STUBS));
        Instance node = Ec2MetadataTestFixture.instance("i-0aaaaaaaaaaaaaaa1");
        fixture.server().reconcileClusterNodeAddresses(Set.of(Ec2MetadataTestFixture.CALLER_IP, "10.42.0.1"), node);

        assertServedOverV2("i-0aaaaaaaaaaaaaaa1");

        fixture.server().reconcileClusterNodeAddresses(Set.of("10.42.0.1"), node);
        assertEquals(404, fixture.putToken("60").statusCode());
    }

    /** A trusted relay (EMR's) names its caller, and the caller, not the relay, must be registered. */
    @Test
    void aTrustedRelayIsServedOnlyForARegisteredCaller() throws Exception {
        fixture.startUnregistered(mock(EmulatorConfig.class, RETURNS_DEEP_STUBS));
        Instance node = Ec2MetadataTestFixture.instance("i-0ccccccccccccccc3");
        fixture.server().trustForwarder(Ec2MetadataTestFixture.CALLER_IP, "172.30.0.7"::equals);
        fixture.server().reconcileClusterNodeAddresses(Set.of("172.30.0.7"), node);

        HttpResponse<String> token = fixture.forwarded("PUT", "/latest/api/token", "172.30.0.7", null);
        assertEquals(200, token.statusCode());
        HttpResponse<String> served = fixture.forwarded("GET", INSTANCE_ID_PATH, "172.30.0.7", token.body());
        assertEquals("i-0ccccccccccccccc3", served.body());

        // 172.30.0.8 is registered, but to an instance this relay does not serve: the header is ignored.
        fixture.server().registerContainer("172.30.0.8", "i-0ddddddddddddddd4", Ec2MetadataTestFixture.instance(
                "i-0ddddddddddddddd4"));
        assertEquals(404, fixture.forwarded("PUT", "/latest/api/token", "172.30.0.8", null).statusCode());
        assertEquals(404, fixture.forwarded("GET", INSTANCE_ID_PATH, "172.30.0.8", token.body()).statusCode());
        fixture.server().distrustForwarder(Ec2MetadataTestFixture.CALLER_IP);
        assertEquals(404, fixture.forwarded("GET", INSTANCE_ID_PATH, "172.30.0.7", token.body()).statusCode());
    }

    /** A forged X-Forwarded-For from a source that is no trusted relay is ignored, not honoured. */
    @Test
    void aForgedForwardedForFromAnUntrustedSourceIsIgnored() throws Exception {
        fixture.startUnregistered(mock(EmulatorConfig.class, RETURNS_DEEP_STUBS));
        Instance victim = Ec2MetadataTestFixture.instance("i-0eeeeeeeeeeeeeee5");
        fixture.server().registerContainer("172.30.0.9", victim.getInstanceId(), victim);

        // Unregistered itself, the source gets nothing for the address it names.
        assertEquals(404, fixture.forwarded("PUT", "/latest/api/token", "172.30.0.9", null).statusCode());
        HttpResponse<String> refused = fixture.forwarded("GET", INSTANCE_ID_PATH, "172.30.0.9", null);
        assertEquals(404, refused.statusCode());
        assertFalse(refused.body().contains(victim.getInstanceId()), refused.body());

        // Registered itself, the source is answered as its own instance, never as the one it names.
        Instance own = Ec2MetadataTestFixture.instance(INSTANCE_ID);
        fixture.server().registerContainer(Ec2MetadataTestFixture.CALLER_IP, INSTANCE_ID, own);
        HttpResponse<String> token = fixture.forwarded("PUT", "/latest/api/token", "172.30.0.9", null);
        assertEquals(INSTANCE_ID, fixture.forwarded("GET", INSTANCE_ID_PATH, "172.30.0.9", token.body()).body());
        assertEquals(INSTANCE_ID, fixture.forwarded("GET", INSTANCE_ID_PATH, "172.30.0.9", null).body());
    }

    @Test
    void aSourceOffLoopbackAndOffDockerNetworksGetsAnEmpty404() throws Exception {
        InetAddress address = assignedNonLoopbackAddress();
        fixture.startUnregistered(mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), address);
        String offSource = DocumentationRanges.rangeHoldingNoLocalAddress();
        fixture.server().dockerSubnetSource(() -> List.of(offSource));

        HttpResponse<String> token = fixture.putToken("60");
        HttpResponse<String> metadata = fixture.get(INSTANCE_ID_PATH, null);

        assertEquals(404, token.statusCode());
        assertEquals("", token.body());
        assertEquals(404, metadata.statusCode());
        assertEquals("", metadata.body());
    }

    @Test
    void aSourceOnADockerNetworkIsToldWhyItIsRefused() throws Exception {
        InetAddress address = assignedNonLoopbackAddress();
        fixture.startUnregistered(mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), address);
        // The kernel picks the source of a connection to a local address, so the subnet covers whichever it picks.
        fixture.server().dockerSubnetSource(() -> List.of("0.0.0.0/0"));

        HttpResponse<String> metadata = fixture.get(INSTANCE_ID_PATH, null);

        assertEquals(404, metadata.statusCode());
        assertTrue(metadata.body().startsWith("Instance not found: no EC2 instance is registered for source IP "),
                metadata.body());
    }

    @Test
    void aSourceIsRefusedSilentlyWhenDockerCannotListItsNetworks() throws Exception {
        InetAddress address = assignedNonLoopbackAddress();
        fixture.startUnregistered(mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), address);
        fixture.server().dockerSubnetSource(() -> {
            throw new IllegalStateException("Docker is not reachable");
        });

        HttpResponse<String> metadata = fixture.get(INSTANCE_ID_PATH, null);

        assertEquals(404, metadata.statusCode());
        assertEquals("", metadata.body());
    }

    /** Refusals that arrive while Docker's networks are being read wait for that one read, and each is told why. */
    @Test
    void refusalsDuringADockerReadShareItAndAreEachToldWhy() throws Exception {
        InetAddress address = assignedNonLoopbackAddress();
        fixture.startUnregistered(mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), address);
        AtomicInteger reads = new AtomicInteger();
        CountDownLatch release = new CountDownLatch(1);
        fixture.server().dockerSubnetSource(() -> {
            reads.incrementAndGet();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return List.of("0.0.0.0/0");
        });

        List<CompletableFuture<HttpResponse<String>>> answers = new ArrayList<>();
        // One thread per request, so all four are in flight however few cores the runner has.
        try (ExecutorService callers = Executors.newFixedThreadPool(4)) {
            for (int i = 0; i < 4; i++) {
                answers.add(CompletableFuture.supplyAsync(() -> {
                    try {
                        return fixture.get(INSTANCE_ID_PATH, null);
                    } catch (Exception e) {
                        throw new CompletionException(e);
                    }
                }, callers));
            }
            // Released only once all four wait for the read, so none can be answered from the snapshot it leaves.
            await("four refusals waiting for one Docker read").atMost(Duration.ofSeconds(5))
                    .pollInterval(Duration.ofMillis(10))
                    .until(() -> fixture.server().refusalsAwaitingDockerRead() == 4);
            release.countDown();

            for (CompletableFuture<HttpResponse<String>> answer : answers) {
                HttpResponse<String> metadata = answer.get(10, TimeUnit.SECONDS);
                assertEquals(404, metadata.statusCode());
                assertTrue(metadata.body().startsWith("Instance not found"), metadata.body());
            }
        }
        assertEquals(1, reads.get());
    }

    /**
     * One gate answers a source registered to no instance before any route: a bad TTL, the versioned token path, an
     * unknown path, a method IMDS doesn't serve and a body all get the same empty 404 and nothing else.
     */
    @Test
    void anUnregisteredSourceGetsOnlyTheEmpty404OnEveryRouteAndMethod() throws Exception {
        InetAddress address = assignedNonLoopbackAddress();
        fixture.startUnregistered(mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), address);
        String offSource = DocumentationRanges.rangeHoldingNoLocalAddress();
        fixture.server().dockerSubnetSource(() -> List.of(offSource));

        List<HttpResponse<String>> answers = List.of(
                fixture.putToken("0"),
                fixture.putToken("sixty"),
                fixture.send("PUT", "/2021-03-23/api/token", null),
                fixture.get("/no/such/path", null),
                fixture.send("DELETE", INSTANCE_ID_PATH, null),
                fixture.send("POST", "/latest/api/token", null),
                withBody("POST", "/latest/meta-data/", 64 * 1024));

        for (HttpResponse<String> answer : answers) {
            String request = answer.request().method() + " " + answer.request().uri().getPath();
            assertEquals(404, answer.statusCode(), request);
            assertEquals("", answer.body(), request);
            assertTrue(answer.headers().firstValue("content-type").isEmpty(), request);
            assertTrue(answer.headers().firstValue("allow").isEmpty(), request);
        }
    }

    @Test
    void anUnregisteredLoopbackSourceIsToldOnlyWhyItIsRefused() throws Exception {
        fixture.startUnregistered(mock(EmulatorConfig.class, RETURNS_DEEP_STUBS));

        for (HttpResponse<String> answer : List.of(fixture.putToken("0"),
                fixture.send("PUT", "/2021-03-23/api/token", null), fixture.get("/no/such/path", null))) {
            assertEquals(404, answer.statusCode());
            assertTrue(answer.body().startsWith("Instance not found"), answer.body());
        }
    }

    /**
     * A registered source keeps every answer it had: the TTL check, the router's 404 for the versioned token path and
     * an unknown category, and a body limit.
     */
    @Test
    void aRegisteredSourceKeepsTheRoutesOwnAnswers() throws Exception {
        fixture.start();

        assertEquals(400, fixture.putToken("0").statusCode());
        assertEquals(404, fixture.send("PUT", "/2021-03-23/api/token", null).statusCode());
        assertEquals(404, fixture.get("/latest/meta-data/no-such-category", null).statusCode());
        assertEquals(413, withBody("PUT", "/latest/api/token", 64 * 1024).statusCode());
        assertEquals(200, fixture.putToken("60").statusCode());
    }

    private HttpResponse<String> withBody(String method, String path, int bytes) throws Exception {
        HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        HttpRequest request = HttpRequest.newBuilder(URI.create(fixture.endpoint() + path))
                .timeout(Duration.ofSeconds(5)).header(Ec2MetadataTestFixture.TTL_HEADER, "60")
                .method(method, HttpRequest.BodyPublishers.ofByteArray(new byte[bytes])).build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private void assertServedOverV2(String instanceId) throws Exception {
        HttpResponse<String> token = fixture.putToken("60");
        assertEquals(200, token.statusCode());
        HttpResponse<String> served = fixture.get(INSTANCE_ID_PATH, token.body());
        assertEquals(200, served.statusCode());
        assertEquals(instanceId, served.body());
    }

    private static InetAddress assignedNonLoopbackAddress() throws SocketException {
        Optional<InetAddress> found = NetworkInterface.networkInterfaces()
                .filter(nic -> {
                    try {
                        return nic.isUp() && !nic.isLoopback();
                    } catch (SocketException e) {
                        return false;
                    }
                })
                .flatMap(NetworkInterface::inetAddresses)
                .filter(candidate -> candidate instanceof Inet4Address && !candidate.isLoopbackAddress()
                        && !candidate.isLinkLocalAddress())
                .findFirst();
        assumeTrue(found.isPresent(), "needs a non-loopback IPv4 interface address");
        return found.get();
    }
}
