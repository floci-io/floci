package io.floci.aws.core.common.tls;

import java.util.List;
import java.util.Optional;
import java.util.ServiceLoader;

/**
 * Names a service adds to Floci's TLS identity: the hosts its clients reach Floci on, and any
 * further names the server certificate must cover.
 *
 * <p>Discovered with {@link ServiceLoader} ({@code META-INF/services}), not CDI, because the server
 * certificate is issued while configuration is still being read, before any bean exists. For the
 * same reason a contributor reads its settings through the {@link ConfigLookup} it is handed rather
 * than through injected configuration: at boot that lookup sees system properties and environment
 * variables only, and at run time the full configuration. An implementation needs a public
 * no-argument constructor and must not keep state between calls.
 *
 * <p>The native image builds without GraalVM's automatic service loader support, so an
 * implementation is also annotated {@code @RegisterForReflection}, and the service file is listed
 * under {@code quarkus.native.resources.includes}; otherwise {@code discover()} finds nothing there.
 */
public interface TlsHostnameContributor {

    /** Reads one configuration property by its full name; empty when unset or blank. */
    @FunctionalInterface
    interface ConfigLookup {
        Optional<String> get(String key);
    }

    /**
     * Host names or IP literals, without wildcards, that clients use to reach Floci for this
     * contributor's service. They go into the server certificate after Floci's own configured
     * hostnames, and the TLS proxy treats them as Floci's endpoint names rather than names a load
     * balancer listener may claim. A value the contributor cannot read is logged and left out.
     */
    default List<String> endpointHosts(ConfigLookup config) {
        return List.of();
    }

    /**
     * Further certificate SANs, wildcards allowed, appended after every contributor's
     * {@link #endpointHosts endpoint hosts}. The TLS proxy does not treat these as endpoint names.
     */
    default List<String> certificateSans(ConfigLookup config) {
        return List.of();
    }

    /** Every contributor on the classpath, in {@code META-INF/services} order. */
    static List<TlsHostnameContributor> discover() {
        return ServiceLoader.load(TlsHostnameContributor.class, TlsHostnameContributor.class.getClassLoader())
                .stream().map(ServiceLoader.Provider::get).toList();
    }
}
