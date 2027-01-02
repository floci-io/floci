package io.floci.aws.services.amazonmq;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.services.amazonmq.model.MqConfiguration;
import io.floci.aws.services.amazonmq.model.MqConfiguration.Revision;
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
import tools.jackson.databind.JsonNode;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;

/** Amazon MQ's configuration operations (REST JSON, camelCase members). */
@Path(AmazonMqRouteFilter.INTERNAL_PREFIX + AmazonMqRouteFilter.CONFIGURATIONS)
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class AmazonMqConfigurationController {

    private final AmazonMqConfigurationService configurations;
    private final AmazonMqService brokers;

    @Inject
    public AmazonMqConfigurationController(AmazonMqConfigurationService configurations, AmazonMqService brokers) {
        this.configurations = configurations;
        this.brokers = brokers;
    }

    @POST
    public Response createConfiguration(JsonNode request) {
        MqConfiguration created = configurations.create(text(request, "name"), text(request, "engineType"),
                text(request, "engineVersion"), text(request, "authenticationStrategy"), tags(request));
        return Response.ok(summary(created)).build();
    }

    @GET
    public Response listConfigurations(@QueryParam("maxResults") String maxResults,
                                       @QueryParam("nextToken") String nextToken) {
        int pageSize = pageSize(maxResults);
        PaginatedResult<MqConfiguration> page = configurations.list(pageSize, nextToken);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("configurations", page.items().stream().map(AmazonMqConfigurationController::details).toList());
        return paged(body, pageSize, page.nextToken());
    }

    @GET
    @Path("/{configuration-id}")
    public Response describeConfiguration(@PathParam("configuration-id") String id) {
        return Response.ok(details(configurations.describe(id))).build();
    }

    @PUT
    @Path("/{configuration-id}")
    public Response updateConfiguration(@PathParam("configuration-id") String id, JsonNode request) {
        String data = text(request, "data");
        if (data == null) {
            throw AmazonMqErrors.badRequest("Specify the configuration data.", "data");
        }
        AmazonMqConfigurationService.Update update = configurations.update(id, data, text(request, "description"));
        Map<String, Object> body = summary(update.configuration());
        body.put("warnings", update.warnings().stream().map(AmazonMqConfigurationController::warning).toList());
        return Response.ok(body).build();
    }

    @DELETE
    @Path("/{configuration-id}")
    public Response deleteConfiguration(@PathParam("configuration-id") String id) {
        brokers.deleteConfiguration(id);
        return Response.ok(Map.of("configurationId", id)).build();
    }

    @GET
    @Path("/{configuration-id}/revisions")
    public Response listConfigurationRevisions(@PathParam("configuration-id") String id,
                                               @QueryParam("maxResults") String maxResults,
                                               @QueryParam("nextToken") String nextToken) {
        int pageSize = pageSize(maxResults);
        PaginatedResult<Revision> page = configurations.listRevisions(id, pageSize, nextToken);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("configurationId", id);
        body.put("revisions", page.items().stream().map(AmazonMqConfigurationController::revision).toList());
        return paged(body, pageSize, page.nextToken());
    }

    @GET
    @Path("/{configuration-id}/revisions/{configuration-revision}")
    public Response describeConfigurationRevision(@PathParam("configuration-id") String id,
                                                  @PathParam("configuration-revision") String number) {
        Revision revision = configurations.describeRevision(id, number);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("configurationId", id);
        body.put("revision", revision.revision());
        body.put("created", revision.created());
        body.put("data", revision.data());
        putIfPresent(body, "description", revision.description());
        return Response.ok(body).build();
    }

    /** The members every answer about one configuration gives. */
    private static Map<String, Object> summary(MqConfiguration configuration) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", configuration.id());
        body.put("name", configuration.name());
        body.put("arn", configuration.arn());
        body.put("latestRevision", revision(configuration.latest()));
        body.put("created", configuration.created());
        body.put("authenticationStrategy", configuration.authenticationStrategy());
        return body;
    }

    private static Map<String, Object> details(MqConfiguration configuration) {
        Map<String, Object> body = summary(configuration);
        body.put("engineType", configuration.engine().displayName());
        body.put("engineVersion", configuration.engineVersion());
        body.put("tags", configuration.tags());
        return body;
    }

    private static Map<String, Object> revision(Revision revision) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("revision", revision.revision());
        body.put("created", revision.created());
        // Not in the API model, but in every answer AWS gives; data that does not parse makes no revision.
        body.put("isInvalid", false);
        putIfPresent(body, "description", revision.description());
        return body;
    }

    private static Map<String, Object> warning(ActiveMqConfigurationXml.Warning warning) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("elementName", warning.elementName());
        putIfPresent(body, "attributeName", warning.attributeName());
        body.put("reason", warning.reason());
        return body;
    }

    private static Response paged(Map<String, Object> body, int pageSize, String nextToken) {
        putIfPresent(body, "nextToken", nextToken);
        body.put("maxResults", pageSize);
        return Response.ok(body).build();
    }

    private static void putIfPresent(Map<String, Object> body, String member, Object value) {
        if (value != null) {
            body.put(member, value);
        }
    }

    private static int pageSize(String maxResults) {
        try {
            return AmazonMqConfigurationService.pageSize(maxResults == null ? null : Integer.valueOf(maxResults));
        } catch (NumberFormatException e) {
            throw AmazonMqErrors.badRequest("Max results value [" + maxResults + "] is not a number.", "maxResults");
        }
    }

    /** A string member of a request, null when the request leaves it out. */
    private static String text(JsonNode request, String member) {
        JsonNode value = request == null ? null : request.get(member);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isString()) {
            throw AmazonMqErrors.badRequest("The value of [" + member + "] must be a string.", member);
        }
        return JsonNodes.asText(value);
    }

    /** The {@code tags} of a request, none when it leaves them out. */
    static Map<String, String> tags(JsonNode request) {
        JsonNode tags = request == null ? null : request.get("tags");
        if (tags == null || tags.isNull()) {
            return Map.of();
        }
        if (!tags.isObject() || tags.valueStream().anyMatch(value -> !value.isString())) {
            throw AmazonMqErrors.badRequest("The value of [tags] must map tag keys to strings.", "tags");
        }
        return tags.properties().stream().collect(Collectors.toMap(Map.Entry::getKey,
                tag -> JsonNodes.asText(tag.getValue()), (first, second) -> second, LinkedHashMap::new));
    }
}
