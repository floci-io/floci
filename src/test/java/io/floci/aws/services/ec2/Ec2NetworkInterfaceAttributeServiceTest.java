package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceNetworkInterface;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.NetworkInterfaceAttachment;
import io.floci.aws.services.ec2.model.VpcEndpoint;
import io.floci.aws.testing.Ec2ServiceFixtures;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.Test;

import static io.floci.aws.testing.Ec2ServiceFixtures.ACCOUNT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verifyNoInteractions;

class Ec2NetworkInterfaceAttributeServiceTest {

    @Test
    void lookupReadsOneInterfaceWithoutReleasingAStoredAttachmentOrScanningEndpoints() {
        String region = "us-east-1";
        AccountAwareStorageBackend<Instance> instances = AccountAwareStorageBackend.inMemory(ACCOUNT);
        AccountAwareStorageBackend<NetworkInterface> interfaces = AccountAwareStorageBackend.inMemory(ACCOUNT);
        AccountAwareStorageBackend<VpcEndpoint> endpoints = spy(AccountAwareStorageBackend.<VpcEndpoint>inMemory(ACCOUNT));
        Ec2Service service = Ec2ServiceFixtures.mockModeService(new InMemoryStorageFactory(ACCOUNT)
                .withStore("ec2-instances.json", instances)
                .withStore("ec2-network-interfaces.json", interfaces)
                .withStore("ec2-vpc-endpoints.json", endpoints));

        Instance ended = host(region, "i-ended", "eni-stale", InstanceState.terminated());
        instances.put(region + "::i-ended", ended);
        NetworkInterface stale = new NetworkInterface();
        stale.setNetworkInterfaceId("eni-stale");
        stale.setStatus("in-use");
        NetworkInterfaceAttachment attachment = new NetworkInterfaceAttachment();
        attachment.setInstanceId(ended.getInstanceId());
        stale.setAttachment(attachment);
        interfaces.put(region + "::eni-stale", stale);

        Instance live = host(region, "i-live", "eni-implicit", InstanceState.running());
        instances.put(region + "::i-live", live);
        NetworkInterface target = new NetworkInterface();
        target.setNetworkInterfaceId("eni-stored");
        interfaces.put(region + "::eni-stored", target);
        clearInvocations(endpoints);

        assertEquals("eni-stored", service.networkInterfaceForAttribute(region, "eni-stored").getNetworkInterfaceId());
        assertEquals("i-live", service.networkInterfaceForAttribute(region, "eni-implicit").getAttachment().getInstanceId());
        assertNull(service.networkInterfaceForAttribute(region, "eni-stale").getAttachment());
        assertEquals("i-ended", interfaces.get(region + "::eni-stale").orElseThrow().getAttachment().getInstanceId());
        assertEquals("eni-stale", instances.get(region + "::i-ended").orElseThrow()
                .getNetworkInterfaces().getFirst().getNetworkInterfaceId());
        verifyNoInteractions(endpoints);
    }

    @Test
    void lookupStaysInTheCallingAccountAndRegion() {
        AccountAwareStorageBackend<NetworkInterface> interfaces = AccountAwareStorageBackend.inMemory(ACCOUNT);
        Ec2Service service = Ec2ServiceFixtures.mockModeService(new InMemoryStorageFactory(ACCOUNT)
                .withStore("ec2-network-interfaces.json", interfaces));
        NetworkInterface ni = new NetworkInterface();
        ni.setNetworkInterfaceId("eni-other");
        interfaces.putForAccount("111111111111", "us-east-1::eni-other", ni);
        interfaces.putForAccount(ACCOUNT, "us-west-2::eni-other", ni);

        AwsException missing = assertThrows(AwsException.class,
                () -> service.networkInterfaceForAttribute("us-east-1", "eni-other"));
        assertEquals("InvalidNetworkInterfaceID.NotFound", missing.getErrorCode());
        assertEquals("eni-other", service.networkInterfaceForAttribute("us-west-2", "eni-other").getNetworkInterfaceId());
    }

    private static Instance host(String region, String id, String eniId, InstanceState state) {
        Instance host = new Instance();
        host.setInstanceId(id);
        host.setRegion(region);
        host.setState(state);
        InstanceNetworkInterface eni = new InstanceNetworkInterface();
        eni.setNetworkInterfaceId(eniId);
        host.getNetworkInterfaces().add(eni);
        return host;
    }
}
