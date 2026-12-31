package io.floci.aws.config;

import io.floci.aws.core.common.dns.DnsSuffixSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * With {@code floci.dns.spoof-aws-endpoints}, every AWS partition's DNS and dual-stack suffix
 * ({@link AwsEndpointSpoofing#endpointSuffixes()}) for the embedded DNS server to answer, so explicit
 * real-AWS endpoints resolve to Floci. Without it, none.
 */
@ApplicationScoped
public class AwsEndpointSpoofingDnsSuffixSource implements DnsSuffixSource {

    private static final Logger LOG = Logger.getLogger(AwsEndpointSpoofingDnsSuffixSource.class);

    private final EmulatorConfig config;
    private final AtomicBoolean warned = new AtomicBoolean();
    private final AtomicBoolean regionWarned = new AtomicBoolean();

    @Inject
    public AwsEndpointSpoofingDnsSuffixSource(EmulatorConfig config) {
        this.config = config;
    }

    /**
     * The AWS endpoint suffixes when spoofing is on. The first time, also warns when TLS is on but
     * the certificate cannot see the flag, or names another region's ECR API host than the default
     * region's, since https:// calls to those names then fail the handshake.
     */
    @Override
    public List<String> suffixes() {
        if (!config.dns().spoofAwsEndpoints()) {
            return List.of();
        }
        if (AwsEndpointSpoofing.shouldWarnSpoofInvisibleToTls(true, TlsConfigSource.tlsEnabledVisibleToTls(),
                AwsEndpointSpoofing.visibleToTls()) && warned.compareAndSet(false, true)) {
            LOG.warnv("floci.dns.spoof-aws-endpoints is set in application config but the TLS certificate only reads it from FLOCI_DNS_SPOOF_AWS_ENDPOINTS or -Dfloci.dns.spoof-aws-endpoints; https:// calls to {0} will fail the handshake until it is set there.", AwsEndpointSpoofing.endpointSuffixes());
        }
        if (AwsEndpointSpoofing.shouldWarnRegionInvisibleToTls(config.defaultRegion(),
                TlsConfigSource.tlsEnabledVisibleToTls(), TlsConfigSource::propertyVisibleToTls)
                && regionWarned.compareAndSet(false, true)) {
            LOG.warnv("floci.default-region is {0} in application config but the TLS certificate only reads it from FLOCI_DEFAULT_REGION or -Dfloci.default-region; https:// calls to the ECR API host of {0} will fail the handshake until it is set there.", config.defaultRegion());
        }
        return List.copyOf(AwsEndpointSpoofing.endpointSuffixes());
    }
}
