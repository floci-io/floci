package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.NetworkExposureGuard;
import io.floci.aws.core.common.AvailabilityZoneIds;
import io.floci.aws.core.common.AvailabilityZones;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.dns.DnsClientVpcSource;
import io.floci.aws.core.common.docker.BridgeGatewayRelay;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.services.ec2.Ec2InstanceCredentials.RoleDelivery;
import io.floci.aws.services.ec2.model.GroupIdentifier;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceNetworkInterface;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2instanceconnect.InstanceConnectKeys;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.InstanceProfile;
import io.floci.aws.services.iam.model.SessionCredential;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import io.vertx.ext.web.handler.BodyHandler;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.inject.Provider;
import org.jboss.logging.Logger;

import java.net.BindException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * IMDS-compatible HTTP server on port 9169 of the Floci host, at the addresses {@link Ec2MetadataBindAddresses} gives.
 * EC2 containers are launched with AWS_EC2_METADATA_SERVICE_ENDPOINT pointing here.
 *
 * Implements IMDSv2 (token-based) and IMDSv1 (no token) — containers using the
 * standard AWS SDK credential chain will hit /latest/meta-data/iam/security-credentials/
 * to obtain temporary credentials backed by the instance's IAM instance profile.
 */
@ApplicationScoped
public class Ec2MetadataServer implements DnsClientVpcSource {

    private static final Logger LOG = Logger.getLogger(Ec2MetadataServer.class);
    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'")
            .withZone(ZoneOffset.UTC);
    /** IMDSv2 tokens live from one second up to six hours. */
    private static final int MAX_TOKEN_TTL_SECONDS = 21_600;
    private static final String IDENTITY_ROLE = "ec2-instance";
    private static final String LOOPBACK = "127.0.0.1";
    private static final long DOCKER_SUBNETS_REFRESH_NANOS = 5_000_000_000L;
    private static final long MAX_REQUEST_BODY_BYTES = 4096;
    private static final String INSTANCE_TAGS_PREFIX = "/latest/meta-data/tags/instance/";
    /** How soon to read Floci's Docker networks again after a failed read, doubling up to the longest wait. */
    static final Duration FIRST_NETWORK_RETRY = Duration.ofSeconds(1);
    static final Duration LONGEST_NETWORK_RETRY = Duration.ofSeconds(30);
    /** A listener after a close retries a refused bind this often, first after this wait, about 0.6 s in all. */
    private static final int REBIND_RETRIES = 6;
    private static final long FIRST_REBIND_WAIT_MILLIS = 10;

    private final Vertx vertx;
    private final EmulatorConfig config;
    private final Ec2InstanceCredentials credentials;
    private final Clock clock;
    private final Provider<Ec2Service> ec2Service;

    /** IMDSv2: token value → Instance */
    private final Map<String, SessionToken> tokens = new ConcurrentHashMap<>();
    /** IMDSv1 fallback: container bridge IP → Instance */
    private final Map<String, Instance> containerIpToInstance = new ConcurrentHashMap<>();
    /** IMDS registrations may survive a stopped workload in a retained helper namespace. */
    // Keep revocation visible to in-flight restarts without retaining discarded instances.
    private final Map<Instance, DnsSuspension> dnsSuspendedInstances =
            Collections.synchronizedMap(new WeakHashMap<>());
    private final Set<Instance> credentialsRevoked = Collections.newSetFromMap(
            Collections.synchronizedMap(new WeakHashMap<>()));
    /** Cluster nodes whose instance-profile identity their registrar synthesizes rather than IAM holding it. */
    private final Set<Instance> synthesizedProfiles = ConcurrentHashMap.newKeySet();
    /**
     * The relays that name each caller in X-Forwarded-For, by address, each with the callers it may name: the header
     * is read from them alone, and only for those callers.
     */
    private final Map<String, Predicate<String>> forwarders = new ConcurrentHashMap<>();

    /** The router the listeners share, set while the server is started. */
    private volatile Router router;
    /** Serializes {@link #syncListeners}, so one reading older addresses cannot apply them after a newer one. */
    private final Object syncLock = new Object();
    /** One listener per address, by address; guarded by this server's monitor. */
    private final Map<String, HttpServer> listeners = new LinkedHashMap<>();
    /** Closes still under way, by address, which a new listener there waits for; guarded by this server's monitor. */
    private final Map<String, Future<Void>> closing = new HashMap<>();
    /** Addresses a listener was closed on and none has listened on since; guarded by this server's monitor. */
    private final Set<String> closedSinceListening = new HashSet<>();
    /** Where to listen; null, as in tests that construct the server, means loopback alone. */
    private final Ec2MetadataBindAddresses bindAddresses;
    private CurrentContainerNetworkResolver membership;
    private final Runnable membershipListener = this::syncListeners;
    private final RetryTimer retryTimer;
    /** Cancels the pending read of Floci's networks, null when none is pending; guarded by this server's monitor. */
    private Runnable pendingNetworkRetry;
    /** The wait before the pending read of Floci's networks; guarded by this server's monitor. */
    private Duration pendingNetworkRetryDelay;
    /** The wait before the next read of Floci's networks after a failed one; guarded by this server's monitor. */
    private Duration networkRetryDelay = FIRST_NETWORK_RETRY;
    /** Reads Docker's network subnets; none outside CDI unless a test sets its own. */
    private volatile Supplier<List<String>> dockerSubnetSource = List::of;
    /** Docker's network subnets as last read, with when; replaced whole, so a reader sees one read. */
    private volatile DockerSubnets dockerSubnets = DockerSubnets.NONE;
    /** The read of Docker's networks under way, null when none is; guarded by this server's monitor. */
    private Future<DockerSubnets> dockerSubnetsRead;
    /** How many refusals wait for {@link #dockerSubnetsRead}; guarded by this server's monitor. */
    private int dockerSubnetsReadWaiters;
    private final InstanceConnectKeys instanceConnect;

    @Inject
    public Ec2MetadataServer(Vertx vertx, EmulatorConfig config, IamService iamService,
                             InstanceConnectKeys instanceConnect, Provider<Ec2Service> ec2Service,
                             Ec2MetadataBindAddresses bindAddresses, ContainerLifecycleManager lifecycleManager) {
        this(vertx, config, iamService, Clock.systemUTC(), instanceConnect, ec2Service, bindAddresses);
        dockerSubnetSource(() -> BridgeGatewayRelay.subnetsOf(
                lifecycleManager.getDockerClient().listNetworksCmd().exec()));
    }

