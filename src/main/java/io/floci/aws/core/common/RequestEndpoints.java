package io.floci.aws.core.common;

import io.floci.aws.core.common.dns.ClientVpcs;
import io.floci.aws.core.common.dns.DnsClientVpcSource.ClientVpc;
import io.floci.aws.services.iam.PrincipalOrganization;
import io.floci.aws.services.iam.PrincipalOrganization.OrganizationContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The VPC endpoint a request is made through: the gateway endpoint the route of the client it came from sends it
 * through, as the {@link GatewayEndpointSource}s find it for the client's VPC ({@link ClientVpcs}).
 */
@ApplicationScoped
public class RequestEndpoints {

    private static final Logger LOG = Logger.getLogger(RequestEndpoints.class);

    private final ClientVpcs clientVpcs;
    private final Instance<GatewayEndpointSource> sources;
    private final Instance<PrincipalOrganization> organizations;

    @Inject
    RequestEndpoints(ClientVpcs clientVpcs, Instance<GatewayEndpointSource> sources,
                     Instance<PrincipalOrganization> organizations) {
        this.clientVpcs = clientVpcs;
        this.sources = sources;
        this.organizations = organizations;
    }

    /**
     * {@code connection}, made through the gateway endpoint the route of its client sends a request for
     * {@code action} called in {@code region} through: the one available gateway endpoint for the endpoint service the
     * AWS PrivateLink guide names for the action's service in that Region
     * ({@link IamGlobalConditionKeys#gatewayEndpointServiceName}), in the client's VPC in the same Region, whose route
     * tables include its subnet's. As it is when none does, when two do, which leaves the route unknown, and when the
     * client's VPC is not one source alone claims: an endpoint is never given to a request it does not route.
     */
    public RequestConnection route(RequestConnection connection, String action, String region) {
        int colon = action == null ? -1 : action.indexOf(':');
        if (connection == null || connection.endpoint() != null || colon <= 0) {
            return connection;
        }
        Optional<String> serviceName = IamGlobalConditionKeys.gatewayEndpointServiceName(
                action.substring(0, colon), region);
        if (serviceName.isEmpty()) {
            return connection;
        }
        Optional<ClientVpc> client = clientVpcs.of(connection.sourceIp())
                .filter(vpc -> vpc.region().equals(region));
        if (client.isEmpty()) {
            return connection;
        }
        List<RequestEndpoint> found = new ArrayList<>();
        for (GatewayEndpointSource source : sources) {
            found.addAll(source.gatewayEndpoints(client.get(), connection.sourceIp(), serviceName.get()));
        }
        if (found.size() != 1) {
            if (found.size() > 1) {
                LOG.debugv("{0} gateway endpoints route {1} from {2}; the request goes through none", found.size(),
                        serviceName.get(), connection.sourceIp());
            }
            return connection;
        }
        RequestEndpoint endpoint = found.getFirst();
        return connection.through(organizationOf(endpoint.ownerAccountId())
                .map(organization -> endpoint.inOrganization(organization.organizationId(), organization.path()))
                .orElse(endpoint));
    }

    /**
     * The Region of the VPC the client of {@code connection} is in, the only one where a gateway endpoint routes its
     * requests ("A gateway endpoint is available only in the Region where you created it."); empty for a client in no
     * VPC, or in a VPC no one source alone claims.
     */
    public Optional<String> clientRegion(RequestConnection connection) {
        return connection == null ? Optional.empty() : clientVpcs.of(connection.sourceIp()).map(ClientVpc::region);
    }

    private Optional<OrganizationContext> organizationOf(String accountId) {
        return organizations.isResolvable() ? organizations.get().organizationContextOf(accountId) : Optional.empty();
    }
}
