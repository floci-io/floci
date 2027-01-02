package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.apigateway.ApiGatewayService;
import io.floci.aws.services.apigateway.model.ApiGatewayResource;
import io.floci.aws.services.apigateway.model.Authorizer;
import io.floci.aws.services.apigateway.model.Deployment;
import io.floci.aws.services.apigateway.model.EndpointConfiguration;
import io.floci.aws.services.apigateway.model.EndpointType;
import io.floci.aws.services.apigateway.model.MethodConfig;
import io.floci.aws.services.apigateway.model.MethodSetting;
import io.floci.aws.services.apigateway.model.Model;
import io.floci.aws.services.apigateway.model.RequestValidator;
import io.floci.aws.services.apigateway.model.RestApi;
import io.floci.aws.services.apigateway.model.Stage;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.s3.S3Service;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeType;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

/**
 * CloudFormation provisioning for the REST API Gateway core types. RestApi, Resource, Method,
 * Deployment, Stage and Authorizer are one coupled family (a resource belongs to an api, a method
 * to a resource, a stage to a deployment), so they share one provisioner over {@link
 * ApiGatewayService}. RestApi also accepts an OpenAPI {@code Body}/{@code BodyS3Location}, resolved
 * through {@link OpenApiDocuments} (shared with {@code AWS::ApiGatewayV2::Api}), which is why
 * {@link S3Service} and {@link ObjectMapper} are injected.
 */
@ApplicationScoped
public class ApiGatewayRestApiCfnProvisioner implements CfnResourceProvisioner {

    public static final String STAGE = "AWS::ApiGateway::Stage";

    private static final Logger LOG = Logger.getLogger(ApiGatewayRestApiCfnProvisioner.class);

    private static final String REST_API = "AWS::ApiGateway::RestApi";
    private static final String RESOURCE = "AWS::ApiGateway::Resource";
    private static final String METHOD = "AWS::ApiGateway::Method";
    private static final String DEPLOYMENT = "AWS::ApiGateway::Deployment";
    private static final String AUTHORIZER = "AWS::ApiGateway::Authorizer";
    private static final String MODEL = "AWS::ApiGateway::Model";
    private static final String REQUEST_VALIDATOR = "AWS::ApiGateway::RequestValidator";
    /**
     * Where the entities a Resource or Method stack resource has named live, keyed by physical id:
     * the API of a Resource, and the API, resource and HTTP method of a Method. The physical id
     * cannot say it: a resource id does not name its API, and a method id joins parts that can
     * themselves contain the joining hyphen. The entry of a replaced entity stays, so the cleanup
     * after the update commits, or a rollback, deletes the right one.
     */
    private static final String LOCATIONS_ATTR = "__FlociApiGatewayLocations";
    /** Where a {@link Location} names an authorizer, in place of the HTTP method. */
    private static final String AUTHORIZER_KIND = "AUTHORIZER";
    private static final String AUTHORIZER_SNAPSHOT_ATTR = CfnRollback.APIGW_AUTHORIZER_UPDATE_SNAPSHOT_ATTR;
    private static final String METHOD_SNAPSHOT_ATTR = CfnRollback.APIGW_METHOD_UPDATE_SNAPSHOT_ATTR;
    /** Where a {@link Location} names a model: the model name in place of the resource id. */
    private static final String MODEL_KIND = "MODEL";
    private static final String MODEL_SNAPSHOT_ATTR = CfnRollback.APIGW_MODEL_UPDATE_SNAPSHOT_ATTR;
    private static final String VALIDATOR_SNAPSHOT_ATTR = CfnRollback.APIGW_VALIDATOR_UPDATE_SNAPSHOT_ATTR;
    /** Where a {@link Location} names a request validator, in place of the HTTP method. */
    private static final String REQUEST_VALIDATOR_KIND = "REQUEST_VALIDATOR";
    /** Where a {@link Location} names a stage: the stage name in place of the resource id. */
    private static final String STAGE_KIND = "STAGE";
    private static final Map<String, String> ACCESS_LOG_FIELDS = Map.of("DestinationArn", "destinationArn", "Format", "format");
    /** The stage's properties that name another resource, by the path UpdateStage patches each at. */
    private static final Map<String, String> STAGE_REFERENCES = Map.of(
            "ClientCertificateId", "/clientCertificateId", "DocumentationVersion", "/documentationVersion");
    private static final Map<String, String> METHOD_SETTING_FIELDS = Map.of(
            "CacheDataEncrypted", "cacheDataEncrypted", "CacheTtlInSeconds", "cacheTtlInSeconds",
            "CachingEnabled", "cachingEnabled", "DataTraceEnabled", "dataTraceEnabled",
            "LoggingLevel", "loggingLevel", "MetricsEnabled", "metricsEnabled",
            "ThrottlingBurstLimit", "throttlingBurstLimit", "ThrottlingRateLimit", "throttlingRateLimit");
    private static final String STAGE_SNAPSHOT_ATTR = CfnRollback.APIGW_STAGE_UPDATE_SNAPSHOT_ATTR;
    /** The stage a RestApiId change left on the old API, owed a delete once the update commits. */
    private static final String STAGE_CLEANUP_ATTR = "__FlociApiGatewayStageCleanup";
    private static final String VPC_ENDPOINT_IDS_PATH = "/endpointConfiguration/vpcEndpointIds";

    private final ApiGatewayService apiGatewayService;
    private final S3Service s3Service;
    private final ObjectMapper objectMapper;

    @Inject
    public ApiGatewayRestApiCfnProvisioner(ApiGatewayService apiGatewayService, S3Service s3Service,
                                           ObjectMapper objectMapper) {
        this.apiGatewayService = apiGatewayService;
        this.s3Service = s3Service;
        this.objectMapper = objectMapper;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(REST_API, RESOURCE, METHOD, DEPLOYMENT, STAGE, AUTHORIZER, MODEL, REQUEST_VALIDATOR);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        switch (r.getResourceType()) {
            case REST_API -> provisionRestApi(r, props, ctx);
            case RESOURCE -> provisionResource(r, props, ctx);
            case METHOD -> provisionMethod(r, props, ctx);
            case DEPLOYMENT -> provisionDeployment(r, props, ctx);
            case STAGE -> provisionStage(r, props, ctx);
            case AUTHORIZER -> provisionAuthorizer(r, props, ctx);
            case MODEL -> provisionModel(r, props, ctx);
            case REQUEST_VALIDATOR -> provisionRequestValidator(r, props, ctx);
            default -> throw new IllegalStateException("Unhandled type: " + r.getResourceType());
        }
    }

    /**
     * A Resource or Method can sit on an API outside the stack, where no RestApi delete cascades to
     * it, so each removes its own entity, found through the location recorded for it. A Deployment
     * has no delete of its own yet. An Authorizer or Stage is deleted at the API recorded for it; one
     * created before its location was recorded is not deleted.
     */
    @Override
    public void delete(StackResource resource, String region) {
        deletePendingStage(resource);
        deleteEntity(resource, resource.getPhysicalId(), region);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (REST_API.equals(resourceType)) {
            // Tolerate an API already removed out of band so DeleteStack does not fail on it;
            // deleteRestApi resolves the id first and raises NotFoundException when it is gone.
            CfnDeletes.safeDelete("REST API", physicalId,
                    () -> apiGatewayService.deleteRestApi(region, physicalId), "NotFoundException");
        } else if (METHOD.equals(resourceType)) {
            Location location = parseMethodId(physicalId);
            if (location != null) {
                deleteLocation(METHOD, physicalId, location, region);
            }
        }
    }

    /**
     * Deletes the entity {@code physicalId} names, at the location recorded for it on
     * {@code resource}. A resource provisioned before locations were recorded has only its id to go
     * by, which names a method but not the API of a resource.
     */
    private void deleteEntity(StackResource resource, String physicalId, String region) {
        Location location = locations(resource).get(physicalId);
        if (location == null) {
            delete(resource.getResourceType(), physicalId, region);
            return;
        }
        deleteLocation(resource.getResourceType(), physicalId, location, region);
    }

    /**
     * A Method's location holds its own HTTP verb where the other kinds hold their kind, and a custom
     * verb can spell one of them, so a Method is deleted as one whatever its verb is.
     */
    private void deleteLocation(String resourceType, String physicalId, Location location, String region) {
        if (METHOD.equals(resourceType) && location.httpMethod() != null) {
            CfnDeletes.safeDelete("API method", physicalId, () -> apiGatewayService.deleteMethod(
                    region, location.restApiId(), location.resourceId(), location.httpMethod()), "NotFoundException");
        } else if (location.stage()) {
            CfnDeletes.safeDelete("API stage", physicalId, () -> apiGatewayService.deleteStage(
                    region, location.restApiId(), location.resourceId()), "NotFoundException");
        } else if (location.model()) {
            CfnDeletes.safeDelete("API model", physicalId, () -> apiGatewayService.deleteModel(
                    region, location.restApiId(), location.resourceId()), "NotFoundException");
        } else if (location.requestValidator()) {
            CfnDeletes.safeDelete("API request validator", physicalId,
                    () -> apiGatewayService.deleteRequestValidator(
                            region, location.restApiId(), location.resourceId()), "NotFoundException");
        } else if (location.authorizer()) {
            CfnDeletes.safeDelete("API authorizer", physicalId, () -> apiGatewayService.deleteAuthorizer(
                    region, location.restApiId(), location.resourceId()), "NotFoundException");
        } else if (location.httpMethod() == null) {
            CfnDeletes.safeDelete("API resource", physicalId, () -> apiGatewayService.deleteResource(
                    region, location.restApiId(), location.resourceId()), "NotFoundException");
        } else {
            CfnDeletes.safeDelete("API method", physicalId, () -> apiGatewayService.deleteMethod(
                    region, location.restApiId(), location.resourceId(), location.httpMethod()), "NotFoundException");
        }
    }

