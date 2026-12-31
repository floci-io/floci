package io.floci.aws.testing;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.ec2.AmiImageResolver;
import io.floci.aws.services.ec2.Ec2ContainerManager;
import io.floci.aws.services.ec2.Ec2ImageCatalog;
import io.floci.aws.services.ec2.Ec2InstanceTypeCatalog;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.TransitGatewayVpcAttachment;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;
import io.floci.aws.services.ram.RamService;
import jakarta.enterprise.context.ContextNotActiveException;
import jakarta.enterprise.inject.Instance;

import java.time.Clock;
import java.util.List;
import java.util.Optional;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A mock-mode {@link Ec2Service} over in-memory storage for account 000000000000, for unit tests
 * that drive the service directly: containers, port forwarding and images are mocks, so nothing
 * leaves the JVM. {@link #securityGroup} builds a group for a test that mocks the service instead.
 */
public final class Ec2ServiceFixtures {

    public static final String ACCOUNT = "000000000000";

    private Ec2ServiceFixtures() {
    }

    public static Ec2Service mockModeService() {
        return mockModeService(new InMemoryStorageFactory(ACCOUNT));
    }

    /** As {@link #mockModeService()}, its images from the real catalog, which gives each its root device. */
    public static Ec2Service realCatalogService() {
        Ec2ImageCatalog catalog = new Ec2ImageCatalog();
        return new Ec2Service(mockModeConfig(), mock(Ec2ContainerManager.class), mock(Ec2PortForwardManager.class),
                new AmiImageResolver(catalog), catalog, new Ec2InstanceTypeCatalog(),
                new InMemoryStorageFactory(ACCOUNT));
    }

    /** Over {@code storage}, for a test that builds a second service on the same stores. */
    public static Ec2Service mockModeService(InMemoryStorageFactory storage) {
        return new Ec2Service(mockModeConfig(), mock(Ec2ContainerManager.class), mock(Ec2PortForwardManager.class),
                mock(AmiImageResolver.class), mock(Ec2ImageCatalog.class), new Ec2InstanceTypeCatalog(),
                storage);
    }

    /**
     * Called as the account of {@code context}, which a test switches between calls, over stores scoped to it, and
     * reading the RAM shares a gateway of another account is seen through from {@code ramService}.
     */
    public static Ec2Service mockModeService(RequestContext context, RamService ramService) {
        Instance<RequestContext> contexts = requestContexts(context);
        return mockModeService(new InMemoryStorageFactory(ACCOUNT, contexts), contexts, ramService);
    }

    /**
     * Over {@code storage}, called as the account {@code contexts} resolves to, and reading RAM shares from
     * {@code ramService}, which may be null: for a test that prepares a store, or seeds it, before the service reads it.
     */
    public static Ec2Service mockModeService(InMemoryStorageFactory storage, Instance<RequestContext> contexts,
                                             RamService ramService) {
        return new Ec2Service(mockModeConfig(), mock(Ec2ContainerManager.class), mock(Ec2PortForwardManager.class),
                mock(AmiImageResolver.class), mock(Ec2ImageCatalog.class), new Ec2InstanceTypeCatalog(),
                storage, contexts, ramService);
    }

    /** A bean as CDI hands it out, resolving to {@code bean}. */
    @SuppressWarnings("unchecked")
    public static <T> Instance<T> resolving(T bean) {
        Instance<T> beans = mock(Instance.class);
        when(beans.isResolvable()).thenReturn(true);
        when(beans.get()).thenReturn(bean);
        return beans;
    }

    /** A request-scoped bean as CDI hands it out outside a request: none. */
    @SuppressWarnings("unchecked")
    public static <T> Instance<T> outsideRequest() {
        Instance<T> beans = mock(Instance.class);
        when(beans.get()).thenThrow(new ContextNotActiveException());
        return beans;
    }

    /** The request-scoped {@link RequestContext} as CDI hands it out, resolving to {@code context}. */
    @SuppressWarnings("unchecked")
    public static Instance<RequestContext> requestContexts(RequestContext context) {
        Instance<RequestContext> contexts = mock(Instance.class);
        when(contexts.isResolvable()).thenReturn(true);
        when(contexts.get()).thenReturn(context);
        return contexts;
    }

    /** With every date the service stamps or decides from read from {@code clock}. */
    public static Ec2Service mockModeService(Clock clock) {
        return new Ec2Service(mockModeConfig(), mock(Ec2ContainerManager.class), mock(Ec2PortForwardManager.class),
                mock(AmiImageResolver.class), mock(Ec2ImageCatalog.class), new Ec2InstanceTypeCatalog(),
                new InMemoryStorageFactory(ACCOUNT), clock);
    }

    private static EmulatorConfig mockModeConfig() {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.Ec2ServiceConfig ec2 = mock(EmulatorConfig.Ec2ServiceConfig.class);
        when(config.defaultAccountId()).thenReturn(ACCOUNT);
        when(config.services()).thenReturn(services);
        when(services.ec2()).thenReturn(ec2);
        when(ec2.mock()).thenReturn(true);
        when(ec2.mockPublicAddresses()).thenReturn(EmulatorConfig.Ec2ServiceConfig.MockPublicAddresses.NONE);
        when(ec2.mockPublicAddress()).thenReturn(Optional.empty());
        return config;
    }

    /**
     * Attaches a new VPC of the calling account, {@code vpcCidr}, a /16, to the transit gateway {@code gatewayId} through
     * one new subnet: the VPC's {@code .1.0/24} in the Region's first zone.
     */
    public static TransitGatewayVpcAttachment attachNewVpc(Ec2Service service, String region, String gatewayId,
                                                           String vpcCidr) {
        return attachNewVpc(service, region, gatewayId, vpcCidr, List.of());
    }

    /** As {@link #attachNewVpc(Ec2Service, String, String, String)}, with the attachment tagged {@code tags}. */
    public static TransitGatewayVpcAttachment attachNewVpc(Ec2Service service, String region, String gatewayId,
                                                           String vpcCidr, List<Tag> tags) {
        String vpcId = service.createVpc(region, vpcCidr, false).getVpcId();
        String subnetId = service.createSubnet(region, vpcId, vpcCidr.replace(".0.0/16", ".1.0/24"), region + "a")
                .getSubnetId();
        return service.createTransitGatewayVpcAttachment(region, gatewayId, vpcId, List.of(subnetId), null, tags);
    }

    /** Security group {@code groupId} named {@code groupName} in {@code vpcId}, with no rules. */
    public static SecurityGroup securityGroup(String groupId, String groupName, String vpcId) {
        SecurityGroup group = new SecurityGroup();
        group.setGroupId(groupId);
        group.setGroupName(groupName);
        group.setVpcId(vpcId);
        return group;
    }
}
