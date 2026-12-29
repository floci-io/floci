package io.floci.aws.services.opensearch;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.services.opensearch.model.CrossClusterConnection;
import io.floci.aws.services.opensearch.model.CrossClusterConnection.Peer;
import io.floci.aws.services.opensearch.model.CrossClusterConnection.Side;
import io.floci.aws.services.opensearch.model.Domain;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * Cross-cluster search connections. A change takes effect at once: its own answer carries the transitional status AWS
 * gives, and the next read sees the settled one.
 */
@ApplicationScoped
public class OpenSearchConnectionService {

    /** "A domain can have a maximum of 20 outgoing connections", and as many incoming ones (Developer Guide). */
    private static final int MAX_CONNECTIONS = 20;
    /** "it's still visible with a Deleted status for a period of 15 days" (Developer Guide). */
    private static final Duration DELETED_VISIBLE = Duration.ofDays(15);
    private static final int MAX_PAGE = 100;
    /** The text AWS was captured giving a connection once it is accepted. */
    private static final String NO_MESSAGE = "None";
    private static final Map<String, Function<CrossClusterConnection, String>> FILTERS = Map.of(
            "connection-id", CrossClusterConnection::id,
            "local-domain-info.domain-name", connection -> connection.local().domainName(),
            "local-domain-info.owner-id", connection -> connection.local().ownerId(),
            "local-domain-info.region", connection -> connection.local().region(),
            "remote-domain-info.domain-name", connection -> connection.remote().domainName(),
            "remote-domain-info.owner-id", connection -> connection.remote().ownerId(),
            "remote-domain-info.region", connection -> connection.remote().region());

    private final OpenSearchConnectionStore store;
    private final OpenSearchService domains;
    private final RegionResolver regionResolver;
    private final Clock clock;

    @Inject
    public OpenSearchConnectionService(OpenSearchConnectionStore store, OpenSearchService domains,
                                       RegionResolver regionResolver, Clock clock) {
        this.store = store;
        this.domains = domains;
        this.regionResolver = regionResolver;
        this.clock = clock;
    }

    /** One filter of a describe request. */
    public record Filter(String name, List<String> values) {
    }

    /** A domain of a create request, with where the request names its owner. */
    public record RequestedPeer(String ownerPath, String ownerId, String domainName, String region) {
        private Peer in(String requestRegion) {
            return new Peer(ownerId, domainName, region == null ? requestRegion : region);
        }
    }

    /** What a create request asks for besides its two domains. */
    public record Properties(String alias, String mode, String skipUnavailable, String endpoint) {
    }

