package io.floci.aws.services.athena;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsJsonCborController;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ResteasyRequests;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HEAD;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Athena over REST-JSON, the protocol its model gives since December 2026 and the SDKs released
 * from then send; older ones keep sending JSON 1.1 to {@code AwsJson11Controller}. Each route is the one Athena's model gives the operation,
 * under the prefix {@link AthenaRouteFilter} moves a request signed for Athena onto, and its path
 * labels carry the model's member names.
 *
 * <p>A REST-JSON request spreads its input over the path, the query string and the body. The
 * controller puts the three back into the one document a JSON 1.1 request carries and hands it to
 * {@link AthenaJsonHandler}, so an operation has one implementation whichever protocol asks for it.
 * Only a member the model puts in the query string is read from there, with the type its shape has
 * in the model, since the handler tells an integer {@code MaxResults} from a string one. Any other
 * query parameter is ignored, a body member's name included, as AWS ignores it and as IAM reads
 * that member from the body alone.
 */
@Path(AthenaRouteFilter.INTERNAL_PREFIX)
@ApplicationScoped
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
public class AthenaRestController {

    private static final Logger LOG = Logger.getLogger(AthenaRestController.class);

    private final AthenaJsonHandler handler;
    private final RegionResolver regionResolver;
    private final ObjectMapper mapper;
    private final ObjectReader strictBodyReader;

