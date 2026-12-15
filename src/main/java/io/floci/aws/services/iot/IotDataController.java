package io.floci.aws.services.iot;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.iot.model.IotRetainedMessage;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.Base64;
import java.util.UUID;

@Path("/")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
public class IotDataController {

    private final IotService iotService;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public IotDataController(IotService iotService, RegionResolver regionResolver, ObjectMapper objectMapper) {
        this.iotService = iotService;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    @GET
    @Path("/things/{thingName}/shadow")
    public Response getThingShadow(@Context HttpHeaders headers,
                                   @PathParam("thingName") String thingName,
                                   @QueryParam("name") String shadowName) {
        return Response.ok(iotService.getThingShadow(thingName, shadowName, regionResolver.resolveRegion(headers))).build();
    }

    @POST
    @Path("/things/{thingName}/shadow")
    @Consumes(MediaType.WILDCARD)
    public Response updateThingShadow(@Context HttpHeaders headers,
                                      @PathParam("thingName") String thingName,
                                      @QueryParam("name") String shadowName,
                                      String body) {
        try {
            JsonNode request = objectMapper.readTree(body == null || body.isBlank() ? "{}" : body);
            return Response.ok(iotService.updateThingShadow(thingName, shadowName, request, regionResolver.resolveRegion(headers))).build();
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            throw new AwsException("InvalidRequestException", e.getMessage(), 400);
        }
    }

    @DELETE
    @Path("/things/{thingName}/shadow")
    public Response deleteThingShadow(@Context HttpHeaders headers,
                                      @PathParam("thingName") String thingName,
                                      @QueryParam("name") String shadowName) {
        return Response.ok(iotService.deleteThingShadow(thingName, shadowName, regionResolver.resolveRegion(headers))).build();
    }

    @GET
    @Path("/api/things/shadow/ListNamedShadowsForThing/{thingName}")
    public Response listNamedShadowsForThing(@Context HttpHeaders headers,
                                             @PathParam("thingName") String thingName) {
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode results = response.putArray("results");
        iotService.listNamedShadowsForThing(thingName, regionResolver.resolveRegion(headers)).forEach(results::add);
        return Response.ok(response).build();
    }

    @POST
    @Path("/topics/{topic: .+}")
    @Consumes(MediaType.WILDCARD)
    public Response publish(@Context HttpHeaders headers,
                            @PathParam("topic") String topic,
                            @QueryParam("retain") Boolean retain,
                            @QueryParam("qos") Integer qos,
                            byte[] payload) {
        // Unsigned or non-SigV4 publishes carry no usable region; both count as unresolved
        String region = regionResolver.resolveRegionFromAuthOrNull(headers.getHeaderString("Authorization"));
        iotService.publish(topic, payload == null ? new byte[0] : payload, Boolean.TRUE.equals(retain), qos == null ? 0 : qos, region, null);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    @DELETE
    @Path("/connections/{clientId: .+}")
    @Consumes(MediaType.WILDCARD)
    public Response deleteConnection(@PathParam("clientId") String clientId,
                                     @QueryParam("cleanSession") Boolean cleanSession,
                                     @QueryParam("preventWillMessage") Boolean preventWillMessage) {
        iotService.deleteConnection(clientId, Boolean.TRUE.equals(cleanSession), Boolean.TRUE.equals(preventWillMessage));
        return Response.ok().build();
    }

    @GET
    @Path("/connections/{clientId: .+}/subscriptions")
    public Response listSubscriptions(@Context HttpHeaders headers,
                                      @PathParam("clientId") String clientId,
                                      @QueryParam("maxResults") Integer maxResults,
                                      @QueryParam("nextToken") String nextToken) {
        IotService.Page<String> page = iotService.listSubscriptions(clientId, maxResults, nextToken,
                regionResolver.resolveRegion(headers));
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode subscriptions = response.putArray("subscriptions");
        for (String topicFilter : page.items()) {
            ObjectNode subscription = subscriptions.addObject();
            subscription.put("topicFilter", topicFilter);
            subscription.put("qos", 0);
        }
        if (page.nextToken() != null) {
            response.put("nextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    @GET
    @Path("/connections/{clientId: .+}")
    public Response getConnection(@PathParam("clientId") String clientId,
                                  @QueryParam("includeSocketInformation") Boolean includeSocketInformation) {
        IotMqttBrokerService.ConnectionInfo connection = iotService.getConnection(clientId);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("clientId", connection.clientId());
        response.put("connected", true);
        response.put("cleanSession", true);
        if (Boolean.TRUE.equals(includeSocketInformation)) {
            response.put("sourceIp", connection.address());
            response.put("sourcePort", connection.port());
        }
        return Response.ok(response).build();
    }

    @POST
    @Path("/connections/{clientId: .+}/messages")
    @Consumes(MediaType.WILDCARD)
    public Response sendDirectMessage(@PathParam("clientId") String clientId,
                                      @QueryParam("topic") String topic,
                                      @QueryParam("confirmation") Boolean confirmation,
                                      byte[] payload) {
        iotService.sendDirectMessage(clientId, topic, payload);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("message", "OK");
        response.put("traceId", UUID.randomUUID().toString());
        return Response.ok(response).build();
    }

    @GET
    @Path("/retainedMessage/{topic: .+}")
    public Response getRetainedMessage(@PathParam("topic") String topic) {
        IotRetainedMessage retained = iotService.getRetainedMessage(topic);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("topic", retained.getTopic());
        response.put("payload", retained.getPayload());
        response.put("qos", retained.getQos());
        putEpochMillis(response, "lastModifiedTime", retained.getLastModifiedTime());
        return Response.ok(response).build();
    }

    @GET
    @Path("/retainedMessage")
    public Response listRetainedMessages(@QueryParam("maxResults") Integer maxResults,
                                         @QueryParam("nextToken") String nextToken) {
        IotService.Page<IotRetainedMessage> page = iotService.listRetainedMessages(maxResults, nextToken);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode topics = response.putArray("retainedTopics");
        for (IotRetainedMessage retained : page.items()) {
            ObjectNode item = topics.addObject();
            item.put("topic", retained.getTopic());
            item.put("payloadSize", Base64.getDecoder().decode(retained.getPayload()).length);
            item.put("qos", retained.getQos());
            putEpochMillis(item, "lastModifiedTime", retained.getLastModifiedTime());
        }
        if (page.nextToken() != null) {
            response.put("nextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    private void putEpochMillis(ObjectNode node, String field, Instant instant) {
        if (instant != null) {
            node.put(field, instant.toEpochMilli());
        }
    }
}
