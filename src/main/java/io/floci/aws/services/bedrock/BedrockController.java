package io.floci.aws.services.bedrock;

import io.floci.aws.core.common.JsonErrorResponseUtils;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.TaggingApiOnly;
import io.floci.aws.services.bedrock.model.ApplicationInferenceProfile;
import io.floci.aws.services.bedrock.model.EnforcedGuardrailConfiguration;
import io.floci.aws.services.bedrock.model.Guardrail;
import io.floci.aws.services.iam.CallerIdentityArn;
import io.floci.aws.services.iam.IamService;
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
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Amazon Bedrock control plane REST-JSON controller.
 *
 * <p>Only the operations declared below are served. The data plane
 * ({@code /model/{modelId}/...}) belongs to the separate bedrock-runtime service,
 * which signs under the same {@code bedrock} name.
 */
@Path("/")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class BedrockController {

    private final BedrockService bedrockService;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;
    private final RequestContext requestContext;
    private final IamService iamService;
    private final BedrockInvocationLoggingService invocationLoggingService;
    private final BedrockTagHandler tagHandler;

    @Inject
    public BedrockController(BedrockService bedrockService, RegionResolver regionResolver,
                             ObjectMapper objectMapper, RequestContext requestContext, IamService iamService,
                             BedrockInvocationLoggingService invocationLoggingService,
                             @TaggingApiOnly BedrockTagHandler tagHandler) {
        this.bedrockService = bedrockService;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
        this.requestContext = requestContext;
        this.iamService = iamService;
        this.invocationLoggingService = invocationLoggingService;
        this.tagHandler = tagHandler;
    }

    // Guardrails

    @POST
    @Path("/guardrails")
    public Response createGuardrail(@Context HttpHeaders headers, String body) {
        String region = regionResolver.resolveRegion(headers);
        Guardrail guardrail = bedrockService.createGuardrail(readTree(body), region);

        ObjectNode response = objectMapper.createObjectNode();
        response.put("guardrailId", guardrail.getGuardrailId());
        response.put("guardrailArn", guardrail.getGuardrailArn());
        response.put("version", guardrail.getVersion());
        response.put("createdAt", iso8601(guardrail.getCreatedAt()));
        return Response.status(202).entity(response).build();
    }

    @GET
    @Path("/guardrails/{guardrailIdentifier}")
    public Response getGuardrail(@PathParam("guardrailIdentifier") String guardrailIdentifier,
                                 @QueryParam("guardrailVersion") String guardrailVersion,
                                 @Context HttpHeaders headers) {
        String region = regionResolver.resolveRegion(headers);
        Guardrail guardrail = bedrockService.getGuardrail(guardrailIdentifier, guardrailVersion, region);
        return Response.ok(guardrailNode(guardrail)).build();
    }

    @PUT
    @Path("/guardrails/{guardrailIdentifier}")
    public Response updateGuardrail(@PathParam("guardrailIdentifier") String guardrailIdentifier,
                                    @Context HttpHeaders headers, String body) {
        String region = regionResolver.resolveRegion(headers);
        Guardrail guardrail = bedrockService.updateGuardrail(guardrailIdentifier, readTree(body), region);

        ObjectNode response = objectMapper.createObjectNode();
        response.put("guardrailId", guardrail.getGuardrailId());
        response.put("guardrailArn", guardrail.getGuardrailArn());
        response.put("version", guardrail.getVersion());
        response.put("updatedAt", iso8601(guardrail.getUpdatedAt()));
        return Response.status(202).entity(response).build();
    }

    @POST
    @Path("/guardrails/{guardrailIdentifier}")
    public Response createGuardrailVersion(@PathParam("guardrailIdentifier") String guardrailIdentifier,
                                           @Context HttpHeaders headers, String body) {
        String region = regionResolver.resolveRegion(headers);
        JsonNode request = readTree(body);
        Guardrail version = bedrockService.createGuardrailVersion(guardrailIdentifier,
                textOrNull(request, "description"), region);

        ObjectNode response = objectMapper.createObjectNode();
        response.put("guardrailId", version.getGuardrailId());
        response.put("version", version.getVersion());
        return Response.status(202).entity(response).build();
    }

    @DELETE
    @Path("/guardrails/{guardrailIdentifier}")
    public Response deleteGuardrail(@PathParam("guardrailIdentifier") String guardrailIdentifier,
                                    @QueryParam("guardrailVersion") String guardrailVersion,
                                    @Context HttpHeaders headers) {
        String region = regionResolver.resolveRegion(headers);
        bedrockService.deleteGuardrail(guardrailIdentifier, guardrailVersion, region);
        return Response.status(202).build();
    }

    @GET
    @Path("/guardrails")
    public Response listGuardrails(@QueryParam("guardrailIdentifier") String guardrailIdentifier,
                                   @QueryParam("maxResults") String maxResults,
                                   @QueryParam("nextToken") String nextToken,
                                   @Context HttpHeaders headers) {
        String region = regionResolver.resolveRegion(headers);
        PaginatedResult<Guardrail> page = bedrockService.listGuardrails(guardrailIdentifier,
                Pagination.parseMaxResults(maxResults, "ValidationException"), nextToken, region);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode summaries = response.putArray("guardrails");
        for (Guardrail guardrail : page.items()) {
            summaries.add(guardrailSummaryNode(guardrail));
        }
        if (page.nextToken() != null) {
            response.put("nextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    // Foundation models and inference profiles

    @GET
    @Path("/foundation-models")
    public Response listFoundationModels(@QueryParam("byProvider") String byProvider,
                                         @QueryParam("byOutputModality") String byOutputModality,
                                         @QueryParam("byInferenceType") String byInferenceType,
                                         @QueryParam("byCustomizationType") String byCustomizationType,
                                         @Context HttpHeaders headers) {
        String region = regionResolver.resolveRegion(headers);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode summaries = response.putArray("modelSummaries");
        for (BedrockModelCatalog.FoundationModel model : bedrockService.listFoundationModels(byProvider,
                byOutputModality, byInferenceType, byCustomizationType, region)) {
            summaries.add(foundationModelNode(model, region));
        }
        return Response.ok(response).build();
    }

    @GET
    @Path("/foundation-models/{modelIdentifier: .+}")
    public Response getFoundationModel(@PathParam("modelIdentifier") String modelIdentifier,
                                       @Context HttpHeaders headers) {
        String region = regionResolver.resolveRegion(headers);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("modelDetails", foundationModelNode(bedrockService.getFoundationModel(modelIdentifier, region),
                region));
        return Response.ok(response).build();
    }

    @GET
    @Path("/inference-profiles")
    public Response listInferenceProfiles(@QueryParam("type") String typeEquals,
                                          @QueryParam("maxResults") String maxResults,
                                          @QueryParam("nextToken") String nextToken,
                                          @Context HttpHeaders headers) {
        String region = regionResolver.resolveRegion(headers);
        PaginatedResult<BedrockService.InferenceProfileView> page = bedrockService.listInferenceProfiles(typeEquals,
                Pagination.parseMaxResults(maxResults, "ValidationException"), nextToken, region);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode summaries = response.putArray("inferenceProfileSummaries");
        for (BedrockService.InferenceProfileView profile : page.items()) {
            summaries.add(inferenceProfileNode(objectMapper, profile));
        }
        if (page.nextToken() != null) {
            response.put("nextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    @GET
    @Path("/inference-profiles/{inferenceProfileIdentifier: .+}")
    public Response getInferenceProfile(@PathParam("inferenceProfileIdentifier") String inferenceProfileIdentifier,
                                        @Context HttpHeaders headers) {
        String region = regionResolver.resolveRegion(headers);
        return Response.ok(inferenceProfileNode(objectMapper,
                bedrockService.getInferenceProfile(inferenceProfileIdentifier, region))).build();
    }

    @POST
    @Path("/inference-profiles")
    public Response createInferenceProfile(@Context HttpHeaders headers, String body) {
        String region = regionResolver.resolveRegion(headers);
        JsonNode request = readTree(body);
        ApplicationInferenceProfile profile = bedrockService.createApplicationInferenceProfile(
                textOrNull(request, "inferenceProfileName"), textOrNull(request, "description"),
                textOrNull(request.path("modelSource"), "copyFrom"),
                applicationProfileTags(request.get("tags")),
                textOrNull(request, "clientRequestToken"), region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("inferenceProfileArn", profile.getInferenceProfileArn());
        response.put("status", "ACTIVE");
        return Response.status(201).entity(response).build();
    }

    @DELETE
    @Path("/inference-profiles/{inferenceProfileIdentifier: .+}")
    public Response deleteInferenceProfile(@PathParam("inferenceProfileIdentifier") String identifier,
                                           @Context HttpHeaders headers) {
        bedrockService.deleteApplicationInferenceProfile(identifier, regionResolver.resolveRegion(headers));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    // Resource policies

    @POST
    @Path("/resource-policy")
    public Response putResourcePolicy(@Context HttpHeaders headers, String body) {
        String region = regionResolver.resolveRegion(headers);
        JsonNode request = readTree(body);
        String resourceArn = textOrNull(request, "resourceArn");
        bedrockService.putResourcePolicy(resourceArn, textOrNull(request, "resourcePolicy"), region);

        ObjectNode response = objectMapper.createObjectNode();
        response.put("resourceArn", resourceArn);
        return Response.status(201).entity(response).build();
    }

    @GET
    @Path("/resource-policy/{resourceArn: .+}")
    public Response getResourcePolicy(@PathParam("resourceArn") String resourceArn, @Context HttpHeaders headers) {
        String region = regionResolver.resolveRegion(headers);
        String policy = bedrockService.getResourcePolicy(resourceArn, region);

        ObjectNode response = objectMapper.createObjectNode();
        if (policy != null) {
            response.put("resourcePolicy", policy);
        }
        return Response.ok(response).build();
    }

    @DELETE
    @Path("/resource-policy/{resourceArn: .+}")
    public Response deleteResourcePolicy(@PathParam("resourceArn") String resourceArn, @Context HttpHeaders headers) {
        String region = regionResolver.resolveRegion(headers);
        bedrockService.deleteResourcePolicy(resourceArn, region);
        return Response.ok().build();
    }

    // Account-level enforced guardrail configurations

    @PUT
    @Path("/enforcedGuardrailsConfiguration")
    public Response putEnforcedGuardrailConfiguration(@Context HttpHeaders headers, String body) {
        EnforcedGuardrailConfiguration configuration = bedrockService.putEnforcedGuardrailConfiguration(
                readTree(body), callerArn(), regionResolver.resolveRegion(headers));

        ObjectNode response = objectMapper.createObjectNode();
        response.put("configId", configuration.getConfigId());
        response.put("updatedAt", iso8601(configuration.getUpdatedAt()));
        response.put("updatedBy", configuration.getUpdatedBy());
        return Response.ok(response).build();
    }

    @GET
    @Path("/enforcedGuardrailsConfiguration")
    public Response listEnforcedGuardrailsConfiguration(@Context HttpHeaders headers,
                                                        @QueryParam("nextToken") String nextToken) {
        PaginatedResult<EnforcedGuardrailConfiguration> page = bedrockService.listEnforcedGuardrailConfigurations(
                nextToken, regionResolver.resolveRegion(headers));

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode configurations = response.putArray("guardrailsConfig");
        page.items().forEach(configuration -> configurations.add(enforcedGuardrailConfigurationNode(configuration)));
        if (page.nextToken() != null) {
            response.put("nextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    @DELETE
    @Path("/enforcedGuardrailsConfiguration/{configId}")
    public Response deleteEnforcedGuardrailConfiguration(@Context HttpHeaders headers,
                                                         @PathParam("configId") String configId) {
        bedrockService.deleteEnforcedGuardrailConfiguration(configId, regionResolver.resolveRegion(headers));
        return Response.ok().build();
    }

    // Model invocation logging configuration

    @PUT
    @Path("/logging/modelinvocations")
    public Response putModelInvocationLoggingConfiguration(@Context HttpHeaders headers, String body) {
        invocationLoggingService.putConfiguration(readTree(body), regionResolver.resolveRegion(headers),
                regionResolver.getAccountId());
        return Response.ok().build();
    }

    /**
     * A Region holding no configuration answers 200 without {@code loggingConfig}, which the AWS
     * model leaves optional.
     */
    @GET
    @Path("/logging/modelinvocations")
    public Response getModelInvocationLoggingConfiguration(@Context HttpHeaders headers) {
        ObjectNode response = objectMapper.createObjectNode();
        invocationLoggingService.getConfiguration(regionResolver.resolveRegion(headers))
                .ifPresent(config -> response.set(BedrockInvocationLoggingService.LOGGING_CONFIG, config));
        return Response.ok(response).build();
    }

    @DELETE
    @Path("/logging/modelinvocations")
    public Response deleteModelInvocationLoggingConfiguration(@Context HttpHeaders headers) {
        invocationLoggingService.deleteConfiguration(regionResolver.resolveRegion(headers));
        return Response.ok().build();
    }

    // Tags

    @POST
    @Path("/tagResource")
    public Response tagResource(@Context HttpHeaders headers, String body) {
        String region = regionResolver.resolveRegion(headers);
        JsonNode request = readTree(body);
        tagHandler.tagResource(region, textOrNull(request, "resourceARN"),
                bedrockTagResourceTags(request.get("tags")));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    @POST
    @Path("/untagResource")
    public Response untagResource(@Context HttpHeaders headers, String body) {
        String region = regionResolver.resolveRegion(headers);
        JsonNode request = readTree(body);
        List<String> tagKeys = new ArrayList<>();
        JsonNode keys = request.get("tagKeys");
        if (keys != null && keys.isArray()) {
            keys.forEach(key -> tagKeys.add(JsonNodes.asText(key)));
        }
        tagHandler.untagResource(region, textOrNull(request, "resourceARN"), tagKeys);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    @POST
    @Path("/listTagsForResource")
    public Response listTagsForResource(@Context HttpHeaders headers, String body) {
        String region = regionResolver.resolveRegion(headers);
        JsonNode request = readTree(body);
        Map<String, String> tags = tagHandler.listTags(region, textOrNull(request, "resourceARN"));

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode array = response.putArray("tags");
        tags.forEach((key, value) -> {
            ObjectNode tag = array.addObject();
            tag.put("key", key);
            tag.put("value", value);
        });
        return Response.ok(response).build();
    }

    // Helpers

    private ObjectNode guardrailNode(Guardrail guardrail) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("name", guardrail.getName());
        if (guardrail.getDescription() != null) {
            node.put("description", guardrail.getDescription());
        }
        node.put("guardrailId", guardrail.getGuardrailId());
        node.put("guardrailArn", guardrail.getGuardrailArn());
        node.put("version", guardrail.getVersion());
        node.put("status", BedrockService.READY);
        setIfPresent(node, "topicPolicy", guardrail.getTopicPolicy());
        setIfPresent(node, "contentPolicy", guardrail.getContentPolicy());
        setIfPresent(node, "wordPolicy", guardrail.getWordPolicy());
        setIfPresent(node, "sensitiveInformationPolicy", guardrail.getSensitiveInformationPolicy());
        setIfPresent(node, "contextualGroundingPolicy", guardrail.getContextualGroundingPolicy());
        setIfPresent(node, "automatedReasoningPolicy", guardrail.getAutomatedReasoningPolicy());
        setIfPresent(node, "crossRegionDetails", guardrail.getCrossRegionDetails());
        node.put("createdAt", iso8601(guardrail.getCreatedAt()));
        node.put("updatedAt", iso8601(guardrail.getUpdatedAt()));
        node.put("blockedInputMessaging", guardrail.getBlockedInputMessaging());
        node.put("blockedOutputsMessaging", guardrail.getBlockedOutputsMessaging());
        if (guardrail.getKmsKeyArn() != null) {
            node.put("kmsKeyArn", guardrail.getKmsKeyArn());
        }
        return node;
    }

    private ObjectNode foundationModelNode(BedrockModelCatalog.FoundationModel model, String region) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("modelArn", bedrockService.foundationModelArn(model.modelId(), region));
        node.put("modelId", model.modelId());
        node.put("modelName", model.modelName());
        node.put("providerName", model.providerName());
        model.inputModalities().forEach(node.putArray("inputModalities")::add);
        model.outputModalities().forEach(node.putArray("outputModalities")::add);
        node.put("responseStreamingSupported", model.responseStreamingSupported());
        node.putArray("customizationsSupported");
        ArrayNode inferenceTypes = node.putArray("inferenceTypesSupported");
        if (model.servedInRegion(region)) {
            inferenceTypes.add("ON_DEMAND");
        }
        if (model.servedThroughProfileFrom(region)) {
            inferenceTypes.add("INFERENCE_PROFILE");
        }
        node.putObject("modelLifecycle").put("status", model.lifecycleStatus());
        return node;
    }

    /**
     * The inference profile as GetInferenceProfile answers it, and ListInferenceProfiles lists it; what IAM reads of
     * the profile's record too ({@link BedrockStoredResourceArns#recordedValues}).
     */
    static ObjectNode inferenceProfileNode(ObjectMapper mapper, BedrockService.InferenceProfileView profile) {
        ObjectNode node = mapper.createObjectNode();
        node.put("inferenceProfileName", profile.inferenceProfileName());
        node.put("inferenceProfileArn", profile.inferenceProfileArn());
        node.put("inferenceProfileId", profile.inferenceProfileId());
        if (profile.description() != null) {
            node.put("description", profile.description());
        }
        node.put("createdAt", iso8601(profile.createdAt()));
        node.put("updatedAt", iso8601(profile.updatedAt()));
        ArrayNode models = node.putArray("models");
        for (String modelArn : profile.models()) {
            models.addObject().put("modelArn", modelArn);
        }
        node.put("status", "ACTIVE");
        node.put("type", profile.type());
        return node;
    }

    private ObjectNode guardrailSummaryNode(Guardrail guardrail) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("id", guardrail.getGuardrailId());
        node.put("arn", guardrail.getGuardrailArn());
        node.put("status", BedrockService.READY);
        node.put("name", guardrail.getName());
        if (guardrail.getDescription() != null) {
            node.put("description", guardrail.getDescription());
        }
        node.put("version", guardrail.getVersion());
        node.put("createdAt", iso8601(guardrail.getCreatedAt()));
        node.put("updatedAt", iso8601(guardrail.getUpdatedAt()));
        setIfPresent(node, "crossRegionDetails", guardrail.getCrossRegionDetails());
        return node;
    }

    /** {@code owner} is always {@code ACCOUNT}: the only {@code ConfigurationOwner} in the AWS model. */
    private ObjectNode enforcedGuardrailConfigurationNode(EnforcedGuardrailConfiguration configuration) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("configId", configuration.getConfigId());
        node.put("guardrailArn", configuration.getGuardrailArn());
        node.put("guardrailId", configuration.getGuardrailId());
        node.put("guardrailVersion", configuration.getGuardrailVersion());
        setIfPresent(node, "selectiveContentGuarding", configuration.getSelectiveContentGuarding());
        setIfPresent(node, "modelEnforcement", configuration.getModelEnforcement());
        node.put("createdAt", iso8601(configuration.getCreatedAt()));
        node.put("createdBy", configuration.getCreatedBy());
        node.put("updatedAt", iso8601(configuration.getUpdatedAt()));
        node.put("updatedBy", configuration.getUpdatedBy());
        node.put("owner", "ACCOUNT");
        return node;
    }

    /** The calling identity's ARN, or the account root when the access key belongs to no IAM identity. */
    private String callerArn() {
        return CallerIdentityArn.of(iamService, regionResolver, requestContext.getAccessKeyId(),
                regionResolver.getAccountId());
    }

    private void setIfPresent(ObjectNode node, String field, JsonNode value) {
        if (value != null && !value.isNull()) {
            node.set(field, value);
        }
    }

    static String iso8601(Instant instant) {
        return DateTimeFormatter.ISO_INSTANT.format(instant);
    }

    private JsonNode readTree(String body) {
        return readTree(objectMapper, body);
    }

    static JsonNode readTree(ObjectMapper mapper, String body) {
        try {
            return mapper.readTree(body == null || body.isBlank() ? "{}" : body);
        } catch (Exception e) {
            throw new WebApplicationException(JsonErrorResponseUtils.createSerializationErrorResponse());
        }
    }

    private String textOrNull(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        return JsonNodes.asText(value);
    }

    private static Map<String, String> applicationProfileTags(JsonNode tags) {
        Map<String, String> parsed = BedrockService.parseTagList(tags);
        BedrockTagValidator.validate(tags, "key", "value", "ValidationException", "tags");
        return parsed;
    }

    private static Map<String, String> bedrockTagResourceTags(JsonNode tags) {
        Map<String, String> parsed = BedrockService.parseTagList(tags);
        BedrockTagValidator.validateRequired(tags, "key", "value", "ValidationException", "tags");
        return parsed;
    }
}
