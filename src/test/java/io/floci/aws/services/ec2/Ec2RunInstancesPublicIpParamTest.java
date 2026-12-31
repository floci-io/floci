package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.floci.aws.services.ec2.model.Reservation;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * What RunInstances takes from the interface spec.
 *
 * <p>The launch-time public-IP override arrives in two wire shapes: the primary network-interface spec
 * (what Terraform sends) and the legacy top-level parameter (what the CLI and older SDKs send). Both
 * must reach Ec2Service; absent must stay null so the subnet's MapPublicIpOnLaunch default still applies.
 *
 * <p>Terraform's aws_instance also sends its security groups on the primary interface spec
 * ({@code NetworkInterface.1.SecurityGroupId.N}) whenever private_ip or associate_public_ip_address is
 * set. RunInstances read only the top-level {@code SecurityGroupId.N}, so the instance landed in the
 * VPC's default group.
 */
class Ec2RunInstancesPublicIpParamTest {

    private static final String REGION = "us-east-1";

    @Test
    void topLevelAssociatePublicIpAddressReachesTheService() {
        assertEquals(Boolean.TRUE, forward(params("AssociatePublicIpAddress", "true")).associatePublicIp());
        assertEquals(Boolean.FALSE, forward(params("AssociatePublicIpAddress", "false")).associatePublicIp());
    }

    @Test
    void networkInterfaceSpecStillReachesTheService() {
        assertEquals(Boolean.TRUE,
                forward(params("NetworkInterface.1.AssociatePublicIpAddress", "true")).associatePublicIp());
        assertEquals(Boolean.FALSE,
                forward(params("NetworkInterface.1.AssociatePublicIpAddress", "false")).associatePublicIp());
    }

    @Test
    void networkInterfaceSpecWinsWhenBothArePresent() {
        MultivaluedMap<String, String> p = params("NetworkInterface.1.AssociatePublicIpAddress", "false");
        p.putSingle("AssociatePublicIpAddress", "true");
        assertEquals(Boolean.FALSE, forward(p).associatePublicIp());
    }

    @Test
    void absentStaysNullSoTheSubnetDefaultApplies() {
        assertNull(forward(baseParams()).associatePublicIp(),
                "an absent override must stay null so the subnet default decides");
    }

    @Test
    void groupsOnThePrimaryInterfaceSpecReachTheService() {
        MultivaluedMap<String, String> p = baseParams();
        p.putSingle("NetworkInterface.1.SecurityGroupId.1", "sg-0123456789abcdef0");
        p.putSingle("NetworkInterface.1.DeviceIndex", "0");
        assertEquals(List.of("sg-0123456789abcdef0"), forward(p).securityGroupIds());
    }

    @Test
    void aSecondaryInterfaceSpecsGroupsAreNotTheInstances() {
        MultivaluedMap<String, String> p = baseParams();
        p.putSingle("NetworkInterface.1.SecurityGroupId.1", "sg-0123456789abcdef0");
        p.putSingle("NetworkInterface.1.DeviceIndex", "1");
        assertEquals(List.of(), forward(p).securityGroupIds());
    }

    @ParameterizedTest
    @CsvSource({
            "NetworkInterface.1.SecurityGroupId.1, sg-0123456789abcdef0",
            "NetworkInterface.1.SubnetId, subnet-0123456789abcdef0",
            "NetworkInterface.1.NetworkInterfaceId, eni-0123456789abcdef0",
            "NetworkInterface.1.DeviceIndex, 1"
    })
    void topLevelGroupsBesideAnInterfaceAreRefused(String parameter, String value) {
        MultivaluedMap<String, String> p = baseParams();
        p.putSingle(parameter, value);
        p.putSingle("SecurityGroupId.1", "sg-0fedcba9876543210");
        Ec2Service service = mock(Ec2Service.class);
        Response response = handler(service).handle("RunInstances", p, REGION);
        assertEquals(400, response.getStatus());
        String error = String.valueOf(response.getEntity());
        assertTrue(error.contains("InvalidParameterCombination"), error);
        assertTrue(error.contains("Network interfaces and an instance-level security groups may not be specified on the "
                + "same request"), error);
        verifyNoInteractions(service);
    }

    /** The interface-spec arguments of the runInstances call the handler forwarded. */
    private record Forwarded(List<String> securityGroupIds, Boolean associatePublicIp) {
    }

    /** Runs RunInstances through the handler and captures the call it forwards to Ec2Service. */
    @SuppressWarnings("unchecked")
    private static Forwarded forward(MultivaluedMap<String, String> p) {
        Ec2Service service = mock(Ec2Service.class);
        when(service.runInstances(anyString(), nullable(String.class), nullable(String.class),
                anyInt(), anyInt(), nullable(String.class), anyList(), nullable(String.class),
                nullable(String.class), anyList(), nullable(String.class), nullable(String.class),
                nullable(Boolean.class), nullable(String.class), anyInt(), nullable(String.class),
                nullable(LaunchTemplateData.MetadataOptions.class), nullable(String.class), nullable(String.class), eq(false),
                nullable(String.class), nullable(String.class), nullable(List.class), eq(false), nullable(String.class),
                nullable(LaunchTemplateData.CapacityReservationSpecification.class), nullable(String.class), isNull(),
                nullable(Boolean.class)))
                .thenReturn(new Reservation());
        handler(service).handle("RunInstances", p, REGION);

        ArgumentCaptor<List<String>> groups = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<Boolean> associatePublicIp = ArgumentCaptor.forClass(Boolean.class);
        verify(service).runInstances(anyString(), nullable(String.class), nullable(String.class),
                anyInt(), anyInt(), nullable(String.class), groups.capture(), nullable(String.class),
                nullable(String.class), anyList(), nullable(String.class), nullable(String.class),
                associatePublicIp.capture(), nullable(String.class), anyInt(), nullable(String.class),
                nullable(LaunchTemplateData.MetadataOptions.class), nullable(String.class), nullable(String.class), eq(false),
                nullable(String.class), nullable(String.class), nullable(List.class), eq(false), nullable(String.class),
                nullable(LaunchTemplateData.CapacityReservationSpecification.class), nullable(String.class), isNull(),
                nullable(Boolean.class));
        return new Forwarded(groups.getValue(), associatePublicIp.getValue());
    }

    private static Ec2QueryHandler handler(Ec2Service service) {
        return new Ec2QueryHandler(service, mock(EmulatorConfig.class), mock(FlowLogService.class),
                mock(Ec2EbsEncryptionService.class), mock(Ec2BlockPublicAccessService.class),
                mock(Ec2IpamService.class), mock(RegionResolver.class));
    }

    private static MultivaluedMap<String, String> baseParams() {
        MultivaluedMap<String, String> p = new MultivaluedHashMap<>();
        p.putSingle("ImageId", "ami-0abcdef1234567890");
        p.putSingle("InstanceType", "t3.micro");
        p.putSingle("MinCount", "1");
        p.putSingle("MaxCount", "1");
        return p;
    }

    private static MultivaluedMap<String, String> params(String key, String value) {
        MultivaluedMap<String, String> p = baseParams();
        p.putSingle(key, value);
        return p;
    }
}
