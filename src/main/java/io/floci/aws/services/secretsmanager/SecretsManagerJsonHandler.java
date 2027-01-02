package io.floci.aws.services.secretsmanager;

import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JsonBooleanCoercion;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestShapeCheck;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.services.iam.IamActionRegistry;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.secretsmanager.model.Secret;
import io.floci.aws.services.secretsmanager.model.SecretVersion;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.StreamSupport;

@ApplicationScoped
public class SecretsManagerJsonHandler {

    /**
     * Secrets Manager's request bodies, from the vendored {@code aws/secretsmanager-request-shapes.json}, generated
     * from botocore's Secrets Manager model by {@code tools/aws/regen_secretsmanager_shapes.py}. Secrets Manager's own
     * wording for a boolean has not been measured, so a body is answered with {@link
     * RequestShapeCheck#UNMEASURED_WORDING}: only a boolean member's scalar is checked, and a structure, list or map of
     * the wrong kind is refused too.
     */
    private static final RequestShapeCheck.Operations SHAPES = new RequestShapeCheck.Operations(
            "aws/secretsmanager-request-shapes.json", "Secrets Manager request shapes",
            RequestShapeCheck.UNMEASURED_WORDING);

    private static final int MAX_FILTERS = 10;
    private static final int MAX_BATCH_SECRET_IDS = 20;
    private static final int MAX_RESOURCE_POLICY_LENGTH = 20480;
    // RotateSecret's member naming the rotation function, which the authorized-actions table keys what it needs on by.
    private static final String ROTATION_LAMBDA = "RotationLambdaARN";
    private static final String DEFAULT_POLICY = "default";
    /** What a request creating a cross-account replica can't include, its primary giving it. */
    private static final List<String> NOT_ON_REPLICA =
            List.of("SecretString", "SecretBinary", "Description", "AddReplicaRegions", "Type");
    private static final List<String> REPLICA_RESTRICTIONS =
            List.of("SameOrg", CrossAccountReplicator.NO_RESTRICTION);
    private static final String SORT_BY_CREATED_DATE = "created-date";
    private static final List<String> SORT_BY_VALUES =
            List.of(SORT_BY_CREATED_DATE, "last-accessed-date", "last-changed-date", "name");
    private static final List<String> SORT_ORDER_VALUES = List.of("asc", "desc");
    /** The Valid Values of Filter.Key in the AWS Filter reference, which both filtered actions share. */
    private static final List<String> FILTER_KEYS =
            List.of("description", "name", "tag-key", "tag-value", "primary-region", "owning-service", "all");

    private final SecretsManagerService service;
    private final ObjectMapper objectMapper;
    private final IamEnforcementFilter iamEnforcementFilter;
    private final SecretsManagerEventPublisher eventPublisher;

    @Inject
    public SecretsManagerJsonHandler(SecretsManagerService service, ObjectMapper objectMapper,
                                     IamEnforcementFilter iamEnforcementFilter,
                                     SecretsManagerEventPublisher eventPublisher) {
        this.service = service;
        this.objectMapper = objectMapper;
        this.iamEnforcementFilter = iamEnforcementFilter;
        this.eventPublisher = eventPublisher;
    }

    /** The secrets the service finds, random suffix included, for a caller naming the resources of a request. */
    public StoredResourceArns storedResourceArns() {
        return service;
    }

    /**
     * Handles a request that carries no caller credential of its own, such as an API Gateway
     * service integration. Checks that authorize the caller for a second resource have no caller to
     * authorize here, so they are skipped, as {@link IamEnforcementFilter} skips unsigned requests.
     */
    public Response handle(String action, JsonNode request, String region) {
        return handle(action, request, region, null);
    }

    /**
     * @param authorization the caller's credential as {@link IamEnforcementFilter#requestAuthorization}
     *                      reads it, used where an operation authorizes the caller for a second
     *                      resource
     */
    public Response handle(String action, JsonNode request, String region, String authorization) {
        Supplier<Response> served = switch (action) {
            case "CreateSecret" -> () -> handleCreateSecret(request, region);
            case "GetSecretValue" -> () -> handleGetSecretValue(request, region);
            case "PutSecretValue" -> () -> handlePutSecretValue(request, region);
            case "UpdateSecret" -> () -> handleUpdateSecret(request, region);
            case "DescribeSecret" -> () -> handleDescribeSecret(request, region);
            case "ListSecrets" -> () -> handleListSecrets(request, region);
            case "DeleteSecret" -> () -> handleDeleteSecret(request, region);
            case "RestoreSecret" -> () -> handleRestoreSecret(request, region);
            case "RotateSecret" -> () -> handleRotateSecret(action, request, region, authorization);
            case "CancelRotateSecret" -> () -> handleCancelRotateSecret(request, region);
            case "TagResource" -> () -> handleTagResource(request, region);
            case "UntagResource" -> () -> handleUntagResource(request, region);
            case "ListSecretVersionIds" -> () -> handleListSecretVersionIds(request, region);
            case "ListResourcePolicies" -> () -> handleListResourcePolicies(request, region);
            case "GetResourcePolicy" -> () -> handleGetResourcePolicy(request, region);
            case "GetRandomPassword" -> () -> handleGetRandomPassword(request, region);
            case "BatchGetSecretValue" -> () -> handleBatchGetSecretValue(action, request, region, authorization);
            case "DeleteResourcePolicy" -> () -> handleDeleteResourcePolicy(request, region);
            case "PutResourcePolicy" -> () -> handlePutResourcePolicy(request, region);
            case "UpdateSecretVersionStage" -> () -> handleUpdateSecretVersionStage(request, region);
            case "ValidateResourcePolicy" -> () -> handleValidateResourcePolicy(request, region);
            case "ReplicateSecretToRegions" -> () -> handleReplicateSecretToRegions(request, region);
            case "RemoveRegionsFromReplication" -> () -> handleRemoveRegionsFromReplication(request, region);
            case "StopReplicationToReplica" -> () -> handleStopReplicationToReplica(request, region);
            case "AssociateCrossAccountReplica" -> () -> handleAssociateCrossAccountReplica(request, region);
            case "DisassociateCrossAccountReplica" -> () -> handleDisassociateCrossAccountReplica(request, region);
            default -> null;
        };
        if (served == null) {
            return Response.status(400)
                    .entity(new AwsErrorResponse("UnsupportedOperation", "Operation " + action + " is not supported."))
                    .build();
        }
        // A number for a boolean, which IAM gives no condition key, is refused before anything reads it.
        SHAPES.checkKnown(action, request);
        Response response = CrossAccountReplicator.servedFor(authorization, served);
        if (response.getStatus() == 200 && ("PutSecretValue".equals(action) || "UpdateSecret".equals(action))) {
            eventPublisher.secretWritten(action, request, (JsonNode) response.getEntity(), region, authorization);
        }
        return response;
    }