    /** Where the explanation of a refusal may go: Docker's networks, read off the event loop. Tests set their own. */
    void dockerSubnetSource(Supplier<List<String>> source) {
        this.dockerSubnetSource = source;
    }

    Ec2MetadataServer(Vertx vertx, EmulatorConfig config, IamService iamService,
                      InstanceConnectKeys instanceConnect) {
        this(vertx, config, iamService, Clock.systemUTC(), instanceConnect, null);
    }

    Ec2MetadataServer(Vertx vertx, EmulatorConfig config, IamService iamService, Clock clock) {
        this(vertx, config, iamService, clock, null);
    }

    Ec2MetadataServer(Vertx vertx, EmulatorConfig config, IamService iamService, Clock clock,
                      InstanceConnectKeys instanceConnect) {
        this(vertx, config, iamService, clock, instanceConnect, null);
    }

    Ec2MetadataServer(Vertx vertx, EmulatorConfig config, IamService iamService, Clock clock,
                      InstanceConnectKeys instanceConnect, Provider<Ec2Service> ec2Service) {
        this(vertx, config, iamService, clock, instanceConnect, ec2Service, null);
    }

    Ec2MetadataServer(Vertx vertx, EmulatorConfig config, IamService iamService, Clock clock,
                      InstanceConnectKeys instanceConnect, Provider<Ec2Service> ec2Service,
                      Ec2MetadataBindAddresses bindAddresses) {
        this(vertx, config, iamService, clock, instanceConnect, ec2Service, bindAddresses, null);
    }

    /** {@code retryTimer} schedules the retries of a failed network read; null means Vert.x timers. */
    Ec2MetadataServer(Vertx vertx, EmulatorConfig config, IamService iamService, Clock clock,
                      InstanceConnectKeys instanceConnect, Provider<Ec2Service> ec2Service,
                      Ec2MetadataBindAddresses bindAddresses, RetryTimer retryTimer) {
        this.retryTimer = retryTimer != null ? retryTimer : this::vertxTimer;
        this.vertx = vertx;
        this.config = config;
        this.credentials = new Ec2InstanceCredentials(iamService);
        this.clock = clock;
        this.instanceConnect = instanceConnect;
        this.ec2Service = ec2Service;
        this.bindAddresses = bindAddresses;
    }

    /** EC2 Instance Connect's signing material, for installing its trust anchor in guests; empty in tests. */
    public Optional<InstanceConnectKeys> instanceConnect() {
        return Optional.ofNullable(instanceConnect);
    }

    /**
     * Trusts the relay at {@code address}, which holds 169.254.169.254 for containers that cannot hold it themselves and
     * names each caller's address in {@code X-Forwarded-For}: a request from it is answered for that caller when
     * {@code callers} accepts the caller's address, the relay's own callers only. A caller it may not name, or a header
     * from any other source, is ignored, so the request is answered for the address it came from.
     */
    public void trustForwarder(String address, Predicate<String> callers) {
        if (address != null && !address.isBlank() && callers != null) {
            forwarders.put(address, callers);
        }
    }

    /** Stops trusting the relay at {@code address}, which has gone. */
    public void distrustForwarder(String address) {
        if (address != null) {
            forwarders.remove(address);
        }
    }

    /** Called by Ec2ContainerManager after a container starts to register its IP. */
    public void registerContainer(String containerIp, String instanceId, Instance instance) {
        if (containerIp != null && !containerIp.isBlank()) {
            synchronized (instance) {
                if (!credentialsRevoked.contains(instance)) {
                    credentials.register(instance);
                }
            }
            containerIpToInstance.put(containerIp, instance);
            LOG.debugv("IMDS: registered container {0} → instance {1}", containerIp, instanceId);
        }
    }

    /** Called by Ec2ContainerManager when a container is terminated. */
    public void unregisterContainer(String containerIp, Instance instance) {
        if (containerIp != null && instance != null) {
            containerIpToInstance.remove(containerIp, instance);
        }
    }

    void rollbackContainerRegistration(String containerIp, Instance instance) {
        containerIpToInstance.remove(containerIp, instance);
        if (!containerIpToInstance.containsValue(instance)) {
            credentials.unregister(instance);
            tokens.values().removeIf(token -> token.instance() == instance);
        }
    }

    /** Reconcile every Docker attachment without retaining stale addresses after restart. */
    public void reconcileContainerAddresses(Set<String> addresses, Instance instance) {
        for (String address : addresses) {
            registerContainer(address, instance.getInstanceId(), instance);
        }
        containerIpToInstance.entrySet().removeIf(entry ->
                entry.getValue() == instance && !addresses.contains(entry.getKey()));
    }

    /**
     * Registers a cluster node that another service synthesizes instead of EC2 launching it. Its
     * instance-profile ARN and ID are the registrar's own, so {@code iam/info} reports them while IAM
     * holds no such profile.
     */
    public void reconcileClusterNodeAddresses(Set<String> addresses, Instance instance) {
        synthesizedProfiles.add(instance);
        reconcileContainerAddresses(addresses, instance);
    }

    public void unregisterInstance(Instance instance) {
        if (instance != null) {
            suspendDns(instance);
            containerIpToInstance.entrySet().removeIf(entry -> entry.getValue() == instance);
            synthesizedProfiles.remove(instance);
            credentials.unregister(instance);
            tokens.values().removeIf(token -> token.instance() == instance);
        }
    }

    /** Revoke guest authentication independently of its retained Docker address ownership. */
    void revokeInstanceCredentials(Instance instance) {
        synchronized (instance) {
            credentialsRevoked.add(instance);
            credentials.unregister(instance);
            tokens.values().removeIf(token -> token.instance() == instance);
        }
    }

    static final class DnsSuspension {
    }

    DnsSuspension suspendDns(Instance instance) {
        DnsSuspension suspension = new DnsSuspension();
        dnsSuspendedInstances.put(instance, suspension);
        return suspension;
    }

    void suspendContainerDns(String containerId) {
        if (containerId == null || containerId.isBlank()) {
            return;
        }
        for (Instance instance : containerIpToInstance.values()) {
            synchronized (instance) {
                if (containerId.equals(instance.getDockerContainerId())) {
                    suspendDns(instance);
                }
            }
        }
    }

    DnsSuspension dnsSuspension(Instance instance) {
        return dnsSuspendedInstances.get(instance);
    }

