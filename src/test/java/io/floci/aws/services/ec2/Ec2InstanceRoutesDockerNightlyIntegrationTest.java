package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.services.ec2.net.VpcRoutes;
import io.floci.aws.testing.TestImages;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@link Ec2InstanceRoutes#script} run by {@link SecurityGroupFirewallManager#runInNamespace} in a real network
 * namespace: an instance's own, as without security group enforcement, and a firewall helper's, as with it.
 */
@QuarkusTest
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class Ec2InstanceRoutesDockerNightlyIntegrationTest {

    @Inject SecurityGroupFirewallManager firewall;
    @Inject ContainerLifecycleManager lifecycle;
    @Inject ContainerBuilder builder;
    @Inject DockerClient docker;

    @BeforeEach
    void requireLinuxDocker() {
        try {
            Assumptions.assumeTrue("linux".equalsIgnoreCase(docker.infoCmd().exec().getOsType()));
        } catch (Exception e) {
            Assumptions.abort("Docker daemon is unavailable");
        }
    }

    @Test
    void routesAreProgrammedIntoAnInstancesOwnNamespaceAndReconciled() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String network = null;
        String guest = null;
        String target = null;
        try {
            docker.createNetworkCmd().withName("floci-routes-" + suffix).exec();
            network = "floci-routes-" + suffix;
            guest = sleeper("floci-routes-guest-" + suffix, network);
            target = sleeper("floci-routes-target-" + suffix, network);

            assertRoutesProgrammedAndReconciled(guest, address(target, network));
        } finally {
            remove(guest);
            remove(target);
            if (network != null) {
                docker.removeNetworkCmd(network).exec();
            }
        }
    }

    @Test
    void routesAreProgrammedIntoAFirewallHelpersNamespace() {
        Assumptions.assumeTrue(firewall.enabled());
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String network = null;
        SecurityGroupFirewallManager.Namespace namespace = null;
        String target = null;
        try {
            docker.createNetworkCmd().withName("floci-routes-" + suffix).exec();
            network = "floci-routes-" + suffix;
            namespace = firewall.createNamespace("ec2", "routes-" + suffix, "000000000000", "us-east-1",
                    Optional.of(network), Map.of());
            target = sleeper("floci-routes-target-" + suffix, network);

            assertRoutesProgrammedAndReconciled(namespace.helperId(), address(target, network));
        } finally {
            remove(target);
            if (namespace != null) {
                firewall.removeProtectedNamespaceStrict("routes-" + suffix);
            }
            if (network != null) {
                docker.removeNetworkCmd(network).exec();
            }
        }
    }

    /**
     * A route through {@code gateway} is programmed with Floci's protocol; a later run without it deletes it, and
     * leaves a route the guest added itself, even to a destination Floci is then asked to route.
     */
    private void assertRoutesProgrammedAndReconciled(String namespaceOwner, String gateway) {
        ContainerExec.Result programmed = firewall.runInNamespace(namespaceOwner,
                Ec2InstanceRoutes.script(List.of(new VpcRoutes.Entry("10.99.0.0/16", gateway, "i-target"),
                        new VpcRoutes.Entry("192.0.2.7/32", gateway, "i-target"))), 60);
        assertEquals(0, programmed.exitCode(), programmed.summary());
        assertEquals("10.99.0.0/16 via " + gateway + " dev eth0\n192.0.2.7 via " + gateway + " dev eth0",
                flociRoutes(namespaceOwner));

        ContainerExec.Result guestsOwn = firewall.runInNamespace(namespaceOwner,
                "ip route add 10.98.0.0/16 via " + gateway, 30);
        assertEquals(0, guestsOwn.exitCode(), guestsOwn.summary());

        ContainerExec.Result reconciled = firewall.runInNamespace(namespaceOwner,
                Ec2InstanceRoutes.script(List.of(new VpcRoutes.Entry("192.0.2.7/32", gateway, "i-target"))), 60);
        assertEquals(0, reconciled.exitCode(), reconciled.summary());
        assertEquals("192.0.2.7 via " + gateway + " dev eth0", flociRoutes(namespaceOwner));
        assertEquals("10.98.0.0/16 via " + gateway + " dev eth0",
                firewall.runInNamespace(namespaceOwner, "ip -4 route show 10.98.0.0/16", 30).stdout().trim());

        // A destination the guest routes itself is kept as the guest set it, and reported.
        ContainerExec.Result kept = firewall.runInNamespace(namespaceOwner,
                Ec2InstanceRoutes.script(List.of(new VpcRoutes.Entry("10.98.0.0/16", gateway, "i-target"),
                        new VpcRoutes.Entry("192.0.2.7/32", gateway, "i-target"))), 60);
        assertEquals(0, kept.exitCode(), kept.summary());
        assertEquals("kept the route to 10.98.0.0/16 that is not Floci's", kept.stdout().trim());
        assertEquals("192.0.2.7 via " + gateway + " dev eth0", flociRoutes(namespaceOwner));
    }

    private String flociRoutes(String namespaceOwner) {
        ContainerExec.Result routes = firewall.runInNamespace(namespaceOwner,
                "ip -4 route show proto " + Ec2InstanceRoutes.ROUTE_PROTOCOL, 30);
        assertEquals(0, routes.exitCode(), routes.summary());
        return routes.stdout().trim().replaceAll(" +\n", "\n").replaceAll(" +$", "");
    }

    private String sleeper(String name, String network) {
        return lifecycle.createAndStart(builder.newContainer(TestImages.BUSYBOX)
                .withName(name)
                .withNetworkMode(network)
                .withEntrypoint(List.of("sleep"))
                .withCmd(List.of("600"))
                .build()).containerId();
    }

    private String address(String container, String network) {
        return docker.inspectContainerCmd(container).exec().getNetworkSettings().getNetworks().get(network)
                .getIpAddress();
    }

    private void remove(String container) {
        if (container != null) {
            lifecycle.removeIfExists(container);
        }
    }
}