    /**
     * BatchGetSecretValue, each secret it reads checked as the actions the authorized-actions table gives the
     * operation on each entry ({@link IamAuthorizedActions#perEntry}: "you must have secretsmanager:GetSecretValue for
     * each secret"), a secret the caller may not read answered in {@code Errors} while the others are returned, as
     * AWS does (aws-emulator-evaluation-suite, {@code
     * check_batch_get_secret_value_returns_partial_results_with_a_per_secret_error_for_a_denied_secret}).
     */
    private Response handleBatchGetSecretValue(String action, JsonNode request, String region,
                                               String authorization) {
        List<IamAuthorizedActions.PerEntry> perEntry = IamAuthorizedActions.perEntry(operationOf(action));
        if (!request.has("SecretIdList") && !request.has("Filters")) {
            return Response.status(400)
                    .entity(new AwsErrorResponse("InvalidParameterException", "You must specify either SecretIdList or Filters."))
                    .build();
        }

        if (request.has("SecretIdList") && request.has("Filters")) {
            return Response.status(400)
                    .entity(new AwsErrorResponse("InvalidParameterException", "You cannot specify both SecretIdList and Filters."))
                    .build();
        }

        List<SecretsManagerService.BatchSecretValue> values;
        List<SecretsManagerService.BatchGetSecretValueError> errors = List.of();
        String nextToken = null;

        if (request.has("SecretIdList")) {
            List<String> secretIdList = new ArrayList<>();
            request.path("SecretIdList").forEach(id -> secretIdList.add(JsonNodes.asText(id)));
            if (secretIdList.size() > MAX_BATCH_SECRET_IDS) {
                return Response.status(400)
                        .entity(new AwsErrorResponse("InvalidParameterException",
                                "SecretIdList can contain at most " + MAX_BATCH_SECRET_IDS + " items."))
                        .build();
            }
            SecretsManagerService.BatchGetSecretValueResult result = service.batchGetSecretValue(secretIdList,
                    region, secret -> authorizeEntry(authorization, perEntry, secret.getArn()));
            values = result.values();
            errors = result.errors();
        } else {
            // Validate paging inputs before the service scans and filters the whole store.
            int maxResults = maxResults(request, 20, 20);

            int startIndex = 0;
            if (request.has("NextToken")) {
                try {
                    startIndex = Integer.parseInt(JsonNodes.asText(request.path("NextToken")));
                    if (startIndex < 0) {
                        throw new NumberFormatException("negative NextToken");
                    }
                } catch (NumberFormatException e) {
                    return Response.status(400)
                            .entity(new AwsErrorResponse("InvalidNextTokenException", "The NextToken value is invalid."))
                            .build();
                }
            }

            List<SecretsManagerService.Filter> filters = parseFilters(request);
            if (filters.size() > MAX_FILTERS) {
                return Response.status(400)
                        .entity(new AwsErrorResponse("InvalidParameterException",
                                "Filters can contain at most " + MAX_FILTERS + " items."))
                        .build();
            }

            List<SecretsManagerService.BatchSecretValue> allFilteredValues =
                    service.batchGetSecretValueByFilters(filters, region);

            if (startIndex > allFilteredValues.size()) {
                values = List.of();
            } else {
                int endIndex = Math.min(startIndex + maxResults, allFilteredValues.size());
                values = allFilteredValues.subList(startIndex, endIndex);
                if (endIndex < allFilteredValues.size()) {
                    nextToken = String.valueOf(endIndex);
                }
            }
            // A secret of the page the caller may not read is answered in Errors under its ARN.
            List<SecretsManagerService.BatchSecretValue> readable = new ArrayList<>();
            List<SecretsManagerService.BatchGetSecretValueError> refused = new ArrayList<>();
            for (SecretsManagerService.BatchSecretValue value : values) {
                try {
                    authorizeEntry(authorization, perEntry, value.arn());
                    readable.add(value);
                } catch (AwsException e) {
                    refused.add(new SecretsManagerService.BatchGetSecretValueError(value.arn(), e.getErrorCode(),
                            e.getMessage()));
                }
            }
            values = readable;
            errors = refused;
        }

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode secretValues = objectMapper.createArrayNode();
        for (SecretsManagerService.BatchSecretValue value : values) {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("ARN", value.arn());
            node.put("Name", value.name());
            node.put("VersionId", value.versionId());
            if (value.secretString() != null) {
                node.put("SecretString", value.secretString());
            }
            if (value.secretBinary() != null) {
                node.put("SecretBinary", value.secretBinary());
            }
            if (value.createdDate() != null) {
                node.put("CreatedDate", EpochSeconds.fromInstant(value.createdDate()));
            }
            putVersionStages(node, value.versionStages());
            secretValues.add(node);
        }
        response.set("SecretValues", secretValues);

        ArrayNode errorNodes = objectMapper.createArrayNode();
        for (SecretsManagerService.BatchGetSecretValueError error : errors) {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("SecretId", error.secretId());
            node.put("ErrorCode", error.errorCode());
            node.put("Message", error.message());
            errorNodes.add(node);
        }
        response.set("Errors", errorNodes);

        if (nextToken != null) {
            response.put("NextToken", nextToken);
        }
        return Response.ok(response).build();
    }

    private Response handleCreateSecret(JsonNode request, String region) {
        String name = JsonNodes.asText(request.path("Name"));
        SecretsManagerService.validateSecretName(name);
        String secretString = request.has("SecretString") ? JsonNodes.asText(request.path("SecretString")) : null;
        String secretBinary = request.has("SecretBinary") ? JsonNodes.asText(request.path("SecretBinary")) : null;
        String description = request.has("Description") ? JsonNodes.asText(request.path("Description")) : null;
        String kmsKeyId = request.has("KmsKeyId") ? JsonNodes.asText(request.path("KmsKeyId")) : null;
        String clientRequestToken = request.hasNonNull("ClientRequestToken")
                ? JsonNodes.asText(request.path("ClientRequestToken")) : null;
        List<Secret.Tag> tags = parseTags(request);
        if (request.hasNonNull("CrossAccountPrimaryARN")) {
            NOT_ON_REPLICA.stream().filter(request::hasNonNull).findFirst().ifPresent(member -> {
                throw new AwsException("InvalidParameterException",
                        "You can't specify " + member + " when you specify CrossAccountPrimaryARN.", 400);
            });
            Secret replica = service.createCrossAccountReplica(name,
                    JsonNodes.asText(request.path("CrossAccountPrimaryARN")), kmsKeyId, tags, clientRequestToken,
                    region);
            return Response.ok(objectMapper.createObjectNode().put("ARN", replica.getArn())
                    .put("Name", replica.getName())).build();
        }

        Secret secret = service.createSecret(name, secretString, secretBinary, description, kmsKeyId,
                tags, null, clientRequestToken, region);

        // AddReplicaRegions is the same work ReplicateSecretToRegions does, so the secret is
        // created first and then replicated, exactly as AWS documents the combined call.
        List<SecretsManagerService.ReplicaRegion> replicaRegions = parseReplicaRegions(request);
        if (!replicaRegions.isEmpty()) {
            secret = service.replicateSecretToRegions(secret.getArn(), replicaRegions,
                    JsonBooleanCoercion.checked(request.path("ForceOverwriteReplicaSecret")), region);
        }

        ObjectNode response = objectMapper.createObjectNode();
        response.put("ARN", secret.getArn());
        response.put("Name", secret.getName());
        if (secret.getCurrentVersionId() != null) {
            response.put("VersionId", secret.getCurrentVersionId());
        }
        if (!replicaRegions.isEmpty()) {
            response.set("ReplicationStatus", replicationStatusNode(secret));
        }
        return Response.ok(response).build();
    }