    @Inject
    public AthenaRestController(AthenaJsonHandler handler, RegionResolver regionResolver, ObjectMapper mapper) {
        this.handler = handler;
        this.regionResolver = regionResolver;
        this.mapper = mapper;
        // The mapper IAM reads a body with, limits included: a body past them is one IAM saw no member of.
        this.strictBodyReader = JacksonConfig.jsonMapper().reader()
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    @POST
    @Path("/named-queries")
    public Response createNamedQuery(@Context UriInfo uriInfo, @Context HttpHeaders headers, byte[] body) {
        return dispatch("CreateNamedQuery", uriInfo, bodyMembers(headers, body));
    }

    @GET
    @Path("/named-queries")
    public Response listNamedQueries(@Context UriInfo uriInfo) {
        return dispatch("ListNamedQueries", uriInfo, mapper.createObjectNode());
    }

    @POST
    @Path("/batch-get-named-queries")
    public Response batchGetNamedQuery(@Context UriInfo uriInfo, @Context HttpHeaders headers, byte[] body) {
        return dispatch("BatchGetNamedQuery", uriInfo, bodyMembers(headers, body));
    }

    @GET
    @Path("/named-queries/{NamedQueryId}")
    public Response getNamedQuery(@Context UriInfo uriInfo) {
        return dispatch("GetNamedQuery", uriInfo, mapper.createObjectNode());
    }

    @PATCH
    @Path("/named-queries/{NamedQueryId}")
    public Response updateNamedQuery(@Context UriInfo uriInfo, @Context HttpHeaders headers, byte[] body) {
        return dispatch("UpdateNamedQuery", uriInfo, bodyMembers(headers, body));
    }

    @DELETE
    @Path("/named-queries/{NamedQueryId}")
    public Response deleteNamedQuery(@Context UriInfo uriInfo) {
        return dispatch("DeleteNamedQuery", uriInfo, mapper.createObjectNode());
    }

    @POST
    @Path("/query-executions")
    public Response startQueryExecution(@Context UriInfo uriInfo, @Context HttpHeaders headers, byte[] body) {
        return dispatch("StartQueryExecution", uriInfo, bodyMembers(headers, body));
    }

    @GET
    @Path("/query-executions")
    public Response listQueryExecutions(@Context UriInfo uriInfo) {
        return dispatch("ListQueryExecutions", uriInfo, mapper.createObjectNode());
    }

    @POST
    @Path("/batch-get-query-executions")
    public Response batchGetQueryExecution(@Context UriInfo uriInfo, @Context HttpHeaders headers, byte[] body) {
        return dispatch("BatchGetQueryExecution", uriInfo, bodyMembers(headers, body));
    }

    @GET
    @Path("/query-executions/{QueryExecutionId}")
    public Response getQueryExecution(@Context UriInfo uriInfo) {
        return dispatch("GetQueryExecution", uriInfo, mapper.createObjectNode());
    }

    @GET
    @Path("/query-executions/{QueryExecutionId}/results")
    public Response getQueryResults(@Context UriInfo uriInfo) {
        return dispatch("GetQueryResults", uriInfo, mapper.createObjectNode());
    }

    @POST
    @Path("/query-executions/{QueryExecutionId}/stop")
    public Response stopQueryExecution(@Context UriInfo uriInfo) {
        return dispatch("StopQueryExecution", uriInfo, mapper.createObjectNode());
    }

    @GET
    @Path("/workgroups")
    public Response listWorkGroups(@Context UriInfo uriInfo) {
        return dispatch("ListWorkGroups", uriInfo, mapper.createObjectNode());
    }

    @POST
    @Path("/workgroups")
    public Response createWorkGroup(@Context UriInfo uriInfo, @Context HttpHeaders headers, byte[] body) {
        return dispatch("CreateWorkGroup", uriInfo, bodyMembers(headers, body));
    }

    @GET
    @Path("/workgroups/{WorkGroup}")
    public Response getWorkGroup(@Context UriInfo uriInfo) {
        return dispatch("GetWorkGroup", uriInfo, mapper.createObjectNode());
    }

    @PATCH
    @Path("/workgroups/{WorkGroup}")
    public Response updateWorkGroup(@Context UriInfo uriInfo, @Context HttpHeaders headers, byte[] body) {
        return dispatch("UpdateWorkGroup", uriInfo, bodyMembers(headers, body));
    }

    @DELETE
    @Path("/workgroups/{WorkGroup}")
    public Response deleteWorkGroup(@Context UriInfo uriInfo) {
        return dispatch("DeleteWorkGroup", uriInfo, mapper.createObjectNode());
    }

    @POST
    @Path("/workgroups/{WorkGroup}/prepared-statements")
    public Response createPreparedStatement(@Context UriInfo uriInfo, @Context HttpHeaders headers, byte[] body) {
        return dispatch("CreatePreparedStatement", uriInfo, bodyMembers(headers, body));
    }

    @GET
    @Path("/workgroups/{WorkGroup}/prepared-statements")
    public Response listPreparedStatements(@Context UriInfo uriInfo) {
        return dispatch("ListPreparedStatements", uriInfo, mapper.createObjectNode());
    }

    @GET
    @Path("/workgroups/{WorkGroup}/prepared-statements/{StatementName}")
    public Response getPreparedStatement(@Context UriInfo uriInfo) {
        return dispatch("GetPreparedStatement", uriInfo, mapper.createObjectNode());
    }

    @PATCH
    @Path("/workgroups/{WorkGroup}/prepared-statements/{StatementName}")
    public Response updatePreparedStatement(@Context UriInfo uriInfo, @Context HttpHeaders headers, byte[] body) {
        return dispatch("UpdatePreparedStatement", uriInfo, bodyMembers(headers, body));
    }

    @DELETE
    @Path("/workgroups/{WorkGroup}/prepared-statements/{StatementName}")
    public Response deletePreparedStatement(@Context UriInfo uriInfo) {
        return dispatch("DeletePreparedStatement", uriInfo, mapper.createObjectNode());
    }

    @POST
    @Path("/workgroups/{WorkGroup}/batch-get-prepared-statements")
    public Response batchGetPreparedStatement(@Context UriInfo uriInfo, @Context HttpHeaders headers, byte[] body) {
        return dispatch("BatchGetPreparedStatement", uriInfo, bodyMembers(headers, body));
    }

    @GET
    @Path("/data-catalogs")
    public Response listDataCatalogs(@Context UriInfo uriInfo) {
        return dispatch("ListDataCatalogs", uriInfo, mapper.createObjectNode());
    }

    @POST
    @Path("/data-catalogs")
    public Response createDataCatalog(@Context UriInfo uriInfo, @Context HttpHeaders headers, byte[] body) {
        return dispatch("CreateDataCatalog", uriInfo, bodyMembers(headers, body));
    }

    @GET
    @Path("/data-catalogs/{Name}")
    public Response getDataCatalog(@Context UriInfo uriInfo) {
        return dispatch("GetDataCatalog", uriInfo, mapper.createObjectNode());
    }

    @PATCH
    @Path("/data-catalogs/{Name}")
    public Response updateDataCatalog(@Context UriInfo uriInfo, @Context HttpHeaders headers, byte[] body) {
        return dispatch("UpdateDataCatalog", uriInfo, bodyMembers(headers, body));
    }

    @DELETE
    @Path("/data-catalogs/{Name}")
    public Response deleteDataCatalog(@Context UriInfo uriInfo) {
        return dispatch("DeleteDataCatalog", uriInfo, mapper.createObjectNode());
    }

    @GET
    @Path("/data-catalogs/{CatalogName}/databases")
    public Response listDatabases(@Context UriInfo uriInfo) {
        return dispatch("ListDatabases", uriInfo, mapper.createObjectNode());
    }

    @GET
    @Path("/data-catalogs/{CatalogName}/databases/{DatabaseName}")
    public Response getDatabase(@Context UriInfo uriInfo) {
        return dispatch("GetDatabase", uriInfo, mapper.createObjectNode());
    }

    @GET
    @Path("/data-catalogs/{CatalogName}/databases/{DatabaseName}/tables")
    public Response listTableMetadata(@Context UriInfo uriInfo) {
        return dispatch("ListTableMetadata", uriInfo, mapper.createObjectNode());
    }

    @GET
    @Path("/data-catalogs/{CatalogName}/databases/{DatabaseName}/tables/{TableName}")
    public Response getTableMetadata(@Context UriInfo uriInfo) {
        return dispatch("GetTableMetadata", uriInfo, mapper.createObjectNode());
    }

    @GET
    @Path("/tags/{ResourceARN: .+}")
    public Response listTagsForResource(@Context UriInfo uriInfo) {
        return dispatch("ListTagsForResource", uriInfo, mapper.createObjectNode());
    }

    @POST
    @Path("/tags/{ResourceARN: .+}")
    public Response tagResource(@Context UriInfo uriInfo, @Context HttpHeaders headers, byte[] body) {
        return dispatch("TagResource", uriInfo, bodyMembers(headers, body));
    }

    @DELETE
    @Path("/tags/{ResourceARN: .+}")
    public Response untagResource(@Context UriInfo uriInfo) {
        return dispatch("UntagResource", uriInfo, mapper.createObjectNode());
    }

    @GET
    @Path("/{unserved: .+}")
    public Response unservedGet() {
        throw unserved();
    }

    // The model gives no operation a HEAD route, so IAM resolves none: a GET route would answer it unchecked.
    @HEAD
    @Path("/{unserved: .+}")
    public Response unservedHead() {
        throw unserved();
    }

    @POST
    @Path("/{unserved: .+}")
    public Response unservedPost() {
        throw unserved();
    }

    @PUT
    @Path("/{unserved: .+}")
    public Response unservedPut() {
        throw unserved();
    }

    @PATCH
    @Path("/{unserved: .+}")
    public Response unservedPatch() {
        throw unserved();
    }

    @DELETE
    @Path("/{unserved: .+}")
    public Response unservedDelete() {
        throw unserved();
    }

    private static AwsException unserved() {
        return new AwsException("UnknownOperationException", "The operation is not supported.", 404);
    }

    private Response dispatch(String action, UriInfo uriInfo, ObjectNode request) {
        uriInfo.getQueryParameters().forEach((name, values) -> AthenaRequestShapes.queryMemberType(action, name)
                .ifPresent(type -> request.set(name, queryMember(type, values))));
        uriInfo.getPathParameters().forEach((name, values) -> request.put(name, values.get(0)));
        try {
            return handler.handle(action, request, regionResolver.getRegion());
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            LOG.errorv(e, "Error processing Athena {0} request", action);
            throw new AwsException("InternalFailure", e.getMessage(), 500);
        }
    }

    /**
     * The members a request's body carries, read as {@code AwsJson11Controller} reads a body: none
     * without one, as an operation with no body member is sent. The body is taken as IAM took it
     * when it looked for the resource the request names: one labelled gzip is decompressed first,
     * one labelled CBOR is refused, and the JSON is parsed within the limits IAM's mapper has.
     * Reading it any other way here would act on members IAM never saw.
     */
    private ObjectNode bodyMembers(HttpHeaders headers, byte[] body) {
        byte[] content = body;
        String encoding = headers.getHeaderString(HttpHeaders.CONTENT_ENCODING);
        if (content != null && content.length > 0 && encoding != null
                && AwsJsonCborController.isGZipped(List.of(encoding))) {
            content = decompressed(content);
        }
        if (content == null || new String(content, StandardCharsets.UTF_8).isBlank()) {
            return mapper.createObjectNode();
        }
        if (ResteasyRequests.isCbor(ResteasyRequests.mediaType(headers))) {
            throw serializationError();
        }
        JsonNode parsed;
        try {
            parsed = strictBodyReader.readTree(content);
        } catch (JacksonException e) {
            throw serializationError();
        }
        if (parsed instanceof ObjectNode members) {
            return members;
        }
        throw serializationError();
    }

    private static byte[] decompressed(byte[] body) {
        try {
            return AwsJsonCborController.decodeBody(body);
        } catch (AwsException e) {
            if (e.getHttpStatus() == 413) {
                throw e;
            }
            throw serializationError();
        }
    }

    private static AwsException serializationError() {
        return new AwsException("SerializationException", "The request could not be parsed as valid JSON.", 400);
    }

    /**
     * A query string member as the JSON value its type gives it. A value that is not of the type
     * stays the string it was sent as, for the handler to refuse as it refuses one in a JSON body.
     */
    private JsonNode queryMember(String type, List<String> values) {
        String value = values.get(0);
        return switch (type) {
            case "list" -> {
                ArrayNode list = mapper.createArrayNode();
                values.forEach(list::add);
                yield list;
            }
            case "integer" -> {
                try {
                    yield mapper.getNodeFactory().numberNode(Integer.parseInt(value));
                } catch (NumberFormatException expected) {
                    // Not an integer: the string goes on to the handler's own type check.
                    yield mapper.getNodeFactory().stringNode(value);
                }
            }
            case "boolean" -> "true".equals(value) || "false".equals(value)
                    ? mapper.getNodeFactory().booleanNode(Boolean.parseBoolean(value))
                    : mapper.getNodeFactory().stringNode(value);
            default -> mapper.getNodeFactory().stringNode(value);
        };
    }
}
