package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.Network;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.ec2.net.Cidr4;
import org.jboss.logging.Logger;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * The links between the routers of two peered transit gateways ({@link TransitGatewayRouters}): a Docker network per
 * available peering attachment, internal to the daemon, which both gateways' routers join at fixed addresses, the
 * requester's at the second address of its block and the accepter's at the third, so each router's configuration knows
 * the other end's address without asking for it. Their tunnel to each other runs over it.
 *
 * <p>Each network takes a free /29 of {@value #POOL}, link-local addresses, which AWS refuses as a VPC's CIDR block,
 * so none of them is a VPC's. It is named after the attachment and labelled with this deployment's owner, so a
 * restarted Floci finds it again, and removes those of attachments deleted meanwhile.
 */
final class TransitGatewayPeeringLinks {

    private static final Logger LOG = Logger.getLogger(TransitGatewayPeeringLinks.class);

    static final String COMPONENT = "transit-gateway-peering-link";
    static final String ATTACHMENT_LABEL = "io.floci.ec2.transit-gateway-peering-attachment";
    /** Where the links' blocks come from: the lower half of 169.254.0.0/16, well clear of 169.254.169.254. */
    static final String POOL = "169.254.0.0/17";
    static final int PREFIX = 29;

    /** The addresses of the two ends of a link: the requester's router's and the accepter's. */
    record Ends(String requester, String accepter) {

        String own(boolean requesterSide) {
            return requesterSide ? requester : accepter;
        }

        String peer(boolean requesterSide) {
            return requesterSide ? accepter : requester;
        }
    }

    private final EmulatorConfig config;
    private final DockerClient dockerClient;

    TransitGatewayPeeringLinks(EmulatorConfig config, DockerClient dockerClient) {
        this.config = config;
        this.dockerClient = dockerClient;
    }

    /**
     * Joins the router {@code containerId} to the link of each peering attachment of {@code peerings} (each with
     * whether the router's gateway is its requester), made when missing, at its end's address, and takes it off the
     * links of attachments not among them: networks named like a link that are this deployment's links by their
     * labels, as {@code VpcNetworkManager.leaveVpcNetwork} checks a VPC network's before a router leaves it. A link it
     * can't join is left out and logged: the router routes the rest.
     *
     * @return the ends of each link the router is on now, by attachment
     */
    Map<String, Ends> join(String containerId, Map<String, Boolean> peerings) {
        Map<String, ContainerNetwork> joined;
        try {
            joined = networksOf(containerId);
        } catch (RuntimeException e) {
            LOG.warnv("Transit gateway peering attachments {0} carry no traffic: the networks of router {1} could not "
                    + "be read: {2}", peerings.keySet(), containerId, e.getMessage());
            return Map.of();
        }
        String prefix = networkName("");
        for (String network : List.copyOf(joined.keySet())) {
            if (network.startsWith(prefix) && !peerings.containsKey(network.substring(prefix.length()))
                    && isOurLink(network)) {
                disconnect(network, containerId);
            }
        }
        Map<String, Ends> links = new LinkedHashMap<>();
        peerings.forEach((attachmentId, requester) -> {
            Optional<Ends> ends = ensureNetwork(attachmentId);
            if (ends.isEmpty()) {
                return;
            }
            String network = networkName(attachmentId);
            String own = ends.get().own(requester);
            ContainerNetwork current = joined.get(network);
            try {
                if (current != null && !own.equals(current.getIpAddress())) {
                    disconnect(network, containerId);
                    current = null;
                }
                if (current == null) {
                    dockerClient.connectToNetworkCmd()
                            .withContainerId(containerId)
                            .withNetworkId(network)
                            .withContainerNetwork(new ContainerNetwork()
                                    .withIpamConfig(new ContainerNetwork.Ipam().withIpv4Address(own)))
                            .exec();
                }
                links.put(attachmentId, ends.get());
            } catch (RuntimeException e) {
                LOG.warnv("Transit gateway peering attachment {0} carries no traffic: router {1} could not join its "
                        + "link {2} at {3}: {4}", attachmentId, containerId, network, own, e.getMessage());
            }
        });
        return links;
    }

    /**
     * Removes the link of the peering attachment {@code attachmentId}, after taking off it any router still on it, as
     * one whose update failed would be.
     */
    void remove(String attachmentId) {
        String name = networkName(attachmentId);
        try {
            Network network = dockerClient.inspectNetworkCmd().withNetworkId(name).exec();
            if (!ours(network)) {
                LOG.warnv("Left network {0} in place for deleted transit gateway peering attachment {1}: it isn't "
                        + "its link", name, attachmentId);
                return;
            }
            removeNetwork(network);
        } catch (NotFoundException expected) {
            // Never made, or removed already.
        } catch (RuntimeException e) {
            LOG.warnv("Could not remove transit gateway peering link {0}: {1}", name, e.getMessage());
        }
    }

    /**
     * Removes the links of this deployment whose attachment isn't among {@code active}, after taking off them any
     * router still on them: one of an attachment deleted while Floci was down, or every one, as Floci's state is reset.
     */
    void retainOnly(Collection<String> active) {
        try {
            List<Network> listed = dockerClient.listNetworksCmd()
                    .withFilter("label", List.of(ContainerStorageHelper.COMPONENT_LABEL + "=" + COMPONENT,
                            ContainerStorageHelper.OWNER_LABEL + "=" + ContainerStorageHelper.ownerIdentity(config)))
                    .exec();
            for (Network network : listed) {
                String attachmentId = network.getLabels() == null ? null : network.getLabels().get(ATTACHMENT_LABEL);
                if (attachmentId != null && active.contains(attachmentId)) {
                    continue;
                }
                removeNetwork(dockerClient.inspectNetworkCmd().withNetworkId(network.getId()).exec());
            }
        } catch (RuntimeException e) {
            LOG.warnv("Could not list the transit gateway peering links a previous run left: {0}", e.getMessage());
        }
    }

    /**
     * The link of {@code attachmentId}, made on a free block of {@value #POOL} when missing; empty when it can't be.
     */
    private synchronized Optional<Ends> ensureNetwork(String attachmentId) {
        String name = networkName(attachmentId);
        try {
            Network existing = dockerClient.inspectNetworkCmd().withNetworkId(name).exec();
            Optional<Cidr4> block = subnets(existing).stream().findFirst();
            if (block.isEmpty() || !ours(existing)) {
                LOG.warnv("Transit gateway peering attachment {0} carries no traffic: a network that isn't its link is "
                        + "named {1}; remove that network for the attachment to carry traffic", attachmentId, name);
                return Optional.empty();
            }
            return Optional.of(ends(block.get()));
        } catch (NotFoundException expected) {
            // None yet: made below.
        } catch (RuntimeException e) {
            LOG.warnv("Transit gateway peering attachment {0} carries no traffic: its link {1} could not be looked "
                    + "up: {2}", attachmentId, name, e.getMessage());
            return Optional.empty();
        }
        try {
            Set<Cidr4> taken = new HashSet<>();
            dockerClient.listNetworksCmd().exec().forEach(network -> taken.addAll(subnets(network)));
            Optional<Cidr4> block = freeBlock(attachmentId, taken);
            if (block.isEmpty()) {
                LOG.warnv("Transit gateway peering attachment {0} carries no traffic: no /{1} of {2} is free for its "
                        + "link", attachmentId, PREFIX, POOL);
                return Optional.empty();
            }
            Map<String, String> labels = new HashMap<>(ContainerStorageHelper.defaultLabels(config));
            labels.put(ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config));
            labels.put(ContainerStorageHelper.SERVICE_LABEL, "ec2");
            labels.put(ContainerStorageHelper.COMPONENT_LABEL, COMPONENT);
            labels.put(ContainerStorageHelper.RESOURCE_ID_LABEL, attachmentId);
            labels.put(ATTACHMENT_LABEL, attachmentId);
            dockerClient.createNetworkCmd()
                    .withName(name)
                    .withDriver("bridge")
                    // Between the two routers only: nothing on it leaves the daemon.
                    .withInternal(true)
                    .withIpam(new Network.Ipam().withConfig(new Network.Ipam.Config()
                            .withSubnet(block.get().toString())
                            .withGateway(block.get().addressAt(1).orElseThrow())))
                    .withLabels(labels)
                    .exec();
            LOG.infov("Created link {0} ({1}) of transit gateway peering attachment {2}", name, block.get(),
                    attachmentId);
            return Optional.of(ends(block.get()));
        } catch (RuntimeException e) {
            LOG.warnv("Transit gateway peering attachment {0} carries no traffic: its link {1} could not be made: {2}",
                    attachmentId, name, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * The first /{@value #PREFIX} of {@value #POOL} overlapping none of {@code taken}, from a place the attachment's
     * id picks, so links made at once by Floci deployments sharing a daemon seldom try the same one.
     */
    static Optional<Cidr4> freeBlock(String attachmentId, Collection<Cidr4> taken) {
        Cidr4 pool = Cidr4.parse(POOL).orElseThrow();
        long size = 1L << (32 - PREFIX);
        int count = (int) (pool.size() / size);
        int start = Math.floorMod(attachmentId.hashCode(), count);
        for (int i = 0; i < count; i++) {
            long network = pool.network() + (long) ((start + i) % count) * size;
            Cidr4 block = Cidr4.parse(Cidr4.format(network) + "/" + PREFIX).orElseThrow();
            if (taken.stream().noneMatch(block::overlaps)) {
                return Optional.of(block);
            }
        }
        return Optional.empty();
    }

    /** The ends of the link on {@code block}: past the network address and Docker's gateway at the first. */
    static Ends ends(Cidr4 block) {
        return new Ends(block.addressAt(2).orElseThrow(), block.addressAt(3).orElseThrow());
    }

    String networkName(String attachmentId) {
        return ContainerStorageHelper.dockerName(config, "tgw-link-" + config.port() + "-"
                + Objects.requireNonNull(attachmentId));
    }

    private Map<String, ContainerNetwork> networksOf(String containerId) {
        InspectContainerResponse inspect = dockerClient.inspectContainerCmd(containerId).exec();
        return inspect.getNetworkSettings() == null || inspect.getNetworkSettings().getNetworks() == null
                ? Map.of() : inspect.getNetworkSettings().getNetworks();
    }

    private static List<Cidr4> subnets(Network network) {
        if (network.getIpam() == null || network.getIpam().getConfig() == null) {
            return List.of();
        }
        return network.getIpam().getConfig().stream()
                .map(Network.Ipam.Config::getSubnet)
                .filter(Objects::nonNull)
                .map(Cidr4::parse)
                .flatMap(Optional::stream)
                .toList();
    }

    private void disconnect(String network, String containerId) {
        try {
            dockerClient.disconnectFromNetworkCmd().withNetworkId(network).withContainerId(containerId)
                    .withForce(true).exec();
        } catch (NotFoundException expected) {
            // Off it already, or the network is gone.
        } catch (RuntimeException e) {
            LOG.warnv("Could not take router {0} off transit gateway peering link {1}: {2}", containerId, network,
                    e.getMessage());
        }
    }

    /**
     * Whether the network {@code name} is a link of this deployment's, by its labels; not when it is gone, or can't be
     * looked up (logged), so a network that may be someone else's is left as it is.
     */
    private boolean isOurLink(String name) {
        try {
            return ours(dockerClient.inspectNetworkCmd().withNetworkId(name).exec());
        } catch (NotFoundException expected) {
            // Gone: nothing to leave.
            return false;
        } catch (RuntimeException e) {
            LOG.warnv("Left network {0} in place: it could not be looked up: {1}", name, e.getMessage());
            return false;
        }
    }

    /** Whether {@code network} is a link of this deployment's, by its labels. */
    private boolean ours(Network network) {
        Map<String, String> labels = network.getLabels() == null ? Map.of() : network.getLabels();
        return COMPONENT.equals(labels.get(ContainerStorageHelper.COMPONENT_LABEL))
                && ContainerStorageHelper.ownerIdentity(config).equals(labels.get(ContainerStorageHelper.OWNER_LABEL));
    }

    /** Removes {@code network} once every container on it is taken off, as Docker refuses it otherwise. */
    private void removeNetwork(Network network) {
        Map<String, Network.ContainerNetworkConfig> endpoints = network.getContainers();
        if (endpoints != null) {
            endpoints.keySet().forEach(containerId -> disconnect(network.getName(), containerId));
        }
        removeNetwork(network.getName());
    }

    private void removeNetwork(String name) {
        try {
            dockerClient.removeNetworkCmd(name).exec();
            LOG.infov("Removed transit gateway peering link {0}", name);
        } catch (NotFoundException expected) {
            // Removed already.
        } catch (RuntimeException e) {
            LOG.warnv("Could not remove transit gateway peering link {0}: {1}", name, e.getMessage());
        }
    }
}
