package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.ConnectToNetworkCmd;
import com.github.dockerjava.api.command.CreateNetworkCmd;
import com.github.dockerjava.api.command.DisconnectFromNetworkCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.InspectNetworkCmd;
import com.github.dockerjava.api.command.RemoveNetworkCmd;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.Network;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.ec2.net.Cidr4;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Answers.RETURNS_DEEP_STUBS;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The link of a peering attachment is a Docker network of its own on a free /29 of 169.254.0.0/17, internal to the
 * daemon and labelled with this deployment's owner, which each gateway's router joins at its end's address.
 */
class TransitGatewayPeeringLinksTest {

    private static final String ATTACHMENT = "tgw-attach-0123456789abcdef0";

    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final DockerClient docker = mock(DockerClient.class, RETURNS_DEEP_STUBS);
    private final CreateNetworkCmd create = mock(CreateNetworkCmd.class, RETURNS_SELF);
    private final ConnectToNetworkCmd connect = mock(ConnectToNetworkCmd.class, RETURNS_SELF);
    private TransitGatewayPeeringLinks links;

    @BeforeEach
    void setUp() {
        when(docker.createNetworkCmd()).thenReturn(create);
        when(docker.connectToNetworkCmd()).thenReturn(connect);
        links = new TransitGatewayPeeringLinks(config, docker);
    }

    /** From where the id points, the first /29 no network of the daemon overlaps. */
    @Test
    void aLinkTakesTheFirstFreeBlockFromWhereItsIdPoints() {
        Cidr4 first = TransitGatewayPeeringLinks.freeBlock(ATTACHMENT, List.of()).orElseThrow();
        Cidr4 next = Cidr4.parse(Cidr4.format(first.network() + 8) + "/29").orElseThrow();

        assertEquals(Optional.of(next), TransitGatewayPeeringLinks.freeBlock(ATTACHMENT,
                List.of(Cidr4.parse(Cidr4.format(first.network()) + "/30").orElseThrow())));
        assertEquals(Optional.empty(), TransitGatewayPeeringLinks.freeBlock(ATTACHMENT,
                List.of(Cidr4.parse("169.254.0.0/17").orElseThrow())));
        assertEquals(new TransitGatewayPeeringLinks.Ends("169.254.3.10", "169.254.3.11"),
                TransitGatewayPeeringLinks.ends(Cidr4.parse("169.254.3.8/29").orElseThrow()));
    }

    /**
     * Missing, the link is made, internal and labelled, past the blocks the daemon's networks have, and the router
     * joins it at the accepter's end; a router on the link of a peering it no longer has leaves it.
     */
    @Test
    void aRouterJoinsItsPeeringsLinkAtItsEndAndLeavesTheOthers() {
        String name = links.networkName(ATTACHMENT);
        String stale = links.networkName("tgw-attach-0fedcba9876543210");
        Map<String, String> own = ownLabels();
        Network staleLink = mock(Network.class);
        when(staleLink.getLabels()).thenReturn(own);
        InspectNetworkCmd inspect = mock(InspectNetworkCmd.class);
        InspectNetworkCmd missing = mock(InspectNetworkCmd.class);
        InspectNetworkCmd ofStale = mock(InspectNetworkCmd.class);
        when(docker.inspectNetworkCmd()).thenReturn(inspect);
        when(inspect.withNetworkId(anyString())).thenReturn(missing);
        when(inspect.withNetworkId(stale)).thenReturn(ofStale);
        when(missing.exec()).thenThrow(new NotFoundException("no such network"));
        when(ofStale.exec()).thenReturn(staleLink);
        Cidr4 first = TransitGatewayPeeringLinks.freeBlock(ATTACHMENT, List.of()).orElseThrow();
        Network taken = mock(Network.class);
        when(taken.getIpam()).thenReturn(new Network.Ipam().withConfig(
                new Network.Ipam.Config().withSubnet(first.toString())));
        when(docker.listNetworksCmd().exec()).thenReturn(List.of(taken));
        InspectContainerResponse router = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(router.getNetworkSettings().getNetworks()).thenReturn(Map.of("net-a", new ContainerNetwork(),
                stale, new ContainerNetwork()));
        when(docker.inspectContainerCmd("router").exec()).thenReturn(router);
        Cidr4 block = TransitGatewayPeeringLinks.freeBlock(ATTACHMENT, List.of(first)).orElseThrow();
        TransitGatewayPeeringLinks.Ends ends = TransitGatewayPeeringLinks.ends(block);

        assertEquals(Map.of(ATTACHMENT, ends), links.join("router", Map.of(ATTACHMENT, false)));

        verify(create).withName(name);
        verify(create).withInternal(true);
        ArgumentCaptor<Network.Ipam> ipam = ArgumentCaptor.forClass(Network.Ipam.class);
        verify(create).withIpam(ipam.capture());
        assertEquals(List.of(block.toString(), block.addressAt(1).orElseThrow()), List.of(
                ipam.getValue().getConfig().getFirst().getSubnet(),
                ipam.getValue().getConfig().getFirst().getGateway()));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> labels = ArgumentCaptor.forClass(Map.class);
        verify(create).withLabels(labels.capture());
        assertEquals(List.of(TransitGatewayPeeringLinks.COMPONENT, ATTACHMENT,
                        ContainerStorageHelper.ownerIdentity(config)),
                List.of(labels.getValue().get(ContainerStorageHelper.COMPONENT_LABEL),
                        labels.getValue().get(TransitGatewayPeeringLinks.ATTACHMENT_LABEL),
                        labels.getValue().get(ContainerStorageHelper.OWNER_LABEL)));
        ArgumentCaptor<ContainerNetwork> endpoint = ArgumentCaptor.forClass(ContainerNetwork.class);
        verify(connect).withNetworkId(name);
        verify(connect).withContainerNetwork(endpoint.capture());
        assertEquals(ends.accepter(), endpoint.getValue().getIpamConfig().getIpv4Address());
        verify(docker.disconnectFromNetworkCmd()).withNetworkId(stale);
        verify(docker.disconnectFromNetworkCmd(), never()).withNetworkId("net-a");
    }