    void resumeDns(Instance instance, DnsSuspension suspension) {
        if (suspension != null) {
            dnsSuspendedInstances.remove(instance, suspension);
        }
    }

    @Override
    public Optional<ClientVpc> vpcForClient(String clientAddress) {
        if (clientAddress == null || clientAddress.isBlank()) {
            return Optional.empty();
        }
        Instance instance = containerIpToInstance.get(clientAddress);
        if (instance == null || dnsSuspendedInstances.containsKey(instance) || instance.getOwnerId() == null || instance.getOwnerId().isBlank()
                || instance.getRegion() == null || instance.getRegion().isBlank()
                || instance.getVpcId() == null || instance.getVpcId().isBlank()) {
            return Optional.empty();
        }
        ClientVpc origin = new ClientVpc(instance.getOwnerId(), instance.getRegion(), instance.getVpcId());
        if (dnsSuspendedInstances.containsKey(instance) || containerIpToInstance.get(clientAddress) != instance) {
            return Optional.empty();
        }
        return Optional.of(origin);
    }

    Optional<Instance> registeredContainer(String containerIp) {
        return Optional.ofNullable(containerIpToInstance.get(containerIp));
    }

    public CompletableFuture<Void> start() {
        return route() ? syncListeners() : CompletableFuture.completedFuture(null);
    }

    /** Builds the router and watches Floci's networks; false when the server was started already. */
    private synchronized boolean route() {
        if (this.router != null) {
            return false;
        }
        Router router = Router.router(vertx);
        // One gate before every route, method and unknown path: a source registered to no instance gets the refusal
        // and nothing else, its body unread. Then an instance whose HttpTokens is required refuses tokenless reads,
        // as on AWS; methods IMDS does not serve keep the router's own answers rather than all becoming 405.
        router.route().handler(this::refuseTokenlessReadsWhenTokensAreRequired);
        // IMDS takes no request bodies, so a registered caller may send only a small one.
        router.route().handler(BodyHandler.create().setBodyLimit(MAX_REQUEST_BODY_BYTES));

        // IMDSv2 token endpoint
        router.put("/latest/api/token").handler(this::handleToken);

        // Metadata endpoints
        router.get("/latest/meta-data/instance-id").handler(ctx -> handleText(ctx, inst -> inst.getInstanceId()));
        router.get("/latest/meta-data/ami-id").handler(ctx -> handleText(ctx, inst -> inst.getImageId()));
        router.get("/latest/meta-data/instance-type").handler(ctx -> handleText(ctx, inst -> inst.getInstanceType()));
        router.get("/latest/meta-data/local-ipv4").handler(ctx -> handleText(ctx, inst -> inst.getPrivateIpAddress()));
        router.get("/latest/meta-data/public-ipv4").handler(ctx -> handleText(ctx, inst -> inst.getPublicIpAddress()));
        router.get("/latest/meta-data/public-hostname").handler(ctx -> handleText(ctx, inst -> inst.getPublicDnsName()));
        router.get("/latest/meta-data/local-hostname").handler(ctx -> handleText(ctx, inst -> inst.getPrivateDnsName()));
        router.get("/latest/meta-data/hostname").handler(ctx -> handleText(ctx, inst -> inst.getPrivateDnsName()));
        router.get("/latest/meta-data/mac").handler(ctx -> handleMac(ctx));
        router.get("/latest/meta-data/security-groups").handler(ctx -> handleSecurityGroups(ctx));
        // The primary interface's IPv6 address; per-interface fields share the live network metadata view below.
        router.get("/latest/meta-data/ipv6")
                .handler(ctx -> handleText(ctx, Ec2MetadataServer::primaryIpv6));
        router.get("/latest/meta-data/network/interfaces/macs").blockingHandler(this::handleNetworkMetadata);
        router.get("/latest/meta-data/network/interfaces/macs/").blockingHandler(this::handleNetworkMetadata);
        router.get("/latest/meta-data/network/interfaces/macs/*").blockingHandler(this::handleNetworkMetadata);

        router.get("/latest/meta-data/placement/availability-zone").handler(ctx -> handleText(ctx,
                this::availabilityZone));
        router.get("/latest/meta-data/placement/availability-zone-id").handler(ctx -> handleText(ctx, inst ->
                AvailabilityZoneIds.forZoneName(inst.getRegion(), availabilityZone(inst))));
        router.get("/latest/meta-data/placement/region").handler(ctx -> handleText(ctx, inst -> inst.getRegion()));
        router.get("/latest/meta-data/iam/info").handler(ctx -> handleIamInfo(ctx));
        router.get("/latest/meta-data/iam/security-credentials/").handler(ctx -> handleCredentialsList(ctx));
        router.get("/latest/meta-data/iam/security-credentials/:role").handler(ctx -> handleCredentials(ctx));
        router.get("/latest/meta-data/identity-credentials").handler(ctx -> handleListing(ctx, "ec2/"));
        router.get("/latest/meta-data/identity-credentials/").handler(ctx -> handleListing(ctx, "ec2/"));
        router.get("/latest/meta-data/identity-credentials/ec2").handler(ctx -> handleListing(ctx, "info\nsecurity-credentials/"));
        router.get("/latest/meta-data/identity-credentials/ec2/").handler(ctx -> handleListing(ctx, "info\nsecurity-credentials/"));
        router.get("/latest/meta-data/identity-credentials/ec2/info").handler(ctx -> handleIdentityInfo(ctx));
        router.get("/latest/meta-data/identity-credentials/ec2/security-credentials")
                .handler(ctx -> handleListing(ctx, IDENTITY_ROLE));
        router.get("/latest/meta-data/identity-credentials/ec2/security-credentials/")
                .handler(ctx -> handleListing(ctx, IDENTITY_ROLE));
        router.get("/latest/meta-data/identity-credentials/ec2/security-credentials/" + IDENTITY_ROLE)
                .handler(ctx -> handleIdentityCredentials(ctx));
        router.get("/latest/meta-data/tags/instance").handler(ctx -> handleInstanceTagKeys(ctx));
        router.get("/latest/meta-data/tags/instance/").handler(ctx -> handleInstanceTagKeys(ctx));
        router.getWithRegex("/latest/meta-data/tags/instance/.+").handler(ctx -> handleInstanceTagValue(ctx));
        router.get("/latest/meta-data/services/domain").handler(ctx -> handleText(ctx, inst -> AwsRegions.dnsSuffixFor(inst.getRegion())));
        // EC2 Instance Connect. The agent probes active-keys with HEAD before fetching it. Blocking
        // handlers: the first call generates RSA key pairs and every one signs, which must not stall the event loop.
        router.route("/latest/meta-data/managed-ssh-keys/active-keys/:user").method(HttpMethod.GET)
                .method(HttpMethod.HEAD).blockingHandler(this::handleManagedSshKeys);
        router.get("/latest/meta-data/managed-ssh-keys/signer-cert").blockingHandler(ctx -> handleInstanceConnect(ctx,
                (keys, inst) -> keys.signerCertificateChain(inst.getRegion())));
        router.get("/latest/meta-data/managed-ssh-keys/signer-ocsp").blockingHandler(ctx -> handleInstanceConnect(ctx,
                (keys, inst) -> String.join("\n", keys.ocspStaples(inst.getRegion()).keySet())));
        router.get("/latest/meta-data/managed-ssh-keys/signer-ocsp/:fingerprint").blockingHandler(ctx -> handleInstanceConnect(ctx,
                (keys, inst) -> keys.ocspStaples(inst.getRegion()).get(ctx.pathParam("fingerprint"))));
        router.get("/latest/user-data").handler(ctx -> handleUserData(ctx));
        router.get("/latest/dynamic/instance-identity/document").handler(ctx -> handleIdentityDocument(ctx));

        this.router = router;
        membership = bindAddresses == null ? null : bindAddresses.membershipSource();
        if (membership != null) {
            membership.onMembershipChange(membershipListener);
        }
        return true;
    }