    private Response handleGetSecretValue(JsonNode request, String region) {
        String secretId = JsonNodes.asText(request.path("SecretId"));
        String versionId = request.has("VersionId") ? JsonNodes.asText(request.path("VersionId")) : null;
        String versionStage = request.has("VersionStage") ? JsonNodes.asText(request.path("VersionStage")) : null;

        Secret secret = service.describeSecret(secretId, region);
        SecretVersion version = service.getSecretValue(secretId, versionId, versionStage, region);

        ObjectNode response = objectMapper.createObjectNode();
        response.put("ARN", secret.getArn());
        response.put("Name", secret.getName());
        response.put("VersionId", version.getVersionId());
        if (version.getSecretString() != null) {
            response.put("SecretString", version.getSecretString());
        }
        if (version.getSecretBinary() != null) {
            response.put("SecretBinary", version.getSecretBinary());
        }
        if (version.getCreatedDate() != null) {
            response.put("CreatedDate", EpochSeconds.fromInstant(version.getCreatedDate()));
        }
        putVersionStages(response, version.getVersionStages());
        return Response.ok(response).build();
    }

    private Response handlePutSecretValue(JsonNode request, String region) {
        String secretId = JsonNodes.asText(request.path("SecretId"));
        String secretString = request.has("SecretString") ? JsonNodes.asText(request.path("SecretString")) : null;
        String secretBinary = request.has("SecretBinary") ? JsonNodes.asText(request.path("SecretBinary")) : null;
        String clientRequestToken = request.has("ClientRequestToken") ? JsonNodes.asText(request.path("ClientRequestToken")) : null;

        // AWS: "You must include SecretBinary or SecretString, but not both." The service allows
        // neither, because that is how a rotation stages an empty AWSPENDING placeholder
        // internally, so the wire API is where a valueless request has to be refused.
        if (secretString == null && secretBinary == null) {
            throw new AwsException("InvalidParameterException",
                    "You must specify either SecretString or SecretBinary.", 400);
        }

        List<String> versionStages = request.has("VersionStages") && request.path("VersionStages").isArray()
                ? StreamSupport.stream(request.path("VersionStages").spliterator(), false).map(JsonNodes::asText).toList()
                : null;

        Secret secret = service.describeSecret(secretId, region);
        SecretVersion version = service.putSecretValue(secretId, secretString, secretBinary, clientRequestToken, region, versionStages);

        ObjectNode response = objectMapper.createObjectNode();
        response.put("ARN", secret.getArn());
        response.put("Name", secret.getName());
        response.put("VersionId", version.getVersionId());
        putVersionStages(response, version.getVersionStages());
        return Response.ok(response).build();
    }

    private Response handleUpdateSecret(JsonNode request, String region) {
        String secretId = JsonNodes.asText(request.path("SecretId"));
        String description = request.has("Description") ? JsonNodes.asText(request.path("Description")) : null;
        String kmsKeyId = request.has("KmsKeyId") ? JsonNodes.asText(request.path("KmsKeyId")) : null;
        String secretString = request.has("SecretString") ? JsonNodes.asText(request.path("SecretString")) : null;
        String secretBinary = request.has("SecretBinary") ? JsonNodes.asText(request.path("SecretBinary")) : null;
        if (secretString != null && secretBinary != null) {
            throw new AwsException("InvalidParameterException",
                    "You can't specify both SecretString and SecretBinary in the same request.", 400);
        }

        Secret existing = service.describeSecret(secretId, region);
        SecretsManagerService.throwIfServiceManaged(existing);

        // UpdateSecret, unlike PutSecretValue and CreateSecret, is NOT idempotent: AWS errors
        // when the token names a version that already exists, because an existing version can
        // never be modified. PutSecretValue below would happily treat it as a no-op retry.
        String clientRequestToken = request.hasNonNull("ClientRequestToken")
                ? JsonNodes.asText(request.path("ClientRequestToken")) : null;
        if (clientRequestToken != null && existing.getVersions() != null
                && existing.getVersions().containsKey(clientRequestToken)) {
            throw new AwsException("ResourceExistsException",
                    "The ClientRequestToken " + clientRequestToken
                            + " already names a version of this secret. You can't modify an existing "
                            + "version, only create a new one.", 400);
        }

        Secret secret = service.updateSecret(secretId, description, kmsKeyId, region);

        String versionId = null;
        if (secretString != null || secretBinary != null) {
            SecretVersion version = service.putSecretValue(secretId, secretString, secretBinary,
                    clientRequestToken != null ? clientRequestToken : UUID.randomUUID().toString(),
                    region, null);
            versionId = version.getVersionId();
        }

        ObjectNode response = objectMapper.createObjectNode();
        response.put("ARN", secret.getArn());
        response.put("Name", secret.getName());
        if (versionId != null) {
            response.put("VersionId", versionId);
        }
        return Response.ok(response).build();
    }

    private Response handleDescribeSecret(JsonNode request, String region) {
        String secretId = JsonNodes.asText(request.path("SecretId"));
        Secret secret = service.describeSecret(secretId, region);

        ObjectNode response = objectMapper.createObjectNode();
        response.put("ARN", secret.getArn());
        response.put("Name", secret.getName());
        if (secret.getDescription() != null) {
            response.put("Description", secret.getDescription());
        }
        if (secret.getKmsKeyId() != null) {
            response.put("KmsKeyId", secret.getKmsKeyId());
        }
        if (secret.isRotationConfigured()) {
            response.put("RotationEnabled", secret.isRotationEnabled());
        }
        if (secret.getRotationLambdaArn() != null) {
            response.put("RotationLambdaARN", secret.getRotationLambdaArn());
        }
        if (secret.getRotationRules() != null) {
            response.set("RotationRules", rotationRulesNode(secret.getRotationRules()));
        }
        if (secret.getLastRotatedDate() != null) {
            response.put("LastRotatedDate", EpochSeconds.fromInstant(secret.getLastRotatedDate()));
        }

        Instant nextRotationDate = nextRotationDate(secret);
        if (nextRotationDate != null) {
            response.put("NextRotationDate", EpochSeconds.fromInstant(nextRotationDate));
        }
        if (secret.getCreatedDate() != null) {
            response.put("CreatedDate", EpochSeconds.fromInstant(secret.getCreatedDate()));
        }
        if (secret.getLastChangedDate() != null) {
            response.put("LastChangedDate", EpochSeconds.fromInstant(secret.getLastChangedDate()));
        }
        if (secret.getLastAccessedDate() != null) {
            response.put("LastAccessedDate", EpochSeconds.fromInstant(secret.getLastAccessedDate()));
        }
        if (secret.getDeletedDate() != null) {
            response.put("DeletedDate", EpochSeconds.fromInstant(secret.getDeletedDate()));
        }
        if (secret.getOwningService() != null) {
            response.put("OwningService", secret.getOwningService());
        }

        // PrimaryRegion is a multi-region-only field: AWS returns only fields "that have a
        // value", and a standalone secret carries none. A replica points back at its primary's
        // region; a primary that has replicas reports its own.
        if (secret.isReplica()) {
            response.put("PrimaryRegion", secret.getPrimaryRegion());
        } else if (isReplicated(secret)) {
            response.put("PrimaryRegion", region);
            response.set("ReplicationStatus", replicationStatusNode(secret));
        }
        if (secret.getCrossAccountReplica() != null) {
            response.putArray("CrossAccountReplicas").add(withValues(secret.getCrossAccountReplica()));
        }
        if (secret.getCrossAccountPrimary() != null) {
            response.set("CrossAccountPrimary", withValues(secret.getCrossAccountPrimary()));
        }
        response.set("Tags", tagsNode(secret));
        putVersionStages(response, "VersionIdsToStages", secret);
        return Response.ok(response).build();
    }

    /** A side of a cross-account link as DescribeSecret answers it, a member with no value left out. */
    private ObjectNode withValues(Object link) {
        ObjectNode node = objectMapper.valueToTree(link);
        node.removeNulls();
        return node;
    }

