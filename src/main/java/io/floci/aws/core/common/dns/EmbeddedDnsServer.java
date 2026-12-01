package io.floci.aws.core.common.dns;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.LocalStackParity;
import io.floci.aws.config.TlsConfigSource;
import io.floci.aws.core.common.DomainNames;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ContainerDetector;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.core.common.docker.DockerBridgeAddress;
import io.quarkus.runtime.Startup;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.WorkerExecutor;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.datagram.DatagramSocket;
import io.vertx.core.datagram.DatagramSocketOptions;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.SequencedSet;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Embedded UDP/53 DNS server that is injected into every spawned container (Lambda, RDS,
 * ElastiCache) as their DNS resolver.
 *
 * Resolves *.{floci.hostname} (and any configured extra-suffixes) to Floci's own
 * Docker network IP so virtual-hosted S3 URLs (my-bucket.floci:4566) work from
 * inside Lambda containers without requiring wildcard Docker aliases.
 *
 * When floci.dns.spoof-aws-endpoints is enabled, every AWS partition suffix and all of its
 * subdomains resolve to Floci's IP as well (transparent endpoint injection), so
 * clients built with explicit real-AWS endpoints land on the emulator.
 *
 * Also answers for any name a {@link DnsRecordSource} owns, which is how a service that holds
 * a private DNS zone (Cloud Map) gets real records rather than only API responses.
 *
 * A {@link DnsForwardingRuleSource} can steer a query away from all of that before it is
 * resolved, which is how a Route 53 Resolver forwarding rule associated with the querying
 * container's VPC sends matching names to the resolvers the rule names instead.
 *
 * All other queries are forwarded to the upstream resolvers read from /etc/resolv.conf
 * (Docker's embedded DNS at 127.0.0.11), falling back to the configured public resolvers
 * (floci.dns.container-fallback-servers) so public hostnames still resolve when the
 * resolv.conf resolver does not answer.
 *
 * Inside Docker it listens on Floci's own container address. When Floci runs natively it listens on
 * the {@code docker0} bridge address, port 53, for the containers it launches (when the process may
 * bind that port), and on {@code 127.0.0.1} at {@code floci.dns.host-port} for the host's own
 * resolver. Each listener answers Floci's own names with its own address; only the one for
 * containers is handed to them. The host listener answers only the names Floci holds and refuses
 * the rest instead of forwarding them: the host's resolver handles those itself, and a forwarded
 * name it routes to Floci would come straight back.
 */
@ApplicationScoped
@Startup
public class EmbeddedDnsServer {

    private static final Logger LOG = Logger.getLogger(EmbeddedDnsServer.class);
    static final int DNS_PORT = 53;
    static final String LOOPBACK = "127.0.0.1";
    /** How long startup waits for the listener containers are given, before any of them can be launched. */
    static final long CONTAINER_LISTENER_WAIT_SECONDS = 5;
    private static final String FALLBACK_UPSTREAM = "127.0.0.11";
    // EDNS0-capable resolvers (Node/c-ares, glibc) advertise UDP payloads well above the
    // legacy 512-byte limit; CDN-backed public names return larger responses. Receiving into
    // a 512-byte buffer silently truncates the datagram and corrupts the forwarded answer.
    private static final int MAX_DNS_UDP_RESPONSE = 4096;
    // Per-upstream timeout. Bounded so trying every upstream stays under a typical 5s client
    // resolver timeout even in the worst case.
    private static final int FORWARD_TIMEOUT_MS = 1500;
    // Forwards block a thread for up to FORWARD_TIMEOUT_MS per target, so they get their own
    // bounded pool: a burst of queries to a dead resolver must not take every thread of the
    // shared worker pool that planQuery and the rest of the emulator also run on.
    private static final String FORWARD_POOL_NAME = "floci-dns-forward";
    private static final int FORWARD_POOL_SIZE = 8;
    public static final String DEFAULT_SUFFIX = "localhost.floci.io";
    public static final String LOCALSTACK_SUFFIX = "localhost.localstack.cloud";
    private static final Pattern EC2_PRIVATE_DNS_NAME =
            Pattern.compile("^ip-(\\d{1,3})-(\\d{1,3})-(\\d{1,3})-(\\d{1,3})\\.(?:ec2|((?:[a-z0-9]+-)+\\d+)\\.compute)\\.internal$",
                    Pattern.CASE_INSENSITIVE);

    // Well-known emulator wildcard DNS domains that always resolve to Floci's IP.
    // The suffix "localhost.X" covers "localhost.X" itself and "*.localhost.X"; it does
    // NOT cover "*.X" (e.g. "localhost.floci.io" does NOT resolve bare "*.floci.io").
    //   localhost.localstack.cloud → localhost.localstack.cloud, *.localhost.localstack.cloud
    //   localhost.floci.io         → localhost.floci.io, *.localhost.floci.io
    public static final List<String> BUILTIN_SUFFIXES = List.of(DEFAULT_SUFFIX, LOCALSTACK_SUFFIX);

    private volatile String serverIp;
    private final SequencedSet<String> suffixes = new LinkedHashSet<>();
    private volatile List<String> upstreamDnsServers = List.of();
    private volatile WorkerExecutor forwardPool;
    // Held as the Iterable a CDI Instance already is, so iterating resolves the beans lazily on
    // the packet path rather than at startup, where a source's storage must not be touched yet.
    private final Iterable<DnsRecordSource> recordSources;
    private final Iterable<DnsForwardingRuleSource> forwardingRuleSources;
    private final Iterable<DnsClientVpcSource> clientVpcSources;

    EmbeddedDnsServer(List<String> suffixes) {
        this(suffixes, List.of());
    }

    /**
     * This container's address on the network the containers it launches join, which is how they reach this server.
     * The host's own lookup takes the first of its networks by name, which after a crash can be one Floci made and
     * is still on; it answers only when that network cannot be told.
     */
    static String ownAddress(CurrentContainerNetworkResolver currentContainer) throws UnknownHostException {
        Optional<String> address = currentContainer.resolveContainerIp();
        return address.isPresent() ? address.get() : InetAddress.getLocalHost().getHostAddress();
    }

    /**
     * The certificate generator cannot read application.yml, so DNS spoofing without AWS SANs on
     * the certificate only happens when the flag and TLS are on but the flag is not visible to it.
     */
    static boolean shouldWarnSpoofInvisibleToTls(boolean spoofConfigured, boolean tlsEnabled,
                                                 boolean spoofVisibleToTls) {
        return spoofConfigured && tlsEnabled && !spoofVisibleToTls;
    }

    EmbeddedDnsServer(List<String> suffixes, boolean spoofAwsEndpoints) {
        this(suffixes, List.of());
        if (spoofAwsEndpoints) {
            this.suffixes.addAll(TlsConfigSource.awsEndpointSuffixes());
        }
    }

    EmbeddedDnsServer(List<String> suffixes, Iterable<DnsRecordSource> recordSources) {
        this(suffixes, recordSources, List.of(), List.of());
    }

    EmbeddedDnsServer(List<String> suffixes, Iterable<DnsRecordSource> recordSources,
                      Iterable<DnsForwardingRuleSource> forwardingRuleSources,
                      Iterable<DnsClientVpcSource> clientVpcSources) {
        this.suffixes.addAll(BUILTIN_SUFFIXES);
        this.suffixes.addAll(suffixes);
        this.recordSources = recordSources;
        this.forwardingRuleSources = forwardingRuleSources;
        this.clientVpcSources = clientVpcSources;
    }

    @Inject
    public EmbeddedDnsServer(EmulatorConfig config, ContainerDetector containerDetector, Vertx vertx,
                             Instance<DnsRecordSource> recordSources,
                             Instance<DnsForwardingRuleSource> forwardingRuleSources,
                             Instance<DnsClientVpcSource> clientVpcSources,
                             CurrentContainerNetworkResolver currentContainer,
                             DockerBridgeAddress dockerBridge) {
        this.recordSources = recordSources;
        this.forwardingRuleSources = forwardingRuleSources;
        this.clientVpcSources = clientVpcSources;
        try {
            if (containerDetector.isRunningInContainer()) {
                prepare(config);
                if (config.dns().hostPort().isPresent()) {
                    LOG.info("floci.dns.host-port only applies when Floci runs natively; "
                            + "publish port 53/udp of the Floci container instead");
                }
                listenForContainers(vertx, ownAddress(currentContainer), false);
                return;
            }
            OptionalInt hostPort = config.dns().hostPort();
            Optional<String> bridge = config.dns().bridgeListenerEnabled() ? dockerBridge.resolve() : Optional.empty();
            if (hostPort.isEmpty() && bridge.isEmpty()) {
                return;
            }
            prepare(config);
            if (hostPort.isPresent()) {
                listenForHost(vertx, hostPort.getAsInt());
            }
            bridge.ifPresent(address -> listenForContainers(vertx, address, true));
        } catch (Exception e) {
            LOG.warnv("Failed to initialize embedded DNS server: {0}", e.getMessage());
        }
    }

    /**
     * The suffixes Floci resolves to itself: the built-in ones, {@code floci.hostname}, the extra suffixes
     * and, with {@code floci.dns.spoof-aws-endpoints}, every AWS endpoint suffix.
     */
    public static SequencedSet<String> emulatorSuffixes(EmulatorConfig config) {
        SequencedSet<String> suffixes = new LinkedHashSet<>(BUILTIN_SUFFIXES);
        config.hostname().ifPresent(suffixes::add);
        LocalStackParity.withDnsSuffixes(config.dns().extraSuffixes()).ifPresent(suffixes::addAll);
        if (config.dns().spoofAwsEndpoints()) {
            suffixes.addAll(TlsConfigSource.awsEndpointSuffixes());
        }
        return suffixes;
    }

    private void prepare(EmulatorConfig config) {
        upstreamDnsServers = composeUpstreams(readResolvConfNameservers(), config.dns().containerFallbackServers());

        suffixes.addAll(emulatorSuffixes(config));
        if (config.dns().spoofAwsEndpoints() && shouldWarnSpoofInvisibleToTls(true,
                TlsConfigSource.tlsEnabledVisibleToTls(), TlsConfigSource.spoofAwsEndpointsVisibleToTls())) {
            LOG.warnv("floci.dns.spoof-aws-endpoints is set in application config but the TLS certificate only reads it from FLOCI_DNS_SPOOF_AWS_ENDPOINTS or -Dfloci.dns.spoof-aws-endpoints; https:// calls to {0} will fail the handshake until it is set there.", TlsConfigSource.awsEndpointSuffixes());
        }
    }

    private void listenForContainers(Vertx vertx, String address, boolean onDockerBridge) {
        Future<DatagramSocket> bound = listen(vertx, address, DNS_PORT)
                .onSuccess(socket -> LOG.infov(
                        "Embedded DNS server started on {0}:53, resolving {1} → {0}", address, suffixes))
                .onFailure(error -> {
                    if (onDockerBridge) {
                        LOG.infov("Embedded DNS server could not listen on the Docker bridge at {0}:53 ({1}), so "
                                + "the containers Floci launches keep resolving through Docker. Port 53 needs root "
                                + "or CAP_NET_BIND_SERVICE, or net.ipv4.ip_unprivileged_port_start=53; "
                                + "floci.dns.bridge-listener-enabled=false turns this listener off.",
                                address, error.getMessage());
                    } else {
                        LOG.warnv("Embedded DNS server failed to bind on {0}:53: {1}", address, error.getMessage());
                    }
                });
        awaitBind(bound, address);
    }

    /**
     * Holds startup until the bind succeeds or fails: until then {@link #getServerIp()} is empty, and a container
     * launched in that window would be created without Floci's resolver and never be given it.
     */
    private static void awaitBind(Future<DatagramSocket> bound, String address) {
        try {
            bound.toCompletionStage().toCompletableFuture().get(CONTAINER_LISTENER_WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (ExecutionException ignored) {
            // The failure handler has already logged why the bind failed; containers keep resolving without it.
        } catch (TimeoutException e) {
            LOG.warnv("Embedded DNS server on {0}:53 did not finish binding within {1} seconds; containers "
                    + "launched before it does are not given Floci''s resolver",
                    address, String.valueOf(CONTAINER_LISTENER_WAIT_SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void listenForHost(Vertx vertx, int port) {
        if (port < 1 || port > 65535) {
            LOG.warnv("Ignoring floci.dns.host-port {0}: not a port between 1 and 65535", String.valueOf(port));
            return;
        }
        bind(vertx, LOOPBACK, port, false)
                .onSuccess(socket -> LOG.infov("Embedded DNS server listening for the host on {0}:{1}",
                        LOOPBACK, String.valueOf(port)))
                .onFailure(error -> LOG.warnv("Embedded DNS server failed to bind on {0}:{1}: {2}",
                        LOOPBACK, String.valueOf(port), error.getMessage()));
    }

    public Optional<String> getServerIp() {
        return Optional.ofNullable(serverIp);
    }

    /** Starts the listener the containers Floci launches are given as their resolver. */
    Future<DatagramSocket> listen(Vertx vertx, String address, int port) {
        return bind(vertx, address, port, true).map(bound -> {
            serverIp = address;
            return bound;
        });
    }

    /**
     * Starts a listener that answers Floci's own names with {@code address}, without handing it to containers. One
     * that does not forward refuses every name Floci does not hold.
     */
    Future<DatagramSocket> bind(Vertx vertx, String address, int port, boolean forwardsUnknownNames) {
        DatagramSocket socket = vertx.createDatagramSocket(new DatagramSocketOptions().setIpV6(false));
        // A wildcard bind can reply from a different interface, which DNS clients reject.
        return socket.listen(port, address).map(bound -> {
            bound.handler(packet -> handleQuery(vertx, bound, packet.data().getBytes(),
                    packet.sender().host(), packet.sender().port(), address, forwardsUnknownNames));
            return bound;
        });
    }

    // ── packet handling ───────────────────────────────────────────────────────

    void handleQuery(Vertx vertx, DatagramSocket socket, byte[] data,
                             String senderHost, int senderPort, String myIp) {
        handleQuery(vertx, socket, data, senderHost, senderPort, myIp, true);
    }

    void handleQuery(Vertx vertx, DatagramSocket socket, byte[] data,
                     String senderHost, int senderPort, String myIp, boolean forwardsUnknownNames) {
        try {
            ByteBuffer buf = ByteBuffer.wrap(data);
            short txId = buf.getShort();
            short flags = buf.getShort();
            short qdCount = buf.getShort();
            buf.getShort(); // ancount
            buf.getShort(); // nscount
            buf.getShort(); // arcount

            if ((flags & 0x8000) != 0 || qdCount < 1) {
                return; // not a standard query
            }

            int questionOffset = buf.position(); // always 12 for a standard query
            String qname = readName(buf, data);
            short qtype = buf.getShort();
            short qclass = buf.getShort();
            int questionEnd = buf.position();
            boolean standardQuery = qdCount == 1 && qclass == 1 && (flags & 0x7840) == 0;

            vertx.<QueryPlan>executeBlocking(() -> planQuery(qname, senderHost, myIp, qtype, standardQuery), false)
                    .onSuccess(plan -> {
                        if (plan.answer().isEmpty()) {
                            if (!plan.ruleTargets().isEmpty()) {
                                forwardToRuleTargets(vertx, socket, data, senderHost, senderPort,
                                        plan.ruleTargets(), qname, txId, questionOffset, questionEnd);
                            } else if (forwardsUnknownNames) {
                                forwardAsync(vertx, socket, data, senderHost, senderPort);
                            } else {
                                byte[] refused = buildPublicResponse(data, txId, questionOffset, questionEnd,
                                        DnsAnswer.refused());
                                socket.send(Buffer.buffer(refused), senderPort, senderHost, v -> {});
                            }
                            return;
                        }
                        DnsAnswer records = plan.answer().orElseThrow();
                        if (records.isPublicAuthorityAnswer() && !standardQuery) {
                            records = DnsAnswer.refused();
                        }
                        byte[] response = records.isPublicAuthorityAnswer()
                                ? buildPublicResponse(data, txId, questionOffset, questionEnd, records)
                                : !records.isEmpty()
                                ? buildAResponse(data, txId, questionOffset, questionEnd, records)
                                : buildEmptyResponse(data, txId, questionOffset, questionEnd,
                                        records.nameExists() ? 0 : 3);
                        socket.send(Buffer.buffer(response), senderPort, senderHost, v -> {});
                    })
                    .onFailure(e -> LOG.warnv("DNS record lookup failed for {0}: {1}", qname, e.getMessage()));
        } catch (Exception e) {
            LOG.debugv("DNS packet error: {0}", e.getMessage());
        }
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    boolean matchesSuffix(String name) {
        if (name == null || name.isEmpty()) {
            return false;
        }
        String lower = name.toLowerCase();
        for (String suffix : suffixes) {
            String s = suffix.toLowerCase();
            if (DomainNames.isWithin(lower, s)) {
                return true;
            }
        }
        return false;
    }

    List<String> resolveARecord(String name, String myIp) {
        return resolveARecordWithOwnership(name, myIp)
                .map(DnsAnswer::addresses).orElse(List.of());
    }

    Optional<DnsAnswer> resolveARecordWithOwnership(String name, String myIp) {
        return resolveRecordWithOwnership(name, myIp, 1);
    }

    /** Only one stored resource may claim an alias target; failures cannot fall through to DNS. */
    public Optional<DnsAnswer> resolveAliasTarget(String name, String hostedZoneId, int type, String listenerAddress) {
        DnsAnswer resolved = null;
        if (recordSources != null) {
            for (DnsRecordSource source : recordSources) {
                try {
                    Optional<DnsAnswer> candidate = source.resolveAliasTarget(name, hostedZoneId, type, listenerAddress);
                    if (candidate.isPresent()) {
                        if (resolved != null) {
                            return Optional.of(DnsAnswer.refused());
                        }
                        resolved = candidate.orElseThrow();
                    }
                } catch (RuntimeException failure) {
                    LOG.debugv("DNS alias source {0} failed to resolve {1}: {2}",
                            source.getClass().getSimpleName(), name, failure.getMessage());
                    return Optional.of(DnsAnswer.refused());
                }
            }
        }
        return Optional.ofNullable(resolved);
    }

    private Optional<DnsAnswer> resolveRecordWithOwnership(String name, String myIp, int type) {
        Optional<DnsAnswer> stored = resolveFromRecordSources(name, type, true, myIp);
        if (stored.isPresent()) {
            return stored;
        }
        Optional<DnsAnswer> emulatorName = resolveEmulatorName(name, myIp, type);
        return emulatorName.isPresent() ? emulatorName : resolveFromRecordSources(name, type);
    }

    /**
     * What happens to one query, decided on a worker thread because every step behind it reads
     * storage: an answer Floci owns, a set of resolvers a rule forwards the query to, or neither,
     * which leaves it to the upstream resolvers.
     */
    record QueryPlan(Optional<DnsAnswer> answer, List<DnsForwardingRule.Target> ruleTargets) {

        static final QueryPlan UPSTREAM = new QueryPlan(Optional.empty(), List.of());

        static QueryPlan answering(DnsAnswer answer) {
            return new QueryPlan(Optional.of(answer), List.of());
        }

        static QueryPlan forwardingTo(List<DnsForwardingRule.Target> targets) {
            return new QueryPlan(Optional.empty(), targets);
        }
    }

    QueryPlan planQuery(String name, String clientAddress, String myIp, int type) {
        return planQuery(name, clientAddress, myIp, type, true);
    }

    /**
     * Stored public authority answers take precedence over broad emulator suffix spoofing.
     * Other names the emulator itself owns come first, whatever the rules say. Route 53 Resolver does
     * the same for the AWS-internal domains it autodefines system rules for, so that a rule for a
     * broad domain (or for "." itself) cannot send the platform's own names off to a resolver that
     * knows nothing about them.
     *
     * <p>A forwarding rule associated with the querying VPC is then applied before Floci resolves
     * the name from a record source, because a Resolver rule takes precedence over a private
     * hosted zone that matches the same name. An address query under an emulator suffix that the
     * stored zone refuses, such as an alias to a target Floci does not serve, is then answered as
     * the emulator's own name, unless the packet has a shape the zone refuses on its own: more
     * than one question, a class other than IN, or a non-standard opcode or flag.
     */
    QueryPlan planQuery(String name, String clientAddress, String myIp, int type, boolean standardQuery) {
        ClientOrigin clientOrigin = originForClient(clientAddress);
        if (clientOrigin.conflicting()) {
            return QueryPlan.answering(DnsAnswer.refused());
        }
        DnsClientVpcSource.ClientVpc origin = clientOrigin.vpc();
        Optional<DnsAnswer> stored = resolveFromRecordSources(name, type, true, myIp, origin);
        Optional<DnsAnswer> emulatorName = resolveEmulatorName(name, myIp, type);
        if (emulatorName.isPresent() && stored.isEmpty()) {
            return QueryPlan.answering(emulatorName.orElseThrow());
        }
        // A rule steers the name whatever the query asks about it, so this is deliberately not
        // gated on the record type: the raw query is relayed to the rule's resolvers as it stands.
        Optional<DnsForwardingRule> rule = matchingRule(name, origin);
        if (rule.isPresent() && rule.orElseThrow().forwards()) {
            return QueryPlan.forwardingTo(rule.orElseThrow().targets());
        }
        if (standardQuery && matchesSuffix(name) && (type == 1 || type == 28)
                && stored.filter(answer -> answer.responseCode() == 5).isPresent()) {
            return QueryPlan.answering(emulatorName.orElseThrow());
        }
        return stored.or(() -> resolveFromRecordSources(name, type, false, myIp, origin))
                .map(QueryPlan::answering).orElse(QueryPlan.UPSTREAM);
    }

    private Optional<DnsAnswer> resolveEmulatorName(String name, String myIp, int type) {
        if (matchesSuffix(name)) {
            return Optional.of(type == 1 ? DnsAnswer.records(List.of(myIp), DnsAnswer.DEFAULT_TTL_SECONDS)
                    : DnsAnswer.noData());
        }
        return resolveEc2PrivateDnsName(name)
                .map(address -> type == 1 ? DnsAnswer.records(List.of(address), DnsAnswer.DEFAULT_TTL_SECONDS)
                        : DnsAnswer.noData());
    }

    /**
     * The rule that governs this query: the most specific one whose domain matches the name among
     * those associated with the VPC the query came from. A source that throws is skipped rather
     * than allowed to fail the query, which is how {@link #resolveFromRecordSources} treats one too.
     */
    Optional<DnsForwardingRule> matchingRule(String name, String clientAddress) {
        return matchingRule(name, originForClient(clientAddress).vpc());
    }

    private Optional<DnsForwardingRule> matchingRule(String name, DnsClientVpcSource.ClientVpc origin) {
        if (forwardingRuleSources == null || name == null || name.isBlank() || origin == null) {
            return Optional.empty();
        }
        DnsForwardingRule best = null;
        for (DnsForwardingRuleSource source : forwardingRuleSources) {
            try {
                for (DnsForwardingRule rule :
                        source.rulesFor(origin.accountId(), origin.region(), origin.vpcId())) {
                    if (rule == null || !rule.matches(name)) {
                        continue;
                    }
                    if (best == null || rule.specificity() > best.specificity()) {
                        best = rule;
                    }
                }
            } catch (Exception e) {
                LOG.debugv("DNS forwarding rule source {0} failed for {1}: {2}",
                        source.getClass().getSimpleName(), name, e.getMessage());
            }
        }
        return Optional.ofNullable(best);
    }

    private record ClientOrigin(DnsClientVpcSource.ClientVpc vpc, boolean conflicting) {
    }

    private ClientOrigin originForClient(String clientAddress) {
        if (clientVpcSources == null || clientAddress == null || clientAddress.isBlank()) {
            return new ClientOrigin(null, false);
        }
        DnsClientVpcSource.ClientVpc result = null;
        for (DnsClientVpcSource source : clientVpcSources) {
            try {
                Optional<DnsClientVpcSource.ClientVpc> clientVpc =
                        source.vpcForClient(clientAddress.trim());
                if (clientVpc != null && clientVpc.isPresent() && isUsableOrigin(clientVpc.orElseThrow())) {
                    DnsClientVpcSource.ClientVpc found = clientVpc.orElseThrow();
                    if (result != null && !result.equals(found)) {
                        return new ClientOrigin(null, true);
                    }
                    result = found;
                }
            } catch (Exception e) {
                LOG.debugv("DNS client VPC source {0} failed for {1}: {2}",
                        source.getClass().getSimpleName(), clientAddress, e.getMessage());
            }
        }
        return new ClientOrigin(result, false);
    }

    private static boolean isUsableOrigin(DnsClientVpcSource.ClientVpc clientVpc) {
        return isPresent(clientVpc.accountId()) && isPresent(clientVpc.region())
                && isPresent(clientVpc.vpcId());
    }

    private static boolean isPresent(String value) {
        return value != null && !value.isBlank();
    }

    /**
     * Answers from a service that owns a private DNS zone, Cloud Map being the one that does
     * today. A source that throws must not take the DNS server down with it: the query falls
     * through to the upstream resolvers, which is what happened before any source existed.
     */
    private Optional<DnsAnswer> resolveFromRecordSources(String name, int type) {
        return resolveFromRecordSources(name, type, false, null);
    }

    private Optional<DnsAnswer> resolveFromRecordSources(
            String name, int type, boolean authoritative, String listenerAddress) {
        return resolveFromRecordSources(name, type, authoritative, listenerAddress, null);
    }

    private Optional<DnsAnswer> resolveFromRecordSources(String name, int type, boolean authoritative,
                                                         String listenerAddress,
                                                         DnsClientVpcSource.ClientVpc origin) {
        if (recordSources == null) {
            return Optional.empty();
        }
        // Two sources can own the same zone (a Cloud Map namespace and the Route 53 zone behind it),
        // and bean order is unspecified. An empty answer (NXDOMAIN, or NODATA for a name holding only
        // other types) only speaks for that source, so it must not win over another source's records;
        // it is returned only if no source has any, an existing name preferred over NXDOMAIN.
        Optional<DnsAnswer> empty = Optional.empty();
        for (DnsRecordSource source : recordSources) {
            try {
                Optional<DnsAnswer> answer = authoritative ? source.resolveAuthoritative(name, type, listenerAddress, origin)
                        : source.resolve(name, type, origin);
                if (answer != null && answer.isPresent()) {
                    if (answer.get().isEmpty()) {
                        if (empty.isEmpty() || (!empty.get().nameExists() && answer.get().nameExists())) {
                            empty = answer;
                        }
                        continue;
                    }
                    return answer;
                }
            } catch (Exception e) {
                LOG.debugv("DNS record source {0} failed to resolve {1}: {2}",
                        source.getClass().getSimpleName(), name, e.getMessage());
            }
        }
        return empty;
    }

    byte[] buildEmptyResponse(byte[] query, short txId, int questionOffset, int questionEnd, int responseCode) {
        return buildAnswerlessResponse(query, txId, questionOffset, questionEnd,
                (short) (0x8580 | responseCode));
    }

    /**
     * The failure answer for a query a forwarding rule claimed and no target answered. Not
     * authoritative, unlike {@link #buildEmptyResponse}: Floci is not the authority for a name a
     * rule sends elsewhere, it only failed to reach the resolver that is.
     */
    byte[] buildServerFailureResponse(byte[] query, short txId, int questionOffset, int questionEnd) {
        return buildAnswerlessResponse(query, txId, questionOffset, questionEnd, (short) 0x8182);
    }

    private static byte[] buildAnswerlessResponse(byte[] query, short txId, int questionOffset,
                                                  int questionEnd, short flags) {
        UdpPayload payload = udpPayload(query, questionEnd);
        ByteBuffer response = ByteBuffer.allocate(12 + questionEnd - questionOffset + (payload.edns() ? 11 : 0));
        response.putShort(txId);
        response.putShort(flags);
        response.putShort((short) 1);
        response.putShort((short) 0);
        response.putShort((short) 0);
        response.putShort((short) (payload.edns() ? 1 : 0));
        response.put(query, questionOffset, questionEnd - questionOffset);
        appendOpt(response, payload);
        return response.array();
    }

    Optional<String> resolveEc2PrivateDnsName(String name) {
        if (name == null || name.isEmpty()) {
            return Optional.empty();
        }
        Matcher matcher = EC2_PRIVATE_DNS_NAME.matcher(name);
        if (!matcher.matches()) {
            return Optional.empty();
        }
        if (matcher.group(5) != null && !RegionResolver.isKnownRegion(matcher.group(5))) {
            return Optional.empty();
        }

        StringBuilder address = new StringBuilder();
        for (int i = 1; i <= 4; i++) {
            int octet = Integer.parseInt(matcher.group(i));
            if (octet > 255) {
                return Optional.empty();
            }
            if (i > 1) {
                address.append('.');
            }
            address.append(octet);
        }
        return Optional.of(address.toString());
    }

    static String readName(ByteBuffer buf, byte[] data) {
        return readName(buf, data, 0);
    }

    private static String readName(ByteBuffer buf, byte[] data, int depth) {
        if (depth > 16) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        int safety = 0;
        while (buf.hasRemaining() && safety++ < 128) {
            int len = buf.get() & 0xFF;
            if (len == 0) {
                break;
            }
            if ((len & 0xC0) == 0xC0) {
                // compression pointer
                if (!buf.hasRemaining()) {
                    break;
                }
                int offset = ((len & 0x3F) << 8) | (buf.get() & 0xFF);
                if (offset >= data.length) {
                    break;
                }
                ByteBuffer ptr = ByteBuffer.wrap(data);
                ptr.position(offset);
                if (sb.length() > 0) {
                    sb.append('.');
                }
                sb.append(readName(ptr, data, depth + 1));
                return sb.toString();
            }
            if (buf.remaining() < len) {
                buf.position(buf.limit());
                break;
            }
            if (sb.length() > 0) {
                sb.append('.');
            }
            byte[] label = new byte[len];
            buf.get(label);
            sb.append(new String(label, StandardCharsets.US_ASCII));
        }
        return sb.toString();
    }

    byte[] buildAResponse(byte[] query, short txId, int questionOffset, int questionEnd, DnsAnswer answer) {
        List<DnsRecord> records = answer.records();
        int questionLength = questionEnd - questionOffset;
        List<byte[]> data = records.stream().map(DnsRecord::data).toList();
        UdpPayload payload = udpPayload(query, questionEnd);
        int responseLength = 12 + questionLength + (payload.edns() ? 11 : 0);
        int answerCount = 0;
        for (byte[] recordData : data) {
            if (responseLength + 12 + recordData.length > payload.size()) {
                break;
            }
            responseLength += 12 + recordData.length;
            answerCount++;
        }
        boolean truncated = answerCount < records.size();
        ByteBuffer resp = ByteBuffer.allocate(responseLength);

        // header
        resp.putShort(txId);
        int flags = answer.authority() == null ? 0x8180 : 0x8400 | (query[2] & 1) << 8;
        resp.putShort((short) (flags | (truncated ? 0x0200 : 0)));
        resp.putShort((short) 1);           // qdcount
        resp.putShort((short) answerCount); // ancount
        resp.putShort((short) 0);           // nscount
        resp.putShort((short) (payload.edns() ? 1 : 0)); // arcount

        // question (copied verbatim from query)
        resp.put(query, questionOffset, questionLength);

        // Each answer carries its own type and rdata; a CNAME can answer an address query.
        for (int i = 0; i < answerCount; i++) {
            resp.putShort((short) 0xC00C); // name pointer to offset 12 (start of question name)
            resp.putShort((short) records.get(i).type());
            resp.putShort((short) 1);       // class IN
            resp.putInt(answer.ttlSeconds());
            resp.putShort((short) data.get(i).length);
            resp.put(data.get(i));
        }
        appendOpt(resp, payload);
        return resp.array();
    }

    byte[] buildPublicResponse(byte[] query, short txId, int questionOffset, int questionEnd, DnsAnswer answer) {
        if (!answer.isEmpty()) {
            return buildAResponse(query, txId, questionOffset, questionEnd, answer);
        }
        int flags = 0x8000 | (query[2] & 0x79) << 8 | answer.responseCode();
        DnsAnswer.Authority authority = answer.authority();
        if (authority == null) {
            return buildAnswerlessResponse(query, txId, questionOffset, questionEnd, (short) flags);
        }
        byte[] owner = DnsRecord.encodeName(authority.name());
        byte[] soa = authority.soa().data();
        UdpPayload payload = udpPayload(query, questionEnd);
        int questionLength = questionEnd - questionOffset;
        int length = 12 + questionLength + (payload.edns() ? 11 : 0);
        boolean fits = length + owner.length + 10 + soa.length <= payload.size();
        ByteBuffer response = ByteBuffer.allocate(length + (fits ? owner.length + 10 + soa.length : 0));
        response.putShort(txId).putShort((short) (flags | 0x0400 | (fits ? 0 : 0x0200)));
        response.putShort((short) 1).putShort((short) 0).putShort((short) (fits ? 1 : 0))
                .putShort((short) (payload.edns() ? 1 : 0));
        response.put(query, questionOffset, questionLength);
        if (fits) {
            response.put(owner).putShort((short) 6).putShort((short) 1).putInt(authority.ttlSeconds())
                    .putShort((short) soa.length).put(soa);
        }
        appendOpt(response, payload);
        return response.array();
    }

    private record UdpPayload(int size, boolean edns) {}

    private static UdpPayload udpPayload(byte[] query, int questionEnd) {
        UdpPayload legacy = new UdpPayload(512, false);
        ByteBuffer packet = ByteBuffer.wrap(query);
        if (query.length < 12 || packet.getShort(4) != 1
                || packet.getShort(6) != 0 || packet.getShort(8) != 0) {
            return legacy;
        }
        int additionalCount = Short.toUnsignedInt(packet.getShort(10));
        packet.position(questionEnd);
        for (int i = 0; i < additionalCount; i++) {
            readName(packet, query);
            if (packet.remaining() < 10) {
                return legacy;
            }
            int type = Short.toUnsignedInt(packet.getShort());
            int size = Short.toUnsignedInt(packet.getShort());
            int ttl = packet.getInt();
            int dataLength = Short.toUnsignedInt(packet.getShort());
            if (packet.remaining() < dataLength) {
                return legacy;
            }
            packet.position(packet.position() + dataLength);
            if (type == 41 && ((ttl >>> 16) & 0xFF) == 0) {
                return new UdpPayload(Math.max(512, Math.min(size, MAX_DNS_UDP_RESPONSE)), true);
            }
        }
        return legacy;
    }

    private static void appendOpt(ByteBuffer response, UdpPayload payload) {
        if (payload.edns()) {
            response.put((byte) 0).putShort((short) 41).putShort((short) payload.size())
                    .putInt(0).putShort((short) 0);
        }
    }

    private void forwardAsync(Vertx vertx, DatagramSocket socket, byte[] query,
                              String senderHost, int senderPort) {
        List<String> upstreams = upstreamDnsServers;
        if (upstreams.isEmpty()) {
            return;
        }
        submitForward(forwardPool(vertx), () -> forwardToUpstreams(query, upstreams, DNS_PORT))
                .onSuccess(response ->
                        socket.send(Buffer.buffer(response), senderPort, senderHost, v -> {}))
                .onFailure(e ->
                        LOG.warnv("DNS forwarding failed on all upstreams {0}: {1}",
                                upstreams, e.getMessage()));
    }

    /**
     * Sends the query to the resolvers a forwarding rule names instead of to the upstreams. The
     * order is shuffled because Route 53 Resolver picks a rule's target at random and retries
     * another one when it does not answer.
     *
     * <p>A rule whose targets are all unreachable fails this query with SERVFAIL rather than
     * falling back to the upstream resolvers. The rule said where the name lives, so an upstream
     * answer for it would be the wrong answer, and resolution of every other name is untouched.
     */
    private void forwardToRuleTargets(Vertx vertx, DatagramSocket socket, byte[] query,
                                      String senderHost, int senderPort,
                                      List<DnsForwardingRule.Target> targets, String qname,
                                      short txId, int questionOffset, int questionEnd) {
        submitForward(forwardPool(vertx), () -> forwardToTargets(query, shuffled(targets)))
                .onSuccess(response ->
                        socket.send(Buffer.buffer(response), senderPort, senderHost, v -> {}))
                .onFailure(e -> {
                    LOG.warnv("Resolver rule forwarding for {0} failed on every target {1}: {2}",
                            qname, targets, e.getMessage());
                    socket.send(Buffer.buffer(
                                    buildServerFailureResponse(query, txId, questionOffset, questionEnd)),
                            senderPort, senderHost, v -> {});
                });
    }

    /**
     * Runs a blocking forward on the pool without Vert.x's per-context ordering, so one
     * unresponsive upstream or rule target does not hold up forwarding for every other query.
     */
    static <T> Future<T> submitForward(WorkerExecutor pool, Callable<T> task) {
        return pool.executeBlocking(task, false);
    }

    private WorkerExecutor forwardPool(Vertx vertx) {
        WorkerExecutor pool = forwardPool;
        if (pool == null) {
            synchronized (this) {
                pool = forwardPool;
                if (pool == null) {
                    pool = vertx.createSharedWorkerExecutor(FORWARD_POOL_NAME, FORWARD_POOL_SIZE);
                    forwardPool = pool;
                }
            }
        }
        return pool;
    }

    private static List<DnsForwardingRule.Target> shuffled(List<DnsForwardingRule.Target> targets) {
        if (targets.size() < 2) {
            return targets;
        }
        List<DnsForwardingRule.Target> order = new ArrayList<>(targets);
        Collections.shuffle(order, ThreadLocalRandom.current());
        return order;
    }

    /**
     * Forwards the query to each upstream in order and returns the first valid UDP response.
     * Throws if every upstream times out or errors, so the caller can log a single warning.
     * The {@code upstreamPort} is parameterised for tests; production always uses {@link #DNS_PORT}.
     */
    static byte[] forwardToUpstreams(byte[] query, List<String> upstreams, int upstreamPort) throws Exception {
        return forwardToTargets(query, upstreams.stream()
                .map(upstream -> new DnsForwardingRule.Target(upstream, upstreamPort)).toList());
    }

    /**
     * Forwards the query to each target in order and returns the first valid UDP response. Targets
     * carry their own port because a resolver rule may name a resolver that does not listen on 53.
     */
    static byte[] forwardToTargets(byte[] query, List<DnsForwardingRule.Target> targets) throws Exception {
        Exception last = null;
        for (DnsForwardingRule.Target target : targets) {
            try (java.net.DatagramSocket fwd = new java.net.DatagramSocket()) {
                InetAddress addr = InetAddress.getByName(target.address());
                fwd.connect(addr, target.port());
                fwd.send(new DatagramPacket(query, query.length, addr, target.port()));
                long deadline = System.nanoTime() + FORWARD_TIMEOUT_MS * 1_000_000L;
                byte[] buf = new byte[MAX_DNS_UDP_RESPONSE];
                DatagramPacket resp = new DatagramPacket(buf, buf.length);
                while (true) {
                    long remainingNs = deadline - System.nanoTime();
                    if (remainingNs <= 0) {
                        throw new SocketTimeoutException("DNS forward timeout");
                    }
                    resp.setLength(buf.length);
                    // setSoTimeout(0) means wait forever, so never let the rounding reach 0.
                    fwd.setSoTimeout((int) Math.max(1, remainingNs / 1_000_000L));
                    fwd.receive(resp);
                    if (isValidResponse(query, resp.getData(), resp.getLength())) {
                        return Arrays.copyOf(resp.getData(), resp.getLength());
                    }
                }
            } catch (Exception e) {
                last = e;
                LOG.debugv("DNS forward to {0} failed: {1}", target.address(), e.getMessage());
            }
        }
        throw last != null ? last : new IOException("no resolvers to forward to");
    }

    /**
     * Builds the ordered, de-duplicated upstream list the forwarder tries in turn: the
     * resolver(s) from {@code /etc/resolv.conf} first (or Docker's embedded resolver as a
     * baseline when none are usable), then the configured public fallbacks. The fallbacks let
     * public names resolve even when the resolv.conf resolver does not answer, mirroring the
     * {@code --dns <FlociIP> --dns 8.8.8.8} workaround.
     */
    static List<String> composeUpstreams(List<String> resolvConf, List<String> fallbacks) {
        SequencedSet<String> ordered = new LinkedHashSet<>();
        for (String server : resolvConf) {
            if (isUsableUpstream(server)) {
                ordered.add(server.trim());
            }
        }
        if (ordered.isEmpty()) {
            ordered.add(FALLBACK_UPSTREAM);
        }
        if (fallbacks != null) {
            for (String server : fallbacks) {
                if (isUsableUpstream(server)) {
                    ordered.add(server.trim());
                }
            }
        }
        return List.copyOf(ordered);
    }

    private static boolean isUsableUpstream(String server) {
        return server != null && !server.isBlank() && !server.trim().equals("127.0.0.1");
    }

    static List<String> readResolvConfNameservers() {
        List<String> servers = new ArrayList<>();
        try {
            Path path = Path.of("/etc/resolv.conf");
            if (Files.exists(path)) {
                for (String line : Files.readAllLines(path)) {
                    line = line.trim();
                    if (line.startsWith("nameserver ")) {
                        servers.add(line.substring("nameserver ".length()).trim());
                    }
                }
            }
        } catch (Exception e) {
            LOG.debugv("Could not read /etc/resolv.conf: {0}", e.getMessage());
        }
        return servers;
    }

    /**
     * True when the datagram answers this query: same transaction ID, QR bit set, the same question
     * count, and the query's question echoed back. The name is compared ignoring ASCII case, like
     * glibc and c-ares, since a resolver may echo it case-folded. Only the question is compared:
     * clients usually append an EDNS OPT record to the query, and the answer section takes its place
     * in the response.
     */
    private static boolean isValidResponse(byte[] query, byte[] response, int length) {
        int questionEnd = questionEnd(query);
        // Also stops the question comparison reading stale buffer bytes past a short datagram.
        if (questionEnd < 0 || length < questionEnd) {
            return false;
        }
        if (response[0] != query[0] || response[1] != query[1]) {
            return false;
        }
        if ((response[2] & 0x80) == 0) {
            return false;
        }
        if (response[4] != query[4] || response[5] != query[5]) {
            return false;
        }
        int nameEnd = questionEnd - 4;
        for (int i = 12; i < nameEnd; i++) {
            if (asciiLower(response[i]) != asciiLower(query[i])) {
                return false;
            }
        }
        return Arrays.equals(query, nameEnd, questionEnd, response, nameEnd, questionEnd);
    }

    /** Label length bytes are below 64, so lowering every byte of the name only touches letters. */
    private static byte asciiLower(byte b) {
        return b >= 'A' && b <= 'Z' ? (byte) (b + ('a' - 'A')) : b;
    }

    /** End offset of the query's single question (name, type, class), or -1 if it is malformed. */
    private static int questionEnd(byte[] query) {
        int pos = 12;
        while (pos < query.length && query[pos] != 0) {
            pos += 1 + (query[pos] & 0xFF);
        }
        int end = pos + 1 + 4;
        return end <= query.length ? end : -1;
    }
}
