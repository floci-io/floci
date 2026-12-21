package io.floci.aws.services.eks;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.services.ec2.SecurityGroupFirewallManager;
import io.floci.aws.services.ec2.net.VpcRoutes;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.TestImages;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@link EksVpcRouteProgramming#script} run by {@link SecurityGroupFirewallManager#runInNamespace} in a container's
 * network namespace, as a cluster's server container is programmed.
 */
@QuarkusTest
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class EksVpcRouteProgrammingDockerNightlyIntegrationTest {

    /** Where the namespace reaches "Floci" in this test: an address no route but the guarded one covers. */
    private static final List<String> FLOCI = List.of("192.0.2.200");

    @Inject SecurityGroupFirewallManager firewall;
    @Inject ContainerLifecycleManager lifecycle;
    @Inject ContainerBuilder builder;
    @Inject DockerClient docker;

    @BeforeEach
    void requireLinuxDocker() {
        DockerAvailability.assumeLinuxDocker(docker);
    }

    /**
     * A route an earlier Floci set, with the kernel's protocol, listed in its record or to a destination due, is
     * deleted; the cluster's routes are set with Floci's protocol, except one covering where the container reaches
     * Floci; a later run without a route deletes it.
     */
    @Test
    void theServerContainersRoutesAreProgrammedAndAnEarlierFlocisAreDeleted() {
        String container = null;
        try {
            container = lifecycle.createAndStart(builder.newContainer(TestImages.BUSYBOX)
                    .withName("floci-eks-routes-" + UUID.randomUUID().toString().substring(0, 8))
                    .withEntrypoint(List.of("sleep"))
                    .withCmd(List.of("600"))
                    .build()).containerId();
            String gateway = run(container, "ip -4 route show default | awk '{print $3}'").stdout().trim();
            run(container, "ip route add 10.123.0.0/16 via " + gateway);
            // One an earlier Floci set but didn't record, covering where the container reaches Floci.
            run(container, "ip route add 192.0.2.0/24 via " + gateway);

            List<EksVpcRouteProgramming.VpcRouteEntry> due = List.of(
                    new EksVpcRouteProgramming.VpcRouteEntry("10.124.0.0/16", gateway),
                    new EksVpcRouteProgramming.VpcRouteEntry("192.0.2.0/24", gateway));
            ContainerExec.Result programmed = firewall.runInNamespace(container, EksVpcRouteProgramming.script(due,
                    List.of("10.123.0.0/16", "10.124.0.0/16", "192.0.2.0/24"), FLOCI), 60);
            assertEquals(0, programmed.exitCode(), programmed.summary());
            // Its stdout and stderr lines, in either order.
            assertEquals(Stream.of("left out the route to 192.0.2.0/24: it covers an address the namespace reaches Floci at",
                    "set the route to 10.124.0.0/16").sorted().toList(),
                programmed.stdout().trim().lines().sorted().toList());
            // What Floci records the node holds: the route set, not the one left out.
            assertEquals(List.of(EksVpcRouteProgramming.scriptEntries(due).get(0)),
                    VpcRoutes.setBy(EksVpcRouteProgramming.scriptEntries(due), programmed.stdout()));
            assertEquals("", run(container, "ip -4 route show 10.123.0.0/16").stdout().trim());
            assertEquals("", run(container, "ip -4 route show 192.0.2.0/24").stdout().trim());
            assertEquals("10.124.0.0/16 via " + gateway + " dev eth0", flociRoutes(container));

            // A name guarded only when it resolves, which this one doesn't, leaves the routes as they are.
            ContainerExec.Result unresolvable = firewall.runInNamespace(container, EksVpcRouteProgramming.script(List.of(
                    new EksVpcRouteProgramming.VpcRouteEntry("10.124.0.0/16", gateway)),
                    List.of(), FLOCI, List.of("nothing.invalid")), 60);
            assertEquals(0, unresolvable.exitCode(), unresolvable.summary());
            assertEquals("10.124.0.0/16 via " + gateway + " dev eth0", flociRoutes(container));

            ContainerExec.Result cleared = firewall.runInNamespace(container,
                    EksVpcRouteProgramming.script(List.of(), List.of(), FLOCI), 60);
            assertEquals(0, cleared.exitCode(), cleared.summary());
            assertEquals("", flociRoutes(container));
        } finally {
            if (container != null) {
                lifecycle.removeIfExists(container);
            }
        }
    }

    private ContainerExec.Result run(String container, String script) {
        ContainerExec.Result result = firewall.runInNamespace(container, script, 30);
        assertEquals(0, result.exitCode(), result.summary());
        return result;
    }

    private String flociRoutes(String container) {
        return run(container, "ip -4 route show proto " + VpcRoutes.ROUTE_PROTOCOL).stdout().trim()
                .replaceAll(" +\n", "\n").replaceAll(" +$", "");
    }
}
