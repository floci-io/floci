package io.floci.aws.services.ecr;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.services.ecr.model.AuthorizationData;
import io.floci.aws.services.ecr.model.Image;
import io.floci.aws.services.ecr.model.ImageDetail;
import io.floci.aws.services.ecr.model.ImageFailure;
import io.floci.aws.services.ecr.model.ImageIdentifier;
import io.floci.aws.services.ecr.model.PullThroughCacheRule;
import io.floci.aws.services.ecr.model.RegistrySettings;
import io.floci.aws.services.ecr.model.Repository;
import io.floci.aws.services.ecr.model.RepositoryCreationTemplate;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * AWS JSON 1.1 dispatcher for the {@code AmazonEC2ContainerRegistry_V20150921}
 * target prefix.
 */
@ApplicationScoped
public class EcrJsonHandler {

    private final EcrService service;
    private final ObjectMapper objectMapper;

    @Inject
    public EcrJsonHandler(EcrService service, ObjectMapper objectMapper) {
        this.service = service;
        this.objectMapper = objectMapper;
    }

    /** The actions whose requests are checked against the vendored model constraints first. */
    private static final Set<String> MODEL_CHECKED = Set.of(
            "GetAccountSetting", "PutAccountSetting",
            "RegisterPullTimeUpdateExclusion", "DeregisterPullTimeUpdateExclusion", "ListPullTimeUpdateExclusions",
            "PutRegistryPolicy", "GetRegistryPolicy", "DeleteRegistryPolicy",
            "PutReplicationConfiguration", "DescribeRegistry",
            "PutRegistryScanningConfiguration", "GetRegistryScanningConfiguration",
            "BatchGetRepositoryScanningConfiguration", "PutImageTagMutability",
            "CreateRepositoryCreationTemplate", "UpdateRepositoryCreationTemplate",
            "DescribeRepositoryCreationTemplates", "DeleteRepositoryCreationTemplate",
            "ListImages", "DescribeImages", "StartLifecyclePolicyPreview", "GetLifecyclePolicyPreview");

    public Response handle(String action, JsonNode request, String region) {
        if (MODEL_CHECKED.contains(action)) {
            EcrRequestShapes.check(action, request);
        }
        return switch (action) {
            case "GetAccountSetting" -> handleAccountSetting(request, region, false);
            case "PutAccountSetting" -> handleAccountSetting(request, region, true);
            case "CreateRepository" -> handleCreateRepository(request, region);
            case "CreatePullThroughCacheRule" -> handleCreatePullThroughCacheRule(request, region);
            case "DescribePullThroughCacheRules" -> handleDescribePullThroughCacheRules(request, region);
            case "UpdatePullThroughCacheRule" -> handleUpdatePullThroughCacheRule(request, region);
            case "ValidatePullThroughCacheRule" -> handleValidatePullThroughCacheRule(request, region);
            case "DeletePullThroughCacheRule" -> handleDeletePullThroughCacheRule(request, region);
            case "CreateRepositoryCreationTemplate" -> handleCreateRepositoryCreationTemplate(request, region);
            case "DescribeRepositoryCreationTemplates" -> handleDescribeRepositoryCreationTemplates(request, region);
            case "UpdateRepositoryCreationTemplate" -> handleUpdateRepositoryCreationTemplate(request, region);
            case "DeleteRepositoryCreationTemplate" -> handleDeleteRepositoryCreationTemplate(request, region);
            case "DescribeRepositories" -> handleDescribeRepositories(request, region);
            case "PutImageScanningConfiguration" -> handlePutImageScanningConfiguration(request, region);
            case "BatchGetRepositoryScanningConfiguration" ->
                    handleBatchGetRepositoryScanningConfiguration(request, region);
            case "DeleteRepository" -> handleDeleteRepository(request, region);
            case "GetAuthorizationToken" -> handleGetAuthorizationToken(request);
            case "ListImages" -> handleListImages(request, region);
            case "DescribeImages" -> handleDescribeImages(request, region);
            case "BatchGetImage" -> handleBatchGetImage(request, region);
            case "BatchDeleteImage" -> handleBatchDeleteImage(request, region);
            case "PutImage" -> handlePutImage(request, region);
            case "BatchCheckLayerAvailability" -> handleBatchCheckLayerAvailability(request, region);
            case "GetDownloadUrlForLayer" -> handleGetDownloadUrlForLayer(request, region);
            case "InitiateLayerUpload" -> handleInitiateLayerUpload(request, region);
            case "UploadLayerPart" -> handleUploadLayerPart(request, region);
            case "CompleteLayerUpload" -> handleCompleteLayerUpload(request, region);
            case "PutImageTagMutability" -> handlePutImageTagMutability(request, region);
            case "TagResource" -> handleTagResource(request, region);
            case "UntagResource" -> handleUntagResource(request, region);
            case "ListTagsForResource" -> handleListTagsForResource(request, region);
            case "PutLifecyclePolicy" -> handlePutLifecyclePolicy(request, region);
            case "GetLifecyclePolicy" -> handleGetLifecyclePolicy(request, region);
            case "DeleteLifecyclePolicy" -> handleDeleteLifecyclePolicy(request, region);
            case "StartLifecyclePolicyPreview" -> handleStartLifecyclePolicyPreview(request, region);
            case "GetLifecyclePolicyPreview" -> handleGetLifecyclePolicyPreview(request, region);
            case "SetRepositoryPolicy" -> handleSetRepositoryPolicy(request, region);
            case "GetRepositoryPolicy" -> handleGetRepositoryPolicy(request, region);
            case "DeleteRepositoryPolicy" -> handleDeleteRepositoryPolicy(request, region);
            case "PutRegistryPolicy" -> registryPolicyResponse(
                    service.putRegistryPolicy(JsonNodes.asText(request.path("policyText"), null), region));
            case "GetRegistryPolicy" -> registryPolicyResponse(service.getRegistryPolicy(region));
            case "DeleteRegistryPolicy" -> registryPolicyResponse(service.deleteRegistryPolicy(region));
            case "PutReplicationConfiguration" -> handlePutReplicationConfiguration(request, region);
            case "DescribeRegistry" -> handleDescribeRegistry(region);
            case "PutRegistryScanningConfiguration" -> handlePutRegistryScanningConfiguration(request, region);
            case "GetRegistryScanningConfiguration" -> handleGetRegistryScanningConfiguration(region);
            case "RegisterPullTimeUpdateExclusion" -> handleRegisterPullTimeUpdateExclusion(request, region);
            case "DeregisterPullTimeUpdateExclusion" -> Response.ok(objectMapper.createObjectNode().put("principalArn",
                    service.deregisterPullTimeUpdateExclusion(JsonNodes.asText(request.path("principalArn"), null), region))).build();
            case "ListPullTimeUpdateExclusions" -> handleListPullTimeUpdateExclusions(request, region);
            default -> Response.status(400)
                    .entity(new AwsErrorResponse("UnsupportedOperation",
                            "Operation " + action + " is not supported."))
                    .build();
        };
    }

