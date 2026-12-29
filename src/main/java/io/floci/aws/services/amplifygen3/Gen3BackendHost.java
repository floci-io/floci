package io.floci.aws.services.amplifygen3;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.tls.TlsCertificateGenerator;
import io.floci.aws.services.amplifygen3.model.Gen3Branch;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The host names of the backends, one for each branch. AWS does not document the form of its own. Floci's leads to
 * Floci from a browser and from the containers of a site alike, {@code <id>.amplify-backend.localhost.floci.io}, or
 * under {@code FLOCI_HOSTNAME} when that is set.
 */
@ApplicationScoped
public class Gen3BackendHost {

    private static final String LABEL = "amplify-backend";
    private static final Pattern HOST = Pattern.compile("([a-z0-9-]+)\\." + LABEL + "\\.[^/]+");

    private final EmulatorConfig config;
    private final TlsCertificateManager certificates;

    @Inject
    public Gen3BackendHost(EmulatorConfig config, TlsCertificateManager certificates) {
        this.config = config;
        this.certificates = certificates;
    }

    String url(Gen3Branch branch) {
        URI base = URI.create(config.effectiveBaseUrl());
        return base.getScheme() + "://" + branch.id() + "." + LABEL + "." + suffix()
                + (base.getPort() > 0 ? ":" + base.getPort() : "");
    }

    /** Has the certificate of Floci name the hosts, which one made while TLS was off does not. */
    void ensureCertified() {
        certificates.ensureHosts(certificateHosts());
    }

    /** The hosts of all backends, for the certificate of Floci. */
    List<String> certificateHosts() {
        return List.of("*." + LABEL + "." + suffix());
    }

    /** The ID of the branch that a host can be of. */
    static Optional<String> branchIdOf(String host) {
        Matcher matcher = HOST.matcher(host.toLowerCase(Locale.ROOT));
        return matcher.matches() ? Optional.of(matcher.group(1)) : Optional.empty();
    }

    private String suffix() {
        return config.hostname().map(String::strip)
                .filter(name -> !name.isEmpty() && !TlsCertificateGenerator.isIpAddress(name))
                .orElse(EmbeddedDnsServer.DEFAULT_SUFFIX);
    }
}