    private static Comparator<Secret> sortComparator(String sortBy) {
        Comparator<Secret> comparator = switch (sortBy) {
            case "name" -> Comparator.comparing(Secret::getName, Comparator.nullsLast(Comparator.naturalOrder()));
            case "last-accessed-date" -> Comparator.comparing(Secret::getLastAccessedDate,
                    Comparator.nullsLast(Comparator.naturalOrder()));
            case "last-changed-date" -> Comparator.comparing(Secret::getLastChangedDate,
                    Comparator.nullsLast(Comparator.naturalOrder()));
            default -> Comparator.comparing(Secret::getCreatedDate,
                    Comparator.nullsLast(Comparator.naturalOrder()));
        };
        return comparator.thenComparing(Secret::getName, Comparator.nullsLast(Comparator.naturalOrder()));
    }

    /**
     * The rotation date AWS reports: the one explicitly stored, otherwise the one implied by
     * {@code AutomaticallyAfterDays}. Null when rotation is off, which is what AWS returns.
     */
    private static Instant nextRotationDate(Secret secret) {
        if (secret.getNextRotationDate() != null) {
            return secret.getNextRotationDate();
        }
        if (!secret.isRotationEnabled() || secret.getRotationRules() == null
                || secret.getRotationRules().automaticallyAfterDays() == null) {
            return null;
        }
        Instant lastRotated = secret.getLastRotatedDate() != null
                ? secret.getLastRotatedDate() : secret.getCreatedDate();
        return lastRotated == null ? null
                : lastRotated.plusSeconds((long) secret.getRotationRules().automaticallyAfterDays() * 86400);
    }

    private ObjectNode rotationRulesNode(Secret.RotationRules rules) {
        ObjectNode node = objectMapper.createObjectNode();
        if (rules.automaticallyAfterDays() != null) {
            node.put("AutomaticallyAfterDays", rules.automaticallyAfterDays());
        }
        if (rules.duration() != null) {
            node.put("Duration", rules.duration());
        }
        if (rules.scheduleExpression() != null) {
            node.put("ScheduleExpression", rules.scheduleExpression());
        }
        return node;
    }

    private ArrayNode tagsNode(Secret secret) {
        ArrayNode tagsArray = objectMapper.createArrayNode();
        if (secret.getTags() != null) {
            for (Secret.Tag tag : secret.getTags()) {
                ObjectNode tagNode = objectMapper.createObjectNode();
                tagNode.put("Key", tag.key());
                tagNode.put("Value", tag.value());
                tagsArray.add(tagNode);
            }
        }
        return tagsArray;
    }

    /**
     * Sets the version-id to staging-label map. DescribeSecret calls it {@code VersionIdsToStages} and
     * ListSecrets calls it {@code SecretVersionsToStages}; the shape is identical. AWS leaves the field
     * out for a secret with no staged version, such as one created without a value.
     */
    private void putVersionStages(ObjectNode node, String field, Secret secret) {
        ObjectNode versionStages = versionStagesNode(secret);
        if (!versionStages.isEmpty()) {
            node.set(field, versionStages);
        }
    }

    private ObjectNode versionStagesNode(Secret secret) {
        ObjectNode versionIdsToStages = objectMapper.createObjectNode();
        if (secret.getVersions() != null) {
            for (Map.Entry<String, SecretVersion> entry : secret.getVersions().entrySet()) {
                List<String> stages = entry.getValue().getVersionStages();
                // A version with every staging label stripped is deprecated - AWS lists only
                // versions "that have staging labels attached" and never an empty array.
                if (stages == null || stages.isEmpty()) {
                    continue;
                }
                ArrayNode stagesArray = objectMapper.createArrayNode();
                stages.forEach(stagesArray::add);
                versionIdsToStages.set(entry.getKey(), stagesArray);
            }
        }
        return versionIdsToStages;
    }

    /**
     * Parses the request's {@code Filters} array, shared by BatchGetSecretValue and ListSecrets. A filter
     * whose key is absent or {@code null} is an invalid parameter, whereas a key the request does carry, but
     * which is outside the Filter reference, breaks the shape's own constraint, which is what AWS's
     * validation layer reports.
     */
    private List<SecretsManagerService.Filter> parseFilters(JsonNode request) {
        List<SecretsManagerService.Filter> filters = new ArrayList<>();
        JsonNode filtersNode = request.path("Filters");
        if (filtersNode.isArray()) {
            int position = 0;
            for (JsonNode f : filtersNode) {
                position++;
                String key = JsonNodes.asText(f.path("Key"), null);
                if (key == null) {
                    throw new AwsException("InvalidParameterException", "Invalid filter key.", 400);
                }
                if (!FILTER_KEYS.contains(key)) {
                    throw SmithyValidationErrors.validationException(SmithyValidationErrors.notInEnum(
                            key, "filters." + position + ".member.key", FILTER_KEYS));
                }
                List<String> filterValues = new ArrayList<>();
                f.path("Values").forEach(v -> filterValues.add(JsonNodes.asText(v)));
                filters.add(new SecretsManagerService.Filter(key, filterValues));
            }
        }
        return filters;
    }

