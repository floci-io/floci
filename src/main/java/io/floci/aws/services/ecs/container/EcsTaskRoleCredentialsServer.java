package io.floci.aws.services.ecs.container;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.NetworkListeners;
import io.floci.aws.core.common.docker.NetworksUnreadable;
import io.floci.aws.core.common.docker.RetryTimer;
import io.floci.aws.services.iam.model.SessionCredential;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/**
 * Serves the AWS container-credentials wire contract that
 * {@code AWS_CONTAINER_CREDENTIALS_RELATIVE_URI} points at: {@code GET /v2/credentials/<id>}
 * returning {@code RoleArn}/{@code AccessKeyId}/{@code SecretAccessKey}/{@code Token}/
 * {@code Expiration}.
 *
 * <p>Bound to a normal Floci-host port, not to 169.254.170.2: the AWS SDK hardcodes that address
 * (it is not configurable, unlike EC2's {@code AWS_EC2_METADATA_SERVICE_ENDPOINT}), and nothing in
 * Floci's own process can bind an address it does not otherwise own on a task's Docker network.
 * {@link EcsCredentialsProxy} is what actually holds 169.254.170.2, one small proxy container per
 * ECS network, forwarding here over {@code host.docker.internal}. It listens only where those proxies
 * forward to, which {@link EcsTaskRoleCredentialsBindAddresses} chooses: it has no authentication of its
 * own, so natively it never listens on every address of the host.
 *
 * <p>It serves a CodeBuild build its project's service role the same way, and a build's need starts
 * it whether or not ECS task-role credentials are enabled.
 */
@ApplicationScoped
public class EcsTaskRoleCredentialsServer {

    private static final Logger LOG = Logger.getLogger(EcsTaskRoleCredentialsServer.class);
    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'")
            .withZone(ZoneOffset.UTC);

    private final Vertx vertx;
    private final EmulatorConfig config;
    private final EcsTaskRoleCredentials credentials;
    /** The listeners, on the addresses {@link EcsTaskRoleCredentialsBindAddresses} gives and following them. */
    private final NetworkListeners listeners;

    /** The start in progress or done, so that a start during another's waits on it; guarded by this monitor. */
    private CompletableFuture<Void> listening;

    @Inject
    public EcsTaskRoleCredentialsServer(Vertx vertx, EmulatorConfig config, EcsTaskRoleCredentials credentials,
                                        EcsTaskRoleCredentialsBindAddresses bindAddresses) {
        this(vertx, config, credentials, bindAddresses, null);
    }

    /** A server outside CDI, listening where {@link EcsTaskRoleCredentialsBindAddresses} says for this host. */
    public EcsTaskRoleCredentialsServer(Vertx vertx, EmulatorConfig config, EcsTaskRoleCredentials credentials) {
        this(vertx, config, credentials, EcsTaskRoleCredentialsBindAddresses.forThisHost(config), null);
    }

    /** {@code retryTimer} schedules the retries of a failed read of Floci's networks; null means Vert.x timers. */
    EcsTaskRoleCredentialsServer(Vertx vertx, EmulatorConfig config, EcsTaskRoleCredentials credentials,
                                 EcsTaskRoleCredentialsBindAddresses bindAddresses, RetryTimer retryTimer) {
        this.vertx = vertx;
        this.config = config;
        this.credentials = credentials;
        this.listeners = new NetworkListeners(vertx, "ECS task-role credentials server", bindAddresses::resolve,
                bindAddresses::membershipSource, retryTimer);
    }

    /**
     * Listens on each address {@link EcsTaskRoleCredentialsBindAddresses} gives, and follows Floci's Docker networks
     * where those addresses do ({@link NetworkListeners}). Completes when every listener listens, also when Docker
     * cannot list Floci's networks yet, which are then read again until it can. Completes exceptionally when the
     * addresses cannot be chosen or one cannot be bound, once every listener is closed, so the next start binds them
     * all again; a start until then waits on the failing one.
     */
    public synchronized CompletableFuture<Void> start() {
        if (listening != null) {
            return listening;
        }
        CompletableFuture<Void> future = new CompletableFuture<>();
        // Set before the listeners start: a bind that has already failed completes on this thread.
        listening = future;
        Router router = Router.router(vertx);
        router.get("/v2/credentials/:id").blockingHandler(this::handleCredentials);
        listeners.start(router, config.services().ecs().taskRoleCredentials().port()).whenComplete((ok, failure) -> {
            Throwable cause = failure instanceof CompletionException && failure.getCause() != null
                    ? failure.getCause() : failure;
            if (cause == null || cause instanceof NetworksUnreadable) {
                future.complete(null);
                return;
            }
            LOG.warnv("ECS task-role credentials server failed to start: {0}", cause.getMessage());
            // A start meanwhile waits on this one, so it cannot open listeners this cleanup would close.
            listeners.stop().whenComplete((closed, ignored) -> {
                synchronized (this) {
                    if (listening == future) {
                        listening = null;
                    }
                }
                future.completeExceptionally(cause);
            });
        });
        return future;
    }

    /**
     * Whether the server was started: by Floci's start with ECS task-role credentials on, or by the
     * first CodeBuild build that needed it.
     */
    public synchronized boolean isRunning() {
        return listening != null;
    }

    /** The addresses the server listens on or is opening a listener on. */
    Set<String> listenAddresses() {
        return listeners.addresses();
    }

    public synchronized void stop() {
        listening = null;
        listeners.stop();
    }

    private void handleCredentials(RoutingContext ctx) {
        String path = "/v2/credentials/" + ctx.pathParam("id");
        Optional<SessionCredential> session = credentials.resolveByPath(path, Instant.now());
        if (session.isEmpty()) {
            ctx.response().setStatusCode(404).end();
            return;
        }
        ctx.response().putHeader("content-type", "application/json").end(asJson(session.get()));
    }

    /** The session as the container credentials provider of the AWS SDKs reads it. */
    static String asJson(SessionCredential session) {
        return new JsonObject()
                .put("RoleArn", session.getRoleArn())
                .put("AccessKeyId", session.getAccessKeyId())
                .put("SecretAccessKey", session.getSecretAccessKey())
                .put("Token", session.getSessionToken())
                .put("Expiration", ISO.format(session.getExpiration())).encode();
    }
}