    /**
     * Opens a listener on each address {@link Ec2MetadataBindAddresses} now gives and closes the rest, so a network
     * Floci joins gets one and one it leaves loses its. Completes when the new listeners listen, exceptionally when
     * one cannot or the addresses cannot be read, which is retried at the next change.
     *
     * <p>When Docker cannot tell which networks Floci is on, the addresses that do not depend on it open and every
     * listener stays: a failed read says nothing about which networks Floci left. The read is then retried on its
     * own, waiting {@link #FIRST_NETWORK_RETRY} and doubling up to {@link #LONGEST_NETWORK_RETRY}, until one
     * succeeds or the server stops.
     */
    CompletableFuture<Void> syncListeners() {
        synchronized (syncLock) {
            if (router == null) {
                return CompletableFuture.completedFuture(null);
            }
            List<String> wanted;
            try {
                wanted = bindAddresses == null ? List.of(LOOPBACK) : bindAddresses.resolve();
            } catch (Ec2MetadataBindAddresses.NetworksUnreadable e) {
                Duration delay = retryNetworksLater();
                LOG.warnv(e, "EC2 IMDS server cannot read Floci''s Docker networks, keeps its listeners and"
                        + " reads them again in {0,number,#} s: {1}", delay.toSeconds(), e.getMessage());
                return apply(e.addresses(), false).thenCompose(opened -> CompletableFuture.<Void>failedFuture(e));
            } catch (RuntimeException e) {
                LOG.warnv(e, "EC2 IMDS server cannot choose its addresses and keeps its listeners: {0}",
                        e.getMessage());
                return CompletableFuture.failedFuture(e);
            }
            cancelNetworkRetry();
            return apply(wanted, true);
        }
    }

    /** Schedules a read of Floci's networks unless one is pending; returns the wait before the pending one. */
    private synchronized Duration retryNetworksLater() {
        if (pendingNetworkRetry == null) {
            pendingNetworkRetryDelay = networkRetryDelay;
            pendingNetworkRetry = retryTimer.schedule(networkRetryDelay, this::retryNetworks);
            Duration doubled = networkRetryDelay.multipliedBy(2);
            networkRetryDelay = doubled.compareTo(LONGEST_NETWORK_RETRY) > 0 ? LONGEST_NETWORK_RETRY : doubled;
        }
        return pendingNetworkRetryDelay;
    }

    private void retryNetworks() {
        synchronized (this) {
            pendingNetworkRetry = null;
        }
        syncListeners();
    }

    private synchronized void cancelNetworkRetry() {
        if (pendingNetworkRetry != null) {
            pendingNetworkRetry.run();
            pendingNetworkRetry = null;
        }
        networkRetryDelay = FIRST_NETWORK_RETRY;
    }

    /** Runs {@code task} off the event loop after {@code delay}, for it reads Docker; the result cancels it. */
    private Runnable vertxTimer(Duration delay, Runnable task) {
        long timer = vertx.setTimer(Math.max(1, delay.toMillis()), fired -> vertx.executeBlocking(() -> {
            task.run();
            return null;
        }));
        return () -> vertx.cancelTimer(timer);
    }

    /**
     * Opens the listeners {@code wanted} lacks and, when {@code closeOthers}, closes those it does not name. The
     * caller holds {@link #syncLock}.
     */
    private synchronized CompletableFuture<Void> apply(List<String> wanted, boolean closeOthers) {
        if (router == null) {
            return CompletableFuture.completedFuture(null);
        }
        int port = config.services().ec2().imdsPort();
        listeners.entrySet().removeIf(listener -> {
            if (!closeOthers || wanted.contains(listener.getKey())) {
                return false;
            }
            close(listener.getKey(), listener.getValue());
            LOG.infov("EC2 IMDS server stopped listening on {0}:{1,number,#}", listener.getKey(), port);
            return true;
        });
        List<CompletableFuture<Void>> opening = new ArrayList<>();
        for (String address : wanted) {
            if (!listeners.containsKey(address)) {
                opening.add(listen(address, port));
            }
        }
        return CompletableFuture.allOf(opening.toArray(CompletableFuture[]::new));
    }

    /** Closes {@code server}, remembering the close until it is done; the caller holds this server's monitor. */
    private void close(String address, HttpServer server) {
        Future<Void> closed = server.close();
        closing.put(address, closed);
        closedSinceListening.add(address);
        closed.onComplete(ignored -> {
            synchronized (this) {
                closing.remove(address, closed);
            }
        });
    }

    /**
     * Opens a listener on {@code address} once any listener there before it has closed, so leaving a network and
     * joining it again does not race the old socket; the caller holds this server's monitor. A close can complete
     * before the operating system lets the address go, so a listener on an address closed since one last listened
     * there retries a refused bind a few times, waiting {@link #FIRST_REBIND_WAIT_MILLIS} and doubling.
     */
    private CompletableFuture<Void> listen(String address, int port) {
        CompletableFuture<Void> future = new CompletableFuture<>();
        HttpServer server = vertx.createHttpServer();
        listeners.put(address, server);
        int retries = closedSinceListening.contains(address) ? REBIND_RETRIES : 0;
        closing.getOrDefault(address, Future.succeededFuture())
                .onComplete(ignored -> bind(server, address, port, future, retries, FIRST_REBIND_WAIT_MILLIS));
        return future;
    }