    private Response handleListSecrets(JsonNode request, String region) {
        List<SecretsManagerService.Filter> filters = parseFilters(request);
        if (filters.size() > MAX_FILTERS) {
            return Response.status(400)
                    .entity(new AwsErrorResponse("InvalidParameterException",
                            "Filters can contain at most " + MAX_FILTERS + " items."))
                    .build();
        }

        // Neither member is required, so leaving one out is not a violation: SortBy falls back to the
        // created-date listing the reference documents, and SortOrder to ascending, which is our own
        // choice. Only a value the request actually sends can break the Valid Values constraint.
        String sortBy = request.hasNonNull("SortBy") ? JsonNodes.asText(request.path("SortBy")) : SORT_BY_CREATED_DATE;
        if (!SORT_BY_VALUES.contains(sortBy)) {
            throw SmithyValidationErrors.validationException(
                    SmithyValidationErrors.notInEnum(sortBy, "sortBy", SORT_BY_VALUES));
        }

        String sortOrder = request.hasNonNull("SortOrder") ? JsonNodes.asText(request.path("SortOrder")) : "asc";
        if (!SORT_ORDER_VALUES.contains(sortOrder)) {
            throw SmithyValidationErrors.validationException(
                    SmithyValidationErrors.notInEnum(sortOrder, "sortOrder", SORT_ORDER_VALUES));
        }

        boolean includePlannedDeletion = JsonBooleanCoercion.checked(request.path("IncludePlannedDeletion"));
        List<Secret> secrets = new ArrayList<>(service.listSecrets(region, filters, includePlannedDeletion));

        // AWS lists secrets by CreatedDate when SortBy is absent. Whatever the key, name breaks
        // ties so offset-based pagination stays stable across calls.
        Comparator<Secret> comparator = sortComparator(sortBy);
        secrets.sort("desc".equals(sortOrder) ? comparator.reversed() : comparator);

        // MaxResults is constrained to 1-100; when absent the full result set is returned.
        int maxResults = maxResults(request, 100, secrets.size());

        // NextToken is an opaque offset into the sorted secret list.
        int offset = 0;
        if (request.hasNonNull("NextToken")) {
            try {
                offset = Integer.parseInt(JsonNodes.asText(request.path("NextToken")));
                if (offset < 0) {
                    throw new NumberFormatException();
                }
            } catch (NumberFormatException e) {
                return Response.status(400)
                        .entity(new AwsErrorResponse("InvalidNextTokenException", "Invalid NextToken"))
                        .build();
            }
        }
        offset = Math.min(offset, secrets.size());
        int end = Math.min(secrets.size(), offset + maxResults);
        List<Secret> page = secrets.subList(offset, end);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode secretList = objectMapper.createArrayNode();
        for (Secret secret : page) {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("ARN", secret.getArn());
            node.put("Name", secret.getName());
            if (secret.getDescription() != null) {
                node.put("Description", secret.getDescription());
            }
            if (secret.getKmsKeyId() != null) {
                node.put("KmsKeyId", secret.getKmsKeyId());
            }
            if (secret.isRotationConfigured()) {
                node.put("RotationEnabled", secret.isRotationEnabled());
            }
            if (secret.getRotationLambdaArn() != null) {
                node.put("RotationLambdaARN", secret.getRotationLambdaArn());
            }
            if (secret.getRotationRules() != null) {
                node.set("RotationRules", rotationRulesNode(secret.getRotationRules()));
            }
            if (secret.getLastRotatedDate() != null) {
                node.put("LastRotatedDate", EpochSeconds.fromInstant(secret.getLastRotatedDate()));
            }
            Instant nextRotation = nextRotationDate(secret);
            if (nextRotation != null) {
                node.put("NextRotationDate", EpochSeconds.fromInstant(nextRotation));
            }
            if (secret.getCreatedDate() != null) {
                node.put("CreatedDate", EpochSeconds.fromInstant(secret.getCreatedDate()));
            }
            if (secret.getLastChangedDate() != null) {
                node.put("LastChangedDate", EpochSeconds.fromInstant(secret.getLastChangedDate()));
            }
            if (secret.getLastAccessedDate() != null) {
                node.put("LastAccessedDate", EpochSeconds.fromInstant(secret.getLastAccessedDate()));
            }
            if (secret.getDeletedDate() != null) {
                node.put("DeletedDate", EpochSeconds.fromInstant(secret.getDeletedDate()));
            }
            if (secret.getOwningService() != null) {
                node.put("OwningService", secret.getOwningService());
            }
            if (secret.isReplica()) {
                node.put("PrimaryRegion", secret.getPrimaryRegion());
            } else if (isReplicated(secret)) {
                node.put("PrimaryRegion", region);
                node.set("ReplicationStatus", replicationStatusNode(secret));
            }
            node.set("Tags", tagsNode(secret));
            putVersionStages(node, "SecretVersionsToStages", secret);
            secretList.add(node);
        }
        response.set("SecretList", secretList);
        if (end < secrets.size()) {
            response.put("NextToken", String.valueOf(end));
        }
        return Response.ok(response).build();
    }

    private Response handleDeleteSecret(JsonNode request, String region) {
        String secretId = JsonNodes.asText(request.path("SecretId"));
        boolean forceDelete = JsonBooleanCoercion.checked(request.path("ForceDeleteWithoutRecovery"));
        Integer recoveryWindowInDays = request.hasNonNull("RecoveryWindowInDays")
                ? JsonNodes.asInt(request.path("RecoveryWindowInDays"), 0) : null;

        Secret secret = service.deleteSecret(secretId, recoveryWindowInDays, forceDelete, region);

        ObjectNode response = objectMapper.createObjectNode();
        response.put("ARN", secret.getArn());
        response.put("Name", secret.getName());
        if (secret.getDeletedDate() != null) {
            response.put("DeletionDate", EpochSeconds.fromInstant(secret.getDeletedDate()));
        }
        return Response.ok(response).build();
    }

    private Response handleRestoreSecret(JsonNode request, String region) {
        String secretId = JsonNodes.asText(request.path("SecretId"));
        Secret secret = service.restoreSecret(secretId, region);

        ObjectNode response = objectMapper.createObjectNode();
        response.put("ARN", secret.getArn());
        response.put("Name", secret.getName());
        return Response.ok(response).build();
    }

    private Response handleRotateSecret(String action, JsonNode request, String region, String authorization) {
        String secretId = JsonNodes.asText(request.path("SecretId"));
        String clientRequestToken = request.has("ClientRequestToken") ? JsonNodes.asText(request.path("ClientRequestToken")) : UUID.randomUUID().toString();
        
        String lambdaArn = request.has(ROTATION_LAMBDA) ? JsonNodes.asText(request.path(ROTATION_LAMBDA)) : null;
                          
        boolean rotateImmediately = true;
        if (request.has("RotateImmediately")) {
            rotateImmediately = JsonBooleanCoercion.checked(request.path("RotateImmediately"));
        }

        Secret.RotationRules rotationRules = null;
        JsonNode rulesNode = request.has("RotationRules") ? request.path("RotationRules") : null;
        
        if (rulesNode != null && !rulesNode.isNull()) {
            Integer automaticallyAfterDays = null;
            if (rulesNode.hasNonNull("AutomaticallyAfterDays")) {
                automaticallyAfterDays = JsonNodes.asInt(rulesNode.path("AutomaticallyAfterDays"), 0);
            }
            
            String duration = rulesNode.hasNonNull("Duration") ? JsonNodes.asText(rulesNode.path("Duration")) : null;
            String scheduleExpression = rulesNode.hasNonNull("ScheduleExpression") ? JsonNodes.asText(rulesNode.path("ScheduleExpression")) : null;
            rotationRules = new Secret.RotationRules(automaticallyAfterDays, duration, scheduleExpression);
        }

        Secret secret = service.rotateSecret(secretId, clientRequestToken, lambdaArn, rotationRules, rotateImmediately,
                region, functionArn -> authorizeRotationInvoke(action, authorization, functionArn));

        ObjectNode response = objectMapper.createObjectNode();
        response.put("ARN", secret.getArn());
        response.put("Name", secret.getName());
        // A service-managed secret is rotated in place by its owning service, staging no version
        // for the request token, so report the version that exists rather than one that would
        // resolve to nothing.
        boolean serviceManaged = secret.getOwningService() != null && secret.getCurrentVersionId() != null;
        response.put("VersionId", serviceManaged ? secret.getCurrentVersionId() : clientRequestToken);
        return Response.ok(response).build();
    }

    /**
     * Authorizes the caller for each action the operation needs on an entry it reads, on the entry's ARN and with
     * the condition keys of its tags, as a request reading that secret alone is. The filter
     * reports a denial as S3's {@code AccessDenied}, so it is raised here the way Secrets Manager reports one:
     * {@code AccessDeniedException} (API Reference, "Common Errors").
     */
    private void authorizeEntry(String authorization, List<IamAuthorizedActions.PerEntry> perEntry, String arn) {
        for (IamAuthorizedActions.PerEntry each : perEntry) {
            try {
                iamEnforcementFilter.authorizeEntryResource(authorization, each.action(), arn);
            } catch (AwsException e) {
                if (!"AccessDenied".equals(e.getErrorCode())) {
                    throw e;
                }
                throw new AwsException("AccessDeniedException", e.getMessage(), 400);
            }
        }
    }

    /**
     * The actions RotateSecret needs beside its own on the rotation function, as botocore documents them
     * ({@link IamAuthorizedActions#neededOn}: "You also need lambda:InvokeFunction permissions on the rotation
     * function"), checked on the function the rotation invokes, the one the request names or the one the secret
     * already holds. The filter has already authorized the operation's own action; this authorizes the rest for the
     * same caller. The filter reports a denial as S3's {@code AccessDenied}, so it is raised here the way Secrets
     * Manager reports one: {@code AccessDeniedException} with HTTP 400 (API Reference, "Common Errors").
     */
    /** The operation a request of {@code action} is, as the generated tables key it, {@code <namespace>:<Op>}. */
    private static String operationOf(String action) {
        return IamActionRegistry.operationOf("secretsmanager", action,
                IamAuthorizedActions.actionFor("secretsmanager", action));
    }

