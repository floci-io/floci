package io.floci.aws.services.ecr;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.EpochSeconds;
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
            "BatchGetRepositoryScanningConfiguration",
            "CreateRepositoryCreationTemplate", "UpdateRepositoryCreationTemplate",
            "DescribeRepositoryCreationTemplates", "DeleteRepositoryCreationTemplate",
            "ListImages", "DescribeImages");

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
            case "SetRepositoryPolicy" -> handleSetRepositoryPolicy(request, region);
            case "GetRepositoryPolicy" -> handleGetRepositoryPolicy(request, region);
            case "DeleteRepositoryPolicy" -> handleDeleteRepositoryPolicy(request, region);
            case "PutRegistryPolicy" -> registryPolicyResponse(
                    service.putRegistryPolicy(request.path("policyText").asString(null), region));
            case "GetRegistryPolicy" -> registryPolicyResponse(service.getRegistryPolicy(region));
            case "DeleteRegistryPolicy" -> registryPolicyResponse(service.deleteRegistryPolicy(region));
            case "PutReplicationConfiguration" -> handlePutReplicationConfiguration(request, region);
            case "DescribeRegistry" -> handleDescribeRegistry(region);
            case "PutRegistryScanningConfiguration" -> handlePutRegistryScanningConfiguration(request, region);
            case "GetRegistryScanningConfiguration" -> handleGetRegistryScanningConfiguration(region);
            case "RegisterPullTimeUpdateExclusion" -> handleRegisterPullTimeUpdateExclusion(request, region);
            case "DeregisterPullTimeUpdateExclusion" -> Response.ok(objectMapper.createObjectNode().put("principalArn",
                    service.deregisterPullTimeUpdateExclusion(request.path("principalArn").asString(null), region))).build();
            case "ListPullTimeUpdateExclusions" -> handleListPullTimeUpdateExclusions(request, region);
            default -> Response.status(400)
                    .entity(new AwsErrorResponse("UnsupportedOperation",
                            "Operation " + action + " is not supported."))
                    .build();
        };
    }

    private Response handleAccountSetting(JsonNode request, String region, boolean put) {
        String name = request.path("name").asString(null);
        String value = put ? service.putAccountSetting(name, request.path("value").asString(null), region)
                : service.getAccountSetting(name, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("name", name);
        response.put("value", value);
        return Response.ok(response).build();
    }

    private Response handleCreateRepository(JsonNode request, String region) {
        String repositoryName = request.path("repositoryName").asString(null);
        String registryId = request.path("registryId").asString(null);
        String tagMutability = request.path("imageTagMutability").asString(null);
        Boolean scanOnPush = request.path("imageScanningConfiguration").has("scanOnPush")
                ? request.path("imageScanningConfiguration").path("scanOnPush").asBoolean()
                : null;
        String encType = request.path("encryptionConfiguration").path("encryptionType").asString(null);
        String kmsKey = request.path("encryptionConfiguration").path("kmsKey").asString(null);
        Map<String, String> tags = parseTags(request.path("tags"));

        Repository repo = service.createRepository(repositoryName, registryId, tagMutability,
                scanOnPush, encType, kmsKey, tags, region);

        ObjectNode response = objectMapper.createObjectNode();
        response.set("repository", buildRepository(repo));
        return Response.ok(response).build();
    }

    private Response handleCreatePullThroughCacheRule(JsonNode request, String region) {
        PullThroughCacheRule rule = service.createPullThroughCacheRule(
                request.path("ecrRepositoryPrefix").asString(null),
                request.path("upstreamRegistryUrl").asString(null),
                request.path("registryId").asString(null),
                request.path("upstreamRegistry").asString(null),
                request.path("credentialArn").asString(null),
                request.path("customRoleArn").asString(null),
                request.path("upstreamRepositoryPrefix").asString(null),
                region);
        return Response.ok(buildPullThroughCacheRule(rule, true, false)).build();
    }

    private Response handleDescribePullThroughCacheRules(JsonNode request, String region) {
        JsonNode prefixesNode = request.path("ecrRepositoryPrefixes");
        List<String> prefixes = prefixesNode.isMissingNode() || prefixesNode.isNull()
                ? null
                : parseStringList(prefixesNode);
        PaginatedResult<PullThroughCacheRule> result = service.describePullThroughCacheRules(
                request.path("registryId").asString(null),
                prefixes,
                parseMaxResults(request.path("maxResults")),
                request.path("nextToken").asString(null),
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
                request.path("ecrRepositoryPrefix").asString(null),
                request.path("registryId").asString(null),
                region);
        return Response.ok(buildPullThroughCacheRule(rule, false, false)).build();
    }

    private Response handleUpdatePullThroughCacheRule(JsonNode request, String region) {
        PullThroughCacheRule rule = service.updatePullThroughCacheRule(
                request.path("ecrRepositoryPrefix").asString(null),
                request.path("registryId").asString(null),
                request.path("credentialArn").asString(null),
                request.path("customRoleArn").asString(null),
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
                request.path("ecrRepositoryPrefix").asString(null),
                request.path("registryId").asString(null),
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
        String registryId = request.path("registryId").asString(null);

        PaginatedResult<Repository> page = service.describeRepositories(names, registryId, region,
                parseMaxResults(request.path("maxResults")), request.path("nextToken").asString(null));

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

        String repositoryName = request.path("repositoryName").asString(null);
        String registryId = request.path("registryId").asString(null);
        JsonNode scanOnPushNode = scanningConfiguration.path("scanOnPush");
        if (!scanOnPushNode.isMissingNode()
                && !scanOnPushNode.isNull()
                && !scanOnPushNode.isBoolean()) {
            throw new AwsException("InvalidParameterException",
                    "scanOnPush must be a boolean", 400);
        }
        boolean scanOnPush = scanOnPushNode.asBoolean(false);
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
        String repositoryName = request.path("repositoryName").asString(null);
        String registryId = request.path("registryId").asString(null);
        boolean force = request.path("force").asBoolean(false);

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
        String repo = request.path("repositoryName").asString(null);
        String registryId = request.path("registryId").asString(null);
        JsonNode limit = request.get("maxResults");
        if (limit != null && !limit.isNull() && (!limit.isIntegralNumber() || !limit.canConvertToInt())) {
            throw new AwsException("InvalidParameterException", "maxResults must be between 1 and 1000", 400);
        }
        JsonNode token = request.get("nextToken");
        if (token != null && !token.isNull() && !token.isString()) {
            throw new AwsException("InvalidParameterException", "Invalid nextToken", 400);
        }
        Integer maxResults = request.hasNonNull("maxResults") ? limit.asInt() : null;
        PaginatedResult<ImageIdentifier> page = service.listImages(repo, registryId, region,
                maxResults, request.path("nextToken").asString(null), tagStatus(request));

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

    private static String tagStatus(JsonNode request) {
        return request.path("filter").path("tagStatus").asString(null);
    }

    private Response handleDescribeImages(JsonNode request, String region) {
        String repo = request.path("repositoryName").asString(null);
        String registryId = request.path("registryId").asString(null);
        List<ImageIdentifier> requested = parseImageIds(request.path("imageIds"));

        EcrService.DescribeImagesResult result = service.describeImages(repo, requested, registryId, region,
                tagStatus(request));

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
        return Response.ok(response).build();
    }

    private Response handleBatchGetImage(JsonNode request, String region) {
        String repo = request.path("repositoryName").asString(null);
        String registryId = request.path("registryId").asString(null);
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
        String repo = request.path("repositoryName").asString(null);
        String registryId = request.path("registryId").asString(null);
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
                request.path("repositoryName").asString(null),
                request.path("imageManifest").asString(null),
                request.path("imageManifestMediaType").asString(null),
                request.path("imageTag").asString(null),
                request.path("imageDigest").asString(null),
                request.path("registryId").asString(null),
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
                request.path("repositoryName").asString(null),
                parseStringList(request.path("layerDigests")),
                request.path("registryId").asString(null),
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
        String digest = request.path("layerDigest").asString(null);
        String url = service.getDownloadUrlForLayer(
                request.path("repositoryName").asString(null),
                digest,
                request.path("registryId").asString(null),
                region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("downloadUrl", url);
        response.put("layerDigest", digest);
        return Response.ok(response).build();
    }

    private Response handleInitiateLayerUpload(JsonNode request, String region) {
        EcrService.LayerUpload upload = service.initiateLayerUpload(
                request.path("repositoryName").asString(null),
                request.path("registryId").asString(null),
                region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("uploadId", upload.uploadId());
        response.put("partSize", EcrLayerUploads.PART_SIZE);
        return Response.ok(response).build();
    }

    private Response handleUploadLayerPart(JsonNode request, String region) {
        String repositoryName = request.path("repositoryName").asString(null);
        String uploadId = request.path("uploadId").asString(null);
        String registryId = request.path("registryId").asString(null);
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
        String repositoryName = request.path("repositoryName").asString(null);
        String uploadId = request.path("uploadId").asString(null);
        String registryId = request.path("registryId").asString(null);
        String digest = service.completeLayerUpload(repositoryName, uploadId,
                parseStringList(request.path("layerDigests")), registryId, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("registryId", service.registryIdFor(registryId));
        response.put("repositoryName", repositoryName);
        response.put("uploadId", uploadId);
        response.put("layerDigest", digest);
        return Response.ok(response).build();
    }

    private Response handlePutImageTagMutability(JsonNode request, String region) {
        String repo = request.path("repositoryName").asString(null);
        String registryId = request.path("registryId").asString(null);
        String mutability = request.path("imageTagMutability").asString(null);

        Repository updated = service.putImageTagMutability(repo, registryId, mutability, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("registryId", updated.getRegistryId());
        response.put("repositoryName", updated.getRepositoryName());
        response.put("imageTagMutability", updated.getImageTagMutability());
        return Response.ok(response).build();
    }

    private Response handleTagResource(JsonNode request, String region) {
        String resourceArn = request.path("resourceArn").asString(null);
        String repoName = repoNameFromArn(resourceArn);
        Map<String, String> tags = parseTags(request.path("tags"));
        service.tagResource(repoName, accountFromArn(resourceArn), tags, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleUntagResource(JsonNode request, String region) {
        String resourceArn = request.path("resourceArn").asString(null);
        String repoName = repoNameFromArn(resourceArn);
        List<String> keys = parseStringList(request.path("tagKeys"));
        service.untagResource(repoName, accountFromArn(resourceArn), keys, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleListTagsForResource(JsonNode request, String region) {
        String resourceArn = request.path("resourceArn").asString(null);
        String repoName = repoNameFromArn(resourceArn);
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
        String repo = request.path("repositoryName").asString(null);
        String registryId = request.path("registryId").asString(null);
        String text = request.path("lifecyclePolicyText").asString(null);
        Repository updated = service.putLifecyclePolicy(repo, registryId, text, region);
        return lifecycleResponse(updated);
    }

    private Response handleGetLifecyclePolicy(JsonNode request, String region) {
        String repo = request.path("repositoryName").asString(null);
        String registryId = request.path("registryId").asString(null);
        Repository r = service.getLifecyclePolicy(repo, registryId, region);
        ObjectNode response = lifecycleBody(r.getRegistryId(), r.getRepositoryName(), r.getLifecyclePolicyText());
        putLastEvaluatedAt(response, service.lifecyclePolicyEvaluatedAt(r, region));
        return Response.ok(response).build();
    }

    private Response handleDeleteLifecyclePolicy(JsonNode request, String region) {
        String repo = request.path("repositoryName").asString(null);
        String registryId = request.path("registryId").asString(null);
        EcrService.DeletedLifecyclePolicy deleted = service.deleteLifecyclePolicy(repo, registryId, region);
        ObjectNode response = lifecycleBody(deleted.registryId(), deleted.repositoryName(),
                deleted.lifecyclePolicyText());
        putLastEvaluatedAt(response, deleted.lastEvaluatedAt());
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
        String repo = request.path("repositoryName").asString(null);
        String registryId = request.path("registryId").asString(null);
        String text = request.path("policyText").asString(null);
        Repository updated = service.setRepositoryPolicy(repo, registryId, text, region);
        return repoPolicyResponse(updated);
    }

    private Response handleGetRepositoryPolicy(JsonNode request, String region) {
        String repo = request.path("repositoryName").asString(null);
        String registryId = request.path("registryId").asString(null);
        Repository r = service.getRepositoryPolicy(repo, registryId, region);
        return repoPolicyResponse(r);
    }

    private Response handleDeleteRepositoryPolicy(JsonNode request, String region) {
        String repo = request.path("repositoryName").asString(null);
        String registryId = request.path("registryId").asString(null);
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
            response.put("policyText", r.getRepositoryPolicyText());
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
                            d.path("region").asString(null), d.path("registryId").asString(null)));
                }
            }
            RegistrySettings.DeleteReplication deletion = rule.has("deleteReplication")
                    ? new RegistrySettings.DeleteReplication(rule.path("deleteReplication").path("enabled").asBoolean())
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
            rules.add(new RegistrySettings.ScanningRule(rule.path("scanFrequency").asString(null),
                    rule.has("repositoryFilters") ? parseRepositoryFilters(rule.path("repositoryFilters")) : null));
        }
        RegistrySettings saved = service.putRegistryScanningConfiguration(
                request.path("scanType").asString(null), rules, region);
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
                request.path("principalArn").asString(null), region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("principalArn", exclusion.principalArn());
        response.put("createdAt", EpochSeconds.fromInstant(exclusion.createdAt()));
        return Response.ok(response).build();
    }

    private Response handleListPullTimeUpdateExclusions(JsonNode request, String region) {
        PaginatedResult<String> page = service.listPullTimeUpdateExclusions(parseMaxResults(request.path("maxResults")),
                request.path("nextToken").asString(null), region);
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
                    f.path("filter").asString(null), f.path("filterType").asString(null)));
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
                e.path("imageTag").asString(null),
                e.path("imageDigest").asString(null))));
        return out;
    }

    private static String repoNameFromArn(String arn) {
        if (arn == null) return null;
        int idx = arn.indexOf(":repository/");
        return idx < 0 ? null : arn.substring(idx + ":repository/".length());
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
        n.put("imageTagMutability", repo.getImageTagMutability());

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
                request.path("prefix").asString(null), region));
    }

    private Response handleDescribeRepositoryCreationTemplates(JsonNode request, String region) {
        JsonNode prefixesNode = request.path("prefixes");
        List<String> prefixes = prefixesNode.isMissingNode() || prefixesNode.isNull()
                ? null
                : parseStringList(prefixesNode);
        PaginatedResult<RepositoryCreationTemplate> result = service.describeRepositoryCreationTemplates(
                prefixes, parseMaxResults(request.path("maxResults")), request.path("nextToken").asString(null), region);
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
        t.setPrefix(request.path("prefix").asString(null));
        t.setDescription(request.path("description").asString(null));
        JsonNode encryption = request.path("encryptionConfiguration");
        if (encryption.isObject()) {
            t.setEncryptionConfiguration(new RepositoryCreationTemplate.EncryptionConfiguration(
                    encryption.path("encryptionType").asString(null), encryption.path("kmsKey").asString(null)));
        }
        if (request.path("resourceTags").isArray()) {
            List<RepositoryCreationTemplate.ResourceTag> tags = new ArrayList<>();
            request.path("resourceTags").forEach(tag -> tags.add(new RepositoryCreationTemplate.ResourceTag(
                    tag.path("Key").asString(null), tag.path("Value").asString(null))));
            t.setResourceTags(tags);
        }
        t.setImageTagMutability(request.path("imageTagMutability").asString(null));
        if (request.path("imageTagMutabilityExclusionFilters").isArray()) {
            List<RepositoryCreationTemplate.ExclusionFilter> filters = new ArrayList<>();
            request.path("imageTagMutabilityExclusionFilters").forEach(f -> filters.add(
                    new RepositoryCreationTemplate.ExclusionFilter(
                            f.path("filterType").asString(null), f.path("filter").asString(null))));
            t.setImageTagMutabilityExclusionFilters(filters);
        }
        t.setRepositoryPolicy(request.path("repositoryPolicy").asString(null));
        t.setLifecyclePolicy(request.path("lifecyclePolicy").asString(null));
        if (request.path("appliedFor").isArray()) {
            t.setAppliedFor(parseStringList(request.path("appliedFor")));
        }
        t.setCustomRoleArn(request.path("customRoleArn").asString(null));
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
        if (t.getImageTagMutabilityExclusionFilters() != null && !t.getImageTagMutabilityExclusionFilters().isEmpty()) {
            ArrayNode filters = n.putArray("imageTagMutabilityExclusionFilters");
            t.getImageTagMutabilityExclusionFilters().forEach(f -> filters.addObject()
                    .put("filterType", f.filterType()).put("filter", f.filter()));
        }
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
        node.forEach(n -> out.add(n.asString()));
        return out;
    }

    private static Long parseLong(JsonNode node, String name) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (!node.isIntegralNumber() || !node.canConvertToLong()) {
            throw new AwsException("InvalidParameterException", name + " must be an integer.", 400);
        }
        return node.longValue();
    }

    private static byte[] parseBlob(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        try {
            return Base64.getDecoder().decode(node.asString());
        } catch (IllegalArgumentException e) {
            throw new AwsException("InvalidParameterException", "layerPartBlob must be base64-encoded.", 400);
        }
    }

    private static Integer parseMaxResults(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (!node.isIntegralNumber() || !node.canConvertToInt()) {
            throw new AwsException("InvalidParameterException", "maxResults must be an integer.", 400);
        }
        return node.intValue();
    }

    private static Map<String, String> parseTags(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull() || !node.isArray()) {
            return new HashMap<>();
        }
        Map<String, String> tags = new HashMap<>();
        Iterator<JsonNode> it = node.values().iterator();
        while (it.hasNext()) {
            JsonNode entry = it.next();
            String key = entry.path("Key").asString(null);
            String value = entry.path("Value").asString("");
            if (key != null) {
                tags.put(key, value);
            }
        }
        return tags;
    }
}