    private synchronized void bind(HttpServer server, String address, int port, CompletableFuture<Void> future,
                                   int retries, long waitMillis) {
        if (listeners.get(address) != server) {
            // The server stopped, or the address was dropped again, while the listener before closed.
            future.complete(null);
            return;
        }
        server.requestHandler(router).listen(port, address).onComplete(result -> {
            if (result.succeeded()) {
                LOG.infov("EC2 IMDS server listening on {0}:{1,number,#}", address, port);
                synchronized (this) {
                    closedSinceListening.remove(address);
                }
                future.complete(null);
            } else if (retries > 0 && result.cause() instanceof BindException) {
                LOG.debugv("EC2 IMDS server retries listening on {0}:{1,number,#}, still held by the listener"
                        + " before: {2}", address, port, result.cause().getMessage());
                rebindLater(server, address, port, future, retries - 1, waitMillis);
            } else {
                LOG.warnv("EC2 IMDS server failed to listen on {0}:{1,number,#}: {2}", address, port,
                        result.cause().getMessage());
                synchronized (this) {
                    listeners.remove(address, server);
                }
                future.completeExceptionally(result.cause());
            }
        });
    }

    /** Binds a fresh listener in place of {@code failed} after {@code waitMillis}, unless the address was dropped. */
    private synchronized void rebindLater(HttpServer failed, String address, int port, CompletableFuture<Void> future,
                                          int retries, long waitMillis) {
        if (listeners.get(address) != failed) {
            future.complete(null);
            return;
        }
        HttpServer next = vertx.createHttpServer();
        listeners.put(address, next);
        vertx.setTimer(waitMillis, fired -> bind(next, address, port, future, retries, waitMillis * 2));
    }

    /** The addresses the server listens on or is opening a listener on. */
    synchronized Set<String> listenAddresses() {
        return Set.copyOf(listeners.keySet());
    }

    public synchronized void stop() {
        credentials.clear();
        tokens.clear();
        containerIpToInstance.clear();
        dnsSuspendedInstances.clear();
        synthesizedProfiles.clear();
        forwarders.clear();
        if (membership != null) {
            membership.removeMembershipListener(membershipListener);
            membership = null;
        }
        cancelNetworkRetry();
        listeners.forEach(this::close);
        listeners.clear();
        router = null;
    }

    /** Runs a task once after a delay; the {@link Runnable} it returns cancels the task if it has not run. */
    @FunctionalInterface
    interface RetryTimer {
        Runnable schedule(Duration delay, Runnable task);
    }

    // ── Token (IMDSv2) ────────────────────────────────────────────────────────

    private void handleToken(RoutingContext ctx) {
        String ttlHeader = ctx.request().getHeader("x-aws-ec2-metadata-token-ttl-seconds");
        Integer ttlSeconds = parseTokenTtl(ttlHeader);
        if (ttlSeconds == null) {
            ctx.response().setStatusCode(400).end(
                    "x-aws-ec2-metadata-token-ttl-seconds must be an integer from 1 to " + MAX_TOKEN_TTL_SECONDS);
            return;
        }

        // Only a source registered to an instance gets a token, and only from that source is it honoured.
        Instance inst = resolveInstanceByIp(ctx);
        if (inst == null) {
            refuseUnregistered(ctx);
            return;
        }
        String token = UUID.randomUUID().toString().replace("-", "");
        synchronized (inst) {
            if (credentialsRevoked.contains(inst)) {
                refuseUnregistered(ctx);
                return;
            }
            Instant now = clock.instant();
            tokens.values().removeIf(existing -> existing.isExpiredAt(now));
            tokens.put(token, new SessionToken(inst, now.plusSeconds(ttlSeconds)));
        }

        ctx.response()
                .setStatusCode(200)
                .putHeader("x-aws-ec2-metadata-token-ttl-seconds", ttlHeader)
                .end(token);
    }