    /**
     * A router left on a deleted peering's link, its update having failed, is taken off it first, or Docker refuses.
     */
    @Test
    void aLinkIsRemovedOnceTheRoutersLeftOnItAreTakenOff() {
        String name = links.networkName(ATTACHMENT);
        Map<String, String> labels = ownLabels();
        Network link = mock(Network.class);
        when(link.getName()).thenReturn(name);
        when(link.getLabels()).thenReturn(labels);
        when(link.getContainers()).thenReturn(Map.of("router", new Network.ContainerNetworkConfig()));
        when(docker.inspectNetworkCmd().withNetworkId(name).exec()).thenReturn(link);
        DisconnectFromNetworkCmd disconnect = mock(DisconnectFromNetworkCmd.class, RETURNS_SELF);
        when(docker.disconnectFromNetworkCmd()).thenReturn(disconnect);
        RemoveNetworkCmd remove = mock(RemoveNetworkCmd.class);
        when(docker.removeNetworkCmd(name)).thenReturn(remove);

        links.remove(ATTACHMENT);

        InOrder order = inOrder(disconnect, remove);
        order.verify(disconnect).withNetworkId(name);
        order.verify(disconnect).withContainerId("router");
        order.verify(disconnect).exec();
        order.verify(remove).exec();
    }

    /**
     * A network the router is on whose name looks like a link's, of a peering it doesn't have, but that isn't this
     * deployment's link by its labels, is left as it is, as a VPC network that isn't this deployment's is.
     */
    @Test
    void aRouterStaysOnANetworkNamedLikeALinkThatIsntOne() {
        String lookalike = links.networkName("tgw-attach-0fedcba9876543210");
        Network foreign = mock(Network.class);
        when(foreign.getLabels()).thenReturn(Map.of());
        when(docker.inspectNetworkCmd().withNetworkId(lookalike).exec()).thenReturn(foreign);
        InspectContainerResponse router = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(router.getNetworkSettings().getNetworks()).thenReturn(Map.of(lookalike, new ContainerNetwork()));
        when(docker.inspectContainerCmd("router").exec()).thenReturn(router);

        assertEquals(Map.of(), links.join("router", Map.of()));

        verify(docker, never()).disconnectFromNetworkCmd();
    }

    /** A network by the link's name that isn't this deployment's link is left as it is. */
    @Test
    void anotherNetworkByTheLinksNameIsLeftAlone() {
        String name = links.networkName(ATTACHMENT);
        Network foreign = mock(Network.class);
        when(foreign.getLabels()).thenReturn(Map.of());
        when(docker.inspectNetworkCmd().withNetworkId(name).exec()).thenReturn(foreign);

        links.remove(ATTACHMENT);

        verify(docker, never()).disconnectFromNetworkCmd();
        verify(docker, never()).removeNetworkCmd(anyString());
    }

    private Map<String, String> ownLabels() {
        return Map.of(ContainerStorageHelper.COMPONENT_LABEL, TransitGatewayPeeringLinks.COMPONENT,
                ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config));
    }
}
