package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.ec2.model.TransitGateway;
import io.floci.aws.services.ram.RamService;
import io.floci.aws.testing.Ec2ServiceFixtures;
import io.floci.aws.testing.InMemoryStorageFactory;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class Ec2RamSharedTransitGatewayTest {

    private static final String REGION = "us-east-1";
    private static final String OWNER = "333333333333";
    private static final String CONSUMER = "444444444444";
    private static final String STRANGER = "555555555555";
    private static final String TGW_ID = "tgw-0123456789abcdef0";
    private static final String TGW_ARN = AwsArnUtils.Arn.of("ec2", REGION, OWNER,
            "transit-gateway/" + TGW_ID).toString();

    private RequestContext context;
    private RamService ramService;
    private Ec2Service service;

    @BeforeEach
    void setUp() {
        context = new RequestContext();
        context.setAccountId(CONSUMER);
        Instance<RequestContext> contexts = Ec2ServiceFixtures.requestContexts(context);

        InMemoryStorageFactory storage = new InMemoryStorageFactory(OWNER, contexts);
        AccountAwareStorageBackend<TransitGateway> gateways = storage.create("ec2", "ec2-transit-gateways.json",
                new TypeReference<Map<String, TransitGateway>>() {});
        TransitGateway gateway = new TransitGateway();
        gateway.setTransitGatewayId(TGW_ID);
        gateway.setRegion(REGION);
        gateway.setOwnerId(OWNER);
        gateway.setTransitGatewayArn(TGW_ARN);
        gateway.setState("available");
        gateways.putForAccount(OWNER, REGION + "::" + TGW_ID, gateway);

        ramService = mock(RamService.class);
        service = Ec2ServiceFixtures.mockModeService(storage, contexts, ramService);
    }

    @Test
    void acceptedShareMakesGatewayReadable() {
        when(ramService.isResourceSharedWithAccount(TGW_ARN, CONSUMER, REGION)).thenReturn(true);

        TransitGateway found = service.findTransitGatewayForRead(REGION, TGW_ID);
        assertEquals(TGW_ID, found.getTransitGatewayId());
        assertEquals(OWNER, found.getOwnerId());
        assertEquals(List.of(found), service.describeTransitGateways(REGION, List.of(TGW_ID), Map.of()));
        assertEquals(List.of(found), service.describeTransitGateways(REGION, List.of(), Map.of()));
    }

    @Test
    void pendingInvitationDoesNotMakeGatewayReadable() {
        when(ramService.isResourceSharedWithAccount(TGW_ARN, CONSUMER, REGION)).thenReturn(false);

        assertEquals("InvalidTransitGatewayID.NotFound", assertThrows(AwsException.class,
                () -> service.findTransitGatewayForRead(REGION, TGW_ID)).getErrorCode());
        assertTrue(service.describeTransitGateways(REGION, List.of(), Map.of()).isEmpty());
    }

    @Test
    void unrelatedAccountDoesNotMakeGatewayReadable() {
        context.setAccountId(STRANGER);
        when(ramService.isResourceSharedWithAccount(TGW_ARN, STRANGER, REGION)).thenReturn(false);

        assertEquals("InvalidTransitGatewayID.NotFound", assertThrows(AwsException.class,
                () -> service.findTransitGatewayForRead(REGION, TGW_ID)).getErrorCode());
    }

    @Test
    void ownerReadsWithoutConsultingRam() {
        context.setAccountId(OWNER);

        assertEquals(TGW_ID, service.findTransitGatewayForRead(REGION, TGW_ID).getTransitGatewayId());
        verify(ramService, never()).isResourceSharedWithAccount(anyString(), anyString(), anyString());
    }

    @Test
    void malformedIdIsRejectedByBothLookups() {
        assertEquals("InvalidTransitGatewayID.Malformed", assertThrows(AwsException.class,
                () -> service.findTransitGatewayForRead(REGION, "tgw-nope")).getErrorCode());
        assertEquals("InvalidTransitGatewayID.Malformed", assertThrows(AwsException.class,
                () -> service.modifyTransitGateway(REGION, "tgw-nope", null, null, List.of(), List.of()))
                .getErrorCode());
        verify(ramService, never()).isResourceSharedWithAccount(anyString(), anyString(), anyString());
    }

    @Test
    void sharedGatewayStaysImmutableToConsumer() {
        when(ramService.isResourceSharedWithAccount(TGW_ARN, CONSUMER, REGION)).thenReturn(true);

        assertEquals("InvalidTransitGatewayID.NotFound", assertThrows(AwsException.class,
                () -> service.modifyTransitGateway(REGION, TGW_ID, "consumer change", null, List.of(), List.of()))
                .getErrorCode());
        verify(ramService, never()).isResourceSharedWithAccount(anyString(), anyString(), anyString());
    }
}
