package io.floci.aws.services.opensearch;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.opensearch.OpenSearchConnectionService.Properties;
import io.floci.aws.services.opensearch.OpenSearchConnectionService.RequestedPeer;
import io.floci.aws.services.opensearch.model.CrossClusterConnection;
import io.floci.aws.services.opensearch.model.CrossClusterConnection.Peer;
import io.floci.aws.services.opensearch.model.CrossClusterConnection.Side;
import jakarta.inject.Inject;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.function.Function;

/**
 * The cross-cluster search connection operations of the legacy Elasticsearch Service API, over the connections of the
 * OpenSearch Service one.
 */
@Path("/2015-01-01/es/ccs")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
public class ElasticsearchConnectionController {

    private final OpenSearchConnectionService connections;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public ElasticsearchConnectionController(OpenSearchConnectionService connections, RegionResolver regionResolver,
                                             ObjectMapper objectMapper) {
        this.connections = connections;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    @POST
    @Path("/outboundConnection")
    public Response createOutboundCrossClusterSearchConnection(@Context HttpHeaders headers, String body) {
        ObjectNode request = OpenSearchRequestShapes.read(objectMapper, body);
        OpenSearchRequestShapes.checkLegacy("CreateOutboundCrossClusterSearchConnection", request);
        CrossClusterConnection created = connections.create(peer(request, "SourceDomainInfo", "sourceDomainInfo"),
                peer(request, "DestinationDomainInfo", "destinationDomainInfo"),
                new Properties(JsonNodes.asText(request.path("ConnectionAlias"), null), "DIRECT", "ENABLED", null),
                regionResolver.resolveRegion(headers));
        return Response.ok(outbound(created)).build();
    }

    @PUT
    @Path("/inboundConnection/{connectionId}/accept")
    public Response acceptInboundCrossClusterSearchConnection(@Context HttpHeaders headers,
                                                              @PathParam("connectionId") String id) {
        return one(inbound(connections.accept(id, regionResolver.resolveRegion(headers))));
    }

    @PUT
    @Path("/inboundConnection/{connectionId}/reject")
    public Response rejectInboundCrossClusterSearchConnection(@Context HttpHeaders headers,
                                                              @PathParam("connectionId") String id) {
        return one(inbound(connections.reject(id, regionResolver.resolveRegion(headers))));
    }

    @DELETE
    @Path("/inboundConnection/{connectionId}")
    public Response deleteInboundCrossClusterSearchConnection(@Context HttpHeaders headers,
                                                              @PathParam("connectionId") String id) {
        return one(inbound(connections.deleteInbound(id, regionResolver.resolveRegion(headers))));
    }

    @DELETE
    @Path("/outboundConnection/{connectionId}")
    public Response deleteOutboundCrossClusterSearchConnection(@Context HttpHeaders headers,
                                                              @PathParam("connectionId") String id) {
        return one(outbound(connections.deleteOutbound(id, regionResolver.resolveRegion(headers))));
    }

    @POST
    @Path("/inboundConnection/search")
    public Response describeInboundCrossClusterSearchConnections(@Context HttpHeaders headers, String body) {
        ObjectNode request = OpenSearchRequestShapes.read(objectMapper, body);
        OpenSearchRequestShapes.checkLegacy("DescribeInboundCrossClusterSearchConnections", request);
        return page(connections.inbound(
                OpenSearchConnectionJson.filters(request, ElasticsearchConnectionController::filterName),
                OpenSearchConnectionJson.maxResults(request), OpenSearchConnectionJson.nextToken(request),
                regionResolver.resolveRegion(headers)), this::inbound);
    }

    @POST
    @Path("/outboundConnection/search")
    public Response describeOutboundCrossClusterSearchConnections(@Context HttpHeaders headers, String body) {
        ObjectNode request = OpenSearchRequestShapes.read(objectMapper, body);
        OpenSearchRequestShapes.checkLegacy("DescribeOutboundCrossClusterSearchConnections", request);
        return page(connections.outbound(
                OpenSearchConnectionJson.filters(request, ElasticsearchConnectionController::filterName),
                OpenSearchConnectionJson.maxResults(request), OpenSearchConnectionJson.nextToken(request),
                regionResolver.resolveRegion(headers)), this::outbound);
    }

    private Response one(ObjectNode connection) {
        return OpenSearchConnectionJson.one(objectMapper, "CrossClusterSearchConnection", connection);
    }

    private Response page(PaginatedResult<CrossClusterConnection> page,
                          Function<CrossClusterConnection, ObjectNode> node) {
        return OpenSearchConnectionJson.page(objectMapper, "CrossClusterSearchConnections", page, node);
    }

    private static RequestedPeer peer(JsonNode request, String member, String path) {
        JsonNode domain = request.path(member);
        return new RequestedPeer(path + ".ownerId", JsonNodes.asText(domain.path("OwnerId"), null),
                JsonNodes.asText(domain.path("DomainName"), null), JsonNodes.asText(domain.path("Region"), null));
    }

    private ObjectNode domain(Peer peer) {
        return objectMapper.createObjectNode().put("OwnerId", peer.ownerId()).put("DomainName", peer.domainName())
                .put("Region", peer.region());
    }

    /** The inbound status of the legacy model has no {@code ACTIVE}: an accepted connection stays approved. */
    private ObjectNode inbound(CrossClusterConnection connection) {
        Side side = connection.inbound();
        return connection(connection, CrossClusterConnection.ACTIVE.equals(side.status())
                ? new Side("APPROVED", side.message()) : side);
    }

    private ObjectNode outbound(CrossClusterConnection connection) {
        return connection(connection, connection.outbound()).put("ConnectionAlias", connection.alias());
    }

    private ObjectNode connection(CrossClusterConnection connection, Side side) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("CrossClusterSearchConnectionId", connection.id());
        node.set("SourceDomainInfo", domain(connection.local()));
        node.set("DestinationDomainInfo", domain(connection.remote()));
        node.putObject("ConnectionStatus").put("StatusCode", side.status()).put("Message", side.message());
        return node;
    }

    /** The name the filter has in the OpenSearch Service API; one of that API is unknown here. */
    private static String filterName(String name) {
        return switch (name) {
            case "cross-cluster-search-connection-id" -> "connection-id";
            case "source-domain-info.domain-name" -> "local-domain-info.domain-name";
            case "source-domain-info.owner-id" -> "local-domain-info.owner-id";
            case "source-domain-info.region" -> "local-domain-info.region";
            case "destination-domain-info.domain-name" -> "remote-domain-info.domain-name";
            case "destination-domain-info.owner-id" -> "remote-domain-info.owner-id";
            case "destination-domain-info.region" -> "remote-domain-info.region";
            default -> "";
        };
    }
}
