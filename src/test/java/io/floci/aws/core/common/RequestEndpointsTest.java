package io.floci.aws.core.common;

import io.floci.aws.core.common.dns.ClientVpcs;
import io.floci.aws.core.common.dns.DnsClientVpcSource.ClientVpc;
import io.floci.aws.services.iam.PrincipalOrganization;
import io.floci.aws.services.iam.PrincipalOrganization.OrganizationContext;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A request is made through the gateway endpoint the route of its client sends it through: the one available for the
 * action's service in the client's VPC, in the Region it is called in, and none when that is not known for sure.
 */
class RequestEndpointsTest {

    private static final String ACCOUNT = "111111111111";
    private static final String CLIENT = "172.17.0.5";
    private static final String S3_GATEWAY = "com.amazonaws.us-east-1.s3";
    private static final ClientVpc VPC = new ClientVpc(ACCOUNT, "us-east-1", "vpc-1");
    private static final RequestEndpoint ENDPOINT = new RequestEndpoint("vpce-1", "vpc-1", null, "10.0.1.15",
            ACCOUNT, null, null, null);
    private static final RequestConnection CONNECTION = new RequestConnection(CLIENT, false, Map.of());

    @Test
    void aClientWhoseRouteSendsTheServiceThroughOneGatewayEndpointIsRoutedThroughIt() {
        GatewayEndpointSource source = source(List.of(ENDPOINT));
        RequestEndpoints endpoints = endpoints(VPC, source, null);

        assertEquals(ENDPOINT, endpoints.route(CONNECTION, "s3:GetObject", "us-east-1").endpoint());
        verify(source).gatewayEndpoints(VPC, CLIENT, S3_GATEWAY);
    }

    /** A request for no action, a CORS preflight, is routed as its service's: through the endpoint for it. */
    @Test
    void aRequestForNoActionIsRoutedThroughTheGatewayEndpointOfItsService() {
        RequestEndpoints endpoints = endpoints(VPC, source(List.of(ENDPOINT)), null);

        assertEquals(ENDPOINT, endpoints.routeTo(CONNECTION, "s3", "us-east-1").endpoint());
        assertSame(CONNECTION, endpoints.routeTo(CONNECTION, null, "us-east-1"));
        assertSame(CONNECTION, endpoints.route(CONNECTION, null, "us-east-1"));
    }

    @Test
    void theEndpointsOwnerIsGivenItsOrganization() {
        RequestEndpoints endpoints = endpoints(VPC, source(List.of(ENDPOINT)),
                new OrganizationContext("o-a1b2c3d4e5",
                        Map.of("Organization", Map.of("MasterAccountId", "222222222222")), "o-a1b2c3d4e5/r-ab12/"));

        RequestEndpoint routed = endpoints.route(CONNECTION, "s3:GetObject", "us-east-1").endpoint();
        assertEquals("o-a1b2c3d4e5", routed.ownerOrganizationId());
        assertEquals("o-a1b2c3d4e5/r-ab12/", routed.ownerOrganizationPath());
    }

    @Test
    void noEndpointIsGivenWhereTheRouteIsNotKnownForSure() {
        GatewayEndpointSource two = source(List.of(ENDPOINT, ENDPOINT));
        assertSame(CONNECTION, endpoints(VPC, two, null)
                .route(CONNECTION, "s3:GetObject", "us-east-1"));

        GatewayEndpointSource none = source(List.of());
        assertSame(CONNECTION, endpoints(VPC, none, null)
                .route(CONNECTION, "s3:GetObject", "us-east-1"));

        GatewayEndpointSource unclaimed = source(List.of(ENDPOINT));
        assertSame(CONNECTION, endpoints(null, unclaimed, null)
                .route(CONNECTION, "s3:GetObject", "us-east-1"));
        verify(unclaimed, never()).gatewayEndpoints(any(), anyString(), anyString());
    }

    @Test
    void aGatewayEndpointServesOnlyItsOwnRegionAndService() {
        GatewayEndpointSource source = source(List.of(ENDPOINT));
        RequestEndpoints endpoints = endpoints(VPC, source, null);

        assertSame(CONNECTION, endpoints.route(CONNECTION, "s3:GetObject", "eu-west-1"));
        assertSame(CONNECTION, endpoints.route(CONNECTION, "sqs:SendMessage", "us-east-1"));
        assertSame(CONNECTION, endpoints.route(CONNECTION, "nonamespace", "us-east-1"));
        assertNull(endpoints.route(null, "s3:GetObject", "us-east-1"));
        verify(source, never()).gatewayEndpoints(any(), anyString(), anyString());
    }

    @Test
    void aRequestAlreadyMadeThroughAnEndpointKeepsIt() {
        RequestConnection through = CONNECTION.through(ENDPOINT);
        GatewayEndpointSource source = source(List.of());
        assertSame(through, endpoints(VPC, source, null)
                .route(through, "s3:GetObject", "us-east-1"));
    }

    private static GatewayEndpointSource source(List<RequestEndpoint> found) {
        GatewayEndpointSource source = mock(GatewayEndpointSource.class);
        when(source.gatewayEndpoints(any(), anyString(), eq(S3_GATEWAY))).thenReturn(found);
        return source;
    }

    @SuppressWarnings("unchecked")
    /** Routing with {@code vpc} the client's (none for null), and {@code organization} the owner's (none for null). */
    private static RequestEndpoints endpoints(ClientVpc vpc, GatewayEndpointSource source,
                                              OrganizationContext organization) {
        ClientVpcs clientVpcs = mock(ClientVpcs.class);
        when(clientVpcs.of(CLIENT)).thenReturn(Optional.ofNullable(vpc));
        Instance<GatewayEndpointSource> sources = mock(Instance.class);
        when(sources.iterator()).thenAnswer(invocation -> List.of(source).iterator());
        PrincipalOrganization principalOrganization = mock(PrincipalOrganization.class);
        when(principalOrganization.organizationContextOf(ACCOUNT)).thenReturn(Optional.ofNullable(organization));
        Instance<PrincipalOrganization> organizations = mock(Instance.class);
        when(organizations.isResolvable()).thenReturn(true);
        when(organizations.get()).thenReturn(principalOrganization);
        return new RequestEndpoints(clientVpcs, sources, organizations);
    }
}
