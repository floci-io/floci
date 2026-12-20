package io.floci.aws.services.opensearch;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.docker.PortAllocator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.opensearch.model.Domain;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testutil.FreePorts;
import io.vertx.core.Vertx;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

// Its fronts listen on ports it picks free, and it holds one taken.
@ResourceLock(ParallelLocks.PORTS)
class OpenSearchSecurityFrontsTest {

    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final PortAllocator portAllocator = new PortAllocator();
    private Vertx vertx;
    private OpenSearchSecurityFronts fronts;
    private int[] ports;

    @BeforeEach
    void setUp() throws Exception {
        ports = FreePorts.anyInterfacePorts(2);
        // A range of one port, so a front that asked for a new port when it keeps one would find none.
        when(config.services().opensearch().fineGrainedAccessControl().proxyBasePort()).thenReturn(ports[0]);
        when(config.services().opensearch().fineGrainedAccessControl().proxyMaxPort()).thenReturn(ports[0]);
        when(config.hostname()).thenReturn(Optional.empty());
        vertx = Vertx.vertx();
        fronts = new OpenSearchSecurityFronts(vertx, mock(IamService.class), portAllocator, config);
    }

    @AfterEach
    void tearDown() throws Exception {
        fronts.stopAll();
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    @Test
    void aDomainKeepsItsFrontsPortWhenItsContainerStartsAgain() {
        Domain domain = domain();

        fronts.start(domain);
        assertEquals(ports[0], domain.getSecurityFrontPort());
        assertEquals(Optional.of("localhost:" + ports[0]), fronts.endpoint(domain));

        domain.setEndpoint("http://127.0.0.1:2");
        fronts.start(domain);
        assertEquals(ports[0], domain.getSecurityFrontPort());
        assertEquals(Optional.of("localhost:" + ports[0]), fronts.endpoint(domain));

        fronts.stop(domain);
        assertEquals(ports[0], domain.getSecurityFrontPort(), "kept, for the front to listen there again");
        assertEquals(Optional.of("localhost:" + ports[0]), fronts.endpoint(domain), "the same meanwhile");
    }

    @Test
    void aFrontStartsAgainOnThePortItsDomainKeptAndOnANewOneWhenThatIsTaken() throws Exception {
        Domain kept = domain();
        kept.setSecurityFrontPort(ports[1]);
        fronts.start(kept);
        assertEquals(ports[1], kept.getSecurityFrontPort(), "the endpoint Floci answered before it restarted");
        fronts.stop(kept);

        // Held from the start rather than bound again once the front lets go: rebinding a port just released fails
        // now and then while something else briefly holds it.
        try (ServerSocket taken = takenPortOtherThan(ports[0])) {
            Domain moved = domain();
            moved.setSecurityFrontPort(taken.getLocalPort());
            fronts.start(moved);
            assertEquals(ports[0], moved.getSecurityFrontPort());
            assertEquals(Optional.of("localhost:" + ports[0]), fronts.endpoint(moved));
        }
    }

    @Test
    void aFrontThatFindsNoFreePortLeavesTheDomainWithoutOne() {
        Domain first = domain();
        fronts.start(first);
        Domain second = domain("other");

        assertThrows(RuntimeException.class, () -> fronts.start(second));

        assertEquals(Optional.empty(), fronts.endpoint(second));
        assertTrue(fronts.endpoint(first).isPresent());
    }

    private static ServerSocket takenPortOtherThan(int range) throws IOException {
        ServerSocket taken = new ServerSocket(0);
        if (taken.getLocalPort() != range) {
            return taken;
        }
        try (taken) {
            return new ServerSocket(0);
        }
    }

    private static Domain domain() {
        return domain("secured");
    }

    private static Domain domain(String name) {
        Domain domain = new Domain();
        domain.setDomainName(name);
        domain.setArn(AwsArnUtils.Arn.of("es", "us-east-1", "000000000000", "domain/" + name).toString());
        domain.setSecurityPluginSigningKey("a2V5");
        domain.setEndpoint("http://127.0.0.1:1");
        return domain;
    }
}
