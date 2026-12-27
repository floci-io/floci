package io.floci.aws.services.cloudmap;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudmap.model.Namespace;
import io.floci.aws.services.route53.Route53Service;
import io.floci.aws.services.route53.model.HostedZone;
import io.floci.aws.services.route53.model.ResourceRecordSet;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CloudMapNamespaceUpdateTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";

    @Test
    void aNamespaceStaysAsItWasWhenRoute53RefusesTheSoa() {
        Route53Service route53 = mock(Route53Service.class);
        HostedZone zone = new HostedZone();
        zone.setId("Z1");
        when(route53.createHostedZone(any(), any(), any(), any()))
                .thenReturn(new Route53Service.CreateZoneResult(zone, null));
        ResourceRecordSet soa = new ResourceRecordSet();
        soa.setType("SOA");
        when(route53.listResourceRecordSets(any(), any(), any(), anyInt())).thenReturn(List.of(soa));
        when(route53.changeResourceRecordSets(any(), any(), any()))
                .thenThrow(new AwsException("PriorRequestNotComplete", "busy", 400));
        CloudMapService service = new CloudMapService(new InMemoryStorageFactory(ACCOUNT),
                mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), new RegionResolver(REGION, ACCOUNT),
                JacksonConfig.jsonMapper(), route53);
        String id = service.createPrivateDnsNamespace("refused.local", "vpc-1", null, "first", null, REGION)
                .getTargets().get("NAMESPACE");

        AwsException refused = assertThrows(AwsException.class,
                () -> service.updateNamespace(id, "DNS_PRIVATE", "second", 77L, REGION));

        assertEquals("PriorRequestNotComplete", refused.getErrorCode());
        Namespace namespace = service.getNamespace(id, REGION);
        assertEquals("first", namespace.getDescription());
        assertNull(namespace.getSoaTtl());
    }
}