    /** Returns the TTL in seconds, or null when the header is missing or outside 1..21600. */
    private static Integer parseTokenTtl(String ttlHeader) {
        if (ttlHeader == null) {
            return null;
        }
        try {
            int ttl = Integer.parseInt(ttlHeader.trim());
            return ttl >= 1 && ttl <= MAX_TOKEN_TTL_SECONDS ? ttl : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private record SessionToken(Instance instance, Instant expiresAt) {
        boolean isExpiredAt(Instant now) {
            return !now.isBefore(expiresAt);
        }
    }

    // ── Metadata helpers ──────────────────────────────────────────────────────

    @FunctionalInterface
    interface InstanceField {
        String get(Instance instance);
    }

    private void handleText(RoutingContext ctx, InstanceField field) {
        Instance inst = resolveInstance(ctx);
        if (inst == null) {
            return;
        }
        String value = field.get(inst);
        if (value == null) {
            ctx.response().setStatusCode(404).end("not-available");
            return;
        }
        ctx.response().setStatusCode(200)
                .putHeader("content-type", "text/plain")
                .end(value);
    }

    private void handleManagedSshKeys(RoutingContext ctx) {
        handleInstanceConnect(ctx, (keys, inst) -> keys.activeKeysDocument(inst.getRegion(),
                inst.getInstanceId(), ctx.pathParam("user")).orElse(null));
    }

    private void handleInstanceConnect(RoutingContext ctx,
                                       BiFunction<InstanceConnectKeys, Instance, String> body) {
        Instance inst = resolveInstance(ctx);
        if (inst == null) {
            return;
        }
        String value = instanceConnect == null ? null : body.apply(instanceConnect, inst);
        if (value == null) {
            ctx.response().setStatusCode(404).end("not-available");
            return;
        }
        ctx.response().setStatusCode(200).putHeader("content-type", "text/plain");
        if (ctx.request().method() == HttpMethod.HEAD) {
            ctx.response().putHeader("content-length", String.valueOf(value.getBytes(StandardCharsets.UTF_8).length))
                    .end();
        } else {
            ctx.response().end(value);
        }
    }

    private void handleMac(RoutingContext ctx) {
        Instance inst = resolveInstance(ctx);
        if (inst == null) {
            return;
        }
        String mac = inst.getNetworkInterfaces().isEmpty()
                ? "02:42:ac:11:00:02"
                : inst.getNetworkInterfaces().get(0).getMacAddress();
        ctx.response().setStatusCode(200)
                .putHeader("content-type", "text/plain")
                .end(mac != null ? mac : "02:42:ac:11:00:02");
    }

    /** The primary interface's first IPv6 address, the {@code meta-data/ipv6} answer; null without one. */
    static String primaryIpv6(Instance inst) {
        for (InstanceNetworkInterface eni : inst.getNetworkInterfaces()) {
            if (eni.getDeviceIndex() == 0 && !eni.getIpv6Addresses().isEmpty()) {
                return eni.getIpv6Addresses().get(0);
            }
        }
        return null;
    }

    private void handleNetworkMetadata(RoutingContext ctx) {
        Instance instance = resolveInstance(ctx);
        if (instance == null) {
            return;
        }
        Map<String, Map<String, String>> interfaces = ec2Service == null ? Map.of()
                : ec2Service.get().networkMetadata(instance);
        String path = ctx.normalizedPath().substring("/latest/meta-data/network/interfaces/macs".length());
        String value = null;
        if (path.isEmpty() || "/".equals(path)) {
            value = String.join("\n", interfaces.keySet().stream().sorted().map(mac -> mac + "/").toList());
        } else {
            String[] parts = path.substring(1).split("/", -1);
            Map<String, String> fields = interfaces.entrySet().stream()
                    .filter(entry -> entry.getKey().equalsIgnoreCase(parts[0]))
                    .map(Map.Entry::getValue).findFirst().orElse(null);
            if (fields != null) {
                if (parts.length == 1 || (parts.length == 2 && parts[1].isEmpty())) {
                    value = String.join("\n", fields.keySet().stream().sorted().toList());
                } else if (parts.length == 2) {
                    value = fields.get(parts[1]);
                }
            }
        }
        if (value == null || value.isBlank()) {
            ctx.response().setStatusCode(404).end("not-available");
        } else {
            ctx.response().putHeader("content-type", "text/plain").end(value);
        }
    }

    private void handleSecurityGroups(RoutingContext ctx) {
        Instance inst = resolveInstance(ctx);
        if (inst == null) {
            return;
        }
        StringBuilder sb = new StringBuilder();
        for (GroupIdentifier sg : inst.getSecurityGroups()) {
            if (!sb.isEmpty()) {
                sb.append("\n");
            }
            sb.append(sg.getGroupName() != null ? sg.getGroupName() : sg.getGroupId());
        }
        ctx.response().setStatusCode(200)
                .putHeader("content-type", "text/plain")
                .end(sb.toString());
    }

    private void handleIamInfo(RoutingContext ctx) {
        Instance inst = resolveInstance(ctx);
        if (inst == null) {
            return;
        }
        Optional<InstanceProfile> resolved = credentials.profile(inst);
        String profileArn;
        String profileId;
        if (resolved.isPresent()) {
            profileArn = resolved.get().getArn();
            profileId = resolved.get().getInstanceProfileId();
        } else if (synthesizedProfiles.contains(inst) && inst.getIamInstanceProfileArn() != null
                && !credentials.holdsProfile(inst)) {
            profileArn = inst.getIamInstanceProfileArn();
            profileId = inst.getIamInstanceProfileId();
        } else {
            ctx.response().setStatusCode(404).end("{}");
            return;
        }
        ctx.response().setStatusCode(200)
                .putHeader("content-type", "application/json")
                .end(new JsonObject().put("Code", "Success").put("LastUpdated", now())
                        .put("InstanceProfileArn", profileArn)
                        .put("InstanceProfileId", profileId).encode());
    }

    private void handleCredentialsList(RoutingContext ctx) {
        Instance inst = resolveInstance(ctx);
        if (inst == null) {
            return;
        }
        Optional<IamRole> role = credentials.role(inst);
        if (role.isEmpty()) {
            ctx.response().setStatusCode(404).end();
            return;
        }
        ctx.response().putHeader("content-type", "text/plain").end(role.get().getRoleName());
    }

    private void handleCredentials(RoutingContext ctx) {
        Instance inst = resolveInstance(ctx);
        if (inst == null) {
            return;
        }
        // A request resolved to an instance with a token presented one that is valid: any other token
        // was refused above, so the token's presence is what tells IMDSv2 from IMDSv1.
        String token = ctx.request().getHeader("x-aws-ec2-metadata-token");
        RoleDelivery delivery = token != null && !token.isBlank()
                ? RoleDelivery.IMDS_V2 : RoleDelivery.IMDS_V1;
        Optional<SessionCredential> result = credentials.get(inst, ctx.pathParam("role"), delivery, Instant.now());
        if (result.isEmpty()) {
            ctx.response().setStatusCode(404).end();
            return;
        }
        SessionCredential session = result.get();
        ctx.response().putHeader("content-type", "application/json").end(credentialsJson(session));
    }

    private void handleListing(RoutingContext ctx, String entries) {
        Instance inst = resolveInstance(ctx);
        if (inst == null) {
            return;
        }
        ctx.response().setStatusCode(200).putHeader("content-type", "text/plain").end(entries);
    }

    private void handleIdentityInfo(RoutingContext ctx) {
        Instance inst = resolveInstance(ctx);
        if (inst == null) {
            return;
        }
        ctx.response().putHeader("content-type", "application/json").end(new JsonObject()
                .put("Code", "Success")
                .put("LastUpdated", ISO.format(clock.instant()))
                .put("AccountId", ownerAccount(inst)).encode());
    }

    private void handleIdentityCredentials(RoutingContext ctx) {
        Instance inst = resolveInstance(ctx);
        if (inst == null) {
            return;
        }
        Optional<SessionCredential> result = credentials.identity(inst, ownerAccount(inst), clock.instant());
        if (result.isEmpty()) {
            ctx.response().setStatusCode(404).end();
            return;
        }
        ctx.response().putHeader("content-type", "application/json").end(credentialsJson(result.get()));
    }

    /** The instance's zone; one without a placement is in the default zone of its Region. */
    private String availabilityZone(Instance inst) {
        return inst.getPlacement() != null ? inst.getPlacement().getAvailabilityZone()
                : AvailabilityZones.defaultFor(inst.getRegion(), config);
    }

    /** The account that launched the instance; instances persisted before it was recorded belong to the default one. */
    private String ownerAccount(Instance inst) {
        return inst.getOwnerId() != null ? inst.getOwnerId() : config.defaultAccountId();
    }

    private static String credentialsJson(SessionCredential session) {
        return new JsonObject()
                .put("Code", "Success")
                .put("LastUpdated", ISO.format(session.getExpiration().minusSeconds(3600)))
                .put("Type", "AWS-HMAC")
                .put("AccessKeyId", session.getAccessKeyId())
                .put("SecretAccessKey", session.getSecretAccessKey())
                .put("Token", session.getSessionToken())
                .put("Expiration", ISO.format(session.getExpiration())).encode();
    }

    private void handleInstanceTagKeys(RoutingContext ctx) {
        Instance inst = resolveInstance(ctx);
        if (inst == null) {
            return;
        }
        ctx.response().setStatusCode(200)
                .putHeader("content-type", "text/plain")
                .end(instanceTagKeys(inst));
    }

    private void handleInstanceTagValue(RoutingContext ctx) {
        Instance inst = resolveInstance(ctx);
        if (inst == null) {
            return;
        }

        String path = ctx.request().path();
        String tagKey = path.length() <= INSTANCE_TAGS_PREFIX.length()
                ? ""
                : URLDecoder.decode(path.substring(INSTANCE_TAGS_PREFIX.length()), StandardCharsets.UTF_8);
        Optional<String> value = instanceTagValue(inst, tagKey);
        if (value.isEmpty()) {
            ctx.response().setStatusCode(404).end("not-found");
            return;
        }
        ctx.response().setStatusCode(200)
                .putHeader("content-type", "text/plain")
                .end(value.get());
    }

    private void handleUserData(RoutingContext ctx) {
        Instance inst = resolveInstance(ctx);
        if (inst == null) {
            return;
        }
        String encoded = inst.getEncodedUserData();
        byte[] userData;
        if (encoded != null) {
            try {
                userData = encoded.isBlank() ? null : Base64.getDecoder().decode(encoded);
            } catch (IllegalArgumentException e) {
                LOG.warnv("Ignoring malformed saved user-data encoding for instance {0}", inst.getInstanceId());
                userData = inst.getUserData() == null ? null : inst.getUserData().getBytes(StandardCharsets.UTF_8);
            }
        } else {
            userData = inst.getUserData() == null ? null : inst.getUserData().getBytes(StandardCharsets.UTF_8);
        }
        if (userData == null || userData.length == 0) {
            ctx.response().setStatusCode(404).end();
            return;
        }
        ctx.response().setStatusCode(200)
                .putHeader("content-type", "application/octet-stream")
                .end(Buffer.buffer(userData));
    }

    private void handleIdentityDocument(RoutingContext ctx) {
        Instance inst = resolveInstance(ctx);
        if (inst == null) {
            return;
        }
        String body = instanceIdentityDocument(inst, ownerAccount(inst),
                AvailabilityZones.defaultFor(inst.getRegion(), config));
        ctx.response().setStatusCode(200)
                .putHeader("content-type", "application/json")
                .end(body);
    }

    /**
     * {@code defaultAvailabilityZone} answers for an instance with no placement, the same
     * zone {@code /latest/meta-data/placement/availability-zone} reports for it.
     */
    static String instanceIdentityDocument(Instance inst, String accountId, String defaultAvailabilityZone) {
        String az = inst.getPlacement() != null ? inst.getPlacement().getAvailabilityZone() : defaultAvailabilityZone;
        String architecture = inst.getArchitecture() == null || inst.getArchitecture().isBlank()
                ? "x86_64"
                : inst.getArchitecture();
        String body = "{\"accountId\":\"" + accountId + "\","
                + "\"architecture\":\"" + architecture + "\","
                + "\"availabilityZone\":\"" + az + "\","
                + "\"imageId\":\"" + inst.getImageId() + "\","
                + "\"instanceId\":\"" + inst.getInstanceId() + "\","
                + "\"instanceType\":\"" + inst.getInstanceType() + "\","
                + "\"privateIp\":\"" + nvl(inst.getPrivateIpAddress()) + "\","
                + "\"region\":\"" + inst.getRegion() + "\","
                + "\"version\":\"2017-09-30\"}";
        return body;
    }

    // ── Instance resolution ───────────────────────────────────────────────────

    private Instance resolveInstanceByIp(RoutingContext ctx) {
        Instance instance = containerIpToInstance.get(callerAddress(ctx));
        return instance != null && credentialsRevoked.contains(instance) ? null : instance;
    }

    // The caller's address: the request's own, or the one a trusted relay names for its caller.
    private String callerAddress(RoutingContext ctx) {
        String remote = ctx.request().remoteAddress().host();
        Predicate<String> callers = forwarders.get(remote);
        String forwarded = callers == null ? null : ctx.request().getHeader("X-Forwarded-For");
        if (forwarded == null || forwarded.isBlank()) {
            return remote;
        }
        String caller = forwarded.trim();
        return callers.test(caller) ? caller : remote;
    }

    /**
     * The gate before every route. A source registered to no instance is refused with 404 and nothing
     * else, before its body is read. An instance whose HttpTokens is required refuses IMDSv1: as AWS
     * does, a GET or HEAD without a token gets 401 before any data is looked up, whatever the path. (No
     * route serves HEAD, so one with a token gets the router's answer: 405 on a path a GET route serves,
     * 404 elsewhere.)
     */
    private void refuseTokenlessReadsWhenTokensAreRequired(RoutingContext ctx) {
        // Nothing of the body is read before the gate: the body handler after it resumes the request, and a refusal
        // drops what is left.
        ctx.request().pause();
        HttpMethod method = ctx.request().method();
        String token = ctx.request().getHeader("x-aws-ec2-metadata-token");
        // The source alone names the instance, and a source registered to none is refused here, before any route.
        Instance inst = resolveInstanceByIp(ctx);
        if (inst == null) {
            ctx.request().resume();
            refuseUnregistered(ctx);
            return;
        }
        if ((HttpMethod.GET.equals(method) || HttpMethod.HEAD.equals(method)) && (token == null || token.isBlank())) {
            if ("required".equals(inst.effectiveMetadataOptions().getHttpTokens())) {
                ctx.request().resume();
                ctx.response().setStatusCode(401).end();
                return;
            }
        }
        ctx.next();
    }

    private Instance resolveInstance(RoutingContext ctx) {
        // The source must be registered to an instance, token or not: a token is honoured only from a source
        // registered to the instance it was issued to, and a source registered to none is refused.
        Instance inst = resolveInstanceByIp(ctx);
        if (inst == null) {
            refuseUnregistered(ctx);
            return null;
        }

        // IMDSv2: a presented token must be valid; an invalid or expired one gets 401 so the
        // caller fetches a new token. A token is not valid on another instance, so a caller whose
        // IP maps to a different instance also gets 401. Requests without a token fall back to
        // IMDSv1; one whose instance requires tokens has already been refused before routing.
        String token = ctx.request().getHeader("x-aws-ec2-metadata-token");
        if (token != null && !token.isBlank()) {
            SessionToken session = tokens.get(token);
            if (session != null && !credentialsRevoked.contains(session.instance())
                    && !session.isExpiredAt(clock.instant())) {
                if (!Objects.equals(inst.getInstanceId(), session.instance().getInstanceId())) {
                    ctx.response().setStatusCode(401).end();
                    return null;
                }
                return session.instance();
            }
            if (session != null) {
                tokens.remove(token, session);
            }
            ctx.response().setStatusCode(401).end();
            return null;
        }
        return inst;
    }

    /**
     * Answers a source registered to no instance with 404. Only a source on loopback or on one of Docker's networks,
     * where the containers Floci launches are, is told why; any other gets an empty 404.
     */
    private void refuseUnregistered(RoutingContext ctx) {
        String peer = ctx.request().remoteAddress().host();
        if (NetworkExposureGuard.isLoopback(peer)) {
            explainRefusal(ctx);
            return;
        }
        DockerSubnets known = dockerSubnets;
        if (known.isFreshAt(System.nanoTime())) {
            refuse(ctx, peer, known);
            return;
        }
        readDockerSubnets().onComplete(read -> refuse(ctx, peer, read.succeeded() ? read.result() : known));
    }

    private void refuse(RoutingContext ctx, String peer, DockerSubnets subnets) {
        if (BridgeGatewayRelay.inAnySubnet(peer, subnets.cidrs())) {
            explainRefusal(ctx);
        } else {
            refuseSilently(ctx, peer);
        }
    }

    /**
     * Reads Docker's networks off the event loop, sharing one read among the requests that wait for it, so a burst
     * of refusals makes one Docker call. A failed read keeps the subnets last read until the next refresh is due.
     */
    private synchronized Future<DockerSubnets> readDockerSubnets() {
        if (dockerSubnetsRead != null) {
            dockerSubnetsReadWaiters++;
            return dockerSubnetsRead;
        }
        Supplier<List<String>> source = dockerSubnetSource;
        DockerSubnets previous = dockerSubnets;
        Future<DockerSubnets> read = vertx.executeBlocking(() -> {
            DockerSubnets current;
            try {
                current = new DockerSubnets(Set.copyOf(source.get()), System.nanoTime());
            } catch (RuntimeException e) {
                LOG.warnv("IMDS: could not list Docker networks, so a refused source is told why only if it is on"
                        + " one of those last read: {0}", e.getMessage());
                current = new DockerSubnets(previous.cidrs(), System.nanoTime());
            }
            dockerSubnets = current;
            return current;
        }, false);
        dockerSubnetsRead = read;
        dockerSubnetsReadWaiters = 1;
        // Registered after the fields are set: a read already done clears them here at once rather than staying put.
        read.onComplete(done -> {
            synchronized (this) {
                if (dockerSubnetsRead == read) {
                    dockerSubnetsRead = null;
                    dockerSubnetsReadWaiters = 0;
                }
            }
        });
        return read;
    }

    /** How many refusals wait for the read of Docker's networks under way; 0 when none is. */
    synchronized int refusalsAwaitingDockerRead() {
        return dockerSubnetsReadWaiters;
    }

    /** Docker's network subnets as read at {@code readAt} ({@link System#nanoTime()}); {@code readAt} 0 is never. */
    private record DockerSubnets(Set<String> cidrs, long readAt) {
        static final DockerSubnets NONE = new DockerSubnets(Set.of(), 0);

        boolean isFreshAt(long now) {
            return readAt != 0 && now - readAt <= DOCKER_SUBNETS_REFRESH_NANOS;
        }
    }

    private void explainRefusal(RoutingContext ctx) {
        String message = unregisteredContainerMessage(callerAddress(ctx));
        LOG.warnv("IMDS: {0}", message);
        ctx.response().setStatusCode(404)
                .putHeader("content-type", "text/plain")
                .end(message);
    }

    private static void refuseSilently(RoutingContext ctx, String peer) {
        LOG.debugv("IMDS: refused {0}, which is registered to no instance and is not on a Docker network", peer);
        ctx.response().setStatusCode(404).end();
    }

    /**
     * Explains why IMDS has nothing to serve for a request coming from {@code remoteIp}.
     *
     * <p>IMDS only knows about containers that {@link Ec2ContainerManager} launched through EC2
     * {@code RunInstances}. Registering a container's SSM agent as a managed instance
     * ({@code UpdateInstanceInformation}) does not create an EC2 instance record, so a container
     * that was only registered with SSM ends up here.
     */
    static String unregisteredContainerMessage(String remoteIp) {
        return "Instance not found: no EC2 instance is registered for source IP " + remoteIp + ". "
                + "IMDS only serves containers launched through EC2 RunInstances; "
                + "registering a container as an SSM managed instance does not register it with IMDS. "
                + "Launch the container with RunInstances first, then register its SSM agent.";
    }

    // ── Utilities ─────────────────────────────────────────────────────────────

    private static String now() {
        return ISO.format(Instant.now());
    }

    private static String nvl(String s) {
        return s != null ? s : "";
    }

    static String instanceTagKeys(Instance instance) {
        StringBuilder tags = new StringBuilder();
        if (instance == null || instance.getTags() == null) {
            return "";
        }
        for (Tag tag : instance.getTags()) {
            if (tag.getKey() == null || tag.getKey().isBlank()) {
                continue;
            }
            if (!tags.isEmpty()) {
                tags.append("\n");
            }
            tags.append(tag.getKey());
        }
        return tags.toString();
    }

    static Optional<String> instanceTagValue(Instance instance, String key) {
        if (instance == null || instance.getTags() == null || key == null) {
            return Optional.empty();
        }
        for (Tag tag : instance.getTags()) {
            if (key.equals(tag.getKey())) {
                return Optional.of(nvl(tag.getValue()));
            }
        }
        return Optional.empty();
    }
}
