package io.floci.aws.services.iot;

import io.floci.aws.core.common.tls.TlsHostnameContributor;
import io.quarkus.runtime.annotations.RegisterForReflection;
import org.jboss.logging.Logger;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;
import java.util.Optional;

/**
 * Adds the host of {@code floci.services.iot.endpoint-address} to Floci's TLS names: devices verify
 * that name on 8883 and 443, so it goes into the server certificate, and the TLS proxy keeps it for
 * Floci rather than letting a load balancer listener claim it. Registered in
 * {@code META-INF/services}.
 */
@RegisterForReflection(methods = false, fields = false)
public class IotTlsHostnameContributor implements TlsHostnameContributor {

    private static final Logger LOG = Logger.getLogger(IotTlsHostnameContributor.class);

    static final String ENDPOINT_ADDRESS = "floci.services.iot.endpoint-address";

    @Override
    public List<String> endpointHosts(ConfigLookup config) {
        Optional<String> address = config.get(ENDPOINT_ADDRESS).map(String::strip).filter(value -> !value.isEmpty());
        if (address.isEmpty()) {
            return List.of();
        }
        try {
            String host = endpointHost(address.get());
            if (host == null) {
                LOG.warnv("TLS: floci.services.iot.endpoint-address is not a host or host:port, not added to the certificate: {0}",
                        address.get());
                return List.of();
            }
            LOG.debugv("TLS: extracted hostname from floci.services.iot.endpoint-address: {0}", host);
            return List.of(host);
        } catch (URISyntaxException e) {
            LOG.warnv("TLS: failed to parse floci.services.iot.endpoint-address for hostname extraction: {0}",
                    address.get());
            return List.of();
        }
    }

    /** The host of an IoT endpoint address in host[:port] form, or null when it is not one. */
    static String endpointHost(String endpointAddress) throws URISyntaxException {
        String authority = endpointAddress.strip();
        URI uri = new URI("//" + authority);
        return uri.getUserInfo() == null && authority.equals(uri.getRawAuthority()) ? uri.getHost() : null;
    }
}
