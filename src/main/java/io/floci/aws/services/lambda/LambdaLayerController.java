package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.lambda.model.LambdaLayerVersion;
import io.floci.aws.services.s3.PreSignedUrlGenerator;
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
import jakarta.ws.rs.core.UriInfo;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;

/**
 * Lambda layer endpoints — uses the /2018-10-31 API version prefix.
 *
 * PublishLayerVersion:  POST   /2018-10-31/layers/{LayerName}/versions
 * ListLayerVersions:   GET    /2018-10-31/layers/{LayerName}/versions
 * GetLayerVersion:      GET    /2018-10-31/layers/{LayerName}/versions/{VersionNumber}
 * DeleteLayerVersion:   DELETE /2018-10-31/layers/{LayerName}/versions/{VersionNumber}
 * ListLayers:           GET    /2018-10-31/layers
 * GetLayerVersionByArn: GET    /2018-10-31/layers?find=LayerVersion&Arn={arn}
 * AddLayerVersionPermission:    POST   /2018-10-31/layers/{LayerName}/versions/{VersionNumber}/policy
 * GetLayerVersionPolicy:        GET    /2018-10-31/layers/{LayerName}/versions/{VersionNumber}/policy
 * RemoveLayerVersionPermission: DELETE /2018-10-31/layers/{LayerName}/versions/{VersionNumber}/policy/{StatementId}
 */
