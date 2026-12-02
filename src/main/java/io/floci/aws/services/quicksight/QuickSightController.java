package io.floci.aws.services.quicksight;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.node.ObjectNode;

@Path("/accounts/{account}")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
public class QuickSightController {
    private final QuickSightService service;
    private final ObjectReader reader;
    private final RegionResolver regions;

    @Inject
    public QuickSightController(QuickSightService service, ObjectMapper mapper, RegionResolver regions) {
        this.service = service;
        this.regions = regions;
        this.reader = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    @POST
    @Path("/search/dashboards")
    public Response searchDashboards(@PathParam("account") String account, String body) {
        requireCallerMayActOnAccount(account);
        return response(200, service.searchDashboards(account, parse(body)));
    }

    @POST
    @Path("/dashboards/{id}")
    public Response createDashboard(@PathParam("account") String account, @PathParam("id") String id, String body) {
        requireCallerMayActOnAccount(account);
        return response(202, service.create(account, "dashboard", id, parse(body)));
    }

    @GET
    @Path("/dashboards/{id}")
    public Response describeDashboard(@PathParam("account") String account, @PathParam("id") String id) {
        requireCallerMayActOnAccount(account);
        return response(200, service.describe(account, "dashboard", id));
    }

    @DELETE
    @Path("/dashboards/{id}")
    public Response deleteDashboard(@PathParam("account") String account, @PathParam("id") String id) {
        requireCallerMayActOnAccount(account);
        return response(200, service.delete(account, "dashboard", id));
    }

    @POST
    @Path("/data-sets")
    public Response createDataSet(@PathParam("account") String account, String body) {
        requireCallerMayActOnAccount(account);
        JsonNode request = parse(body);
        return response(201, service.create(account, "dataset", JsonNodes.asText(request.path("DataSetId")), request));
    }

    @GET
    @Path("/data-sets/{id}")
    public Response describeDataSet(@PathParam("account") String account, @PathParam("id") String id) {
        requireCallerMayActOnAccount(account);
        return response(200, service.describe(account, "dataset", id));
    }

    @DELETE
    @Path("/data-sets/{id}")
    public Response deleteDataSet(@PathParam("account") String account, @PathParam("id") String id) {
        requireCallerMayActOnAccount(account);
        return response(200, service.delete(account, "dataset", id));
    }

    @POST
    @Path("/data-sources")
    public Response createDataSource(@PathParam("account") String account, String body) {
        requireCallerMayActOnAccount(account);
        JsonNode request = parse(body);
        return response(202, service.create(account, "datasource", JsonNodes.asText(request.path("DataSourceId")), request));
    }

    @GET
    @Path("/data-sources/{id}")
    public Response describeDataSource(@PathParam("account") String account, @PathParam("id") String id) {
        requireCallerMayActOnAccount(account);
        return response(200, service.describe(account, "datasource", id));
    }

    @DELETE
    @Path("/data-sources/{id}")
    public Response deleteDataSource(@PathParam("account") String account, @PathParam("id") String id) {
        requireCallerMayActOnAccount(account);
        return response(200, service.delete(account, "datasource", id));
    }

    @GET
    @Path("/namespaces")
    public Response listNamespaces(@PathParam("account") String account,
                                   @QueryParam("max-results") String maximum, @QueryParam("next-token") String token) {
        requireCallerMayActOnAccount(account);
        Integer limit = Pagination.parseMaxResults(maximum, "InvalidParameterValueException");
        return response(200, service.listNamespaces(account, limit == null ? 100 : limit, token));
    }

    @POST
    @Path("/namespaces/{namespace}/users")
    public Response registerUser(@PathParam("account") String account, @PathParam("namespace") String namespace, String body) {
        requireCallerMayActOnAccount(account);
        return response(201, service.registerUser(account, namespace, parse(body)));
    }

    @GET
    @Path("/namespaces/{namespace}/users/{name}")
    public Response describeUser(@PathParam("account") String account, @PathParam("namespace") String namespace,
                                 @PathParam("name") String name) {
        requireCallerMayActOnAccount(account);
        return response(200, service.describeUser(account, namespace, name));
    }

    @GET
    @Path("/namespaces/{namespace}/users")
    public Response listUsers(@PathParam("account") String account, @PathParam("namespace") String namespace,
                              @QueryParam("max-results") String maximum, @QueryParam("next-token") String token) {
        requireCallerMayActOnAccount(account);
        Integer limit = Pagination.parseMaxResults(maximum, "InvalidParameterValueException");
        return response(200, service.listUsers(account, namespace, limit == null ? 100 : limit, token));
    }

    @DELETE
    @Path("/namespaces/{namespace}/users/{name}")
    public Response deleteUser(@PathParam("account") String account, @PathParam("namespace") String namespace,
                               @PathParam("name") String name) {
        requireCallerMayActOnAccount(account);
        return response(200, service.deleteUser(account, namespace, name));
    }

    @POST
    @Path("/namespaces/{namespace}/groups")
    public Response createGroup(@PathParam("account") String account, @PathParam("namespace") String namespace, String body) {
        requireCallerMayActOnAccount(account);
        return response(200, service.createGroup(account, namespace, parse(body)));
    }

    @GET
    @Path("/namespaces/{namespace}/groups")
    public Response listGroups(@PathParam("account") String account, @PathParam("namespace") String namespace,
                               @QueryParam("max-results") String maximum, @QueryParam("next-token") String token) {
        requireCallerMayActOnAccount(account);
        Integer limit = Pagination.parseMaxResults(maximum, "InvalidParameterValueException");
        return response(200, service.listGroups(account, namespace, limit == null ? 100 : limit, token));
    }

    @GET
    @Path("/namespaces/{namespace}/groups/{name}")
    public Response describeGroup(@PathParam("account") String account, @PathParam("namespace") String namespace,
                                  @PathParam("name") String name) {
        requireCallerMayActOnAccount(account);
        return response(200, service.describeGroup(account, namespace, name));
    }

    @DELETE
    @Path("/namespaces/{namespace}/groups/{name}")
    public Response deleteGroup(@PathParam("account") String account, @PathParam("namespace") String namespace,
                                @PathParam("name") String name) {
        requireCallerMayActOnAccount(account);
        return response(200, service.deleteGroup(account, namespace, name));
    }

    @PUT
    @Path("/namespaces/{namespace}/groups/{name}/members/{member}")
    public Response createGroupMembership(@PathParam("account") String account, @PathParam("namespace") String namespace,
                                         @PathParam("name") String name, @PathParam("member") String member) {
        requireCallerMayActOnAccount(account);
        return response(200, service.createGroupMembership(account, namespace, name, member));
    }

    @GET
    @Path("/namespaces/{namespace}/groups/{name}/members")
    public Response listGroupMemberships(@PathParam("account") String account, @PathParam("namespace") String namespace,
                                         @PathParam("name") String name, @QueryParam("max-results") String maximum,
                                         @QueryParam("next-token") String token) {
        requireCallerMayActOnAccount(account);
        Integer limit = Pagination.parseMaxResults(maximum, "InvalidParameterValueException");
        return response(200, service.listGroupMemberships(account, namespace, name, limit == null ? 100 : limit, token));
    }

    @DELETE
    @Path("/namespaces/{namespace}/groups/{name}/members/{member}")
    public Response deleteGroupMembership(@PathParam("account") String account, @PathParam("namespace") String namespace,
                                          @PathParam("name") String name, @PathParam("member") String member) {
        requireCallerMayActOnAccount(account);
        return response(200, service.deleteGroupMembership(account, namespace, name, member));
    }

    @PUT
    @Path("/data-sets/{id}/ingestions/{ingestion}")
    public Response createIngestion(@PathParam("account") String account, @PathParam("id") String id,
                                   @PathParam("ingestion") String ingestion, String body) {
        requireCallerMayActOnAccount(account);
        return response(201, service.createIngestion(account, id, ingestion, parse(body)));
    }

    @GET
    @Path("/data-sets/{id}/ingestions")
    public Response listIngestions(@PathParam("account") String account, @PathParam("id") String id,
                                  @QueryParam("max-results") String maximum,
                                  @QueryParam("next-token") String token) {
        requireCallerMayActOnAccount(account);
        Integer limit = Pagination.parseMaxResults(maximum, "InvalidParameterValueException");
        return response(200, service.listIngestions(account, id, limit == null ? 100 : limit, token));
    }

    @GET
    @Path("/data-sets/{id}/ingestions/{ingestion}")
    public Response describeIngestion(@PathParam("account") String account, @PathParam("id") String id,
                                     @PathParam("ingestion") String ingestion) {
        requireCallerMayActOnAccount(account);
        return response(200, service.describeIngestion(account, id, ingestion));
    }

    @POST
    @Path("/embed-url/registered-user")
    public Response generateEmbedUrlForRegisteredUser(@PathParam("account") String account, String body) {
        requireCallerMayActOnAccount(account);
        return response(200, service.generateEmbedUrl(account, parse(body)));
    }

    private void requireCallerMayActOnAccount(String account) {
        if (!account.equals(regions.getAccountId())) {
            throw new AwsException("AccessDeniedException", "AwsAccountId must match the caller's account.", 401);
        }
    }

    private JsonNode parse(String body) {
        try {
            JsonNode node = reader.readTree(body == null || body.isBlank() ? "{}" : body);
            if (node == null || !node.isObject()) {
                throw new AwsException("InvalidParameterValueException", "Request must be a JSON object.", 400);
            }
            return node;
        } catch (AwsException exception) {
            throw exception;
        } catch (Exception exception) {
            throw new AwsException("InvalidParameterValueException", "Request body is not valid JSON.", 400);
        }
    }

    private Response response(int status, ObjectNode body) {
        return Response.status(status).header("x-amzn-RequestId", JsonNodes.asText(body.path("RequestId"))).entity(body).build();
    }
}
