package io.floci.aws.services.opensearch;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.docker.PortAllocator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.opensearch.model.Domain;
import io.vertx.core.Vertx;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * The SigV4 fronts of the domains that have one, by domain ARN, and the ports they listen on, in
 * {@code floci.services.opensearch.fine-grained-access-control.proxy-base-port} to {@code proxy-max-port}. A domain
 * keeps its front's port, so its endpoint stays the same when its container or Floci restarts.
 */
@ApplicationScoped
public class OpenSearchSecurityFronts {

    private static final Logger LOG = Logger.getLogger(OpenSearchSecurityFronts.class);

    private final Vertx vertx;
    private final IamService iamService;
    private final PortAllocator portAllocator;
    private final EmulatorConfig config;
    private final Map<String, OpenSearchSecurityFront> fronts = new HashMap<>();

    @Inject
    public OpenSearchSecurityFronts(Vertx vertx, IamService iamService, PortAllocator portAllocator,
                                    EmulatorConfig config) {
        this.vertx = vertx;
        this.iamService = iamService;
        this.portAllocator = portAllocator;
        this.config = config;
    }

    /**
     * Starts the front of a domain whose node answers at its endpoint, in place of one it had, on the port the domain
     * kept or, when that one is taken or it kept none, on a new one it keeps. Throws when the front can't listen,
     * leaving no front for the domain.
     */
    public synchronized void start(Domain domain) {
        OpenSearchSecurityFront running = fronts.remove(domain.getArn());
        if (running != null) {
            // Its port stays held: the domain keeps it, and the new front listens there again.
            running.stop();
        }
        int port = running != null ? running.port() : reservePort(domain);
        OpenSearchSecurityFront front = new OpenSearchSecurityFront(vertx, iamService, Clock.systemUTC(),
                domain.getDomainName(), AwsArnUtils.parse(domain.getArn()).region(),
                domain.getSecurityPluginSigningKey(), domain.getEndpoint(), OpenSearchSecurityFront.MAX_BODY_BYTES);
        try {
            front.start(port);
        } catch (RuntimeException e) {
            portAllocator.release(port);
            throw e;
        }
        domain.setSecurityFrontPort(port);
        fronts.put(domain.getArn(), front);
    }

    /**
     * Stops the domain's front, if it has one, and frees its port; the domain still names the port, for its front to
     * listen on again when Floci restarts.
     */
    public synchronized void stop(Domain domain) {
        OpenSearchSecurityFront front = fronts.remove(domain.getArn());
        if (front != null) {
            front.stop();
            portAllocator.release(front.port());
        }
    }

    /** Stops every front: Floci is shutting down. */
    public synchronized void stopAll() {
        fronts.values().forEach(front -> {
            front.stop();
            portAllocator.release(front.port());
        });
        fronts.clear();
    }

    /**
     * The endpoint a client reaches the domain's front at, as {@code host:port}, once the domain keeps a port for one:
     * the same while its front starts again, so the domain's endpoint doesn't change meanwhile.
     */
    public Optional<String> endpoint(Domain domain) {
        Integer port = domain.getSecurityFrontPort();
        return port == null ? Optional.empty() : Optional.of(config.hostname().orElse("localhost") + ":" + port);
    }

    private int reservePort(Domain domain) {
        int kept = domain.getSecurityFrontPort() == null ? 0 : domain.getSecurityFrontPort();
        if (kept > 0) {
            OptionalInt free = portAllocator.allocateIfFreeForInProcessListener(kept);
            if (free.isPresent()) {
                return kept;
            }
            LOG.warnv("OpenSearch domain {0} gets a new endpoint: port {1} its front listened on is taken",
                    domain.getDomainName(), String.valueOf(kept));
        }
        EmulatorConfig.OpenSearchServiceConfig.FineGrainedAccessControlConfig fgac =
                config.services().opensearch().fineGrainedAccessControl();
        return portAllocator.allocateForInProcessListener(fgac.proxyBasePort(), fgac.proxyMaxPort());
    }
}