    public CrossClusterConnection create(RequestedPeer requestedLocal, RequestedPeer requestedRemote,
                                         Properties properties, String region) {
        List<String> violations = Stream.of(requestedLocal, requestedRemote).filter(peer -> peer.ownerId() == null)
                .map(peer -> SmithyValidationErrors.notNull(peer.ownerPath())).toList();
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }
        Peer local = requestedLocal.in(region);
        Peer remote = requestedRemote.in(region);
        if (!regionResolver.getAccountId().equals(local.ownerId())) {
            throw invalid("OwnerId for local domain should be the same as caller account id.");
        }
        if (!region.equals(local.region())) {
            throw invalid("Region for local domain should be the same as the Region of the request.");
        }
        synchronized (store) {
            store.all().stream().filter(connection -> expired(connection.outbound())
                    && (connection.inbound() == null || expired(connection.inbound()))).forEach(store::delete);
            List<CrossClusterConnection> outgoing = store.all().stream()
                    .filter(connection -> connection.live() && connection.local().equals(local)).toList();
            if (outgoing.stream().anyMatch(connection -> connection.alias().equals(properties.alias())
                    || connection.remote().equals(remote) && connection.mode().equals(properties.mode()))) {
                throw new AwsException("ResourceAlreadyExistsException", "Domain " + local.domainName()
                        + " already has a connection with this alias or to this remote domain.", 409);
            }
            requireRoom(outgoing.size(), "outgoing", local);
            Optional<String> problem = problem(local, remote);
            CrossClusterConnection connection = new CrossClusterConnection("cs-" + UUID.randomUUID(),
                    properties.alias(), properties.mode(), properties.skipUnavailable(), properties.endpoint(), local,
                    remote, new Side(problem.isPresent() ? CrossClusterConnection.VALIDATION_FAILED
                            : CrossClusterConnection.PENDING_ACCEPTANCE, problem.orElse(null)),
                    problem.isPresent() ? null : new Side(CrossClusterConnection.PENDING_ACCEPTANCE, null));
            store.put(connection);
            return answered(connection, "VALIDATING", null);
        }
    }

    public CrossClusterConnection accept(String id, String region) {
        synchronized (store) {
            CrossClusterConnection connection = require(id, inbound(region));
            requireStatus(connection, CrossClusterConnection.PENDING_ACCEPTANCE);
            requireRoom((int) store.all().stream().filter(other -> other.remote().equals(connection.remote())
                    && CrossClusterConnection.ACTIVE.equals(other.outbound().status())).count(), "incoming",
                    connection.remote());
            Side active = new Side(CrossClusterConnection.ACTIVE, NO_MESSAGE);
            store.put(connection.with(active, active));
            return answered(connection, "APPROVED", null);
        }
    }

    /** Rejecting a rejected connection again answers it as it is, as AWS was captured doing. */
    public CrossClusterConnection reject(String id, String region) {
        synchronized (store) {
            CrossClusterConnection connection = require(id, inbound(region));
            if (CrossClusterConnection.REJECTED.equals(connection.inbound().status())) {
                return connection;
            }
            requireStatus(connection, CrossClusterConnection.PENDING_ACCEPTANCE);
            Side rejected = new Side(CrossClusterConnection.REJECTED, null);
            store.put(connection.with(rejected, rejected));
            return answered(connection, "REJECTING", null);
        }
    }

    /** Removes the connection from its remote domain, which AWS refuses once that domain has rejected it. */
    public CrossClusterConnection deleteInbound(String id, String region) {
        synchronized (store) {
            CrossClusterConnection connection = require(id, inbound(region));
            if (connection.inbound().deletedAt() != null) {
                return connection;
            }
            if (CrossClusterConnection.REJECTED.equals(connection.inbound().status())) {
                throw wrongStatus(connection);
            }
            return deleted(connection);
        }
    }

    /** Removes the connection from its local domain. The inbound side of a rejected one stays as it is. */
    public CrossClusterConnection deleteOutbound(String id, String region) {
        synchronized (store) {
            CrossClusterConnection connection = require(id, outbound(region));
            return connection.outbound().deletedAt() != null ? connection : deleted(connection);
        }
    }

    public PaginatedResult<CrossClusterConnection> inbound(List<Filter> filters, Integer maxResults, String nextToken,
                                                           String region) {
        return page("inbound", inbound(region), filters, maxResults, nextToken, region);
    }

    public PaginatedResult<CrossClusterConnection> outbound(List<Filter> filters, Integer maxResults, String nextToken,
                                                            String region) {
        return page("outbound", outbound(region), filters, maxResults, nextToken, region);
    }

    private PaginatedResult<CrossClusterConnection> page(String side, Predicate<CrossClusterConnection> visible,
                                                         List<Filter> filters, Integer maxResults, String nextToken,
                                                         String region) {
        Predicate<CrossClusterConnection> matching = visible;
        for (Filter filter : filters) {
            Function<CrossClusterConnection, String> member = FILTERS.get(filter.name());
            if (member == null) {
                throw invalid("Invalid input filters provided");
            }
            matching = matching.and(connection -> filter.values().contains(member.apply(connection)));
        }
        if (maxResults != null && maxResults < 0) {
            throw invalid("MaxResults must not be negative.");
        }
        int size = maxResults == null || maxResults == 0 ? MAX_PAGE : maxResults;
        return Pagination.paginate(store.all().stream().filter(matching).toList(), CrossClusterConnection::id, size,
                nextToken, "opensearch:" + side + ":" + regionResolver.getAccountId() + ":" + region,
                token -> new AwsException("InvalidPaginationTokenException",
                        "Pagination token provided is invalid", 400));
    }

    private CrossClusterConnection deleted(CrossClusterConnection connection) {
        long now = clock.instant().getEpochSecond();
        Side outbound = deleted(connection.outbound(), now);
        Side inbound = connection.inbound();
        if (inbound != null && !CrossClusterConnection.REJECTED.equals(inbound.status())) {
            inbound = deleted(inbound, now);
        }
        store.put(connection.with(outbound, inbound));
        return answered(connection, "DELETING", connection.outbound().message());
    }

    private static Side deleted(Side side, long now) {
        return new Side(CrossClusterConnection.DELETED, side.message(),
                side.deletedAt() == null ? now : side.deletedAt());
    }

    /** The connection as the answer to a change shows it, whose settled form is the stored one. */
    private static CrossClusterConnection answered(CrossClusterConnection connection, String status, String message) {
        Side side = new Side(status, message);
        return connection.with(side, side);
    }

    /** Why the two domains cannot be connected, by the prerequisites and limitations of the Developer Guide. */
    private Optional<String> problem(Peer localPeer, Peer remotePeer) {
        Optional<Domain> local = domain(localPeer);
        Optional<Domain> remote = domain(remotePeer);
        if (local.isEmpty() || remote.isEmpty()) {
            return Optional.of("Domain " + (local.isEmpty() ? localPeer : remotePeer).domainName()
                    + " does not exist.");
        }
        for (Domain domain : List.of(local.get(), remote.get())) {
            if (domain.getAdvancedSecurityOptions() == null || !domain.getAdvancedSecurityOptions().isEnabled()
                    || domain.getNodeToNodeEncryptionOptions() == null
                    || !domain.getNodeToNodeEncryptionOptions().isEnabled()) {
                return Optional.of("Domain " + domain.getDomainName()
                        + " must have fine-grained access control and node-to-node encryption enabled.");
            }
        }
        return OpenSearchVersions.connectionProblem(local.get().getEngineVersion(), remote.get().getEngineVersion(),
                !localPeer.region().equals(remotePeer.region()));
    }

    private Optional<Domain> domain(Peer peer) {
        return domains.findDomainForAccount(peer.ownerId(), regionResolver.buildArn("es", peer.region(),
                peer.ownerId(), "domain/" + peer.domainName())).filter(domain -> !domain.isDeleted());
    }

    private Predicate<CrossClusterConnection> outbound(String region) {
        String account = regionResolver.getAccountId();
        return connection -> visible(connection.local(), connection.outbound(), account, region);
    }

    private Predicate<CrossClusterConnection> inbound(String region) {
        String account = regionResolver.getAccountId();
        return connection -> visible(connection.remote(), connection.inbound(), account, region);
    }

    private boolean visible(Peer peer, Side side, String account, String region) {
        return side != null && account.equals(peer.ownerId()) && region.equals(peer.region()) && !expired(side);
    }

    private boolean expired(Side side) {
        return side.deletedAt() != null
                && side.deletedAt() < clock.instant().minus(DELETED_VISIBLE).getEpochSecond();
    }

    private CrossClusterConnection require(String id, Predicate<CrossClusterConnection> visible) {
        return store.all().stream().filter(connection -> connection.id().equals(id)).filter(visible).findFirst()
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "Connection ID " + id + " does not exist", 404));
    }

    private static void requireStatus(CrossClusterConnection connection, String status) {
        if (!status.equals(connection.inbound().status())) {
            throw wrongStatus(connection);
        }
    }

    private static void requireRoom(int connections, String direction, Peer domain) {
        if (connections >= MAX_CONNECTIONS) {
            throw new AwsException("LimitExceededException", "Domain " + domain.domainName() + " can have at most "
                    + MAX_CONNECTIONS + " " + direction + " connections.", 409);
        }
    }

    private static AwsException wrongStatus(CrossClusterConnection connection) {
        return invalid("Connection " + connection.id() + " existing status is " + connection.inbound().status()
                + ", unable to make necessary change");
    }

    private static AwsException invalid(String message) {
        return new AwsException("ValidationException", message, 400);
    }
}
