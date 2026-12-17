package io.floci.aws.testing;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.model.Container;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.SecurityGroupFirewallManager;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import io.floci.aws.services.ec2.net.VpcRoutes;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Filter;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Stand-in workloads on Docker-backed VPC networks, for the nightlies of the routers between VPCs and of the
 * addresses served in a VPC: each is a container on its VPC's network serving its client's address over HTTP, given
 * its subnet's routes as an EC2 instance is ({@link VpcRoutes#resolve}, then {@link VpcRoutes#script} in its
 * namespace). One per test; {@link #removeAll} in its {@code finally}.
 */
public final class VpcWorkloads {

    /** A stand-in workload: its container, and where it is. */
    public record Workload(String containerId, String accountId, String region, String vpcId, String subnetId,
                    String address) {}

    private final Ec2Service ec2;
    private final VpcNetworkManager networks;
    private final SecurityGroupFirewallManager firewall;
    private final ContainerLifecycleManager lifecycle;
    private final ContainerBuilder builder;
    private final DockerClient docker;
    private final String namePrefix;
    private final String namespace;
    private final List<Workload> workloads = new ArrayList<>();

    /**
     * Workloads named {@code namePrefix} and a name of the test's, in the test profile's Docker resource namespace
     * {@code namespace}.
     */
    public VpcWorkloads(Ec2Service ec2, VpcNetworkManager networks, SecurityGroupFirewallManager firewall,
                 ContainerLifecycleManager lifecycle, ContainerBuilder builder, DockerClient docker,
                 String namePrefix, String namespace) {
        this.ec2 = ec2;
        this.networks = networks;
        this.firewall = firewall;
        this.lifecycle = lifecycle;
        this.builder = builder;
        this.docker = docker;
        this.namePrefix = namePrefix;
        this.namespace = namespace;
    }

    /** A container on {@code vpcId}'s network serving, at {@code /cgi-bin/addr} on port 8080, its client's address. */
    public Workload start(String name, String accountId, String region, String vpcId, String subnetId) {
        String containerId = lifecycle.createAndStart(builder.newContainer(TestImages.BUSYBOX)
                .withName(namePrefix + name)
                .withEntrypoint(List.of("sh", "-c"))
                .withCmd(List.of("mkdir -p /www/cgi-bin"
                        + " && printf '#!/bin/sh\\necho Content-Type: text/plain\\necho\\necho $REMOTE_ADDR\\n'"
                        + " > /www/cgi-bin/addr && chmod +x /www/cgi-bin/addr && exec httpd -f -p 8080 -h /www"))
                .build()).containerId();
        String address = null;
        try {
            assertEquals(true, networks.attachContainer(accountId, region, vpcId, containerId));
            String network = networks.networkNameFor(accountId, region, vpcId).orElseThrow();
            address = docker.inspectContainerCmd(containerId).exec().getNetworkSettings().getNetworks().get(network)
                    .getIpAddress();
        } finally {
            workloads.add(new Workload(containerId, accountId, region, vpcId, subnetId, address));
        }
        return workloads.getLast();
    }

    /** Gives {@code workload} its subnet's routes, as an EC2 instance gets them. */
    public void program(Workload workload) {
        List<VpcRoutes.Entry> routes = RequestScopes.callAs(workload.accountId(), workload.region(),
                () -> VpcRoutes.resolve("test workload", workload.accountId(), workload.region(),
                        VpcRoutes.applicableTables(workload.vpcId(), List.of(workload.subnetId()),
                                ec2.describeRouteTables(workload.accountId(), workload.region(), List.of(),
                                        Map.of("vpc-id", List.of(workload.vpcId())))),
                        ec2, true));
        ContainerExec.Result result = firewall.runInNamespace(workload.containerId(),
                VpcRoutes.script(routes, List.of()), 60);
        assertEquals(0, result.exitCode(), result.summary());
    }

    public ContainerExec.Result fetch(Workload from, Workload to) {
        return run(from, "wget -q -T 5 -O - http://" + to.address() + ":8080/cgi-bin/addr");
    }

    /** The client address a workload answered with; its {@code httpd} writes an IPv4 one as IPv6-mapped. */
    public static String seen(ContainerExec.Result fetched) {
        assertEquals(0, fetched.exitCode(), fetched.summary());
        return fetched.stdout().trim().replaceAll("^\\[(::ffff:)?|]$", "");
    }

    public ContainerExec.Result run(Workload workload, String command) {
        return ContainerExec.run(docker, workload.containerId(), new String[]{"sh", "-c", command}, 30);
    }

    /** Removes every workload started. */
    public void removeAll() {
        workloads.forEach(workload -> lifecycle.removeIfExists(workload.containerId()));
    }

    /** What the routers of {@code component} in this namespace serve, by their {@code resourceLabel}. */
    public List<String> routers(String component, String resourceLabel) {
        return docker.listContainersCmd().withShowAll(true)
                .withLabelFilter(Map.of(ContainerStorageHelper.COMPONENT_LABEL, component))
                .exec().stream()
                .map(Container::getLabels)
                .filter(labels -> labels.get(resourceLabel) != null
                        && namespace.equals(labels.get("floci_namespace")))
                .map(labels -> labels.get(resourceLabel))
                .sorted()
                .toList();
    }

    /** The main route table of {@code vpcId}. */
    public static String mainTable(Ec2Client client, String vpcId) {
        return client.describeRouteTables(r -> r.filters(Filter.builder().name("vpc-id").values(vpcId).build(),
                        Filter.builder().name("association.main").values("true").build()))
                .routeTables().getFirst().routeTableId();
    }
}
