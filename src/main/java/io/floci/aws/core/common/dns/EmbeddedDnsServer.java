package io.floci.aws.core.common.dns;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.LocalStackParity;
import io.floci.aws.core.common.DomainNames;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.core.common.docker.DockerBridgeAddress;
import io.floci.core.dns.ContainerDns;
import io.floci.core.dns.DnsQuery;
import io.floci.core.dns.DnsResolver;
import io.floci.core.dns.DnsResponse;
import io.floci.core.dns.DnsServer;
import io.floci.core.dns.DnsTarget;
import io.floci.core.dns.DnsUpstreams;
import io.floci.core.dns.EmulatorNamesResolver;
import io.floci.core.docker.ContainerDetector;
import io.quarkus.runtime.Startup;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.datagram.DatagramSocket;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.SequencedSet;
import java.util.concurrent.ThreadLocalRandom;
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
 * A {@link DnsSuffixSource} adds further suffixes that resolve to Floci's IP with all of their
 * subdomains, which is how real provider endpoint names are intercepted (transparent endpoint
 * injection), so clients built with explicit real endpoints land on the emulator.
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
public class EmbeddedDnsServer implements DnsResolver, ContainerDns {

    private static final Logger LOG = Logger.getLogger(EmbeddedDnsServer.class);
    public static final String DEFAULT_SUFFIX = EmulatorNamesResolver.DEFAULT_SUFFIX;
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