    private void authorizeRotationInvoke(String operation, String authorization, String functionArn) {
        List<String> actions = IamAuthorizedActions.neededOn("secretsmanager", operation, ROTATION_LAMBDA);
        if (actions.isEmpty()) {
            // The rotation invokes the function whatever the table says, so a table giving it no action was generated
            // without botocore's sentence: refuse rather than let a rotation go unchecked.
            throw new IllegalStateException("The authorized-actions table gives no action RotateSecret needs on the "
                    + "rotation function");
        }
        for (String action : actions) {
            try {
                iamEnforcementFilter.authorizeAdditionalResource(authorization, action, functionArn);
            } catch (AwsException e) {
                if (!"AccessDenied".equals(e.getErrorCode())) {
                    throw e;
                }
                throw new AwsException("AccessDeniedException", e.getMessage(), 400);
            }
        }
    }

    private Response handleCancelRotateSecret(JsonNode request, String region) {
        String secretId = JsonNodes.asText(request.path("SecretId"));
        // A service-managed secret is rotated by its owning service, so rotation can't be turned
        // off from outside - the same guard RotateSecret applies.
        SecretsManagerService.throwIfServiceManaged(service.describeSecret(secretId, region));
        SecretsManagerService.CancelRotationResult result = service.cancelRotateSecret(secretId, region);

        ObjectNode response = objectMapper.createObjectNode();
        response.put("ARN", result.secret().getArn());
        response.put("Name", result.secret().getName());
        // AWS omits VersionId when no rotation was in flight, as in its own example response.
        if (result.pendingVersionId() != null) {
            response.put("VersionId", result.pendingVersionId());
        }
        return Response.ok(response).build();
    }