@Path("/2018-10-31")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class LambdaLayerController {

    private static final String FIND_LAYER_VERSION = "LayerVersion";

    private final ObjectMapper objectMapper;
    private final LambdaLayerService layerService;
    private final LambdaLayerPolicyService policyService;
    private final RegionResolver regionResolver;
    private final PreSignedUrlGenerator presignGenerator;

    @Inject
    public LambdaLayerController(ObjectMapper objectMapper,
                                 LambdaLayerService layerService,
                                 LambdaLayerPolicyService policyService,
                                 RegionResolver regionResolver,
                                 PreSignedUrlGenerator presignGenerator) {
        this.objectMapper = objectMapper;
        this.layerService = layerService;
        this.policyService = policyService;
        this.regionResolver = regionResolver;
        this.presignGenerator = presignGenerator;
    }

    @POST
    @Path("/layers/{layerName}/versions")
    public Response publishLayerVersion(@PathParam("layerName") String layerName,
                                        @Context HttpHeaders headers,
                                        @Context UriInfo uriInfo,
                                        Map<String, Object> request) {
        String region = regionResolver.resolveRegion(headers);
        LambdaLayerVersion lv = layerService.publishLayerVersion(region, layerName, request);
        return Response.status(201).entity(buildLayerVersionResponse(lv, region, uriInfo)).build();
    }

    @GET
    @Path("/layers/{layerName}/versions")
    public Response listLayerVersions(@PathParam("layerName") String layerName,
                                      @QueryParam("CompatibleRuntime") String compatibleRuntime,
                                      @QueryParam("CompatibleArchitecture") String compatibleArchitecture,
                                      @QueryParam("MaxItems") String maxItems,
                                      @QueryParam("Marker") String marker,
                                      @Context HttpHeaders headers) {
        String region = regionResolver.resolveRegion(headers);
        PaginatedResult<LambdaLayerVersion> result = layerService.listLayerVersions(
                region, layerName, compatibleRuntime, compatibleArchitecture, maxItems, marker);
        ObjectNode root = objectMapper.createObjectNode();
        ArrayNode arr = root.putArray("LayerVersions");
        for (LambdaLayerVersion lv : result.items()) {
            arr.add(buildLayerVersionSummary(lv));
        }
        putNextMarker(root, result.nextToken());
        return Response.ok(root).build();
    }

    @GET
    @Path("/layers/{layerName}/versions/{versionNumber}")
    public Response getLayerVersion(@PathParam("layerName") String layerName,
                                    @PathParam("versionNumber") long versionNumber,
                                    @Context HttpHeaders headers,
                                    @Context UriInfo uriInfo) {
        String region = regionResolver.resolveRegion(headers);
        LambdaLayerVersion lv = layerService.getLayerVersion(region, layerName, versionNumber);
        String layerRegion = AwsArnUtils.parse(lv.getLayerVersionArn()).region();
        return Response.ok(buildLayerVersionResponse(lv, layerRegion, uriInfo)).build();
    }

    @DELETE
    @Path("/layers/{layerName}/versions/{versionNumber}")
    public Response deleteLayerVersion(@PathParam("layerName") String layerName,
                                       @PathParam("versionNumber") long versionNumber,
                                       @Context HttpHeaders headers) {
        String region = regionResolver.resolveRegion(headers);
        layerService.deleteLayerVersion(region, layerName, versionNumber);
        return Response.noContent().build();
    }

    @POST
    @Path("/layers/{layerName}/versions/{versionNumber}/policy")
    public Response addLayerVersionPermission(@PathParam("layerName") String layerName,
                                              @PathParam("versionNumber") long versionNumber,
                                              @QueryParam("RevisionId") String revisionId,
                                              @Context HttpHeaders headers,
                                              Map<String, Object> request) {
        String region = regionResolver.resolveRegion(headers);
        LambdaLayerPolicyService.Added added = policyService.addLayerVersionPermission(region, layerName,
                versionNumber, request, revisionId);
        ObjectNode root = objectMapper.createObjectNode();
        root.put("Statement", added.statement());
        root.put("RevisionId", added.revisionId());
        return Response.status(201).entity(root).build();
    }

    @GET
    @Path("/layers/{layerName}/versions/{versionNumber}/policy")
    public Response getLayerVersionPolicy(@PathParam("layerName") String layerName,
                                          @PathParam("versionNumber") long versionNumber,
                                          @Context HttpHeaders headers) {
        String region = regionResolver.resolveRegion(headers);
        LambdaLayerPolicyService.Policy policy = policyService.getLayerVersionPolicy(region, layerName,
                versionNumber);
        ObjectNode root = objectMapper.createObjectNode();
        root.put("Policy", policy.policy());
        root.put("RevisionId", policy.revisionId());
        return Response.ok(root).build();
    }

    @DELETE
    @Path("/layers/{layerName}/versions/{versionNumber}/policy/{statementId}")
    public Response removeLayerVersionPermission(@PathParam("layerName") String layerName,
                                                 @PathParam("versionNumber") long versionNumber,
                                                 @PathParam("statementId") String statementId,
                                                 @QueryParam("RevisionId") String revisionId,
                                                 @Context HttpHeaders headers) {
        String region = regionResolver.resolveRegion(headers);
        policyService.removeLayerVersionPermission(region, layerName, versionNumber, statementId, revisionId);
        return Response.noContent().build();
    }

    /**
     * ListLayers, and GetLayerVersionByArn when {@code find=LayerVersion}. AWS gives the two
     * actions the same method and path, and JAX-RS cannot route on a query parameter. The match
     * is case-sensitive; any other value is a ListLayers call.
     */
    @GET
    @Path("/layers")
    public Response listLayers(@QueryParam("find") String find,
                               @QueryParam("Arn") String arn,
                               @QueryParam("CompatibleRuntime") String compatibleRuntime,
                               @QueryParam("CompatibleArchitecture") String compatibleArchitecture,
                               @QueryParam("MaxItems") String maxItems,
                               @QueryParam("Marker") String marker,
                               @Context HttpHeaders headers,
                               @Context UriInfo uriInfo) {
        if (FIND_LAYER_VERSION.equals(find)) {
            LambdaLayerVersion lv = layerService.getLayerVersionByArn(arn);
            // The layer's own region, not the caller's: tasksLocation resolves the bucket from it.
            String layerRegion = AwsArnUtils.parse(lv.getLayerVersionArn()).region();
            return Response.ok(buildLayerVersionResponse(lv, layerRegion, uriInfo)).build();
        }
        String region = regionResolver.resolveRegion(headers);
        PaginatedResult<LambdaLayerVersion> result = layerService.listLayers(
                region, compatibleRuntime, compatibleArchitecture, maxItems, marker);
        ObjectNode root = objectMapper.createObjectNode();
        ArrayNode arr = root.putArray("Layers");
        for (LambdaLayerVersion lv : result.items()) {
            ObjectNode layerNode = objectMapper.createObjectNode();
            layerNode.put("LayerName", lv.getLayerName());
            layerNode.put("LayerArn", lv.getLayerArn());
            ObjectNode latestVersion = layerNode.putObject("LatestMatchingVersion");
            latestVersion.put("LayerVersionArn", lv.getLayerVersionArn());
            latestVersion.put("Version", lv.getVersion());
            latestVersion.put("Description", lv.getDescription() != null ? lv.getDescription() : "");
            latestVersion.put("CreatedDate", lv.getCreatedDate());
            latestVersion.put("LicenseInfo", lv.getLicenseInfo() != null ? lv.getLicenseInfo() : "");
            if (lv.getCompatibleRuntimes() != null && !lv.getCompatibleRuntimes().isEmpty()) {
                ArrayNode runtimes = latestVersion.putArray("CompatibleRuntimes");
                lv.getCompatibleRuntimes().forEach(runtimes::add);
            }
            if (lv.getCompatibleArchitectures() != null && !lv.getCompatibleArchitectures().isEmpty()) {
                ArrayNode archs = latestVersion.putArray("CompatibleArchitectures");
                lv.getCompatibleArchitectures().forEach(archs::add);
            }
            arr.add(layerNode);
        }
        putNextMarker(root, result.nextToken());
        return Response.ok(root).build();
    }

    /** AWS always emits NextMarker, null on the last page rather than omitting the field. */
    private static void putNextMarker(ObjectNode root, String nextMarker) {
        if (nextMarker == null) {
            root.putNull("NextMarker");
        } else {
            root.put("NextMarker", nextMarker);
        }
    }

    private ObjectNode buildLayerVersionResponse(LambdaLayerVersion lv, String region, UriInfo uriInfo) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("LayerArn", lv.getLayerArn());
        node.put("LayerVersionArn", lv.getLayerVersionArn());
        node.put("Version", lv.getVersion());
        node.put("Description", lv.getDescription() != null ? lv.getDescription() : "");
        node.put("CreatedDate", lv.getCreatedDate());
        node.put("LicenseInfo", lv.getLicenseInfo() != null ? lv.getLicenseInfo() : "");

        // Content block
        ObjectNode contentNode = node.putObject("Content");
        contentNode.put("CodeSha256", lv.getCodeSha256() != null ? lv.getCodeSha256() : "");
        contentNode.put("CodeSize", lv.getCodeSizeBytes());
        // Only advertise a fetchable Location when the archive was actually stored; AWS
        // clients treat Content.Location as a downloadable URL, so a placeholder empty
        // string is correct for pre-upgrade or failed-store layers.
        contentNode.put("Location", lv.isArchiveStored() ? tasksLocation(lv, region, uriInfo) : "");

        if (lv.getCompatibleRuntimes() != null && !lv.getCompatibleRuntimes().isEmpty()) {
            ArrayNode runtimes = node.putArray("CompatibleRuntimes");
            lv.getCompatibleRuntimes().forEach(runtimes::add);
        }
        if (lv.getCompatibleArchitectures() != null && !lv.getCompatibleArchitectures().isEmpty()) {
            ArrayNode archs = node.putArray("CompatibleArchitectures");
            lv.getCompatibleArchitectures().forEach(archs::add);
        }
        return node;
    }

    /**
     * Signed URL to the archive in Floci's own S3, using the layer's owning account.
     */
    private String tasksLocation(LambdaLayerVersion lv, String region, UriInfo uriInfo) {
        String base = uriInfo.getBaseUri().toString();
        if (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        String account = AwsArnUtils.accountOrDefault(lv.getLayerVersionArn(), "000000000000");
        String bucket = LambdaService.tasksBucketName(region);
        String key = LambdaService.layerObjectKey(account, lv.getLayerName(), lv.getVersion());
        return presignGenerator.generatePresignedUrl(base, bucket, key, "GET", 0, region, account);
    }

    private ObjectNode buildLayerVersionSummary(LambdaLayerVersion lv) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("LayerVersionArn", lv.getLayerVersionArn());
        node.put("Version", lv.getVersion());
        node.put("Description", lv.getDescription() != null ? lv.getDescription() : "");
        node.put("CreatedDate", lv.getCreatedDate());
        node.put("LicenseInfo", lv.getLicenseInfo() != null ? lv.getLicenseInfo() : "");
        if (lv.getCompatibleRuntimes() != null && !lv.getCompatibleRuntimes().isEmpty()) {
            ArrayNode runtimes = node.putArray("CompatibleRuntimes");
            lv.getCompatibleRuntimes().forEach(runtimes::add);
        }
        if (lv.getCompatibleArchitectures() != null && !lv.getCompatibleArchitectures().isEmpty()) {
            ArrayNode archs = node.putArray("CompatibleArchitectures");
            lv.getCompatibleArchitectures().forEach(archs::add);
        }
        return node;
    }
}
