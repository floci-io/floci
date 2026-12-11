package io.floci.aws.testing;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.ec2.AmiImageResolver;
import io.floci.aws.services.ec2.Ec2ContainerManager;
import io.floci.aws.services.ec2.Ec2ImageCatalog;
import io.floci.aws.services.ec2.Ec2InstanceTypeCatalog;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;

import java.time.Clock;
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

    /** Over {@code storage}, for a test that builds a second service on the same stores. */
    public static Ec2Service mockModeService(InMemoryStorageFactory storage) {
        return new Ec2Service(mockModeConfig(), mock(Ec2ContainerManager.class), mock(Ec2PortForwardManager.class),
                mock(AmiImageResolver.class), mock(Ec2ImageCatalog.class), new Ec2InstanceTypeCatalog(),
                storage);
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

    /** Security group {@code groupId} named {@code groupName} in {@code vpcId}, with no rules. */
    public static SecurityGroup securityGroup(String groupId, String groupName, String vpcId) {
        SecurityGroup group = new SecurityGroup();
        group.setGroupId(groupId);
        group.setGroupName(groupName);
        group.setVpcId(vpcId);
        return group;
    }
}