    private Response handleTagResource(JsonNode request, String region) {
        String secretId = JsonNodes.asText(request.path("SecretId"));
        // Tags is a required parameter; an absent list used to parse to empty and no-op.
        if (!request.path("Tags").isArray() || request.path("Tags").isEmpty()) {
            return Response.status(400)
                    .entity(new AwsErrorResponse("InvalidParameterException",
                            "Tags must contain at least one tag."))
                    .build();
        }
        List<Secret.Tag> tags = parseTags(request);
        service.tagResource(secretId, tags, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleUntagResource(JsonNode request, String region) {
        String secretId = JsonNodes.asText(request.path("SecretId"));
        // TagKeys is a required parameter; an absent list used to parse to empty and no-op.
        if (!request.path("TagKeys").isArray() || request.path("TagKeys").isEmpty()) {
            return Response.status(400)
                    .entity(new AwsErrorResponse("InvalidParameterException",
                            "TagKeys must contain at least one key."))
                    .build();
        }
        List<String> tagKeys = new ArrayList<>();
        request.path("TagKeys").forEach(k -> tagKeys.add(JsonNodes.asText(k)));
        service.untagResource(secretId, tagKeys, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleListSecretVersionIds(JsonNode request, String region) {
        String secretId = JsonNodes.asText(request.path("SecretId"));
        // A version with no staging labels is deprecated and AWS hides it unless asked.
        boolean includeDeprecated = JsonBooleanCoercion.checked(request.path("IncludeDeprecated"));

        int maxResults = maxResults(request, 100, 100);
        int offset = 0;
        if (request.hasNonNull("NextToken")) {
            try {
                offset = Integer.parseInt(JsonNodes.asText(request.path("NextToken")));
                if (offset < 0) {
                    throw new NumberFormatException();
                }
            } catch (NumberFormatException e) {
                throw invalidNextToken();
            }
        }

        Secret secret = service.describeSecret(secretId, region);
        Map<String, List<String>> versionMap = service.listSecretVersionIds(secretId, region);

        // Sorted by creation so offset-based pagination is stable across calls.
        List<String> versionIds = new ArrayList<>(versionMap.keySet());
        versionIds.removeIf(id -> {
            List<String> stages = versionMap.get(id);
            return !includeDeprecated && (stages == null || stages.isEmpty());
        });
        versionIds.sort(Comparator.comparing(
                id -> versionCreatedDate(secret, id), Comparator.nullsLast(Comparator.naturalOrder())));

        ObjectNode response = objectMapper.createObjectNode();
        response.put("ARN", secret.getArn());
        response.put("Name", secret.getName());

        offset = Math.min(offset, versionIds.size());
        int end = Math.min(versionIds.size(), offset + maxResults);

        ArrayNode versions = objectMapper.createArrayNode();
        for (String versionId : versionIds.subList(offset, end)) {
            ObjectNode versionNode = objectMapper.createObjectNode();
            versionNode.put("VersionId", versionId);
            List<String> stages = versionMap.get(versionId);
            // AWS's own example omits VersionStages entirely for a deprecated version rather
            // than returning an empty array.
            if (stages != null && !stages.isEmpty()) {
                ArrayNode stagesArray = objectMapper.createArrayNode();
                stages.forEach(stagesArray::add);
                versionNode.set("VersionStages", stagesArray);
            }
            SecretVersion sv = secret.getVersions() != null ? secret.getVersions().get(versionId) : null;
            if (sv != null && sv.getCreatedDate() != null) {
                versionNode.put("CreatedDate", EpochSeconds.fromInstant(sv.getCreatedDate()));
            }
            if (sv != null && sv.getLastAccessedDate() != null) {
                versionNode.put("LastAccessedDate", EpochSeconds.fromInstant(sv.getLastAccessedDate()));
            }
            versions.add(versionNode);
        }
        response.set("Versions", versions);
        if (end < versionIds.size()) {
            response.put("NextToken", String.valueOf(end));
        }
        return Response.ok(response).build();
    }

    private static Instant versionCreatedDate(Secret secret, String versionId) {
        SecretVersion version = secret.getVersions() != null ? secret.getVersions().get(versionId) : null;
        return version != null ? version.getCreatedDate() : null;
    }

    /** The request's page size, {@code absent} when it has none; one outside 1 to {@code limit} is refused. */
    private static int maxResults(JsonNode request, int limit, int absent) {
        if (!request.hasNonNull("MaxResults")) {
            return absent;
        }
        int maxResults = JsonNodes.asInt(request.path("MaxResults"), 0);
        if (maxResults < 1 || maxResults > limit) {
            throw SmithyValidationErrors.validationException(
                    SmithyValidationErrors.outOfRange("maxResults", maxResults, 1, limit));
        }
        return maxResults;
    }

    private static AwsException invalidNextToken() {
        return new AwsException("InvalidNextTokenException", "Invalid NextToken", 400);
    }

    /**
     * A secret has the default policy at most, and a cross-account replica the managed one, so the list is one page and
     * no request has a token to give back.
     */
    private Response handleListResourcePolicies(JsonNode request, String region) {
        maxResults(request, 100, 100);
        if (request.hasNonNull("NextToken")) {
            throw invalidNextToken();
        }
        Secret secret = service.getResourcePolicy(JsonNodes.asText(request.path("SecretId")), region);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode policies = response.putArray("ResourcePolicies");
        if (secret.getResourcePolicy() != null) {
            policies.addObject().put("PolicyName", DEFAULT_POLICY);
        }
        if (secret.getCrossAccountPrimary() != null) {
            policies.addObject().put("PolicyName", ReplicationAccess.replication().policy().name());
        }
        return Response.ok(response).build();
    }

    /** Refuses a policy other than the default, the one policy a request may attach or delete. */
    private static void requireDefaultPolicy(JsonNode request) {
        if (!namesDefaultPolicy(request)) {
            throw new AwsException("InvalidParameterException",
                    "Invalid parameter: PolicyName must be " + DEFAULT_POLICY + ".", 400);
        }
    }

    private static boolean namesDefaultPolicy(JsonNode request) {
        return !request.hasNonNull("PolicyName")
                || DEFAULT_POLICY.equals(JsonNodes.asText(request.path("PolicyName")));
    }

    private Response handleGetResourcePolicy(JsonNode request, String region) {
        String secretId = JsonNodes.asText(request.path("SecretId"));
        Secret secret = service.getResourcePolicy(secretId, region);
        ObjectNode response = objectMapper.createObjectNode();
        if (!namesDefaultPolicy(request)) {
            String managed = ReplicationAccess.replication().policy().name();
            String policy = SecretsManagerService.managedPolicy(secret)
                    .filter(held -> managed.equals(JsonNodes.asText(request.path("PolicyName"))))
                    .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                            "Secrets Manager can't find the specified resource policy.", 400));
            return Response.ok(response.put("ARN", secret.getArn()).put("Name", secret.getName())
                    .put("PolicyName", managed).put("ResourcePolicy", policy)).build();
        }
        response.put("ARN", secret.getArn());
        response.put("Name", secret.getName());
        response.put("PolicyName", DEFAULT_POLICY);
        // AWS omits ResourcePolicy entirely when no policy is attached; the terraform provider
        // reads the absent field as "no policy" rather than as an error.
        if (secret.getResourcePolicy() != null) {
            response.put("ResourcePolicy", service.resourcePolicyAsKept(secret));
        }
        return Response.ok(response).build();
    }

    private Response handlePutResourcePolicy(JsonNode request, String region) {
        String secretId = JsonNodes.asText(request.path("SecretId"));
        requireDefaultPolicy(request);
        String resourcePolicy = request.hasNonNull("ResourcePolicy") ? JsonNodes.asText(request.get("ResourcePolicy")) : null;
        if (resourcePolicy == null || resourcePolicy.isBlank()) {
            return Response.status(400)
                    .entity(new AwsErrorResponse("InvalidParameterException",
                            "Invalid parameter: ResourcePolicy must not be null or empty."))
                    .build();
        }
        if (resourcePolicy.length() > MAX_RESOURCE_POLICY_LENGTH) {
            return Response.status(400)
                    .entity(new AwsErrorResponse("InvalidParameterException",
                            "ResourcePolicy must be at most " + MAX_RESOURCE_POLICY_LENGTH + " characters."))
                    .build();
        }

        JsonNode parsedPolicy;
        try {
            parsedPolicy = objectMapper.readTree(resourcePolicy);
        } catch (JacksonException e) {
            parsedPolicy = null;
        }
        if (parsedPolicy == null || !parsedPolicy.isObject()) {
            return Response.status(400)
                    .entity(new AwsErrorResponse("MalformedPolicyDocumentException",
                            "The resource policy is not a valid JSON policy document."))
                    .build();
        }

        // BlockPublicPolicy refuses a policy that hands the secret to everyone. AWS leaves it off
        // by default, so an unguarded call still accepts a wildcard principal.
        if (JsonBooleanCoercion.checked(request.path("BlockPublicPolicy"))
                && !ResourcePolicyValidator.validate(parsedPolicy).isEmpty()) {
            return Response.status(400)
                    .entity(new AwsErrorResponse("PublicPolicyException",
                            "The BlockPublicPolicy parameter is set to true, and the resource policy "
                                    + "did not prevent broad access to the secret."))
                    .build();
        }

        Secret secret = service.putResourcePolicy(secretId, resourcePolicy, region);
        ObjectNode response = objectMapper.createObjectNode();
        // The terraform provider uses the returned ARN as the aws_secretsmanager_secret_policy
        // resource id, so an empty response breaks its create outright.
        response.put("ARN", secret.getArn());
        response.put("Name", secret.getName());
        response.put("PolicyName", DEFAULT_POLICY);
        return Response.ok(response).build();
    }

    /** Parses an {@code AddReplicaRegions} array into replication targets. */
    private List<SecretsManagerService.ReplicaRegion> parseReplicaRegions(JsonNode request) {
        List<SecretsManagerService.ReplicaRegion> targets = new ArrayList<>();
        JsonNode node = request.path("AddReplicaRegions");
        if (node.isArray()) {
            for (JsonNode entry : node) {
                targets.add(new SecretsManagerService.ReplicaRegion(
                        JsonNodes.asText(entry.path("Region"), null),
                        entry.hasNonNull("KmsKeyId") ? JsonNodes.asText(entry.path("KmsKeyId")) : null));
            }
        }
        return targets;
    }

    /**
     * Attaches {@code VersionStages} only when the version actually carries labels. AWS models
     * the array with a one-item minimum, so a deprecated version omits the field rather than
     * sending an empty array.
     */
    private void putVersionStages(ObjectNode node, List<String> stages) {
        if (stages == null || stages.isEmpty()) {
            return;
        }
        ArrayNode array = objectMapper.createArrayNode();
        stages.forEach(array::add);
        node.set("VersionStages", array);
    }

    /** True when this primary has at least one replica. */
    private static boolean isReplicated(Secret secret) {
        return secret.getReplicationStatus() != null && !secret.getReplicationStatus().isEmpty();
    }

    private ArrayNode replicationStatusNode(Secret secret) {
        ArrayNode statuses = objectMapper.createArrayNode();
        if (secret.getReplicationStatus() == null) {
            return statuses;
        }
        for (Secret.ReplicaStatus status : secret.getReplicationStatus()) {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("Region", status.region());
            if (status.kmsKeyId() != null) {
                node.put("KmsKeyId", status.kmsKeyId());
            }
            node.put("Status", status.status());
            if (status.statusMessage() != null) {
                node.put("StatusMessage", status.statusMessage());
            }
            if (status.lastAccessedDate() != null) {
                node.put("LastAccessedDate", EpochSeconds.fromInstant(status.lastAccessedDate()));
            }
            statuses.add(node);
        }
        return statuses;
    }

    private Response handleReplicateSecretToRegions(JsonNode request, String region) {
        String secretId = JsonNodes.asText(request.path("SecretId"));
        boolean force = JsonBooleanCoercion.checked(request.path("ForceOverwriteReplicaSecret"));
        Secret primary = service.replicateSecretToRegions(
                secretId, parseReplicaRegions(request), force, region);

        ObjectNode response = objectMapper.createObjectNode();
        response.put("ARN", primary.getArn());
        response.set("ReplicationStatus", replicationStatusNode(primary));
        return Response.ok(response).build();
    }

    private Response handleRemoveRegionsFromReplication(JsonNode request, String region) {
        String secretId = JsonNodes.asText(request.path("SecretId"));
        List<String> regionsToRemove = new ArrayList<>();
        request.path("RemoveReplicaRegions").forEach(r -> regionsToRemove.add(JsonNodes.asText(r)));

        Secret primary = service.removeRegionsFromReplication(secretId, regionsToRemove, region);

        ObjectNode response = objectMapper.createObjectNode();
        response.put("ARN", primary.getArn());
        response.set("ReplicationStatus", replicationStatusNode(primary));
        return Response.ok(response).build();
    }

    /** The association answers before AWS has copied the secret, so it reports the copy under way. */
    private Response handleAssociateCrossAccountReplica(JsonNode request, String region) {
        String restriction = JsonNodes.asText(request.path("ReplicaRestriction"), null);
        if (restriction != null && !REPLICA_RESTRICTIONS.contains(restriction)) {
            throw SmithyValidationErrors.validationException(SmithyValidationErrors.notInEnum(restriction,
                    "replicaRestriction", REPLICA_RESTRICTIONS));
        }
        String replicaArn = replicaArn(request);
        Secret primary = service.associateCrossAccountReplica(new CrossAccountReplicator.Association(
                JsonNodes.asText(request.path("SecretId")), replicaArn, restriction,
                JsonNodes.asText(request.path("ReplicationRoleARN"), null)), region);
        return Response.ok(objectMapper.createObjectNode().put("ARN", primary.getArn())
                .put("CrossAccountReplicaARN", replicaArn)
                .put("ReplicationStatus", CrossAccountReplicator.IN_PROGRESS)).build();
    }

    private Response handleDisassociateCrossAccountReplica(JsonNode request, String region) {
        String replicaArn = replicaArn(request);
        Secret primary = service.disassociateCrossAccountReplica(JsonNodes.asText(request.path("SecretId")),
                replicaArn, region);
        return Response.ok(objectMapper.createObjectNode().put("ARN", primary.getArn())
                .put("CrossAccountReplicaARN", replicaArn)).build();
    }

    private static String replicaArn(JsonNode request) {
        if (!request.hasNonNull("CrossAccountReplicaARN")) {
            throw new AwsException("InvalidParameterException", "You must provide CrossAccountReplicaARN.", 400);
        }
        return JsonNodes.asText(request.path("CrossAccountReplicaARN"));
    }

    private Response handleStopReplicationToReplica(JsonNode request, String region) {
        String secretId = JsonNodes.asText(request.path("SecretId"));
        Secret promoted = service.stopReplicationToReplica(secretId, region);

        ObjectNode response = objectMapper.createObjectNode();
        response.put("ARN", promoted.getArn());
        return Response.ok(response).build();
    }

    private Response handleValidateResourcePolicy(JsonNode request, String region) {
        String resourcePolicy = request.hasNonNull("ResourcePolicy")
                ? JsonNodes.asText(request.get("ResourcePolicy")) : null;
        if (resourcePolicy == null || resourcePolicy.isBlank()) {
            return Response.status(400)
                    .entity(new AwsErrorResponse("InvalidParameterException",
                            "Invalid parameter: ResourcePolicy must not be null or empty."))
                    .build();
        }

        // SecretId is optional on this operation, but a caller that names a secret expects the
        // usual not-found handling rather than a silent pass.
        if (request.hasNonNull("SecretId")) {
            service.describeSecret(JsonNodes.asText(request.path("SecretId")), region);
        }

        JsonNode parsedPolicy;
        try {
            parsedPolicy = objectMapper.readTree(resourcePolicy);
        } catch (JacksonException e) {
            parsedPolicy = null;
        }
        if (parsedPolicy == null || !parsedPolicy.isObject()) {
            return Response.status(400)
                    .entity(new AwsErrorResponse("MalformedPolicyDocumentException",
                            "The resource policy is not a valid JSON policy document."))
                    .build();
        }

        List<ResourcePolicyValidator.ValidationError> errors =
                ResourcePolicyValidator.validate(parsedPolicy);

        ObjectNode response = objectMapper.createObjectNode();
        response.put("PolicyValidationPassed", errors.isEmpty());
        ArrayNode errorNodes = objectMapper.createArrayNode();
        for (ResourcePolicyValidator.ValidationError error : errors) {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("CheckName", error.checkName());
            node.put("ErrorMessage", error.errorMessage());
            errorNodes.add(node);
        }
        response.set("ValidationErrors", errorNodes);
        return Response.ok(response).build();
    }

    private Response handleDeleteResourcePolicy(JsonNode request, String region) {
        String secretId = JsonNodes.asText(request.path("SecretId"));
        requireDefaultPolicy(request);
        Secret secret = service.deleteResourcePolicy(secretId, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("ARN", secret.getArn());
        response.put("Name", secret.getName());
        response.put("PolicyName", DEFAULT_POLICY);
        return Response.ok(response).build();
    }

    /**
     * Generates a random password.
     * <p>
     * By default uses uppercase and lowercase letters, numbers, and the following special characters:
     * {@code !"#$%&'()*+,-./:;<=>?@[\]^_`{|}~}
     *
     * @param request JSON request body with the following optional fields:
     *   <ul>
     *     <li>{@code PasswordLength} (Long) – Length of the password. Default: 32. Min: 1, Max: 4096.</li>
     *     <li>{@code ExcludeCharacters} (String) – Characters to exclude from the password. Max length: 4096.</li>
     *     <li>{@code ExcludeLowercase} (Boolean) – Exclude lowercase letters.</li>
     *     <li>{@code ExcludeUppercase} (Boolean) – Exclude uppercase letters.</li>
     *     <li>{@code ExcludeNumbers} (Boolean) – Exclude numbers.</li>
     *     <li>{@code ExcludePunctuation} (Boolean) – Exclude punctuation characters.</li>
     *     <li>{@code IncludeSpace} (Boolean) – Include the space character.</li>
     *     <li>{@code RequireEachIncludedType} (Boolean) – Require at least one character from each included type. Default: true.</li>
     *   </ul>
     * @param region AWS region (unused for this operation)
     * @return response containing {@code RandomPassword} string
     * @see <a href="https://docs.aws.amazon.com/secretsmanager/latest/apireference/API_GetRandomPassword.html">AWS Secrets Manager – GetRandomPassword</a>
     */
    private Response handleGetRandomPassword(JsonNode request, String region) {
        try {
            String password = RandomPasswordGenerator.generate(request);
            ObjectNode response = objectMapper.createObjectNode();
            response.put("RandomPassword", password);
            return Response.ok(response).build();
        } catch (IllegalArgumentException e) {
            return Response.status(400)
                    .entity(new AwsErrorResponse("InvalidParameterException", e.getMessage()))
                    .build();
        }
    }

    private Response handleUpdateSecretVersionStage(JsonNode request, String region) {
        String secretId = JsonNodes.asText(request.path("SecretId"));
        String moveToVersionId = JsonNodes.asText(request.path("MoveToVersionId"), null);
        String removeFromVersionId = JsonNodes.asText(request.path("RemoveFromVersionId"), null);
        String versionStage = JsonNodes.asText(request.path("VersionStage"));

        Secret secret = service.updateSecretVersionStage(secretId,
                moveToVersionId, removeFromVersionId, versionStage, region);

        ObjectNode response = objectMapper.createObjectNode();
        response.put("ARN", secret.getArn());
        response.put("Name", secret.getName());
        return Response.ok(response).build();
    }

    private List<Secret.Tag> parseTags(JsonNode request) {
        List<Secret.Tag> tags = new ArrayList<>();
        JsonNode tagsNode = request.path("Tags");
        if (tagsNode.isArray()) {
            tagsNode.forEach(t -> tags.add(new Secret.Tag(JsonNodes.asText(t.path("Key")), JsonNodes.asText(t.path("Value")))));
        }
        return tags;
    }

}
