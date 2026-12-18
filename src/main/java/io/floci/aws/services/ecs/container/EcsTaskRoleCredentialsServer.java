package io.floci.aws.services.ecs.container;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.services.iam.model.SessionCredential;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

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
    /** The first wait before Floci's Docker networks are read again after a failed read; it doubles up to the max. */
    static final long FIRST_RETRY_MILLIS = 1_000;
    private static final long MAX_RETRY_MILLIS = 30_000;
    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'")
            .withZone(ZoneOffset.UTC);

    private final Vertx vertx;
    private final EmulatorConfig config;
    private final EcsTaskRoleCredentials credentials;
    private final EcsTaskRoleCredentialsBindAddresses bindAddresses;
    private final Runnable membershipListener = this::listenOnJoinedNetworks;

    /** One listener per address; guarded by this server's monitor, as are the fields below. */
    private final Map<String, HttpServer> listeners = new LinkedHashMap<>();
    /** The bind in progress or done, so that a start during another's bind waits on that bind. */
    private CompletableFuture<Void> listening;
    private Router router;
    private int port;
    private CurrentContainerNetworkResolver membership;
    /** Whether a read of Floci's Docker networks is already scheduled. */
    private boolean rereadScheduled;

    @Inject
    public EcsTaskRoleCredentialsServer(Vertx vertx, EmulatorConfig config, EcsTaskRoleCredentials credentials,
                                        EcsTaskRoleCredentialsBindAddresses bindAddresses) {
        this.vertx = vertx;
        this.config = config;
        this.credentials = credentials;
        this.bindAddresses = bindAddresses;
    }

    /** A server outside CDI, listening where {@link EcsTaskRoleCredentialsBindAddresses} says for this host. */
    public EcsTaskRoleCredentialsServer(Vertx vertx, EmulatorConfig config, EcsTaskRoleCredentials credentials) {
        this(vertx, config, credentials, EcsTaskRoleCredentialsBindAddresses.forThisHost(config));
    }

    /**
     * Listens on each address {@link EcsTaskRoleCredentialsBindAddresses} gives. Completes when every one listens,
     * and exceptionally when the addresses cannot be chosen or one cannot be bound, leaving none open. Where the
     * addresses follow Floci's Docker networks, a network Floci joins later gets a listener when it joins, and
     * networks Docker could not list yet are read again until it can.
     */
    public synchronized CompletableFuture<Void> start() {
        if (listening != null) {
            return listening;
        }
        List<String> addresses;
        boolean networksUnread = false;
        try {
            addresses = bindAddresses.resolve();
        } catch (EcsTaskRoleCredentialsBindAddresses.NetworksUnreadable e) {
            LOG.warnv("ECS task-role credentials server cannot read Floci''s Docker networks yet, and reads them"
                    + " again: {0}", e.getMessage());
            addresses = e.addresses();
            networksUnread = true;
        } catch (RuntimeException e) {
            LOG.warnv("ECS task-role credentials server cannot choose its addresses: {0}", e.getMessage());
            return CompletableFuture.failedFuture(e);
        }
        CompletableFuture<Void> future = new CompletableFuture<>();
        port = config.services().ecs().taskRoleCredentials().port();
        router = Router.router(vertx);
        router.get("/v2/credentials/:id").blockingHandler(this::handleCredentials);

        List<HttpServer> servers = new ArrayList<>();
        List<Future<HttpServer>> binds = new ArrayList<>();
        for (String address : addresses) {
            HttpServer server = vertx.createHttpServer();
            servers.add(server);
            listeners.put(address, server);
            binds.add(server.requestHandler(router).listen(port, address));
        }
        String where = String.join(", ", addresses);
        int boundPort = port;
        Future.join(binds).onComplete(result -> {
            if (result.succeeded()) {
                LOG.infov("ECS task-role credentials server listening on {0} port {1,number,#}", where, boundPort);
                future.complete(null);
            } else {
                LOG.warnv("ECS task-role credentials server failed to start on {0} port {1,number,#}: {2}",
                        where, boundPort, result.cause().getMessage());
                // A failed bind leaves nothing behind, so the next start tries every bind again.
                synchronized (this) {
                    if (listening == future) {
                        release();
                    }
                }
                servers.forEach(HttpServer::close);
                future.completeExceptionally(result.cause());
            }
        });
        listening = future;
        membership = bindAddresses.membershipSource();
        if (membership != null) {
            membership.onMembershipChange(membershipListener);
        }
        rereadScheduled = false;
        if (networksUnread) {
            readNetworksAgainLater(FIRST_RETRY_MILLIS);
        }
        return future;
    }

    /**
     * Whether the server was started: by Floci's start with ECS task-role credentials on, or by the
     * first CodeBuild build that needed it.
     */
    public synchronized boolean isRunning() {
        return !listeners.isEmpty();
    }

    public synchronized void stop() {
        listeners.values().forEach(HttpServer::close);
        release();
    }

    /** Forgets the listeners and the bind, and stops following Floci's networks. Holds this server's monitor. */
    private void release() {
        listeners.clear();
        listening = null;
        if (membership != null) {
            membership.removeMembershipListener(membershipListener);
            membership = null;
        }
    }

    /**
     * Opens a listener on each address the server should listen on and does not yet, such as Floci's address on a
     * Docker network it just joined. Waits for a start's bind in progress; does nothing once the server stops.
     */
    void listenOnJoinedNetworks() {
        listenOnJoinedNetworks(FIRST_RETRY_MILLIS);
    }

    /** {@link #listenOnJoinedNetworks()}, reading the networks again after {@code retryMillis} if Docker cannot. */
    private void listenOnJoinedNetworks(long retryMillis) {
        CompletableFuture<Void> bound;
        synchronized (this) {
            bound = listening;
        }
        if (bound == null) {
            return;
        }
        if (!bound.isDone()) {
            bound.thenRunAsync(() -> listenOnJoinedNetworks(retryMillis));
            return;
        }
        List<String> wanted;
        boolean networksUnread = false;
        try {
            wanted = bindAddresses.resolve();
        } catch (EcsTaskRoleCredentialsBindAddresses.NetworksUnreadable e) {
            LOG.debugv("ECS task-role credentials server still cannot read Floci''s Docker networks: {0}",
                    e.getMessage());
            wanted = e.addresses();
            networksUnread = true;
        } catch (RuntimeException e) {
            LOG.warnv("ECS task-role credentials server cannot choose its addresses: {0}", e.getMessage());
            return;
        }
        synchronized (this) {
            if (listening != bound || bound.isCompletedExceptionally()) {
                return;
            }
            for (String address : wanted) {
                if (!listeners.containsKey(address)) {
                    listenAlsoOn(address);
                }
            }
            if (networksUnread) {
                readNetworksAgainLater(Math.min(retryMillis * 2, MAX_RETRY_MILLIS));
            }
        }
    }

    /**
     * Reads Floci's Docker networks again after {@code delayMillis}, off the event loop, as Docker calls block; once,
     * however many reads failed meanwhile. Holds this server's monitor.
     */
    private void readNetworksAgainLater(long delayMillis) {
        if (rereadScheduled) {
            return;
        }
        rereadScheduled = true;
        vertx.setTimer(delayMillis, id -> CompletableFuture.runAsync(() -> {
            synchronized (this) {
                rereadScheduled = false;
            }
            listenOnJoinedNetworks(delayMillis);
        }));
    }

    /** Opens one more listener, which a failed bind removes again. Holds this server's monitor. */
    private void listenAlsoOn(String address) {
        HttpServer server = vertx.createHttpServer();
        listeners.put(address, server);
        int boundPort = port;
        server.requestHandler(router).listen(port, address).onComplete(result -> {
            if (result.succeeded()) {
                LOG.infov("ECS task-role credentials server also listening on {0} port {1,number,#}", address,
                        boundPort);
                return;
            }
            LOG.warnv("ECS task-role credentials server could not listen on {0} port {1,number,#}: {2}", address,
                    boundPort, result.cause().getMessage());
            synchronized (this) {
                listeners.remove(address, server);
            }
            server.close();
        });
    }

    private void handleCredentials(RoutingContext ctx) {
        String path = "/v2/credentials/" + ctx.pathParam("id");
        Optional<SessionCredential> session = credentials.resolveByPath(path, Instant.now());
        if (session.isEmpty()) {
            ctx.response().setStatusCode(404).end();
            return;
        }
        SessionCredential creds = session.get();
        ctx.response().putHeader("content-type", "application/json").end(new JsonObject()
                .put("RoleArn", creds.getRoleArn())
                .put("AccessKeyId", creds.getAccessKeyId())
                .put("SecretAccessKey", creds.getSecretAccessKey())
                .put("Token", creds.getSessionToken())
                .put("Expiration", ISO.format(creds.getExpiration())).encode());
    }
}