    private volatile DnsServer server;
    private final SequencedSet<String> suffixes = new LinkedHashSet<>();
    private List<String> upstreamDnsServers = List.of();
    // Held as the Iterable a CDI Instance already is, so iterating resolves the beans lazily on
    // the packet path rather than at startup, where a source's storage must not be touched yet.
    private final Iterable<DnsRecordSource> recordSources;
    private final Iterable<DnsForwardingRuleSource> forwardingRuleSources;
    private final Iterable<DnsClientVpcSource> clientVpcSources;
    private final Iterable<DnsSuffixSource> suffixSources;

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
        this.suffixSources = List.of();
    }

    @Inject
    public EmbeddedDnsServer(EmulatorConfig config, ContainerDetector containerDetector, Vertx vertx,
                             Instance<DnsRecordSource> recordSources,
                             Instance<DnsForwardingRuleSource> forwardingRuleSources,
                             Instance<DnsClientVpcSource> clientVpcSources,
                             Instance<DnsSuffixSource> suffixSources,
                             CurrentContainerNetworkResolver currentContainer,
                             DockerBridgeAddress dockerBridge) {
        this.recordSources = recordSources;
        this.forwardingRuleSources = forwardingRuleSources;
        this.clientVpcSources = clientVpcSources;
        this.suffixSources = suffixSources;
        try {
            if (containerDetector.isRunningInContainer()) {
                prepare(config, vertx);
                if (config.dns().hostPort().isPresent()) {
                    LOG.info("floci.dns.host-port only applies when Floci runs natively; "
                            + "publish port 53/udp of the Floci container instead");
                }
                server.listenForContainers(ownAddress(currentContainer));
                return;
            }
            OptionalInt hostPort = config.dns().hostPort();
            Optional<String> bridge = config.dns().bridgeListenerEnabled() ? dockerBridge.resolve() : Optional.empty();
            if (hostPort.isEmpty() && bridge.isEmpty()) {
                return;
            }
            prepare(config, vertx);
            if (hostPort.isPresent()) {
                server.listenForHost(hostPort.getAsInt());
            }
            bridge.ifPresent(address -> server.listenForContainers(address, failure -> LOG.infov(
                    "Embedded DNS server could not listen on the Docker bridge at {0}:53 ({1}), so "
                            + "the containers Floci launches keep resolving through Docker. Port 53 needs root "
                            + "or CAP_NET_BIND_SERVICE, or net.ipv4.ip_unprivileged_port_start=53; "
                            + "floci.dns.bridge-listener-enabled=false turns this listener off.",
                    address, failure.getMessage())));
        } catch (Exception e) {
            LOG.warnv("Failed to initialize embedded DNS server: {0}", e.getMessage());
        }
    }

    /**
     * The suffixes Floci resolves to itself: the built-in ones, {@code floci.hostname}, the extra suffixes
     * and whatever each {@link DnsSuffixSource} contributes, in that order.
     */
    public static SequencedSet<String> emulatorSuffixes(EmulatorConfig config, Iterable<DnsSuffixSource> sources) {
        SequencedSet<String> suffixes = new LinkedHashSet<>(BUILTIN_SUFFIXES);
        config.hostname().ifPresent(suffixes::add);
        LocalStackParity.withDnsSuffixes(config.dns().extraSuffixes()).ifPresent(suffixes::addAll);
        for (DnsSuffixSource source : sources) {
            suffixes.addAll(source.suffixes());
        }
        return suffixes;
    }

    private void prepare(EmulatorConfig config, Vertx vertx) {
        upstreamDnsServers = DnsUpstreams.compose(DnsUpstreams.resolvConfNameservers(),
                config.dns().containerFallbackServers());
        suffixes.addAll(emulatorSuffixes(config, suffixSources));
        server = new DnsServer(vertx, this, upstreamDnsServers);
    }

    @Override
    public Optional<String> getServerIp() {
        return server == null ? Optional.empty() : server.containerAddress();
    }

    /** Starts the listener the containers Floci launches are given as their resolver. */
    Future<DatagramSocket> listen(Vertx vertx, String address, int port) {
        server = new DnsServer(vertx, this, upstreamDnsServers);
        return server.listenForContainers(address, port);
    }

    /**
     * Starts a listener that answers Floci's own names with {@code address}, without handing it to containers. One
     * that does not forward refuses every name Floci does not hold.
     */
    Future<DatagramSocket> bind(Vertx vertx, String address, int port, boolean forwardsUnknownNames) {
        return new DnsServer(vertx, this, upstreamDnsServers).listen(address, port, forwardsUnknownNames);
    }

    // ── queries ───────────────────────────────────────────────────────────────

    /**
     * A query a forwarding rule claims goes to the rule's resolvers. Their order is shuffled because Route 53
     * Resolver picks a rule's target at random and retries another one when it does not answer. When none does, the
     * query fails instead of falling back to the upstream resolvers: the rule said where the name lives, so an
     * upstream answer for it would be the wrong answer.
     */
    @Override
    public Outcome resolve(DnsQuery query, Client client) {
        QueryPlan plan = planQuery(query.name(), client.address(), client.emulatorAddress(), query.type(),
                query.isStandard());
        if (plan.answer().isPresent()) {
            return new Answer(response(plan.answer().orElseThrow(), query));
        }
        return plan.ruleTargets().isEmpty() ? Outcome.UPSTREAM : new Forward(shuffled(plan.ruleTargets()));
    }

    /**
     * The reply that carries {@code answer}. A public zone answers with its own authority and repeats the query's
     * flags, as Route 53's name servers do, and refuses a query that is not a standard one.
     */
    static DnsResponse response(DnsAnswer answer, DnsQuery query) {
        if (answer.isPublicAuthorityAnswer() && !query.isStandard()) {
            return DnsResponse.refused(query);
        }
        List<DnsResponse.Entry> records = answer.records().stream()
                .map(record -> new DnsResponse.Entry(answer.ttlSeconds(), record)).toList();
        DnsAnswer.Authority authority = answer.authority();
        if (!answer.isEmpty()) {
            return new DnsResponse(authority == null
                    ? DnsResponse.RECURSION_DESIRED | DnsResponse.RECURSION_AVAILABLE
                    : DnsResponse.AUTHORITATIVE | DnsResponse.echoedFlags(query), records, null);
        }
        if (authority != null) {
            return new DnsResponse(DnsResponse.AUTHORITATIVE | DnsResponse.echoedFlags(query) | answer.responseCode(),
                    records, new DnsResponse.Entry(authority.name(), authority.ttlSeconds(), authority.soa()));
        }
        if (answer.isPublicAuthorityAnswer()) {
            return new DnsResponse(DnsResponse.echoedFlags(query) | answer.responseCode(), records, null);
        }
        return new DnsResponse(DnsResponse.AUTHORITATIVE | DnsResponse.RECURSION_DESIRED
                | DnsResponse.RECURSION_AVAILABLE
                | (answer.nameExists() ? DnsResponse.NO_ERROR : DnsResponse.NAME_ERROR), records, null);
    }

    /** The suffixes, for the startup log. */
    @Override
    public String toString() {
        return suffixes.toString();
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    boolean matchesSuffix(String name) {
        if (name == null || name.isEmpty()) {
            return false;
        }
        return DomainNames.isWithinAnyIgnoreCase(name, suffixes);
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
    record QueryPlan(Optional<DnsAnswer> answer, List<DnsTarget> ruleTargets) {

        static final QueryPlan UPSTREAM = new QueryPlan(Optional.empty(), List.of());

        static QueryPlan answering(DnsAnswer answer) {
            return new QueryPlan(Optional.of(answer), List.of());
        }

        static QueryPlan forwardingTo(List<DnsTarget> targets) {
            return new QueryPlan(Optional.empty(), targets);
        }
    }

    QueryPlan planQuery(String name, String clientAddress, String myIp, int type) {
        return planQuery(name, clientAddress, myIp, type, true);
    }

    /**
     * Stored public authority answers take precedence over broad emulator suffix spoofing, except
     * for the address queries described below. Other names the emulator itself owns come first,
     * whatever the rules say. Route 53 Resolver does the same for the AWS-internal domains it
     * autodefines system rules for, so that a rule for a broad domain (or for "." itself) cannot
     * send the platform's own names off to a resolver that knows nothing about them.
     *
     * <p>A forwarding rule associated with the querying VPC is then applied before Floci resolves
     * the name from a record source, because a Resolver rule takes precedence over a private
     * hosted zone that matches the same name. For a standard address query under an emulator
     * suffix, what one of Floci's own sources answers, such as an RDS endpoint served in its VPC,
     * comes before a public zone's answer, whichever order CDI lists the sources in, and a name only
     * a public zone answers is answered as the emulator's own name, whatever the zone holds there,
     * as AWS answers its own endpoint names whatever public zone an account names like them. The
     * zone keeps the answer to other query types, and to a packet with a shape it refuses on its
     * own: more than one question, a class other than IN, or a non-standard opcode or flag.
     */
    QueryPlan planQuery(String name, String clientAddress, String myIp, int type, boolean standardQuery) {
        ClientVpcs.Origin clientOrigin = originForClient(clientAddress);
        if (clientOrigin.conflicting()) {
            return QueryPlan.answering(DnsAnswer.refused());
        }
        DnsClientVpcSource.ClientVpc origin = clientOrigin.vpc();
        boolean emulatorAddress = standardQuery && matchesSuffix(name) && (type == 1 || type == 28);
        Optional<DnsAnswer> stored = resolveFromRecordSources(name, type, true, myIp, origin, emulatorAddress);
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
        if (emulatorAddress && stored.filter(DnsAnswer::isPublicAuthorityAnswer).isPresent()) {
            return QueryPlan.answering(emulatorName.orElseThrow());
        }
        return stored.or(() -> resolveFromRecordSources(name, type, false, myIp, origin, false))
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

    private ClientVpcs.Origin originForClient(String clientAddress) {
        return ClientVpcs.origin(clientVpcSources, clientAddress);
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
        return resolveFromRecordSources(name, type, authoritative, listenerAddress, null, false);
    }

    /**
     * With {@code ownAnswersFirst}, every answer of a public zone comes after every answer of Floci's own sources, an
     * empty one included, as it does for a standard address query under an emulator suffix.
     */
    private Optional<DnsAnswer> resolveFromRecordSources(String name, int type, boolean authoritative,
                                                         String listenerAddress,
                                                         DnsClientVpcSource.ClientVpc origin,
                                                         boolean ownAnswersFirst) {
        if (recordSources == null) {
            return Optional.empty();
        }
        // Two sources can own the same zone (a Cloud Map namespace and the Route 53 zone behind it),
        // and bean order is unspecified. An empty answer (NXDOMAIN, or NODATA for a name holding only
        // other types) only speaks for that source, so it ranks after another source's records, an
        // existing name before NXDOMAIN. With ownAnswersFirst, every answer of a public zone ranks
        // after every answer of Floci's own sources instead, so an empty answer of theirs, such as
        // RDS's for a stopped instance, wins over the zone's records.
        Optional<DnsAnswer> best = Optional.empty();
        int bestPrecedence = Integer.MAX_VALUE;
        for (DnsRecordSource source : recordSources) {
            try {
                Optional<DnsAnswer> answer = authoritative ? source.resolveAuthoritative(name, type, listenerAddress, origin)
                        : source.resolve(name, type, origin);
                if (answer != null && answer.isPresent()) {
                    int precedence = precedence(answer.get(), ownAnswersFirst);
                    if (precedence == 0) {
                        return answer;
                    }
                    if (precedence < bestPrecedence) {
                        best = answer;
                        bestPrecedence = precedence;
                    }
                }
            } catch (Exception e) {
                LOG.debugv("DNS record source {0} failed to resolve {1}: {2}",
                        source.getClass().getSimpleName(), name, e.getMessage());
            }
        }
        return best;
    }

    /**
     * Lowest first: records, an existing name without them, NXDOMAIN; with {@code ownAnswersFirst}, a public zone's
     * answers follow all three, in the same order.
     */
    private static int precedence(DnsAnswer answer, boolean ownAnswersFirst) {
        int precedence = !answer.isEmpty() ? 0 : answer.nameExists() ? 1 : 2;
        return ownAnswersFirst && answer.isPublicAuthorityAnswer() ? precedence + 3 : precedence;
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

    private static List<DnsTarget> shuffled(List<DnsTarget> targets) {
        if (targets.size() < 2) {
            return targets;
        }
        List<DnsTarget> order = new ArrayList<>(targets);
        Collections.shuffle(order, ThreadLocalRandom.current());
        return order;
    }
}
