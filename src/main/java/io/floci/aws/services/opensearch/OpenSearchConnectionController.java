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
import java.util.function.UnaryOperator;

/** The cross-cluster connection operations of the OpenSearch Service API. */
@Path("/2021-01-01/opensearch/cc")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
public class OpenSearchConnectionController {

    private final OpenSearchConnectionService connections;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public OpenSearchConnectionController(OpenSearchConnectionService connections, RegionResolver regionResolver,
                                          ObjectMapper objectMapper) {
        this.connections = connections;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    @POST
    @Path("/outboundConnection")
    public Response createOutboundConnection(@Context HttpHeaders headers, String body) {
        ObjectNode request = OpenSearchRequestShapes.read(objectMapper, body);
        OpenSearchRequestShapes.check("CreateOutboundConnection", request);
        JsonNode properties = request.path("ConnectionProperties");
        CrossClusterConnection created = connections.create(peer(request, "LocalDomainInfo", "localDomainInfo"),
                peer(request, "RemoteDomainInfo", "remoteDomainInfo"),
                new Properties(JsonNodes.asText(request.path("ConnectionAlias"), null),
                        JsonNodes.asText(request.path("ConnectionMode"), "DIRECT"),
                        JsonNodes.asText(properties.path("CrossClusterSearch").path("SkipUnavailable"), "ENABLED"),
                        JsonNodes.asText(properties.path("Endpoint"), null)), regionResolver.resolveRegion(headers));
        return Response.ok(outbound(created)).build();
    }

    @PUT
    @Path("/inboundConnection/{connectionId}/accept")
    public Response acceptInboundConnection(@Context HttpHeaders headers, @PathParam("connectionId") String id) {
        checkId(id);
        return one(inbound(connections.accept(id, regionResolver.resolveRegion(headers))));
    }

    @PUT
    @Path("/inboundConnection/{connectionId}/reject")
    public Response rejectInboundConnection(@Context HttpHeaders headers, @PathParam("connectionId") String id) {
        checkId(id);
        return one(inbound(connections.reject(id, regionResolver.resolveRegion(headers))));
    }

    @DELETE
    @Path("/inboundConnection/{connectionId}")
    public Response deleteInboundConnection(@Context HttpHeaders headers, @PathParam("connectionId") String id) {
        checkId(id);
        return one(inbound(connections.deleteInbound(id, regionResolver.resolveRegion(headers))));
    }

    @DELETE
    @Path("/outboundConnection/{connectionId}")
    public Response deleteOutboundConnection(@Context HttpHeaders headers, @PathParam("connectionId") String id) {
        checkId(id);
        return one(outbound(connections.deleteOutbound(id, regionResolver.resolveRegion(headers))));
    }

    @POST
    @Path("/inboundConnection/search")
    public Response describeInboundConnections(@Context HttpHeaders headers, String body) {
        ObjectNode request = OpenSearchRequestShapes.read(objectMapper, body);
        OpenSearchRequestShapes.check("DescribeInboundConnections", request);
        return page(connections.inbound(OpenSearchConnectionJson.filters(request, UnaryOperator.identity()),
                OpenSearchConnectionJson.maxResults(request), OpenSearchConnectionJson.nextToken(request),
                regionResolver.resolveRegion(headers)), this::inbound);
    }

    @POST
    @Path("/outboundConnection/search")
    public Response describeOutboundConnections(@Context HttpHeaders headers, String body) {
        ObjectNode request = OpenSearchRequestShapes.read(objectMapper, body);
        OpenSearchRequestShapes.check("DescribeOutboundConnections", request);
        return page(connections.outbound(OpenSearchConnectionJson.filters(request, UnaryOperator.identity()),
                OpenSearchConnectionJson.maxResults(request), OpenSearchConnectionJson.nextToken(request),
                regionResolver.resolveRegion(headers)), this::outbound);
    }

    private Response one(ObjectNode connection) {
        return OpenSearchConnectionJson.one(objectMapper, "Connection", connection);
    }

    private Response page(PaginatedResult<CrossClusterConnection> page,
                          Function<CrossClusterConnection, ObjectNode> node) {
        return OpenSearchConnectionJson.page(objectMapper, "Connections", page, node);
    }

    private static RequestedPeer peer(JsonNode request, String member, String path) {
        JsonNode domain = request.path(member).path("AWSDomainInformation");
        return new RequestedPeer(path + ".awsDomainInformation.ownerId", JsonNodes.asText(domain.path("OwnerId"), null),
                JsonNodes.asText(domain.path("DomainName"), null), JsonNodes.asText(domain.path("Region"), null));
    }

    private ObjectNode domain(Peer peer) {
        ObjectNode node = objectMapper.createObjectNode();
        node.putObject("AWSDomainInformation").put("OwnerId", peer.ownerId()).put("DomainName", peer.domainName())
                .put("Region", peer.region());
        return node;
    }

    private ObjectNode inbound(CrossClusterConnection connection) {
        return connection(connection, connection.inbound());
    }

    private ObjectNode outbound(CrossClusterConnection connection) {
        ObjectNode node = connection(connection, connection.outbound()).put("ConnectionAlias", connection.alias());
        ObjectNode properties = node.putObject("ConnectionProperties").put("Endpoint", connection.endpoint());
        properties.putObject("CrossClusterSearch").put("SkipUnavailable", connection.skipUnavailable());
        return node;
    }

    private ObjectNode connection(CrossClusterConnection connection, Side side) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("ConnectionId", connection.id());
        node.set("LocalDomainInfo", domain(connection.local()));
        node.set("RemoteDomainInfo", domain(connection.remote()));
        node.putObject("ConnectionStatus").put("StatusCode", side.status()).put("Message", side.message());
        node.put("ConnectionMode", connection.mode());
        return node;
    }

    /** AWS was captured looking the ID up as a filter's value, which is shorter than the 256 characters of an ID. */
    private void checkId(String id) {
        OpenSearchRequestShapes.check("AcceptInboundConnection",
                objectMapper.createObjectNode().put("ConnectionId", id));
        ObjectNode search = objectMapper.createObjectNode();
        search.putArray("Filters").addObject().put("Name", "connection-id").putArray("Values").add(id);
        OpenSearchRequestShapes.check("DescribeInboundConnections", search);
    }
}