    private Response handleAccountSetting(JsonNode request, String region, boolean put) {
        String name = JsonNodes.asText(request.path("name"), null);
        String value = put ? service.putAccountSetting(name, JsonNodes.asText(request.path("value"), null), region)
                : service.getAccountSetting(name, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("name", name);
        response.put("value", value);
        return Response.ok(response).build();
    }

    private Response handleCreateRepository(JsonNode request, String region) {
        EcrRequestShapes.checkCreateTagMutability(request);
        String repositoryName = JsonNodes.asText(request.path("repositoryName"), null);
        String registryId = JsonNodes.asText(request.path("registryId"), null);
        String tagMutability = JsonNodes.asText(request.path("imageTagMutability"), null);
        Boolean scanOnPush = request.path("imageScanningConfiguration").has("scanOnPush")
                ? JsonNodes.asBoolean(request.path("imageScanningConfiguration").path("scanOnPush"), false)
                : null;
        String encType = JsonNodes.asText(request.path("encryptionConfiguration").path("encryptionType"), null);
        String kmsKey = JsonNodes.asText(request.path("encryptionConfiguration").path("kmsKey"), null);
        Map<String, String> tags = parseTags(request.path("tags"));

        Repository repo = service.createRepository(repositoryName, registryId, tagMutability,
                exclusionFilters(request), scanOnPush, encType, kmsKey, tags, region);

        ObjectNode response = objectMapper.createObjectNode();
        response.set("repository", buildRepository(repo));
        return Response.ok(response).build();
    }

    private Response handleCreatePullThroughCacheRule(JsonNode request, String region) {
        PullThroughCacheRule rule = service.createPullThroughCacheRule(
                JsonNodes.asText(request.path("ecrRepositoryPrefix"), null),
                JsonNodes.asText(request.path("upstreamRegistryUrl"), null),
                JsonNodes.asText(request.path("registryId"), null),
                JsonNodes.asText(request.path("upstreamRegistry"), null),
                JsonNodes.asText(request.path("credentialArn"), null),
                JsonNodes.asText(request.path("customRoleArn"), null),
                JsonNodes.asText(request.path("upstreamRepositoryPrefix"), null),
                region);
        return Response.ok(buildPullThroughCacheRule(rule, true, false)).build();
    }

    private Response handleDescribePullThroughCacheRules(JsonNode request, String region) {
        JsonNode prefixesNode = request.path("ecrRepositoryPrefixes");
        List<String> prefixes = prefixesNode.isMissingNode() || prefixesNode.isNull()
                ? null
                : parseStringList(prefixesNode);
        PaginatedResult<PullThroughCacheRule> result = service.describePullThroughCacheRules(
                JsonNodes.asText(request.path("registryId"), null),
                prefixes,
                parseMaxResults(request.path("maxResults")),
                JsonNodes.asText(request.path("nextToken"), null),
                region);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode rules = objectMapper.createArrayNode();
        for (PullThroughCacheRule rule : result.items()) {
            rules.add(buildPullThroughCacheRule(rule, true, true));
        }
        response.set("pullThroughCacheRules", rules);
        if (result.nextToken() != null) {
            response.put("nextToken", result.nextToken());
        }
        return Response.ok(response).build();
    }

    private Response handleDeletePullThroughCacheRule(JsonNode request, String region) {
        PullThroughCacheRule rule = service.deletePullThroughCacheRule(
                JsonNodes.asText(request.path("ecrRepositoryPrefix"), null),
                JsonNodes.asText(request.path("registryId"), null),
                region);
        return Response.ok(buildPullThroughCacheRule(rule, false, false)).build();
    }

    private Response handleUpdatePullThroughCacheRule(JsonNode request, String region) {
        PullThroughCacheRule rule = service.updatePullThroughCacheRule(
                JsonNodes.asText(request.path("ecrRepositoryPrefix"), null),
                JsonNodes.asText(request.path("registryId"), null),
                JsonNodes.asText(request.path("credentialArn"), null),
                JsonNodes.asText(request.path("customRoleArn"), null),
                region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("ecrRepositoryPrefix", rule.getEcrRepositoryPrefix());
        response.put("registryId", rule.getRegistryId());
        response.put("updatedAt", rule.getUpdatedAt().getEpochSecond());
        if (rule.getCredentialArn() != null) {
            response.put("credentialArn", rule.getCredentialArn());
        }
        if (rule.getCustomRoleArn() != null) {
            response.put("customRoleArn", rule.getCustomRoleArn());
        }
        if (rule.getUpstreamRepositoryPrefix() != null) {
            response.put("upstreamRepositoryPrefix", rule.getUpstreamRepositoryPrefix());
        }
        return Response.ok(response).build();
    }

    private Response handleValidatePullThroughCacheRule(JsonNode request, String region) {
        PullThroughCacheRule rule = service.validatePullThroughCacheRule(
                JsonNodes.asText(request.path("ecrRepositoryPrefix"), null),
                JsonNodes.asText(request.path("registryId"), null),
                region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("ecrRepositoryPrefix", rule.getEcrRepositoryPrefix());
        response.put("registryId", rule.getRegistryId());
        response.put("upstreamRegistryUrl", rule.getUpstreamRegistryUrl());
        if (rule.getCredentialArn() != null) {
            response.put("credentialArn", rule.getCredentialArn());
        }
        if (rule.getCustomRoleArn() != null) {
            response.put("customRoleArn", rule.getCustomRoleArn());
        }
        if (rule.getUpstreamRepositoryPrefix() != null) {
            response.put("upstreamRepositoryPrefix", rule.getUpstreamRepositoryPrefix());
        }
        response.put("isValid", true);
        return Response.ok(response).build();
    }

    private Response handleDescribeRepositories(JsonNode request, String region) {
        List<String> names = parseStringList(request.path("repositoryNames"));
        String registryId = JsonNodes.asText(request.path("registryId"), null);

        PaginatedResult<Repository> page = service.describeRepositories(names, registryId, region,
                parseMaxResults(request.path("maxResults")), JsonNodes.asText(request.path("nextToken"), null));

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode arr = objectMapper.createArrayNode();
        for (Repository r : page.items()) {
            arr.add(buildRepository(r));
        }
        response.set("repositories", arr);
        if (page.nextToken() != null) {
            response.put("nextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    private Response handleBatchGetRepositoryScanningConfiguration(JsonNode request, String region) {
        List<String> names = parseStringList(request.path("repositoryNames"));
        EcrService.BatchScanningConfigurationResult result =
                service.batchGetRepositoryScanningConfiguration(names, null, region);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode configs = objectMapper.createArrayNode();
        for (Repository r : result.repositories()) {
            ObjectNode cfg = objectMapper.createObjectNode();
            cfg.put("repositoryArn", r.getRepositoryArn());
            cfg.put("repositoryName", r.getRepositoryName());
            cfg.put("scanOnPush", r.isScanOnPush());
            cfg.put("scanFrequency", r.isScanOnPush() ? "SCAN_ON_PUSH" : "MANUAL");
            cfg.set("appliedScanFilters", objectMapper.createArrayNode());
            configs.add(cfg);
        }
        response.set("scanningConfigurations", configs);
        ArrayNode failures = objectMapper.createArrayNode();
        for (EcrService.ScanningConfigurationFailure failure : result.failures()) {
            ObjectNode entry = objectMapper.createObjectNode();
            entry.put("repositoryName", failure.repositoryName());
            entry.put("failureCode", failure.failureCode());
            entry.put("failureReason", failure.failureReason());
            failures.add(entry);
        }
        response.set("failures", failures);
        return Response.ok(response).build();
    }

    private Response handlePutImageScanningConfiguration(JsonNode request, String region) {
        JsonNode scanningConfiguration = request.path("imageScanningConfiguration");
        if (!scanningConfiguration.isObject()) {
            throw new AwsException("InvalidParameterException",
                    "imageScanningConfiguration is required", 400);
        }

        String repositoryName = JsonNodes.asText(request.path("repositoryName"), null);
        String registryId = JsonNodes.asText(request.path("registryId"), null);
        JsonNode scanOnPushNode = scanningConfiguration.path("scanOnPush");
        if (!scanOnPushNode.isMissingNode()
                && !scanOnPushNode.isNull()
                && !scanOnPushNode.isBoolean()) {
            throw new AwsException("InvalidParameterException",
                    "scanOnPush must be a boolean", 400);
        }
        boolean scanOnPush = JsonNodes.asBoolean(scanOnPushNode, false);
        Repository updated = service.putImageScanningConfiguration(
                repositoryName, registryId, scanOnPush, region);

        ObjectNode response = objectMapper.createObjectNode();
        response.put("registryId", updated.getRegistryId());
        response.put("repositoryName", updated.getRepositoryName());
        ObjectNode imageScanningConfiguration = objectMapper.createObjectNode();
        imageScanningConfiguration.put("scanOnPush", updated.isScanOnPush());
        response.set("imageScanningConfiguration", imageScanningConfiguration);
        return Response.ok(response).build();
    }

    private Response handleDeleteRepository(JsonNode request, String region) {
        String repositoryName = JsonNodes.asText(request.path("repositoryName"), null);
        String registryId = JsonNodes.asText(request.path("registryId"), null);
        boolean force = JsonNodes.asBoolean(request.path("force"), false);

        Repository repo = service.deleteRepository(repositoryName, registryId, force, region);

        ObjectNode response = objectMapper.createObjectNode();
        response.set("repository", buildRepository(repo));
        return Response.ok(response).build();
    }

    private Response handleGetAuthorizationToken(JsonNode request) {
        AuthorizationData data = service.getAuthorizationToken();
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode arr = objectMapper.createArrayNode();
        ObjectNode entry = objectMapper.createObjectNode();
        entry.put("authorizationToken", data.getAuthorizationToken());
        entry.put("expiresAt", data.getExpiresAt().getEpochSecond());
        entry.put("proxyEndpoint", data.getProxyEndpoint());
        arr.add(entry);
        response.set("authorizationData", arr);
        return Response.ok(response).build();
    }

    // ============================================================
    // Image inspection / batch operations
    // ============================================================

    private Response handleListImages(JsonNode request, String region) {
        String repo = JsonNodes.asText(request.path("repositoryName"), null);
        String registryId = JsonNodes.asText(request.path("registryId"), null);
        Integer maxResults = parseImageMaxResults(request);
        String nextToken = parseImageNextToken(request);
        PaginatedResult<ImageIdentifier> page = service.listImages(repo, registryId, region,
                maxResults, nextToken, tagStatus(request), imageStatus(request));

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode arr = objectMapper.createArrayNode();
        for (ImageIdentifier id : page.items()) {
            arr.add(buildImageIdentifier(id));
        }
        response.set("imageIds", arr);
        if (page.nextToken() != null) {
            response.put("nextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    private static Integer parseImageMaxResults(JsonNode request) {
        return request.hasNonNull("maxResults") ? JsonNodes.asInt(request.get("maxResults"), 0) : null;
    }

    private static String parseImageNextToken(JsonNode request) {
        return JsonNodes.asText(request.path("nextToken"), null);
    }

    private static String tagStatus(JsonNode request) {
        return JsonNodes.asText(request.path("filter").path("tagStatus"), null);
    }

    private static String imageStatus(JsonNode request) {
        return JsonNodes.asText(request.path("filter").path("imageStatus"), null);
    }

    private Response handleDescribeImages(JsonNode request, String region) {
        String repo = JsonNodes.asText(request.path("repositoryName"), null);
        String registryId = JsonNodes.asText(request.path("registryId"), null);
        List<ImageIdentifier> requested = parseImageIds(request.path("imageIds"));
        Integer maxResults = parseImageMaxResults(request);
        String nextToken = parseImageNextToken(request);

        EcrService.DescribeImagesResult result = service.describeImages(repo, requested, registryId, region,
                tagStatus(request), imageStatus(request), maxResults, nextToken);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode details = objectMapper.createArrayNode();
        for (ImageDetail d : result.imageDetails()) {
            details.add(buildImageDetail(d));
        }
        response.set("imageDetails", details);
        ArrayNode failures = objectMapper.createArrayNode();
        for (ImageFailure f : result.failures()) {
            failures.add(buildImageFailure(f));
        }
        response.set("failures", failures);
        if (result.nextToken() != null) {
            response.put("nextToken", result.nextToken());
        }
        return Response.ok(response).build();
    }

    private Response handleBatchGetImage(JsonNode request, String region) {
        String repo = JsonNodes.asText(request.path("repositoryName"), null);
        String registryId = JsonNodes.asText(request.path("registryId"), null);
        List<ImageIdentifier> ids = parseImageIds(request.path("imageIds"));
        List<String> accepted = parseStringList(request.path("acceptedMediaTypes"));

        EcrService.BatchGetImageResult result = service.batchGetImage(repo, ids, accepted, registryId, region);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode imgs = objectMapper.createArrayNode();
        for (Image img : result.images()) {
            ObjectNode n = objectMapper.createObjectNode();
            n.put("registryId", img.getRegistryId());
            n.put("repositoryName", img.getRepositoryName());
            n.set("imageId", buildImageIdentifier(img.getImageId()));
            if (img.getImageManifest() != null) {
                n.put("imageManifest", img.getImageManifest());
            }
            if (img.getImageManifestMediaType() != null) {
                n.put("imageManifestMediaType", img.getImageManifestMediaType());
            }
            imgs.add(n);
        }
        response.set("images", imgs);
        ArrayNode failures = objectMapper.createArrayNode();
        for (ImageFailure f : result.failures()) {
            failures.add(buildImageFailure(f));
        }
        response.set("failures", failures);
        return Response.ok(response).build();
    }

    private Response handleBatchDeleteImage(JsonNode request, String region) {
        String repo = JsonNodes.asText(request.path("repositoryName"), null);
        String registryId = JsonNodes.asText(request.path("registryId"), null);
        List<ImageIdentifier> ids = parseImageIds(request.path("imageIds"));

        EcrService.BatchDeleteImageResult result = service.batchDeleteImage(repo, ids, registryId, region);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode arr = objectMapper.createArrayNode();
        for (ImageIdentifier id : result.imageIds()) {
            arr.add(buildImageIdentifier(id));
        }
        response.set("imageIds", arr);
        ArrayNode failures = objectMapper.createArrayNode();
        for (ImageFailure f : result.failures()) {
            failures.add(buildImageFailure(f));
        }
        response.set("failures", failures);
        return Response.ok(response).build();
    }

    // ============================================================
    // Tag mutability + resource tags
    // ============================================================

    private Response handlePutImage(JsonNode request, String region) {
        Image img = service.putImage(
                JsonNodes.asText(request.path("repositoryName"), null),
                JsonNodes.asText(request.path("imageManifest"), null),
                JsonNodes.asText(request.path("imageManifestMediaType"), null),
                JsonNodes.asText(request.path("imageTag"), null),
                JsonNodes.asText(request.path("imageDigest"), null),
                JsonNodes.asText(request.path("registryId"), null),
                region);
        ObjectNode n = objectMapper.createObjectNode();
        n.put("registryId", img.getRegistryId());
        n.put("repositoryName", img.getRepositoryName());
        n.set("imageId", buildImageIdentifier(img.getImageId()));
        n.put("imageManifest", img.getImageManifest());
        n.put("imageManifestMediaType", img.getImageManifestMediaType());
        ObjectNode response = objectMapper.createObjectNode();
        response.set("image", n);
        return Response.ok(response).build();
    }

    private Response handleBatchCheckLayerAvailability(JsonNode request, String region) {
        EcrService.BatchCheckLayerAvailabilityResult result = service.batchCheckLayerAvailability(
                JsonNodes.asText(request.path("repositoryName"), null),
                parseStringList(request.path("layerDigests")),
                JsonNodes.asText(request.path("registryId"), null),
                region);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode layers = response.putArray("layers");
        for (EcrService.LayerAvailability layer : result.layers()) {
            ObjectNode n = layers.addObject();
            n.put("layerDigest", layer.layerDigest());
            n.put("layerAvailability", layer.availability());
            n.put("layerSize", layer.layerSize());
        }
        ArrayNode failures = response.putArray("failures");
        for (EcrService.LayerFailure failure : result.failures()) {
            ObjectNode n = failures.addObject();
            if (failure.layerDigest() != null) {
                n.put("layerDigest", failure.layerDigest());
            }
            n.put("failureCode", failure.failureCode());
            n.put("failureReason", failure.failureReason());
        }
        return Response.ok(response).build();
    }

    private Response handleGetDownloadUrlForLayer(JsonNode request, String region) {
        String digest = JsonNodes.asText(request.path("layerDigest"), null);
        String url = service.getDownloadUrlForLayer(
                JsonNodes.asText(request.path("repositoryName"), null),
                digest,
                JsonNodes.asText(request.path("registryId"), null),
                region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("downloadUrl", url);
        response.put("layerDigest", digest);
        return Response.ok(response).build();
    }

    private Response handleInitiateLayerUpload(JsonNode request, String region) {
        EcrService.LayerUpload upload = service.initiateLayerUpload(
                JsonNodes.asText(request.path("repositoryName"), null),
                JsonNodes.asText(request.path("registryId"), null),
                region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("uploadId", upload.uploadId());
        response.put("partSize", EcrLayerUploads.PART_SIZE);
        return Response.ok(response).build();
    }

    private Response handleUploadLayerPart(JsonNode request, String region) {
        String repositoryName = JsonNodes.asText(request.path("repositoryName"), null);
        String uploadId = JsonNodes.asText(request.path("uploadId"), null);
        String registryId = JsonNodes.asText(request.path("registryId"), null);
        long lastByte = service.uploadLayerPart(repositoryName, uploadId,
                parseLong(request.path("partFirstByte"), "partFirstByte"),
                parseLong(request.path("partLastByte"), "partLastByte"),
                parseBlob(request.path("layerPartBlob")),
                registryId, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("registryId", service.registryIdFor(registryId));
        response.put("repositoryName", repositoryName);
        response.put("uploadId", uploadId);
        response.put("lastByteReceived", lastByte);
        return Response.ok(response).build();
    }

    private Response handleCompleteLayerUpload(JsonNode request, String region) {
        String repositoryName = JsonNodes.asText(request.path("repositoryName"), null);
        String uploadId = JsonNodes.asText(request.path("uploadId"), null);
        String registryId = JsonNodes.asText(request.path("registryId"), null);
        String digest = service.completeLayerUpload(repositoryName, uploadId,
                parseStringList(request.path("layerDigests")), registryId, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("registryId", service.registryIdFor(registryId));
        response.put("repositoryName", repositoryName);
        response.put("uploadId", uploadId);
        response.put("layerDigest", digest);
        return Response.ok(response).build();
    }

    private static List<RepositoryCreationTemplate.ExclusionFilter> exclusionFilters(JsonNode request) {
        JsonNode filters = request.path("imageTagMutabilityExclusionFilters");
        if (!filters.isArray()) {
            return null;
        }
        List<RepositoryCreationTemplate.ExclusionFilter> result = new ArrayList<>();
        filters.forEach(f -> result.add(new RepositoryCreationTemplate.ExclusionFilter(
                JsonNodes.asText(f.path("filterType"), null), JsonNodes.asText(f.path("filter"), null))));
        return result;
    }

    private static void writeTagMutability(ObjectNode response, Repository repo) {
        synchronized (repo) {
            response.put("imageTagMutability", repo.getImageTagMutability());
            writeExclusionFilters(response, repo.getImageTagMutabilityExclusionFilters());
        }
    }

    private static void writeExclusionFilters(ObjectNode response,
                                              List<RepositoryCreationTemplate.ExclusionFilter> filters) {
        if (filters != null && !filters.isEmpty()) {
            ArrayNode array = response.putArray("imageTagMutabilityExclusionFilters");
            filters.forEach(f -> array.addObject().put("filterType", f.filterType()).put("filter", f.filter()));
        }
    }

    private Response handlePutImageTagMutability(JsonNode request, String region) {
        String repo = JsonNodes.asText(request.path("repositoryName"), null);
        String registryId = JsonNodes.asText(request.path("registryId"), null);
        String mutability = JsonNodes.asText(request.path("imageTagMutability"), null);

        Repository updated = service.putImageTagMutability(repo, registryId, mutability,
                exclusionFilters(request), region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("registryId", updated.getRegistryId());
        response.put("repositoryName", updated.getRepositoryName());
        writeTagMutability(response, updated);
        return Response.ok(response).build();
    }

    private Response handleTagResource(JsonNode request, String region) {
        String resourceArn = JsonNodes.asText(request.path("resourceArn"), null);
        String repoName = service.repositoryNameForArn(resourceArn, region);
        Map<String, String> tags = parseTags(request.path("tags"));
        service.tagResource(repoName, accountFromArn(resourceArn), tags, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleUntagResource(JsonNode request, String region) {
        String resourceArn = JsonNodes.asText(request.path("resourceArn"), null);
        String repoName = service.repositoryNameForArn(resourceArn, region);
        List<String> keys = parseStringList(request.path("tagKeys"));
        service.untagResource(repoName, accountFromArn(resourceArn), keys, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleListTagsForResource(JsonNode request, String region) {
        String resourceArn = JsonNodes.asText(request.path("resourceArn"), null);
        String repoName = service.repositoryNameForArn(resourceArn, region);
        Map<String, String> tags = service.listTagsForResource(repoName, accountFromArn(resourceArn), region);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode arr = objectMapper.createArrayNode();
        for (Map.Entry<String, String> e : tags.entrySet()) {
            ObjectNode entry = objectMapper.createObjectNode();
            entry.put("Key", e.getKey());
            entry.put("Value", e.getValue());
            arr.add(entry);
        }
        response.set("tags", arr);
        return Response.ok(response).build();
    }

    // ============================================================
    // Lifecycle + repository policies
    // ============================================================

    private Response handlePutLifecyclePolicy(JsonNode request, String region) {
        String repo = JsonNodes.asText(request.path("repositoryName"), null);
        String registryId = JsonNodes.asText(request.path("registryId"), null);
        String text = JsonNodes.asText(request.path("lifecyclePolicyText"), null);
        Repository updated = service.putLifecyclePolicy(repo, registryId, text, region);
        return lifecycleResponse(updated);
    }

    private Response handleGetLifecyclePolicy(JsonNode request, String region) {
        String repo = JsonNodes.asText(request.path("repositoryName"), null);
        String registryId = JsonNodes.asText(request.path("registryId"), null);
        Repository r = service.getLifecyclePolicy(repo, registryId, region);
        ObjectNode response = lifecycleBody(r.getRegistryId(), r.getRepositoryName(), r.getLifecyclePolicyText());
        putLastEvaluatedAt(response, service.lifecyclePolicyEvaluatedAt(r, region));
        return Response.ok(response).build();
    }

    private Response handleDeleteLifecyclePolicy(JsonNode request, String region) {
        String repo = JsonNodes.asText(request.path("repositoryName"), null);
        String registryId = JsonNodes.asText(request.path("registryId"), null);
        EcrService.DeletedLifecyclePolicy deleted = service.deleteLifecyclePolicy(repo, registryId, region);
        ObjectNode response = lifecycleBody(deleted.registryId(), deleted.repositoryName(),
                deleted.lifecyclePolicyText());
        putLastEvaluatedAt(response, deleted.lastEvaluatedAt());
        return Response.ok(response).build();
    }

    private Response handleStartLifecyclePolicyPreview(JsonNode request, String region) {
        EcrService.LifecyclePolicyPreview preview = service.startLifecyclePolicyPreview(
                JsonNodes.asText(request.path("repositoryName"), null),
                JsonNodes.asText(request.path("registryId"), null),
                JsonNodes.asText(request.path("lifecyclePolicyText"), null), region);
        ObjectNode response = lifecycleBody(preview.registryId(), preview.repositoryName(),
                preview.lifecyclePolicyText());
        // Answered as the API reference's example answers; the preview is already complete when Get reads it.
        response.put("status", "IN_PROGRESS");
        return Response.ok(response).build();
    }

    private Response handleGetLifecyclePolicyPreview(JsonNode request, String region) {
        EcrService.LifecyclePolicyPreviewPage page = service.getLifecyclePolicyPreview(
                JsonNodes.asText(request.path("repositoryName"), null),
                JsonNodes.asText(request.path("registryId"), null), region,
                parseImageIds(request.path("imageIds")), tagStatus(request), parseImageMaxResults(request),
                parseImageNextToken(request));
        EcrService.LifecyclePolicyPreview preview = page.preview();
        ObjectNode response = lifecycleBody(preview.registryId(), preview.repositoryName(),
                preview.lifecyclePolicyText());
        response.put("status", "COMPLETE");
        if (page.nextToken() != null) {
            response.put("nextToken", page.nextToken());
        }
        ArrayNode results = response.putArray("previewResults");
        for (EcrService.LifecyclePolicyPreviewResult result : page.results()) {
            ObjectNode n = results.addObject();
            ArrayNode tags = n.putArray("imageTags");
            result.imageTags().forEach(tags::add);
            n.put("imageDigest", result.imageDigest());
            n.put("imagePushedAt", result.imagePushedAt().getEpochSecond());
            n.putObject("action").put("type", "EXPIRE");
            n.put("appliedRulePriority", result.appliedRulePriority());
            n.put("storageClass", "STANDARD");
        }
        response.putObject("summary").put("expiringImageTotalCount", preview.results().size());
        return Response.ok(response).build();
    }

    private Response lifecycleResponse(Repository r) {
        return Response.ok(lifecycleBody(r.getRegistryId(), r.getRepositoryName(), r.getLifecyclePolicyText()))
                .build();
    }

    private ObjectNode lifecycleBody(String registryId, String repositoryName, String lifecyclePolicyText) {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("registryId", registryId);
        response.put("repositoryName", repositoryName);
        if (lifecyclePolicyText != null) {
            response.put("lifecyclePolicyText", lifecyclePolicyText);
        }
        return response;
    }

    /** ECR answers with a time stamp before the policy is first applied, as Floci does with the epoch. */
    private static void putLastEvaluatedAt(ObjectNode response, Instant lastEvaluatedAt) {
        response.put("lastEvaluatedAt", lastEvaluatedAt != null ? lastEvaluatedAt.getEpochSecond() : 0L);
    }

    private Response handleSetRepositoryPolicy(JsonNode request, String region) {
        String repo = JsonNodes.asText(request.path("repositoryName"), null);
        String registryId = JsonNodes.asText(request.path("registryId"), null);
        String text = JsonNodes.asText(request.path("policyText"), null);
        Repository updated = service.setRepositoryPolicy(repo, registryId, text, region);
        return repoPolicyResponse(updated);
    }

    private Response handleGetRepositoryPolicy(JsonNode request, String region) {
        String repo = JsonNodes.asText(request.path("repositoryName"), null);
        String registryId = JsonNodes.asText(request.path("registryId"), null);
        Repository r = service.getRepositoryPolicy(repo, registryId, region);
        return repoPolicyResponse(r);
    }

    private Response handleDeleteRepositoryPolicy(JsonNode request, String region) {
        String repo = JsonNodes.asText(request.path("repositoryName"), null);
        String registryId = JsonNodes.asText(request.path("registryId"), null);
        Repository r = service.deleteRepositoryPolicy(repo, registryId, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("registryId", r.getRegistryId());
        response.put("repositoryName", r.getRepositoryName());
        return Response.ok(response).build();
    }

    private Response repoPolicyResponse(Repository r) {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("registryId", r.getRegistryId());
        response.put("repositoryName", r.getRepositoryName());
        if (r.getRepositoryPolicyText() != null) {
            response.put("policyText", service.repositoryPolicyAsKept(r));
        }
        return Response.ok(response).build();
    }

    // ============================================================
    // Builders / parsers
    // ============================================================

    private Response registryPolicyResponse(String policyText) {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("registryId", service.registryId());
        response.put("policyText", policyText);
        return Response.ok(response).build();
    }

    private Response handlePutReplicationConfiguration(JsonNode request, String region) {
        JsonNode config = request.path("replicationConfiguration");
        List<RegistrySettings.ReplicationRule> rules = new ArrayList<>();
        for (JsonNode rule : config.path("rules")) {
            List<RegistrySettings.ReplicationDestination> destinations = null;
            if (rule.path("destinations").isArray()) {
                destinations = new ArrayList<>();
                for (JsonNode d : rule.path("destinations")) {
                    destinations.add(new RegistrySettings.ReplicationDestination(
                            JsonNodes.asText(d.path("region"), null), JsonNodes.asText(d.path("registryId"), null)));
                }
            }
            RegistrySettings.DeleteReplication deletion = rule.has("deleteReplication")
                    ? new RegistrySettings.DeleteReplication(JsonNodes.asBoolean(rule.path("deleteReplication").path("enabled"), false))
                    : null;
            rules.add(new RegistrySettings.ReplicationRule(destinations,
                    rule.has("repositoryFilters") ? parseRepositoryFilters(rule.path("repositoryFilters")) : null,
                    deletion));
        }
        ObjectNode response = objectMapper.createObjectNode();
        response.set("replicationConfiguration",
                buildReplicationConfiguration(service.putReplicationConfiguration(rules, region)));
        return Response.ok(response).build();
    }

    private Response handleDescribeRegistry(String region) {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("registryId", service.registryId());
        response.set("replicationConfiguration", buildReplicationConfiguration(service.replicationRules(region)));
        return Response.ok(response).build();
    }

    private Response handlePutRegistryScanningConfiguration(JsonNode request, String region) {
        List<RegistrySettings.ScanningRule> rules = new ArrayList<>();
        for (JsonNode rule : request.path("rules")) {
            rules.add(new RegistrySettings.ScanningRule(JsonNodes.asText(rule.path("scanFrequency"), null),
                    rule.has("repositoryFilters") ? parseRepositoryFilters(rule.path("repositoryFilters")) : null));
        }
        RegistrySettings saved = service.putRegistryScanningConfiguration(
                JsonNodes.asText(request.path("scanType"), null), rules, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("registryScanningConfiguration", buildScanningConfiguration(saved));
        return Response.ok(response).build();
    }

    private Response handleGetRegistryScanningConfiguration(String region) {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("registryId", service.registryId());
        response.set("scanningConfiguration", buildScanningConfiguration(service.registryScanningConfiguration(region)));
        return Response.ok(response).build();
    }

    private Response handleRegisterPullTimeUpdateExclusion(JsonNode request, String region) {
        RegistrySettings.PullTimeUpdateExclusion exclusion = service.registerPullTimeUpdateExclusion(
                JsonNodes.asText(request.path("principalArn"), null), region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("principalArn", exclusion.principalArn());
        response.put("createdAt", EpochSeconds.fromInstant(exclusion.createdAt()));
        return Response.ok(response).build();
    }

    private Response handleListPullTimeUpdateExclusions(JsonNode request, String region) {
        PaginatedResult<String> page = service.listPullTimeUpdateExclusions(parseMaxResults(request.path("maxResults")),
                JsonNodes.asText(request.path("nextToken"), null), region);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("pullTimeUpdateExclusions", objectMapper.valueToTree(page.items()));
        if (page.nextToken() != null) {
            response.put("nextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    private static List<RegistrySettings.RepositoryFilter> parseRepositoryFilters(JsonNode node) {
        List<RegistrySettings.RepositoryFilter> filters = new ArrayList<>();
        for (JsonNode f : node) {
            filters.add(new RegistrySettings.RepositoryFilter(
                    JsonNodes.asText(f.path("filter"), null), JsonNodes.asText(f.path("filterType"), null)));
        }
        return filters;
    }

    private ObjectNode buildReplicationConfiguration(List<RegistrySettings.ReplicationRule> rules) {
        ObjectNode config = objectMapper.createObjectNode();
        ArrayNode out = config.putArray("rules");
        for (RegistrySettings.ReplicationRule rule : rules) {
            ObjectNode n = out.addObject();
            ArrayNode destinations = n.putArray("destinations");
            for (RegistrySettings.ReplicationDestination d : rule.destinations()) {
                destinations.addObject().put("region", d.region()).put("registryId", d.registryId());
            }
            if (rule.repositoryFilters() != null) {
                n.set("repositoryFilters", buildRepositoryFilters(rule.repositoryFilters()));
            }
            if (rule.deleteReplication() != null) {
                n.putObject("deleteReplication").put("enabled", rule.deleteReplication().enabled());
            }
        }
        return config;
    }

    private ObjectNode buildScanningConfiguration(RegistrySettings settings) {
        ObjectNode config = objectMapper.createObjectNode();
        config.put("scanType", settings.getScanType());
        ArrayNode out = config.putArray("rules");
        for (RegistrySettings.ScanningRule rule : settings.getScanningRules()) {
            ObjectNode n = out.addObject();
            n.put("scanFrequency", rule.scanFrequency());
            n.set("repositoryFilters", buildRepositoryFilters(rule.repositoryFilters()));
        }
        return config;
    }

    private ArrayNode buildRepositoryFilters(List<RegistrySettings.RepositoryFilter> filters) {
        ArrayNode out = objectMapper.createArrayNode();
        for (RegistrySettings.RepositoryFilter f : filters) {
            out.addObject().put("filter", f.filter()).put("filterType", f.filterType());
        }
        return out;
    }

    private ObjectNode buildImageIdentifier(ImageIdentifier id) {
        ObjectNode n = objectMapper.createObjectNode();
        if (id.getImageTag() != null) n.put("imageTag", id.getImageTag());
        if (id.getImageDigest() != null) n.put("imageDigest", id.getImageDigest());
        return n;
    }

    private ObjectNode buildPullThroughCacheRule(PullThroughCacheRule rule,
                                                 boolean includeUpstreamRegistry,
                                                 boolean includeUpdatedAt) {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("ecrRepositoryPrefix", rule.getEcrRepositoryPrefix());
        response.put("upstreamRegistryUrl", rule.getUpstreamRegistryUrl());
        response.put("createdAt", rule.getCreatedAt().getEpochSecond());
        response.put("registryId", rule.getRegistryId());
        if (rule.getCredentialArn() != null) {
            response.put("credentialArn", rule.getCredentialArn());
        }
        if (rule.getCustomRoleArn() != null) {
            response.put("customRoleArn", rule.getCustomRoleArn());
        }
        if (rule.getUpstreamRepositoryPrefix() != null) {
            response.put("upstreamRepositoryPrefix", rule.getUpstreamRepositoryPrefix());
        }
        if (includeUpstreamRegistry && rule.getUpstreamRegistry() != null) {
            response.put("upstreamRegistry", rule.getUpstreamRegistry());
        }
        if (includeUpdatedAt && rule.getUpdatedAt() != null) {
            response.put("updatedAt", rule.getUpdatedAt().getEpochSecond());
        }
        return response;
    }

    private ObjectNode buildImageDetail(ImageDetail d) {
        ObjectNode n = objectMapper.createObjectNode();
        n.put("registryId", d.getRegistryId());
        n.put("repositoryName", d.getRepositoryName());
        if (d.getImageDigest() != null) n.put("imageDigest", d.getImageDigest());
        ArrayNode tags = objectMapper.createArrayNode();
        for (String t : d.getImageTags()) tags.add(t);
        n.set("imageTags", tags);
        n.put("imageSizeInBytes", d.getImageSizeInBytes());
        // An image here always sits in standard storage: no lifecycle path archives one, so the status the
        // model reports for every described image is the one AWS reserves for images that can be pulled.
        n.put("imageStatus", "ACTIVE");
        if (d.getImagePushedAt() != null) {
            n.put("imagePushedAt", d.getImagePushedAt().getEpochSecond());
        }
        if (d.getImageManifestMediaType() != null) {
            n.put("imageManifestMediaType", d.getImageManifestMediaType());
        }
        if (d.getArtifactMediaType() != null) {
            n.put("artifactMediaType", d.getArtifactMediaType());
        }
        return n;
    }

    private ObjectNode buildImageFailure(ImageFailure f) {
        ObjectNode n = objectMapper.createObjectNode();
        if (f.getImageId() != null) n.set("imageId", buildImageIdentifier(f.getImageId()));
        if (f.getFailureCode() != null) n.put("failureCode", f.getFailureCode());
        if (f.getFailureReason() != null) n.put("failureReason", f.getFailureReason());
        return n;
    }

    private static List<ImageIdentifier> parseImageIds(JsonNode node) {
        List<ImageIdentifier> out = new ArrayList<>();
        if (node == null || node.isMissingNode() || node.isNull() || !node.isArray()) {
            return out;
        }
        node.forEach(e -> out.add(new ImageIdentifier(
                JsonNodes.asText(e.path("imageTag"), null),
                JsonNodes.asText(e.path("imageDigest"), null))));
        return out;
    }

    private static String accountFromArn(String arn) {
        return AwsArnUtils.accountOrDefault(arn, null);
    }

    private ObjectNode buildRepository(Repository repo) {
        ObjectNode n = objectMapper.createObjectNode();
        n.put("repositoryArn", repo.getRepositoryArn());
        n.put("registryId", repo.getRegistryId());
        n.put("repositoryName", repo.getRepositoryName());
        n.put("repositoryUri", repo.getRepositoryUri());
        if (repo.getCreatedAt() != null) {
            n.put("createdAt", repo.getCreatedAt().getEpochSecond());
        }
        writeTagMutability(n, repo);

        ObjectNode scanCfg = objectMapper.createObjectNode();
        scanCfg.put("scanOnPush", repo.isScanOnPush());
        n.set("imageScanningConfiguration", scanCfg);

        ObjectNode enc = objectMapper.createObjectNode();
        enc.put("encryptionType", repo.getEncryptionType());
        if (repo.getKmsKey() != null) {
            enc.put("kmsKey", repo.getKmsKey());
        }
        n.set("encryptionConfiguration", enc);
        return n;
    }

    // ──────────────────────────── Repository creation templates ────────────────────────────

    private Response handleCreateRepositoryCreationTemplate(JsonNode request, String region) {
        return templateResponse(service.createRepositoryCreationTemplate(parseTemplate(request), region));
    }

    private Response handleUpdateRepositoryCreationTemplate(JsonNode request, String region) {
        return templateResponse(service.updateRepositoryCreationTemplate(parseTemplate(request), region));
    }

    private Response handleDeleteRepositoryCreationTemplate(JsonNode request, String region) {
        return templateResponse(service.deleteRepositoryCreationTemplate(
                JsonNodes.asText(request.path("prefix"), null), region));
    }

    private Response handleDescribeRepositoryCreationTemplates(JsonNode request, String region) {
        JsonNode prefixesNode = request.path("prefixes");
        List<String> prefixes = prefixesNode.isMissingNode() || prefixesNode.isNull()
                ? null
                : parseStringList(prefixesNode);
        PaginatedResult<RepositoryCreationTemplate> result = service.describeRepositoryCreationTemplates(
                prefixes, parseMaxResults(request.path("maxResults")), JsonNodes.asText(request.path("nextToken"), null), region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("registryId", service.templateRegistryId());
        ArrayNode templates = response.putArray("repositoryCreationTemplates");
        result.items().forEach(t -> templates.add(buildTemplate(t)));
        if (result.nextToken() != null) {
            response.put("nextToken", result.nextToken());
        }
        return Response.ok(response).build();
    }

    private Response templateResponse(RepositoryCreationTemplate template) {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("registryId", service.templateRegistryId());
        response.set("repositoryCreationTemplate", buildTemplate(template));
        return Response.ok(response).build();
    }

    /** The template fields a request sets; each one it leaves out stays null. */
    private static RepositoryCreationTemplate parseTemplate(JsonNode request) {
        RepositoryCreationTemplate t = new RepositoryCreationTemplate();
        t.setPrefix(JsonNodes.asText(request.path("prefix"), null));
        t.setDescription(JsonNodes.asText(request.path("description"), null));
        JsonNode encryption = request.path("encryptionConfiguration");
        if (encryption.isObject()) {
            t.setEncryptionConfiguration(new RepositoryCreationTemplate.EncryptionConfiguration(
                    JsonNodes.asText(encryption.path("encryptionType"), null), JsonNodes.asText(encryption.path("kmsKey"), null)));
        }
        if (request.path("resourceTags").isArray()) {
            List<RepositoryCreationTemplate.ResourceTag> tags = new ArrayList<>();
            request.path("resourceTags").forEach(tag -> tags.add(new RepositoryCreationTemplate.ResourceTag(
                    JsonNodes.asText(tag.path("Key"), null), JsonNodes.asText(tag.path("Value"), null))));
            t.setResourceTags(tags);
        }
        t.setImageTagMutability(JsonNodes.asText(request.path("imageTagMutability"), null));
        t.setImageTagMutabilityExclusionFilters(exclusionFilters(request));
        t.setRepositoryPolicy(JsonNodes.asText(request.path("repositoryPolicy"), null));
        t.setLifecyclePolicy(JsonNodes.asText(request.path("lifecyclePolicy"), null));
        if (request.path("appliedFor").isArray()) {
            t.setAppliedFor(parseStringList(request.path("appliedFor")));
        }
        t.setCustomRoleArn(JsonNodes.asText(request.path("customRoleArn"), null));
        return t;
    }

    private ObjectNode buildTemplate(RepositoryCreationTemplate t) {
        ObjectNode n = objectMapper.createObjectNode();
        n.put("prefix", t.getPrefix());
        if (t.getDescription() != null) {
            n.put("description", t.getDescription());
        }
        if (t.getEncryptionConfiguration() != null) {
            ObjectNode enc = n.putObject("encryptionConfiguration");
            enc.put("encryptionType", t.getEncryptionConfiguration().encryptionType());
            if (t.getEncryptionConfiguration().kmsKey() != null) {
                enc.put("kmsKey", t.getEncryptionConfiguration().kmsKey());
            }
        }
        ArrayNode tags = n.putArray("resourceTags");
        if (t.getResourceTags() != null) {
            t.getResourceTags().forEach(tag -> tags.addObject().put("Key", tag.key()).put("Value", tag.value()));
        }
        if (t.getImageTagMutability() != null) {
            n.put("imageTagMutability", t.getImageTagMutability());
        }
        writeExclusionFilters(n, t.getImageTagMutabilityExclusionFilters());
        if (t.getRepositoryPolicy() != null) {
            n.put("repositoryPolicy", t.getRepositoryPolicy());
        }
        if (t.getLifecyclePolicy() != null) {
            n.put("lifecyclePolicy", t.getLifecyclePolicy());
        }
        ArrayNode appliedFor = n.putArray("appliedFor");
        if (t.getAppliedFor() != null) {
            t.getAppliedFor().forEach(appliedFor::add);
        }
        if (t.getCustomRoleArn() != null) {
            n.put("customRoleArn", t.getCustomRoleArn());
        }
        n.put("createdAt", t.getCreatedAt().getEpochSecond());
        n.put("updatedAt", t.getUpdatedAt().getEpochSecond());
        return n;
    }

    private static List<String> parseStringList(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull() || !node.isArray()) {
            return new ArrayList<>();
        }
        List<String> out = new ArrayList<>();
        node.forEach(n -> out.add(JsonNodes.asText(n)));
        return out;
    }

    private static Long parseLong(JsonNode node, String name) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (!node.isIntegralNumber() || !JsonNodes.canConvertToLong(node)) {
            throw new AwsException("InvalidParameterException", name + " must be an integer.", 400);
        }
        return JsonNodes.longValue(node);
    }

    private static byte[] parseBlob(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        try {
            return Base64.getDecoder().decode(JsonNodes.asText(node));
        } catch (IllegalArgumentException e) {
            throw new AwsException("InvalidParameterException", "layerPartBlob must be base64-encoded.", 400);
        }
    }

    private static Integer parseMaxResults(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (!node.isIntegralNumber() || !JsonNodes.canConvertToInt(node)) {
            throw new AwsException("InvalidParameterException", "maxResults must be an integer.", 400);
        }
        return JsonNodes.intValue(node);
    }

    private static Map<String, String> parseTags(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull() || !node.isArray()) {
            return new HashMap<>();
        }
        Map<String, String> tags = new HashMap<>();
        Iterator<JsonNode> it = node.values().iterator();
        while (it.hasNext()) {
            JsonNode entry = it.next();
            String key = JsonNodes.asText(entry.path("Key"), null);
            String value = JsonNodes.asText(entry.path("Value"), "");
            if (key != null) {
                tags.put(key, value);
            }
        }
        return tags;
    }
}