    /**
     * The location in a method's physical id, {@code <RestApiId>-<ResourceId>-<HttpMethod>}, for a
     * method provisioned before locations were recorded. Split from the right, which is right unless
     * the HTTP method has a hyphen: a custom API id can contain one, a resource id cannot.
     */
    private static Location parseMethodId(String physicalId) {
        int methodStart = physicalId == null ? -1 : physicalId.lastIndexOf('-');
        int resourceStart = methodStart > 0 ? physicalId.lastIndexOf('-', methodStart - 1) : -1;
        if (resourceStart <= 0) {
            return null;
        }
        return new Location(physicalId.substring(0, resourceStart),
                physicalId.substring(resourceStart + 1, methodStart), physicalId.substring(methodStart + 1));
    }

    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        return resource.getAttributes().containsKey(STAGE_CLEANUP_ATTR) || ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        ObjectNode movedStage = readStageCleanup(resource);
        return movedStage != null ? CfnLifecycleRecords.cleanupPhysicalId(resource, movedStage)
                : ReplacementCleanup.cleanupPhysicalId(resource);
    }

    private void deleteMovedStage(ObjectNode record) {
        String name = JsonNodes.asText(record.path("name"));
        deleteLocation(STAGE, name, new Location(JsonNodes.asText(record.path("restApiId")), name, STAGE_KIND),
                JsonNodes.asText(record.path("region")));
    }

    /** Deletes the old stage a failed or unfinished cleanup still owes, {@code Retain} honoured. */
    private void deletePendingStage(StackResource resource) {
        CfnLifecycleRecords.deletePending(resource, STAGE_CLEANUP_ATTR, readStageCleanup(resource), true,
                this::deleteMovedStage);
    }

    private static ObjectNode readStageCleanup(StackResource resource) {
        return CfnLifecycleRecords.read(resource, STAGE_CLEANUP_ATTR,
                "Invalid API Gateway stage cleanup record", "API Gateway stage cleanup record must be an object");
    }

    /**
     * Deletes the Resource or Method a replacement displaced, once the stack update has committed.
     * {@link ReplacementCleanup} keeps it under {@code UpdateReplacePolicy: Retain}.
     */
    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(AUTHORIZER_SNAPSHOT_ATTR);
        resource.getAttributes().remove(METHOD_SNAPSHOT_ATTR);
        resource.getAttributes().remove(MODEL_SNAPSHOT_ATTR);
        resource.getAttributes().remove(VALIDATOR_SNAPSHOT_ATTR);
        ObjectNode pendingStage = readStageCleanup(resource);
        UpdateCleanupResult movedStage = pendingStage == null ? UpdateCleanupResult.notApplicable()
                : CfnLifecycleRecords.completePending(resource, STAGE_CLEANUP_ATTR, STAGE_SNAPSHOT_ATTR,
                        pendingStage, true, this::deleteMovedStage);
        if (!resource.getAttributes().containsKey(STAGE_CLEANUP_ATTR)) {
            resource.getAttributes().remove(STAGE_SNAPSHOT_ATTR);
        }
        UpdateCleanupResult displaced = ReplacementCleanup.complete(resource,
                (type, physicalId, region) -> deleteEntity(resource, physicalId, region));
        return movedStage.applicable() && (!displaced.applicable() || displaced.complete()) ? movedStage : displaced;
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(CfnRollback.REST_API_UPDATE_SNAPSHOT_ATTR);
        resource.getAttributes().remove(AUTHORIZER_SNAPSHOT_ATTR);
        resource.getAttributes().remove(METHOD_SNAPSHOT_ATTR);
        resource.getAttributes().remove(MODEL_SNAPSHOT_ATTR);
        resource.getAttributes().remove(VALIDATOR_SNAPSHOT_ATTR);
        resource.getAttributes().remove(STAGE_SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
    }

    /**
     * Keeps the snapshot of a kept API whose own undo did not complete. The engine restores the
     * previous resource and reports the rollback failure once; with the snapshot, a
     * ContinueUpdateRollback tries the restore again, or fails again when the update's document had
     * replaced the definition, instead of finding nothing to undo.
     */
    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        if (REST_API.equals(previous.getResourceType())) {
            CfnRollback.carryFailedUndoSnapshot(previous, attempted, CfnRollback.REST_API_UPDATE_SNAPSHOT_ATTR);
        } else if (METHOD.equals(previous.getResourceType())) {
            CfnRollback.carryFailedUndoSnapshot(previous, attempted, METHOD_SNAPSHOT_ATTR);
        }
    }

    /**
     * Puts a replaced RestApi, Resource, Method, Authorizer or Stage back when a later resource fails the
     * update, a RestApi patched in place back to its snapshot, and an Authorizer patched in place, or
     * created because the prior was gone, back through its own snapshot, and the same for a Stage.
     * An in-place Method update restores the complete method it replaced. Without a replacement, a
     * Resource update changed nothing, since all its properties are createOnly.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        JsonNode methodSnapshot = METHOD.equals(resource.getResourceType())
                ? CfnRollback.updateSnapshot(resource, METHOD_SNAPSHOT_ATTR) : null;
        if (methodSnapshot != null) {
            return rollbackMethodUpdate(resource, methodSnapshot);
        }
        JsonNode authorizerSnapshot = AUTHORIZER.equals(resource.getResourceType())
                ? CfnRollback.updateSnapshot(resource, AUTHORIZER_SNAPSHOT_ATTR) : null;
        if (authorizerSnapshot != null) {
            return rollbackAuthorizerUpdate(resource, authorizerSnapshot);
        }
        JsonNode stageSnapshot = STAGE.equals(resource.getResourceType())
                ? CfnRollback.updateSnapshot(resource, STAGE_SNAPSHOT_ATTR) : null;
        if (stageSnapshot != null) {
            return rollbackStageUpdate(resource, stageSnapshot);
        }
        JsonNode modelSnapshot = MODEL.equals(resource.getResourceType())
                ? CfnRollback.updateSnapshot(resource, MODEL_SNAPSHOT_ATTR) : null;
        if (modelSnapshot != null) {
            if (CfnRollback.undoCreatedByUpdate(resource, modelSnapshot, MODEL_SNAPSHOT_ATTR, null,
                    (createdName, region) -> deleteEntity(resource, createdName, region))) {
                return true;
            }
            apiGatewayService.restoreModel(JsonNodes.asText(modelSnapshot.path("region")),
                    JsonNodes.asText(modelSnapshot.path("apiId")), JsonNodes.asText(modelSnapshot.path("name")),
                    CfnRollback.snapshotText(modelSnapshot, "description"),
                    CfnRollback.snapshotText(modelSnapshot, "schema"));
            resource.getAttributes().remove(MODEL_SNAPSHOT_ATTR);
            return true;
        }
        JsonNode validatorSnapshot = REQUEST_VALIDATOR.equals(resource.getResourceType())
                ? CfnRollback.updateSnapshot(resource, VALIDATOR_SNAPSHOT_ATTR) : null;
        if (validatorSnapshot != null) {
            if (CfnRollback.undoCreatedByUpdate(resource, validatorSnapshot, VALIDATOR_SNAPSHOT_ATTR,
                    "RequestValidatorId", (createdId, region) -> deleteEntity(resource, createdId, region))) {
                return true;
            }
            apiGatewayService.updateRequestValidator(JsonNodes.asText(validatorSnapshot.path("region")),
                    JsonNodes.asText(validatorSnapshot.path("apiId")), JsonNodes.asText(validatorSnapshot.path("validatorId")),
                    List.of(replacePatchOp("/validateRequestBody",
                                    String.valueOf(JsonNodes.asBoolean(validatorSnapshot.path("validateRequestBody"), false))),
                            replacePatchOp("/validateRequestParameters",
                                    String.valueOf(JsonNodes.asBoolean(validatorSnapshot.path("validateRequestParameters"), false)))));
            resource.getAttributes().remove(VALIDATOR_SNAPSHOT_ATTR);
            return true;
        }
        if (ReplacementCleanup.rollback(resource,
                (type, physicalId, region) -> deleteEntity(resource, physicalId, region))) {
            return true;
        }
        if (REST_API.equals(resource.getResourceType())) {
            return rollbackRestApiUpdate(resource);
        }
        return RESOURCE.equals(resource.getResourceType());
    }

    private boolean rollbackMethodUpdate(StackResource resource, JsonNode snapshot) {
        String region = JsonNodes.asText(snapshot.path("region"));
        String apiId = JsonNodes.asText(snapshot.path("apiId"));
        String resourceId = JsonNodes.asText(snapshot.path("resourceId"));
        String httpMethod = JsonNodes.asText(snapshot.path("httpMethod"));
        if (snapshot.path("created").asBoolean(false)) {
            // A write that failed because the method's resource is gone created nothing to remove.
            CfnDeletes.safeDelete("API method", resource.getPhysicalId(),
                    () -> apiGatewayService.deleteMethod(region, apiId, resourceId, httpMethod), "NotFoundException");
            resource.getAttributes().remove(METHOD_SNAPSHOT_ATTR);
            return true;
        }
        try {
            MethodConfig prior = objectMapper.treeToValue(snapshot.path("method"), MethodConfig.class);
            apiGatewayService.restoreMethod(region, apiId, resourceId, httpMethod, prior);
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not read the API Gateway method update snapshot for "
                    + resource.getLogicalId(), e);
        }
        resource.getAttributes().remove(METHOD_SNAPSHOT_ATTR);
        return true;
    }

    /**
     * Patches the API back from the snapshot taken before its in-place update. An update whose
     * OpenAPI document was applied replaced the API's resources, methods and models, which the
     * snapshot does not hold, so its rollback is not implemented. With no snapshot, nothing changed.
     */
    private boolean rollbackRestApiUpdate(StackResource resource) {
        if (!resource.getAttributes().containsKey(CfnRollback.REST_API_UPDATE_SNAPSHOT_ATTR)) {
            return true;
        }
        JsonNode snapshot = readSnapshot(resource);
        restore(resource.getPhysicalId(), snapshot);
        // The settings and the policy are back; the definition an OpenAPI document replaced has no copy.
        if (JsonNodes.asBoolean(snapshot.path("body"), false)) {
            return false;
        }
        // Spent only once the restore succeeded, so a restore that throws can be tried again.
        resource.getAttributes().remove(CfnRollback.REST_API_UPDATE_SNAPSHOT_ATTR);
        return true;
    }

    /**
     * A resource of a REST API, or with an HTTP method, one of that resource's methods. An
     * authorizer is the API and the authorizer id, with the kind in place of the method.
     */
    private record Location(String restApiId, String resourceId, String httpMethod) {

        /** An authorizer, recorded with {@link #AUTHORIZER_KIND} where a method would name its verb. */
        boolean authorizer() {
            return AUTHORIZER_KIND.equals(httpMethod);
        }

        /** A model, recorded with {@link #MODEL_KIND} and its name as the resource id. */
        boolean model() {
            return MODEL_KIND.equals(httpMethod);
        }

        /** A request validator, recorded with {@link #REQUEST_VALIDATOR_KIND}. */
        boolean requestValidator() {
            return REQUEST_VALIDATOR_KIND.equals(httpMethod);
        }

        /** A stage, recorded with {@link #STAGE_KIND} and its name as the resource id. */
        boolean stage() {
            return STAGE_KIND.equals(httpMethod);
        }
    }

    private Map<String, Location> locations(StackResource r) {
        Map<String, Location> locations = new HashMap<>();
        String recorded = r.getAttributes().get(LOCATIONS_ATTR);
        if (recorded == null) {
            return locations;
        }
        try {
            objectMapper.readTree(recorded).properties().iterator().forEachRemaining(entry -> locations.put(entry.getKey(),
                    new Location(JsonNodes.asText(entry.getValue().path(0)), JsonNodes.asText(entry.getValue().path(1)),
                            JsonNodes.asText(entry.getValue().path(2), null))));
        } catch (JacksonException e) {
            LOG.warnv("Unreadable API Gateway locations on {0}, ignoring them: {1}", r.getLogicalId(), e.getMessage());
        }
        return locations;
    }

    /**
     * Records where the entity {@code r} now names lives, keeping the entry of the one this update
     * replaced until the next provision.
     */
    private void recordLocation(StackResource r, ProvisionContext ctx, Location location) {
        ObjectNode recorded = objectMapper.createObjectNode();
        Location prior = ctx.isUpdate() ? locations(r).get(ctx.priorPhysicalId()) : null;
        if (prior != null && !ctx.priorPhysicalId().equals(r.getPhysicalId())) {
            recorded.set(ctx.priorPhysicalId(), locationNode(prior));
        }
        recorded.set(r.getPhysicalId(), locationNode(location));
        r.getAttributes().put(LOCATIONS_ATTR, recorded.toString());
    }

    private ArrayNode locationNode(Location location) {
        ArrayNode node = objectMapper.createArrayNode().add(location.restApiId()).add(location.resourceId());
        return location.httpMethod() == null ? node : node.add(location.httpMethod());
    }

    private void provisionRestApi(StackResource r, JsonNode props, ProvisionContext ctx) {
        // A snapshot describes the update in flight; one an earlier update left behind is stale.
        r.getAttributes().remove(CfnRollback.REST_API_UPDATE_SNAPSHOT_ATTR);
        Map<String, String> attributesBefore = new HashMap<>(r.getAttributes());
        String region = ctx.region();
        CloudFormationTemplateEngine engine = ctx.engine();
        // No RestApi property requires replacement, so an update keeps the API, and with it the id
        // and the invoke URL. An API removed out of band is created again.
        RestApi existing = ctx.isUpdate()
                ? CfnLookups.findOrNull("REST API", ctx.priorPhysicalId(),
                        () -> apiGatewayService.getRestApi(region, ctx.priorPhysicalId()), "NotFoundException")
                : null;
        String name = ctx.resolveOptional(props, "Name");
        if (name == null || name.isBlank()) {
            name = existing != null
                    ? existing.getName()
                    : ctx.generatePhysicalName(r.getLogicalId(), 255, false);
        }
        String description = ctx.resolveOptional(props, "Description");
        JsonNode endpoint = props != null ? props.get("EndpointConfiguration") : null;
        List<String> endpointTypes = endpoint != null ? ctx.resolveStringList(endpoint, "Types") : List.of();
        // CreateRestApi rejects more than one type. An update rejects them too, before anything changes.
        if (endpointTypes.size() > 1) {
            throw new AwsException("BadRequestException",
                    "Endpoint configuration types must contain exactly one value.", 400);
        }
        // A declared Body or BodyS3Location is the whole OpenAPI document. Measured on real AWS
        // it becomes the RestApi's Body with no synthesized Resource or Method, so putRestApi plus
        // applyOpenApiSpec is the only place that turns it into resources and methods. Resolved
        // before anything changes, so a document that cannot be read leaves the API as it was.
        JsonNode openApiDocument = OpenApiDocuments.resolve(props, engine, s3Service, objectMapper);
        // The declared resource policy, which takes the place of one the document carries. An update that
        // drops the Policy of the previous template clears it; one set outside the stack stays.
        String policy = props == null ? null : engine.resolveJsonAttributeStrict(props.path("Policy"));
        boolean dropsPolicy = existing != null && policy == null && ctx.previouslyDeclared("Policy");
        Settings declared = declaredSettings(props, ctx);
        // The declared Name and Description; null clears an undeclared Description.
        List<Map<String, String>> nameAndDescription = List.of(
                replacePatchOp("/name", name), replacePatchOp("/description", description));

        RestApi api;
        if (existing != null) {
            snapshotBeforeUpdate(r, existing, region);
            List<Map<String, String>> operations = new ArrayList<>(nameAndDescription);
            if (endpoint != null) {
                operations.addAll(endpointPatchOps(existing.getEndpointConfiguration(),
                        endpointTypes.isEmpty() ? null : endpointTypes.getFirst(),
                        ctx.resolveStringList(endpoint, "VpcEndpointIds")));
            }
            operations.addAll(settingPatchOps(existing, withDefaultsForDropped(declared, ctx)));
            api = apiGatewayService.updateRestApi(region, existing.getId(), operations);
        } else {
            Map<String, Object> req = new HashMap<>();
            req.put("name", name);
            req.put("description", description);
            if (endpoint != null) {
                Map<String, Object> epReq = new HashMap<>();
                epReq.put("types", endpointTypes);
                epReq.put("vpcEndpointIds", ctx.resolveStringList(endpoint, "VpcEndpointIds"));
                req.put("endpointConfiguration", epReq);
            }
            req.put("binaryMediaTypes", declared.binaryMediaTypes());
            req.put("apiKeySource", declared.apiKeySource());
            req.put("minimumCompressionSize", declared.minimumCompressionSize());
            if (declared.disabled() != null) {
                req.put("disableExecuteApiEndpoint", declared.disabled());
            }
            api = apiGatewayService.createRestApi(region, req);
        }
        r.setPhysicalId(api.getId());
        boolean created = existing == null;
        // A step that fails once the API exists undoes this provision. An API it created is deleted
        // again; if that delete fails too, a create leaves the API marked as created by the stack, and
        // an update lists it for the stack's next cleanup. A kept API gets back what the update
        // patched (putRestApi leaves the API as it was when it rejects the document); when its
        // document was already applied, the definition cannot be put back, which is reported as a
        // rollback failure.
        CfnRollback.guarded(r, ctx, created,
                () -> delete(REST_API, api.getId(), region),
                () -> {
                    JsonNode snapshot = readSnapshot(r);
                    restore(api.getId(), snapshot);
                    if (JsonNodes.asBoolean(snapshot.path("body"), false)) {
                        throw new IllegalStateException("its OpenAPI document was already applied, and the"
                                + " update keeps no copy of the definition it replaced");
                    }
                },
                () -> {
                    r.getAttributes().put("RestApiId", api.getId());
                    // Not the first of getResources, which is the root only on a freshly created API.
                    r.getAttributes().put("RootResourceId",
                            apiGatewayService.findRootResourceId(region, api.getId()).orElseThrow());
                    if (dropsPolicy) {
                        // Before the document, so a policy the document carries is the one that stays.
                        apiGatewayService.updateRestApi(region, api.getId(), List.of(replacePatchOp("/policy", "")));
                        markPolicyApplied(r);
                    }
                    if (openApiDocument != null) {
                        apiGatewayService.putRestApi(region, api.getId(), "overwrite", openApiDocument.toString());
                        markDocumentApplied(r);
                        // putRestApi overwrites Name and Description from the document's info, so the
                        // declared ones are applied again. Its API key source and compression size take
                        // precedence over the declared ones, while its binary types join them.
                        List<Map<String, String>> afterDocument = new ArrayList<>(nameAndDescription);
                        if (declared.binaryMediaTypes() != null) {
                            afterDocument.addAll(binaryMediaTypeOps("add", declared.binaryMediaTypes(),
                                    apiGatewayService.getRestApi(region, api.getId()).getBinaryMediaTypes()));
                        }
                        apiGatewayService.updateRestApi(region, api.getId(), afterDocument);
                    }
                    if (policy != null) {
                        apiGatewayService.updateRestApi(region, api.getId(),
                                List.of(replacePatchOp("/policy", policy)));
                        markPolicyApplied(r);
                    }
                });
        // An API created in place of one removed out of band is a replacement: a rollback deletes it.
        ReplacementCleanup.record(r, ctx, attributesBefore);
    }

    /**
     * The patch operations that take the endpoint configuration {@code current} to {@code type} and
     * {@code vpcEndpointIds}: the type through the path that names the one the API has now, as
     * UpdateRestApi requires, then each VPC endpoint to associate or disassociate. A null
     * {@code type} keeps the current one.
     */
    private List<Map<String, String>> endpointPatchOps(EndpointConfiguration current, String type,
                                                       List<String> vpcEndpointIds) {
        String currentType = endpointType(current);
        List<String> currentIds = current == null ? List.of() : current.getVpcEndpointIds();
        List<Map<String, String>> operations = new ArrayList<>();
        if (type != null && !type.equalsIgnoreCase(currentType)) {
            operations.add(replacePatchOp("/endpointConfiguration/types/" + currentType, type));
        }
        for (String id : vpcEndpointIds) {
            if (!currentIds.contains(id)) {
                operations.add(Map.of("op", "add", "path", VPC_ENDPOINT_IDS_PATH, "value", id));
            }
        }
        for (String id : currentIds) {
            if (!vpcEndpointIds.contains(id)) {
                operations.add(Map.of("op", "remove", "path", VPC_ENDPOINT_IDS_PATH, "value", id));
            }
        }
        return operations;
    }

    /**
     * The binary media types, API key source and minimum compression size to give an API. A null
     * member leaves the API's own; a blank compression size turns compression off.
     */
    private record Settings(List<String> binaryMediaTypes, String apiKeySource, String minimumCompressionSize,
                            Boolean disabled) {

        static Settings of(RestApi api) {
            Integer size = api.getMinimumCompressionSize();
            return new Settings(api.getBinaryMediaTypes(), api.getApiKeySource(), size == null ? "" : size.toString(),
                    api.isDisableExecuteApiEndpoint());
        }
    }

    private static Settings declaredSettings(JsonNode props, ProvisionContext ctx) {
        Integer size = ctx.resolveOptionalInt(props, "MinimumCompressionSize");
        return new Settings(
                props != null && props.hasNonNull("BinaryMediaTypes")
                        ? ctx.resolveStringList(props, "BinaryMediaTypes").stream().distinct().toList() : null,
                ctx.resolveOptionalWritten(props, "ApiKeySourceType"),
                size == null ? null : size.toString(), ctx.resolveOptionalBoolean(props, "DisableExecuteApiEndpoint"));
    }

    /**
     * {@code declared}, with AWS's default for each setting the previous template declared and this one
     * drops. A setting neither declares stays null, so a value set outside the stack is kept.
     */
    private static Settings withDefaultsForDropped(Settings declared, ProvisionContext ctx) {
        Settings defaults = Settings.of(new RestApi());
        return new Settings(
                declared.binaryMediaTypes() == null && ctx.previouslyDeclared("BinaryMediaTypes")
                        ? defaults.binaryMediaTypes() : declared.binaryMediaTypes(),
                declared.apiKeySource() == null && ctx.previouslyDeclared("ApiKeySourceType")
                        ? defaults.apiKeySource() : declared.apiKeySource(),
                declared.minimumCompressionSize() == null && ctx.previouslyDeclared("MinimumCompressionSize")
                        ? defaults.minimumCompressionSize() : declared.minimumCompressionSize(),
                declared.disabled() == null && ctx.previouslyDeclared("DisableExecuteApiEndpoint")
                        ? defaults.disabled() : declared.disabled());
    }

    /** The patch operations that take {@code api} to {@code desired}, none for what it already has. */
    private List<Map<String, String>> settingPatchOps(RestApi api, Settings desired) {
        Settings current = Settings.of(api);
        List<Map<String, String>> operations = new ArrayList<>();
        if (desired.binaryMediaTypes() != null) {
            operations.addAll(binaryMediaTypeOps("remove", current.binaryMediaTypes(), desired.binaryMediaTypes()));
            operations.addAll(binaryMediaTypeOps("add", desired.binaryMediaTypes(), current.binaryMediaTypes()));
        }
        if (desired.apiKeySource() != null && !desired.apiKeySource().equals(current.apiKeySource())) {
            operations.add(replacePatchOp("/apiKeySource", desired.apiKeySource()));
        }
        if (desired.disabled() != null && !desired.disabled().equals(current.disabled())) {
            operations.add(replacePatchOp("/disableExecuteApiEndpoint", desired.disabled().toString()));
        }
        if (desired.minimumCompressionSize() != null
                && !desired.minimumCompressionSize().equals(current.minimumCompressionSize())) {
            operations.add(replacePatchOp("/minimumCompressionSize", desired.minimumCompressionSize()));
        }
        return operations;
    }

    /** One {@code operation} per type of {@code types} that is not in {@code except}, named in its path. */
    private static List<Map<String, String>> binaryMediaTypeOps(String operation, List<String> types,
                                                                List<String> except) {
        return types.stream().filter(type -> !except.contains(type))
                .map(type -> Map.of("op", operation, "path",
                        "/binaryMediaTypes/" + ApiGatewayService.escapeJsonPointer(type)))
                .toList();
    }

    /** The API's endpoint type; one stored without an endpoint configuration is REGIONAL. */
    private static String endpointType(EndpointConfiguration endpoint) {
        return endpoint == null || endpoint.getTypes().isEmpty()
                ? EndpointType.REGIONAL.name()
                : endpoint.getTypes().getFirst().name();
    }

    /**
     * Keeps what an in-place update is about to patch, the name, description, endpoint
     * configuration, {@link Settings} and resource policy the API has now, so {@link #rollbackUpdate}
     * can put them back. Its {@code body} flag starts false and is set by {@link #markDocumentApplied} once the
     * update's OpenAPI document has replaced the API's definition; its {@code policyApplied} flag is
     * set by {@link #markPolicyApplied} once the update has written its declared policy.
     */
    private void snapshotBeforeUpdate(StackResource r, RestApi existing, String region) {
        ObjectNode snapshot = objectMapper.createObjectNode();
        snapshot.put("region", region);
        snapshot.put("name", existing.getName());
        snapshot.put("description", existing.getDescription());
        snapshot.put("endpointType", endpointType(existing.getEndpointConfiguration()));
        ArrayNode vpcEndpointIds = snapshot.putArray("vpcEndpointIds");
        if (existing.getEndpointConfiguration() != null) {
            existing.getEndpointConfiguration().getVpcEndpointIds().forEach(vpcEndpointIds::add);
        }
        Settings settings = Settings.of(existing);
        ArrayNode binaryMediaTypes = snapshot.putArray("binaryMediaTypes");
        settings.binaryMediaTypes().forEach(binaryMediaTypes::add);
        snapshot.put("apiKeySource", settings.apiKeySource());
        snapshot.put("minimumCompressionSize", settings.minimumCompressionSize());
        snapshot.put("disableExecuteApiEndpoint", settings.disabled());
        snapshot.put("policy", existing.getPolicy());
        snapshot.put("policyApplied", false);
        snapshot.put("body", false);
        r.getAttributes().put(CfnRollback.REST_API_UPDATE_SNAPSHOT_ATTR, snapshot.toString());
    }

    /**
     * Records on an in-place update's snapshot that the update wrote its declared resource policy,
     * or cleared the one the previous template declared.
     */
    private void markPolicyApplied(StackResource r) {
        markSnapshot(r, "policyApplied");
    }

    /**
     * Records on an in-place update's snapshot that putRestApi accepted its OpenAPI document, which
     * replaced the API's resources, methods and models: the snapshot cannot put those back.
     */
    private void markDocumentApplied(StackResource r) {
        markSnapshot(r, "body");
    }

    /** Sets {@code flag} on an in-place update's snapshot. An API this provision created has none. */
    private void markSnapshot(StackResource r, String flag) {
        if (!r.getAttributes().containsKey(CfnRollback.REST_API_UPDATE_SNAPSHOT_ATTR)) {
            return;
        }
        ObjectNode snapshot = (ObjectNode) readSnapshot(r);
        snapshot.put(flag, true);
        r.getAttributes().put(CfnRollback.REST_API_UPDATE_SNAPSHOT_ATTR, snapshot.toString());
    }

    private JsonNode readSnapshot(StackResource r) {
        try {
            return objectMapper.readTree(r.getAttributes().get(CfnRollback.REST_API_UPDATE_SNAPSHOT_ATTR));
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not read the REST API update snapshot for "
                    + r.getLogicalId(), e);
        }
    }

    /**
     * Patches the API back to the name, description, endpoint configuration and settings {@code snapshot}
     * holds (one taken before the settings were kept has none), and to its resource policy when the
     * update or its OpenAPI document may have changed it (an empty value clears it).
     */
    private void restore(String apiId, JsonNode snapshot) {
        String region = JsonNodes.asText(snapshot.path("region"));
        List<String> vpcEndpointIds = new ArrayList<>();
        snapshot.path("vpcEndpointIds").forEach(id -> vpcEndpointIds.add(JsonNodes.asText(id)));
        List<Map<String, String>> operations = new ArrayList<>(List.of(
                replacePatchOp("/name", JsonNodes.asText(snapshot.path("name"), null)),
                replacePatchOp("/description", JsonNodes.asText(snapshot.path("description"), null))));
        RestApi current = apiGatewayService.getRestApi(region, apiId);
        operations.addAll(endpointPatchOps(current.getEndpointConfiguration(),
                JsonNodes.asText(snapshot.path("endpointType")), vpcEndpointIds));
        if (snapshot.has("binaryMediaTypes")) {
            List<String> binaryMediaTypes = new ArrayList<>();
            snapshot.path("binaryMediaTypes").forEach(type -> binaryMediaTypes.add(JsonNodes.asText(type)));
            operations.addAll(settingPatchOps(current, new Settings(binaryMediaTypes,
                    JsonNodes.asText(snapshot.path("apiKeySource")),
                    JsonNodes.asText(snapshot.path("minimumCompressionSize")),
                    JsonNodes.asBoolean(snapshot.path("disableExecuteApiEndpoint"), false))));
        }
        if (JsonNodes.asBoolean(snapshot.path("policyApplied"), false)
                || JsonNodes.asBoolean(snapshot.path("body"), false)) {
            JsonNode before = snapshot.path("policy");
            operations.add(replacePatchOp("/policy", before.isString() ? JsonNodes.asText(before) : ""));
        }
        apiGatewayService.updateRestApi(region, apiId, operations);
    }

    /**
     * A {@code replace} patch operation for {@link ApiGatewayService#updateRestApi}, allowing a
     * {@code null} value ({@code Map.of} rejects one) so an undeclared property can still be
     * cleared rather than left at whatever {@code putRestApi} last wrote to it.
     */
    private Map<String, String> replacePatchOp(String path, String value) {
        Map<String, String> op = new HashMap<>();
        op.put("op", "replace");
        op.put("path", path);
        op.put("value", value);
        return op;
    }

    private void provisionResource(StackResource r, JsonNode props, ProvisionContext ctx) {
        Map<String, String> attributesBefore = new HashMap<>(r.getAttributes());
        String region = ctx.region();
        String apiId = ctx.resolveOptional(props, "RestApiId");
        String parentId = ctx.resolveOptional(props, "ParentId");
        String pathPart = ctx.resolveOptional(props, "PathPart");

        // RestApiId, ParentId and PathPart are all createOnly, so an update that keeps them keeps
        // the resource. Creating it again collides with itself under the same parent.
        ApiGatewayResource res = ctx.isUpdate()
                ? CfnLookups.findOrNull("API resource", ctx.priorPhysicalId(),
                        () -> apiGatewayService.getResource(region, apiId, ctx.priorPhysicalId()), "NotFoundException")
                : null;
        if (res == null || !Objects.equals(res.getParentId(), parentId)
                || !Objects.equals(res.getPathPart(), pathPart)) {
            Map<String, Object> req = new HashMap<>();
            req.put("pathPart", pathPart);
            res = apiGatewayService.createResource(region, apiId, parentId, req);
        }
        r.setPhysicalId(res.getId());
        r.getAttributes().put("ResourceId", res.getId());
        recordLocation(r, ctx, new Location(apiId, res.getId(), null));
        // A replaced resource is deleted, with its methods, once the stack update commits.
        ReplacementCleanup.record(r, ctx, attributesBefore);
    }

    /**
     * An update refuses a stage name {@code lookup} finds on the API it moves to: a REST API's CreateStage here
     * overwrites that stage, and a rollback or a stack delete would delete one the stack did not create.
     */
    static void requireStageNameFree(String description, String stageName, Supplier<?> lookup) {
        if (stageName != null && CfnLookups.findOrNull(description, stageName, lookup, "NotFoundException") != null) {
            throw new AwsException("ConflictException", "Stage already exists", 409);
        }
    }

    /**
     * RestApiId is the one create-only property: a change to it replaces the authorizer, and any
     * other change patches the authorizer in place, which keeps its id for the methods that name it.
     */
    private void provisionAuthorizer(StackResource r, JsonNode props, ProvisionContext ctx) {
        // A snapshot describes the update in flight; one an earlier update left behind is stale.
        r.getAttributes().remove(AUTHORIZER_SNAPSHOT_ATTR);
        if (ctx.isUpdate()) {
            ReplacementCleanup.endRollbackRetry(r);
        }
        Map<String, String> attributesBefore = new HashMap<>(r.getAttributes());
        String region = ctx.region();
        String apiId = ctx.resolveOptional(props, "RestApiId");
        PropertyChanges changes = ctx.isUpdate() ? ctx.changes(AUTHORIZER, props) : null;
        boolean replaces = changes != null && changes.requiresReplacement();
        Authorizer live = ctx.isUpdate() && !replaces
                ? CfnLookups.findOrNull("API authorizer", ctx.priorPhysicalId(),
                        () -> apiGatewayService.getAuthorizer(region, apiId, ctx.priorPhysicalId()),
                        "NotFoundException")
                : null;
        if (live != null) {
            updateAuthorizerInPlace(r, props, ctx, apiId, live);
            return;
        }
        Map<String, Object> req = new HashMap<>();
        req.put("name", ctx.resolveOptional(props, "Name"));
        req.put("type", ctx.resolveOptional(props, "Type"));
        req.put("authorizerUri", ctx.resolveOptional(props, "AuthorizerUri"));
        req.put("identitySource", ctx.resolveOptional(props, "IdentitySource"));
        String ttl = ctx.resolveOptional(props, "AuthorizerResultTtlInSeconds");
        if (ttl != null) {
            req.put("authorizerResultTtlInSeconds", ttl);
        }
        if (props != null && props.has("ProviderARNs")) {
            req.put("providerARNs", ctx.resolveStringList(props, "ProviderARNs"));
        }
        Authorizer authorizer = apiGatewayService.createAuthorizer(region, apiId, req);
        r.setPhysicalId(authorizer.getId());
        r.getAttributes().put("AuthorizerId", authorizer.getId());
        recordLocation(r, ctx, new Location(apiId, authorizer.getId(), AUTHORIZER_KIND));
        if (ctx.isUpdate() && !replaces) {
            // The authorizer the update started from is gone, so this one is the update's to undo.
            CfnRollback.recordCreatedByUpdate(r, ctx, AUTHORIZER_SNAPSHOT_ATTR);
        }
        if (ctx.isUpdate()) {
            // The authorizer the prior physical id named is deleted once the update commits, and the
            // new one is removed if the update rolls back.
            ReplacementCleanup.record(r, ctx, attributesBefore, replaces);
        }
    }

    /**
     * Patches the authorizer to the template. A declared property is set; a dropped one goes back to
     * its create default (the TTL, 300) or is cleared (identity source, Cognito pools), except the URI,
     * which the patch cannot remove and which is kept; one the
     * template never declared keeps what the authorizer has.
     */
    private void updateAuthorizerInPlace(StackResource r, JsonNode props, ProvisionContext ctx, String apiId,
                                         Authorizer live) {
        ObjectNode snapshot = objectMapper.createObjectNode();
        snapshot.put("region", ctx.region());
        snapshot.put("apiId", apiId);
        snapshot.put("authorizerId", live.getId());
        snapshot.put("name", live.getName());
        snapshot.put("type", live.getType());
        snapshot.put("authorizerUri", live.getAuthorizerUri());
        snapshot.put("identitySource", live.getIdentitySource());
        snapshot.put("authorizerResultTtlInSeconds", live.getAuthorizerResultTtlInSeconds());
        ArrayNode providers = snapshot.putArray("providerARNs");
        providerArns(live).forEach(providers::add);
        r.getAttributes().put(AUTHORIZER_SNAPSHOT_ATTR, snapshot.toString());

        Set<String> dropped = ctx.changes(AUTHORIZER, props).dropped();
        String name = ctx.resolveOptional(props, "Name");
        String type = ctx.resolveOptional(props, "Type");
        String uri = ctx.resolveOptional(props, "AuthorizerUri");
        String identity = ctx.resolveOptional(props, "IdentitySource");
        String ttl = ctx.resolveOptional(props, "AuthorizerResultTtlInSeconds");
        List<String> arns = props != null && props.has("ProviderARNs")
                ? ctx.resolveStringList(props, "ProviderARNs") : null;
        applyAuthorizer(ctx.region(), apiId, live,
                name != null ? name : live.getName(),
                type != null ? type : live.getType(),
                orLive(uri, live.getAuthorizerUri()),
                identity != null || !dropped.contains("IdentitySource")
                        ? orLive(identity, live.getIdentitySource()) : null,
                ttl != null ? ttl : dropped.contains("AuthorizerResultTtlInSeconds") ? "300"
                        : live.getAuthorizerResultTtlInSeconds(),
                arns != null ? arns : dropped.contains("ProviderARNs") ? List.of() : providerArns(live));
        r.setPhysicalId(live.getId());
        r.getAttributes().put("AuthorizerId", live.getId());
        recordLocation(r, ctx, new Location(apiId, live.getId(), AUTHORIZER_KIND));
    }

    private static String orLive(String declared, String live) {
        return declared != null ? declared : live;
    }

    private static List<String> providerArns(Authorizer authorizer) {
        return authorizer.getProviderARNs() == null ? List.of() : authorizer.getProviderARNs();
    }

    /**
     * One UpdateAuthorizer patch that takes {@code live} to the values given; a null identity
     * source clears it. Nothing is sent when the authorizer already has them.
     */
    private void applyAuthorizer(String region, String apiId, Authorizer live, String name, String type,
                                 String uri, String identitySource, String ttl, List<String> providerArns) {
        List<Map<String, String>> ops = new ArrayList<>();
        addIfChanged(ops, "/name", live.getName(), name);
        addIfChanged(ops, "/type", live.getType(), type);
        if (uri != null) {
            // The patch has no remove for the URI: a drop keeps it, and a rollback writes it back whole.
            addIfChanged(ops, "/authorizerUri", live.getAuthorizerUri(), uri);
        }
        addIfChanged(ops, "/identitySource", live.getIdentitySource(), identitySource);
        addIfChanged(ops, "/authorizerResultTtlInSeconds", live.getAuthorizerResultTtlInSeconds(), ttl);
        for (String arn : providerArns) {
            if (!providerArns(live).contains(arn)) {
                ops.add(Map.of("op", "add", "path", "/providerARNs", "value", arn));
            }
        }
        for (String arn : providerArns(live)) {
            if (!providerArns.contains(arn)) {
                ops.add(Map.of("op", "remove", "path", "/providerARNs", "value", arn));
            }
        }
        if (!ops.isEmpty()) {
            apiGatewayService.updateAuthorizer(region, apiId, live.getId(), ops);
        }
    }

    private void addIfChanged(List<Map<String, String>> ops, String path, String current, String desired) {
        if (Objects.equals(current, desired)) {
            return;
        }
        ops.add(desired == null ? Map.of("op", "remove", "path", path) : replacePatchOp(path, desired));
    }

    /**
     * Puts an authorizer the update patched back as it was, or deletes the one the update created
     * because the prior was gone. Spent only once it succeeded, so a failure can be retried.
     */
    private boolean rollbackAuthorizerUpdate(StackResource resource, JsonNode snapshot) {
        if (CfnRollback.undoCreatedByUpdate(resource, snapshot, AUTHORIZER_SNAPSHOT_ATTR, "AuthorizerId",
                (createdId, region) -> deleteEntity(resource, createdId, region))) {
            return true;
        }
        String region = JsonNodes.asText(snapshot.path("region"));
        String apiId = JsonNodes.asText(snapshot.path("apiId"));
        List<String> arns = new ArrayList<>();
        snapshot.path("providerARNs").forEach(arn -> arns.add(JsonNodes.asText(arn)));
        Authorizer prior = new Authorizer();
        prior.setId(JsonNodes.asText(snapshot.path("authorizerId")));
        prior.setName(CfnRollback.snapshotText(snapshot, "name"));
        prior.setType(CfnRollback.snapshotText(snapshot, "type"));
        prior.setAuthorizerUri(CfnRollback.snapshotText(snapshot, "authorizerUri"));
        prior.setIdentitySource(CfnRollback.snapshotText(snapshot, "identitySource"));
        prior.setAuthorizerResultTtlInSeconds(CfnRollback.snapshotText(snapshot, "authorizerResultTtlInSeconds"));
        prior.setProviderARNs(arns);
        apiGatewayService.restoreAuthorizer(region, apiId, prior);
        resource.getAttributes().remove(AUTHORIZER_SNAPSHOT_ATTR);
        return true;
    }

    /**
     * The name is the physical id and what a method's {@code RequestModels} names. {@code Description}
     * and {@code Schema} update in place, keeping the model; {@code RestApiId}, {@code Name} and
     * {@code ContentType} are create-only, so a change to one makes a new model and the old one is
     * deleted once the update commits. A model left without a name is given an alphanumeric one, as
     * the API requires, and keeps it across an update that does not replace it. As on AWS, a model
     * with a name of its own cannot be replaced without a new name. An in-place update keeps a snapshot
     * of the description and schema, which a failed stack update puts back.
     */
    private void provisionModel(StackResource r, JsonNode props, ProvisionContext ctx) {
        // A snapshot describes the update in flight; one an earlier update left behind is stale.
        r.getAttributes().remove(MODEL_SNAPSHOT_ATTR);
        Map<String, String> attributesBefore = new HashMap<>(r.getAttributes());
        String region = ctx.region();
        String apiId = ctx.resolveOptional(props, "RestApiId");
        String declared = ctx.resolveOptional(props, "Name");
        if (declared != null) {
            ApiGatewayService.requireModelName(declared);
        }
        ProvisionContext.NamedChange named = ctx.changes(MODEL, props, declared, r.getLogicalId(), 0, false,
                generated -> generated.replaceAll("[^A-Za-z0-9]", ""));
        String name = named.name();
        boolean replaces = named.replaces();
        String description = ctx.resolveOptional(props, "Description");
        JsonNode schemaNode = props != null && props.has("Schema")
                ? ctx.engine().resolveNode(props.get("Schema")) : null;
        String schema = schemaNode == null || schemaNode.isNull() ? null
                : schemaNode.isString() ? JsonNodes.asText(schemaNode) : schemaNode.toString();
        String finalName = name;
        Model live = ctx.isUpdate() && !replaces ? CfnLookups.findOrNull("API model", finalName,
                () -> apiGatewayService.getModel(region, apiId, finalName), "NotFoundException") : null;
        if (live != null) {
            ObjectNode snapshot = objectMapper.createObjectNode();
            snapshot.put("region", region);
            snapshot.put("apiId", apiId);
            snapshot.put("name", name);
            snapshot.put("description", live.getDescription());
            snapshot.put("schema", live.getSchema());
            r.getAttributes().put(MODEL_SNAPSHOT_ATTR, snapshot.toString());
            List<Map<String, String>> ops = new ArrayList<>();
            if (description != null) {
                ops.add(replacePatchOp("/description", description));
            }
            if (schema != null) {
                ops.add(replacePatchOp("/schema", schema));
            }
            apiGatewayService.updateModel(region, apiId, name, ops);
        } else {
            Map<String, Object> req = new HashMap<>();
            req.put("name", name);
            req.put("description", description);
            String contentType = ctx.resolveOptional(props, "ContentType");
            if (contentType != null) {
                req.put("contentType", contentType);
            }
            if (schema != null) {
                req.put("schema", schema);
            }
            apiGatewayService.createModel(region, apiId, req);
        }
        r.setPhysicalId(name);
        if (live == null && ctx.isUpdate() && !replaces) {
            // The model the update started from is gone, so this one is the update's to undo.
            CfnRollback.recordCreatedByUpdate(r, ctx, MODEL_SNAPSHOT_ATTR);
        }
        recordLocation(r, ctx, new Location(apiId, name, MODEL_KIND));
        ReplacementCleanup.record(r, ctx, attributesBefore);
    }

    /**
     * {@code ValidateRequestBody} and {@code ValidateRequestParameters} update in place, keeping the id
     * a method names; {@code RestApiId} and {@code Name} are create-only, so a change to one makes a
     * new validator and the old one is deleted once the update commits. An in-place update keeps a
     * snapshot of the two flags, which a failed stack update puts back.
     */
    private void provisionRequestValidator(StackResource r, JsonNode props, ProvisionContext ctx) {
        r.getAttributes().remove(VALIDATOR_SNAPSHOT_ATTR);
        Map<String, String> attributesBefore = new HashMap<>(r.getAttributes());
        String region = ctx.region();
        String apiId = ctx.resolveOptional(props, "RestApiId");
        boolean body = Boolean.TRUE.equals(ctx.resolveOptionalBoolean(props, "ValidateRequestBody"));
        boolean parameters = Boolean.TRUE.equals(ctx.resolveOptionalBoolean(props, "ValidateRequestParameters"));
        PropertyChanges changes = ctx.isUpdate() ? ctx.changes(REQUEST_VALIDATOR, props) : null;
        boolean replaces = changes != null && changes.requiresReplacement();
        RequestValidator live = ctx.isUpdate() && !replaces ? CfnLookups.findOrNull("API request validator",
                ctx.priorPhysicalId(),
                () -> apiGatewayService.getRequestValidator(region, apiId, ctx.priorPhysicalId()),
                "NotFoundException") : null;
        String validatorId;
        if (live != null) {
            ObjectNode snapshot = objectMapper.createObjectNode();
            snapshot.put("region", region);
            snapshot.put("apiId", apiId);
            snapshot.put("validatorId", live.getId());
            snapshot.put("validateRequestBody", live.isValidateRequestBody());
            snapshot.put("validateRequestParameters", live.isValidateRequestParameters());
            r.getAttributes().put(VALIDATOR_SNAPSHOT_ATTR, snapshot.toString());
            validatorId = ctx.priorPhysicalId();
            apiGatewayService.updateRequestValidator(region, apiId, validatorId, List.of(
                    replacePatchOp("/validateRequestBody", String.valueOf(body)),
                    replacePatchOp("/validateRequestParameters", String.valueOf(parameters))));
        } else {
            Map<String, Object> req = new HashMap<>();
            req.put("name", ctx.resolveOptional(props, "Name"));
            req.put("validateRequestBody", body);
            req.put("validateRequestParameters", parameters);
            validatorId = apiGatewayService.createRequestValidator(region, apiId, req).getId();
        }
        r.setPhysicalId(validatorId);
        r.getAttributes().put("RequestValidatorId", validatorId);
        if (live == null && ctx.isUpdate() && !replaces) {
            // The validator the update started from is gone, so this one is the update's to undo.
            CfnRollback.recordCreatedByUpdate(r, ctx, VALIDATOR_SNAPSHOT_ATTR);
        }
        recordLocation(r, ctx, new Location(apiId, validatorId, REQUEST_VALIDATOR_KIND));
        ReplacementCleanup.record(r, ctx, attributesBefore);
    }

    private void provisionMethod(StackResource r, JsonNode props, ProvisionContext ctx) {
        // A snapshot describes only the update in flight, never an earlier successful update.
        r.getAttributes().remove(METHOD_SNAPSHOT_ATTR);
        if (ctx.isUpdate()) {
            ReplacementCleanup.endRollbackRetry(r);
        }
        String apiId = ctx.resolveOptional(props, "RestApiId");
        String resourceId = ctx.resolveOptional(props, "ResourceId");
        String httpMethod = ctx.resolveOptional(props, "HttpMethod");
        if (ctx.isUpdate() && ctx.priorPhysicalId().equalsIgnoreCase(methodPhysicalId(apiId, resourceId, httpMethod))) {
            MethodConfig live = CfnLookups.findOrNull("API method", ctx.priorPhysicalId(),
                    () -> apiGatewayService.getMethod(ctx.region(), apiId, resourceId, httpMethod),
                    "NotFoundException");
            ObjectNode snapshot = objectMapper.createObjectNode();
            snapshot.put("region", ctx.region());
            snapshot.put("apiId", apiId);
            snapshot.put("resourceId", resourceId);
            snapshot.put("httpMethod", httpMethod);
            if (live != null) {
                snapshot.set("method", objectMapper.valueToTree(live));
            } else {
                // The method from the previous provision is gone; this update owns its replacement.
                snapshot.put("created", true);
            }
            r.getAttributes().put(METHOD_SNAPSHOT_ATTR, snapshot.toString());
            CfnRollback.guarded(r, ctx, false, () -> { }, () -> rollbackUpdate(r),
                    () -> applyMethod(r, props, ctx, apiId, resourceId, httpMethod));
            return;
        }
        applyMethod(r, props, ctx, apiId, resourceId, httpMethod);
    }

    private void applyMethod(StackResource r, JsonNode props, ProvisionContext ctx, String apiId,
                             String resourceId, String httpMethod) {
        Map<String, String> attributesBefore = new HashMap<>(r.getAttributes());
        String region = ctx.region();
        CloudFormationTemplateEngine engine = ctx.engine();

        Map<String, Object> req = new HashMap<>();
        req.put("authorizationType", ctx.resolveOrDefault(props, "AuthorizationType", "NONE"));
        String authorizerId = ctx.resolveOptional(props, "AuthorizerId");
        if (authorizerId != null) {
            req.put("authorizerId", authorizerId);
        }
        req.put("apiKeyRequired", Boolean.parseBoolean(ctx.resolveOrDefault(props, "ApiKeyRequired", "false")));
        String operationName = ctx.resolveOptional(props, "OperationName");
        if (operationName != null) {
            req.put("operationName", operationName);
        }
        String requestValidatorId = ctx.resolveOptional(props, "RequestValidatorId");
        if (requestValidatorId != null) {
            req.put("requestValidatorId", requestValidatorId);
        }
        if (props != null && props.has("RequestModels")) {
            req.put("requestModels", resolveStringMap(props, "RequestModels", engine));
        }
        if (props != null && props.has("RequestParameters")) {
            req.put("requestParameters", resolveBooleanMap(props, "RequestParameters", engine));
        }

        apiGatewayService.putMethodReplacing(region, apiId, resourceId, httpMethod, req);
        // putMethod upper-cases the method, so a change of case alone names the same method. The
        // prior id stays, or the cleanup would delete the method as the one this update replaced.
        String physicalId = methodPhysicalId(apiId, resourceId, httpMethod);
        r.setPhysicalId(ctx.isUpdate() && ctx.priorPhysicalId().equalsIgnoreCase(physicalId)
                ? ctx.priorPhysicalId() : physicalId);

        if (props != null && props.has("MethodResponses")) {
            JsonNode responses = engine.resolveNode(props.get("MethodResponses"));
            if (responses != null && responses.isArray()) {
                for (JsonNode response : responses) {
                    String statusCode = ctx.resolveOptional(response, "StatusCode");
                    Map<String, Object> responseReq = new HashMap<>();
                    responseReq.put("responseParameters",
                            resolveBooleanMap(response, "ResponseParameters", engine));
                    apiGatewayService.putMethodResponse(region, apiId, resourceId, httpMethod,
                            statusCode, responseReq);
                }
            }
        }

        if (props != null && props.has("Integration")) {
            JsonNode integNode = engine.resolveNode(props.get("Integration"));
            Map<String, Object> integReq = new HashMap<>();
            integReq.put("type", ctx.resolveOptional(integNode, "Type"));
            integReq.put("httpMethod", ctx.resolveOptional(integNode, "IntegrationHttpMethod"));
            integReq.put("uri", ctx.resolveOptional(integNode, "Uri"));
            integReq.put("credentials", ctx.resolveOptional(integNode, "Credentials"));
            integReq.put("requestTemplates", resolveStringMap(integNode, "RequestTemplates", engine));
            integReq.put("requestParameters", resolveStringMap(integNode, "RequestParameters", engine));
            integReq.put("passthroughBehavior", ctx.resolveOptional(integNode, "PassthroughBehavior"));
            integReq.put("contentHandling", ctx.resolveOptional(integNode, "ContentHandling"));

            apiGatewayService.putIntegration(region, apiId, resourceId, httpMethod, integReq);

            JsonNode responses = engine.resolveNode(integNode.path("IntegrationResponses"));
            if (responses != null && responses.isArray()) {
                for (JsonNode response : responses) {
                    String statusCode = ctx.resolveOptional(response, "StatusCode");
                    Map<String, Object> responseReq = new HashMap<>();
                    responseReq.put("responseParameters", resolveStringMap(response, "ResponseParameters", engine));
                    responseReq.put("responseTemplates", resolveStringMap(response, "ResponseTemplates", engine));
                    responseReq.put("selectionPattern", ctx.resolveOptional(response, "SelectionPattern"));
                    responseReq.put("contentHandling", ctx.resolveOptional(response, "ContentHandling"));
                    apiGatewayService.putIntegrationResponse(region, apiId, resourceId, httpMethod,
                            statusCode, responseReq);
                }
            }
        }

        // RestApiId, ResourceId and HttpMethod are createOnly, so a different one is a new method,
        // and the one it replaced is deleted once the stack update commits.
        recordLocation(r, ctx, new Location(apiId, resourceId, httpMethod));
        ReplacementCleanup.record(r, ctx, attributesBefore);
    }

    /** A Method's physical id, which an update compares with the prior one to tell an in-place update. */
    private static String methodPhysicalId(String apiId, String resourceId, String httpMethod) {
        return apiId + "-" + resourceId + "-" + httpMethod;
    }

    private Map<String, String> resolveStringMap(JsonNode props, String name,
                                                  CloudFormationTemplateEngine engine) {
        Map<String, String> result = new LinkedHashMap<>();
        JsonNode node = engine.resolveNode(props.path(name));
        if (node != null && node.isObject()) {
            node.properties().iterator().forEachRemaining(entry ->
                    result.put(entry.getKey(), engine.resolve(entry.getValue())));
        }
        return result;
    }

    private Map<String, Boolean> resolveBooleanMap(JsonNode props, String name,
                                                   CloudFormationTemplateEngine engine) {
        Map<String, Boolean> result = new LinkedHashMap<>();
        resolveStringMap(props, name, engine).forEach((key, value) -> result.put(key, Boolean.parseBoolean(value)));
        return result;
    }

    private void provisionDeployment(StackResource r, JsonNode props, ProvisionContext ctx) {
        String region = ctx.region();
        String apiId = ctx.resolveOptional(props, "RestApiId");
        Map<String, Object> req = new HashMap<>();
        req.put("description", ctx.resolveOptional(props, "Description"));
        // AWS::ApiGateway::Deployment accepts an inline StageName: when present, AWS creates that
        // stage pointing at this deployment, with no separate AWS::ApiGateway::Stage resource.
        String stageName = ctx.resolveOptional(props, "StageName");
        boolean createsStage = stageName != null && !stageName.isBlank();
        JsonNode stageDescription = props != null ? props.get("StageDescription") : null;
        Map<String, String> variables = createsStage ? stageVariables(stageDescription, ctx) : Map.of();

        Deployment deployment = apiGatewayService.createDeployment(region, apiId, req);
        if (createsStage) {
            Map<String, Object> stageReq = new HashMap<>();
            stageReq.put("stageName", stageName);
            stageReq.put("deploymentId", deployment.id());
            if (stageDescription != null && stageDescription.has("Description")) {
                stageReq.put("description", ctx.resolveOptional(stageDescription, "Description"));
            }
            if (!variables.isEmpty()) {
                stageReq.put("variables", variables);
            }
            stageReq.put("documentationVersion", ctx.resolveOptional(stageDescription, "DocumentationVersion"));
            try {
                apiGatewayService.createStage(region, apiId, stageReq,
                        ctx.resolveOptional(stageDescription, "ClientCertificateId"));
            } catch (AwsException e) {
                apiGatewayService.deleteDeployment(region, apiId, deployment.id());
                throw e;
            }
        }
        r.setPhysicalId(deployment.id());
        r.getAttributes().put("DeploymentId", deployment.id());
    }

    /**
     * RestApiId and StageName are create-only: a change to either replaces the stage. Any other
     * change patches it in place, keeping the settings the template does not model. A change to
     * RestApiId that keeps the name leaves the physical id as it was, so the stage on the old API
     * is recorded through {@link CfnLifecycleRecords} and deleted once the update commits, unless
     * {@code UpdateReplacePolicy: Retain} keeps it ({@link ReplacementCleanup} lists one entity per
     * physical id, so it cannot hold this one). A new stage is refused when its name is already
     * taken on the API, so a rollback never deletes a stage the update did not create. A stage provisioned before its location was
     * recorded is not deleted, and is not deleted as the old stage of a move either.
     */
    private void provisionStage(StackResource r, JsonNode props, ProvisionContext ctx) {
        // A snapshot describes the update in flight; one an earlier update left behind is stale.
        r.getAttributes().remove(STAGE_SNAPSHOT_ATTR);
        deletePendingStage(r);
        if (ctx.isUpdate()) {
            ReplacementCleanup.endRollbackRetry(r);
        }
        Map<String, String> attributesBefore = new HashMap<>(r.getAttributes());
        String region = ctx.region();
        String apiId = ctx.resolveOptional(props, "RestApiId");
        String stageName = ctx.resolveOptional(props, "StageName");
        PropertyChanges changes = ctx.isUpdate() ? ctx.changes(STAGE, props) : null;
        boolean replaces = changes != null && changes.requiresReplacement();
        Stage live = ctx.isUpdate() && !replaces
                ? CfnLookups.findOrNull("API stage", ctx.priorPhysicalId(),
                        () -> apiGatewayService.getStage(region, apiId, ctx.priorPhysicalId()), "NotFoundException")
                : null;
        if (live != null) {
            updateStageInPlace(r, props, ctx, apiId, live);
            return;
        }
        Location prior = ctx.isUpdate() ? locations(r).get(ctx.priorPhysicalId()) : null;
        if (ctx.isUpdate()) {
            requireStageNameFree("API stage", stageName,
                    () -> apiGatewayService.getStage(region, apiId, stageName));
        }
        Map<String, Object> req = new HashMap<>();
        req.put("stageName", stageName);
        req.put("deploymentId", ctx.resolveOptional(props, "DeploymentId"));
        req.put("description", ctx.resolveOptional(props, "Description"));

        Map<String, String> logs = accessLogSettings(props, ctx);
        if (!logs.isEmpty()) {
            req.put("accessLogSettings", logs);
        }
        Map<String, String> variables = stageVariables(props, ctx);
        if (!variables.isEmpty()) {
            req.put("variables", variables);
        }
        Map<String, MethodSetting> methods = new HashMap<>();
        methodSettingEntries(props, ctx.engine()).forEach((key, entry) -> methods.put(key,
                objectMapper.convertValue(methodSettingFields(entry, ctx.engine()), MethodSetting.class)));
        if (!methods.isEmpty()) {
            req.put("methodSettings", methods);
        }
        req.put("documentationVersion", ctx.resolveOptional(props, "DocumentationVersion"));
        apiGatewayService.createStage(region, apiId, req, ctx.resolveOptional(props, "ClientCertificateId"));
        r.setPhysicalId(stageName);
        recordLocation(r, ctx, new Location(apiId, stageName, STAGE_KIND));
        if (ctx.isUpdate() && !replaces) {
            // The stage the update started from is gone, so this one is the update's to undo.
            CfnRollback.recordCreatedByUpdate(r, ctx, STAGE_SNAPSHOT_ATTR);
        } else if (replaces && stageName.equals(ctx.priorPhysicalId()) && prior != null
                && prior.stage() && !apiId.equals(prior.restApiId())) {
            ObjectNode moved = objectMapper.createObjectNode();
            moved.put("region", region);
            moved.put("apiId", apiId);
            moved.put("stageName", stageName);
            moved.put("movedFromApiId", prior.restApiId());
            r.getAttributes().put(STAGE_SNAPSHOT_ATTR, moved.toString());
            CfnLifecycleRecords.setCleanup(r, STAGE_CLEANUP_ATTR, objectMapper.createObjectNode()
                    .put("name", stageName).put("restApiId", prior.restApiId()).put("region", region), true);
        }
        if (ctx.isUpdate()) {
            ReplacementCleanup.record(r, ctx, attributesBefore, replaces);
        }
    }

    private void updateStageInPlace(StackResource r, JsonNode props, ProvisionContext ctx, String apiId, Stage live) {
        Map<String, String> changes = new HashMap<>();
        String deployment = ctx.resolveOptional(props, "DeploymentId");
        String description = ctx.resolveOptional(props, "Description");
        if (deployment != null) {
            changes.put("/deploymentId", deployment);
        }
        if (description != null || ctx.changes(STAGE, props).dropped().contains("Description")) {
            changes.put("/description", "".equals(description) ? null : description);
        }
        STAGE_REFERENCES.forEach((property, path) -> {
            String value = ctx.resolveOptional(props, property);
            if (value != null || ctx.changes(STAGE, props).dropped().contains(property)) {
                changes.put(path, value == null || value.isEmpty() ? null : value);
            }
        });
        Map<String, String> logs = accessLogSettings(props, ctx);
        logs.forEach((field, value) -> changes.put("/accessLogSettings/" + field, value));
        if (logs.size() < ACCESS_LOG_FIELDS.size() && ctx.priorProperties() != null) {
            // Only a drop needs the old shape. Its member payloads may no longer resolve.
            JsonNode priorLogs = ctx.priorEngine().resolvePropertyShape(ctx.priorProperties().get("AccessLogSetting"));
            if (priorLogs != null) {
                ACCESS_LOG_FIELDS.forEach((property, field) -> {
                    if (priorLogs.hasNonNull(property)) {
                        changes.putIfAbsent("/accessLogSettings/" + field, null);
                    }
                });
            }
        }
        Map<String, String> variables = stageVariables(props, ctx);
        variables.forEach((name, value) -> changes.put("/variables/" + name, value));
        if (ctx.priorProperties() != null) {
            JsonNode priorVariables = ctx.priorEngine().resolvePropertyShape(ctx.priorProperties().get("Variables"));
            if (priorVariables != null) {
                priorVariables.properties().forEach(prior -> {
                    if (!variables.containsKey(prior.getKey())) {
                        changes.put("/variables/" + prior.getKey(), null);
                    }
                });
            }
        }
        String stageName = live.getStageName();
        r.setPhysicalId(stageName);
        recordLocation(r, ctx, new Location(apiId, stageName, STAGE_KIND));
        ObjectNode snapshot = objectMapper.createObjectNode().put("region", ctx.region())
                .put("apiId", apiId).put("stageName", stageName);
        ObjectNode undo = snapshot.putObject("stagePatch");
        Map<String, ObjectNode> methods = new HashMap<>();
        methodSettingEntries(props, ctx.engine()).forEach((key, entry) ->
                methods.put(key, methodSettingFields(entry, ctx.engine())));
        // A method setting the template no longer lists is removed. One that only drops a field keeps
        // that field's value, as AWS does (measured, us-east-1, 2026-12-11): the update patches only the
        // fields a setting names.
        methodSettingEntries(ctx.priorProperties(), ctx.priorEngine()).keySet()
                .forEach(key -> methods.putIfAbsent(key, null));
        apiGatewayService.updateStageForStack(ctx.region(), apiId, stageName, changes, methods).forEach(undo::put);
        r.getAttributes().put(STAGE_SNAPSHOT_ATTR, snapshot.toString());
    }

    private static Map<String, JsonNode> methodSettingEntries(JsonNode props, CloudFormationTemplateEngine engine) {
        JsonNode entries = engine.resolvePropertyShape(props == null ? null : props.get("MethodSettings"));
        Map<String, JsonNode> result = new HashMap<>();
        if (entries == null || entries.isNull() || entries.isMissingNode()) {
            return result;
        }
        CfnPropertyTypes.requireType("MethodSettings", entries, JsonNodeType.ARRAY);
        for (JsonNode raw : entries) {
            JsonNode entry = engine.resolvePropertyShape(raw);
            CfnPropertyTypes.requireType("MethodSettings entry", entry, JsonNodeType.OBJECT);
            String resource = engine.resolve(entry.path("ResourcePath"));
            String method = engine.resolve(entry.path("HttpMethod"));
            if (resource.isBlank() || method.isBlank()) {
                throw new AwsException("ValidationError", "MethodSettings requires ResourcePath and HttpMethod", 400);
            }
            String path = "/".equals(resource) ? "~1" : resource.startsWith("/") ? resource.substring(1) : resource;
            result.put(path + "/" + method, entry);
        }
        return result;
    }

    private ObjectNode methodSettingFields(JsonNode entry, CloudFormationTemplateEngine engine) {
        ObjectNode fields = objectMapper.createObjectNode();
        METHOD_SETTING_FIELDS.forEach((property, field) -> {
            JsonNode value = engine.resolveNodeOmittingNoValue(entry.get(property));
            if (value != null && !value.isNull() && !value.isMissingNode()) {
                fields.set(field, value);
            }
        });
        return fields;
    }

    /** The variables a stage declares, refusing the names and values API Gateway does not allow. */
    private static Map<String, String> stageVariables(JsonNode owner, ProvisionContext ctx) {
        JsonNode node = ctx.engine().resolvePropertyShape(owner == null ? null : owner.get("Variables"));
        Map<String, String> variables = new HashMap<>();
        if (node != null && !node.isNull() && !node.isMissingNode()) {
            CfnPropertyTypes.requireType("Variables", node, JsonNodeType.OBJECT);
            node.properties().forEach(entry -> {
                String text = stringMember("Variables", entry.getKey(), entry.getValue(), ctx);
                if (text != null) {
                    ApiGatewayService.requireValidStageVariable(entry.getKey(), text);
                    variables.put(entry.getKey(), text);
                }
            });
        }
        return variables;
    }

    private static Map<String, String> accessLogSettings(JsonNode props, ProvisionContext ctx) {
        JsonNode node = ctx.engine().resolvePropertyShape(props == null ? null : props.get("AccessLogSetting"));
        Map<String, String> fields = new HashMap<>();
        if (node != null && !node.isNull() && !node.isMissingNode()) {
            CfnPropertyTypes.requireType("AccessLogSetting", node, JsonNodeType.OBJECT);
            ACCESS_LOG_FIELDS.forEach((property, field) -> {
                String text = stringMember("AccessLogSetting", property, node.get(property), ctx);
                if (text != null) {
                    fields.put(field, text);
                }
            });
        }
        return fields;
    }

    /** The text of one member of a string map or object, or null when the template leaves it out. */
    private static String stringMember(String owner, String member, JsonNode written, ProvisionContext ctx) {
        JsonNode value = ctx.engine().resolveNodeOmittingNoValue(written);
        if (value == null || value.isNull() || value.isMissingNode()) {
            return null;
        }
        if (value.isContainer()) {
            throw CfnPropertyTypes.templateMismatch(owner + "." + member, "String",
                    value.isArray() ? "JSONArray" : "JSONObject");
        }
        return JsonNodes.asText(value);
    }

    /**
     * Puts the stage back after a failed stack update: deletes the one the update created because
     * the prior was gone, or the one a RestApiId change made on the new API (the stage on the old API
     * was never touched), or restores the fields changed by a patch. Spent only once it
     * succeeded, so a failure can be retried.
     */
    private boolean rollbackStageUpdate(StackResource resource, JsonNode snapshot) {
        if (CfnRollback.undoCreatedByUpdate(resource, snapshot, STAGE_SNAPSHOT_ATTR, null,
                (createdId, region) -> deleteEntity(resource, createdId, region))) {
            return true;
        }
        String region = JsonNodes.asText(snapshot.path("region"));
        String apiId = JsonNodes.asText(snapshot.path("apiId"));
        String stageName = JsonNodes.asText(snapshot.path("stageName"));
        String movedFrom = CfnRollback.snapshotText(snapshot, "movedFromApiId");
        if (movedFrom != null) {
            deleteLocation(STAGE, stageName, new Location(apiId, stageName, STAGE_KIND), region);
            ObjectNode recorded = objectMapper.createObjectNode();
            recorded.set(stageName, locationNode(new Location(movedFrom, stageName, STAGE_KIND)));
            resource.getAttributes().put(LOCATIONS_ATTR, recorded.toString());
            ReplacementCleanup.rollback(resource, (type, physicalId, regionName) -> { });
        } else {
            Map<String, String> fields = new HashMap<>();
            if (snapshot.has("stagePatch")) {
                snapshot.path("stagePatch").properties().forEach(entry -> fields.put(entry.getKey(), entry.getValue().stringValue(null)));
            } else {
                fields.put("/deploymentId", CfnRollback.snapshotText(snapshot, "deploymentId"));
                fields.put("/description", CfnRollback.snapshotText(snapshot, "description"));
            }
            apiGatewayService.restoreStage(region, apiId, stageName, fields);
        }
        resource.getAttributes().remove(STAGE_SNAPSHOT_ATTR);
        resource.getAttributes().remove(STAGE_CLEANUP_ATTR);
        return true;
    }

    /** Resolves an optional property, falling back to {@code defaultValue} when absent or blank. */
}
