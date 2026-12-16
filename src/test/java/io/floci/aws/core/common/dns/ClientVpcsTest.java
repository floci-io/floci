package io.floci.aws.core.common.dns;

import io.floci.aws.core.common.dns.DnsClientVpcSource.ClientVpc;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.net.SocketAddress;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The VPC of the client an API request came from, as the VPC sources claim the connection's address. */
class ClientVpcsTest {

    private static final ClientVpc VPC_A = new ClientVpc("000000000000", "us-east-1", "vpc-a");
    private static final ClientVpc VPC_B = new ClientVpc("000000000000", "us-east-1", "vpc-b");

    @Test
    void aRequestIsInTheVpcItsSourcesAgreeOn() {
        Map<String, ClientVpc> first = Map.of("10.0.0.5", VPC_A, "10.0.0.7", VPC_A);
        Map<String, ClientVpc> second = Map.of("10.0.0.7", VPC_B);
        ClientVpcs vpcs = new ClientVpcs(sources(first, second), null);

        assertEquals(Optional.of(VPC_A), vpcsFrom("10.0.0.5", first, second).ofCurrentRequest());
        assertEquals(Optional.empty(), vpcsFrom("172.17.0.1", first, second).ofCurrentRequest(), "unclaimed");
        assertEquals(Optional.empty(), vpcsFrom("10.0.0.7", first, second).ofCurrentRequest(), "two VPCs claim it");
        assertEquals(Optional.empty(), vpcs.ofCurrentRequest(), "no request");
    }

    @SafeVarargs
    private static ClientVpcs vpcsFrom(String address, Map<String, ClientVpc>... claims) {
        HttpServerRequest request = mock(HttpServerRequest.class);
        when(request.remoteAddress()).thenReturn(SocketAddress.inetSocketAddress(40000, address));
        RoutingContext context = mock(RoutingContext.class);
        when(context.request()).thenReturn(request);
        CurrentVertxRequest current = mock(CurrentVertxRequest.class);
        when(current.getCurrent()).thenReturn(context);
        return new ClientVpcs(sources(claims), current);
    }

    @SafeVarargs
    @SuppressWarnings("unchecked")
    private static Instance<DnsClientVpcSource> sources(Map<String, ClientVpc>... claims) {
        List<DnsClientVpcSource> list = Arrays.stream(claims)
                .<DnsClientVpcSource>map(claim -> address -> Optional.ofNullable(claim.get(address)))
                .toList();
        Instance<DnsClientVpcSource> instance = mock(Instance.class);
        when(instance.iterator()).thenAnswer(call -> list.iterator());
        return instance;
    }
}
