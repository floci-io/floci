package io.floci.aws.core.common.dns;

import io.floci.aws.core.common.RequestSourceAddress;
import io.floci.aws.core.common.dns.DnsClientVpcSource.ClientVpc;
import io.quarkus.arc.Arc;
import io.quarkus.arc.ArcContainer;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.Optional;

/**
 * The VPC a client is in, as the {@link DnsClientVpcSource}s claim its address: for a DNS query, the address it came
 * from, and for an API request, the address of the connection it arrived on ({@link RequestSourceAddress}).
 */
@ApplicationScoped
public class ClientVpcs {

    private static final Logger LOG = Logger.getLogger(ClientVpcs.class);

    /**
     * What the sources claim of an address: the one VPC they agree on, none when no source claims it, and
     * {@code conflicting} when two claim it for different VPCs.
     */
    record Origin(ClientVpc vpc, boolean conflicting) {

        static final Origin NONE = new Origin(null, false);

        Optional<ClientVpc> agreed() {
            return conflicting ? Optional.empty() : Optional.ofNullable(vpc);
        }
    }

    private final Instance<DnsClientVpcSource> sources;
    private final CurrentVertxRequest currentRequest;

    @Inject
    ClientVpcs(Instance<DnsClientVpcSource> sources, CurrentVertxRequest currentRequest) {
        this.sources = sources;
        this.currentRequest = currentRequest;
    }

    /** The VPC of the client the current API request came from, when one source alone claims its address. */
    public Optional<ClientVpc> ofCurrentRequest() {
        return origin(sources, currentRequestAddress().orElse(null)).agreed();
    }

    /** The address the current API request came from ({@link RequestSourceAddress}), empty off a request. */
    public Optional<String> currentRequestAddress() {
        // Off a request (a background thread), the request-scoped bean has no context to read.
        ArcContainer container = Arc.container();
        if (currentRequest == null || container != null
                && (!container.isRunning() || !container.requestContext().isActive())) {
            return Optional.empty();
        }
        RoutingContext context = currentRequest.getCurrent();
        return Optional.ofNullable(context == null || context.request() == null ? null
                : RequestSourceAddress.of(context.request()));
    }

    /** What {@code sources} claim of {@code clientAddress}. */
    static Origin origin(Iterable<? extends DnsClientVpcSource> sources, String clientAddress) {
        if (sources == null || clientAddress == null || clientAddress.isBlank()) {
            return Origin.NONE;
        }
        ClientVpc result = null;
        for (DnsClientVpcSource source : sources) {
            try {
                Optional<ClientVpc> clientVpc = source.vpcForClient(clientAddress.trim());
                if (clientVpc != null && clientVpc.isPresent() && isUsable(clientVpc.orElseThrow())) {
                    ClientVpc found = clientVpc.orElseThrow();
                    if (result != null && !result.equals(found)) {
                        return new Origin(null, true);
                    }
                    result = found;
                }
            } catch (Exception e) {
                LOG.debugv("Client VPC source {0} failed for {1}: {2}",
                        source.getClass().getSimpleName(), clientAddress, e.getMessage());
            }
        }
        return new Origin(result, false);
    }

    private static boolean isUsable(ClientVpc clientVpc) {
        return isPresent(clientVpc.accountId()) && isPresent(clientVpc.region()) && isPresent(clientVpc.vpcId());
    }

    private static boolean isPresent(String value) {
        return value != null && !value.isBlank();
    }
}
