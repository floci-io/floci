package io.floci.aws.services.marketplace;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.kms.model.KmsKey;
import io.floci.aws.services.kms.model.KmsKeySpec;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.PutObjectOptions;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The data subscriptions of Marketplace Reporting, which deliver a seller dataset to an S3 bucket. Creating one
 * writes the access check file to the bucket; Floci has no seller data, so nothing is delivered after it.
 */
@ApplicationScoped
public class MarketplaceDataSubscriptionService implements Resettable {

    private static final String ACCESS_CHECK_KEY = "AWSDataSubscriptions/access-check.json";
    private static final String DATASET_SEGMENT = "/Dataset/";
    private static final String CREATED = "Created";
    private static final String DELETED = "Deleted";
    private static final int MAX_ACTIVE_PER_DATASET = 100;
    private static final int MAX_TAGS = 50;
    private static final int MAX_PAGE = 100;
    private static final Duration CLIENT_TOKEN_LIFETIME = Duration.ofHours(24);

    private final ObjectMapper mapper;
    private final AccountAwareStorageBackend<JsonNode> subscriptions;
    private final AccountAwareStorageBackend<JsonNode> clientTokens;
    private final S3Service s3Service;
    private final KmsService kmsService;
    private final Clock clock;

    @Inject
    public MarketplaceDataSubscriptionService(StorageFactory factory, ObjectMapper mapper, S3Service s3Service,
                                              KmsService kmsService, Clock clock) {
        this(mapper,
                factory.create("marketplace", "marketplace-data-subscriptions.json", type()),
                factory.create("marketplace", "marketplace-data-subscription-tokens.json", type()),
                s3Service, kmsService, clock);
    }

    MarketplaceDataSubscriptionService(ObjectMapper mapper, AccountAwareStorageBackend<JsonNode> subscriptions,
                                       AccountAwareStorageBackend<JsonNode> clientTokens, S3Service s3Service,
                                       KmsService kmsService, Clock clock) {
        this.mapper = mapper;
        this.subscriptions = subscriptions;
        this.clientTokens = clientTokens;
        this.s3Service = s3Service;
        this.kmsService = kmsService;
        this.clock = clock;
    }

    private static TypeReference<Map<String, JsonNode>> type() {
        return new TypeReference<>() {};
    }

    public synchronized ObjectNode create(JsonNode request, String accountId) {
        MarketplaceReportingRequestShapes.check("CreateDataSubscription", request);
        String dataset = JsonNodes.asText(request.path("datasetIdentifier"));
        AwsArnUtils.Arn datasetArn = AwsArnUtils.parse(dataset);
        if (!accountId.equals(datasetArn.accountId())) {
            throw badRequest("The account in datasetIdentifier must be the calling account.");
        }
        requireNoReservedKeys(request.path("tags"));
        String clientToken = JsonNodes.asText(request.path("clientToken"), null);
        JsonNode original = clientToken == null ? null : clientTokens.get(clientToken)
                .filter(used -> clock.instant().isBefore(instant(used, "usedAt").plus(CLIENT_TOKEN_LIFETIME)))
                .orElse(null);
        if (original != null) {
            if (!original.path("request").equals(request)) {
                throw new AwsException("IdempotentParameterMismatchException",
                        "The clientToken was used on a prior successful request with different parameters.", 409);
            }
            return identifier(JsonNodes.asText(original.path("arn")));
        }

        String bucketArn = JsonNodes.asText(request.path("s3Arn"));
        List<JsonNode> active = active().stream()
                .filter(subscription -> dataset.equals(JsonNodes.asText(subscription.path("datasetIdentifier"))))
                .toList();
        if (active.stream().anyMatch(existing -> bucketArn.equals(JsonNodes.asText(existing.path("s3Arn"))))) {
            throw new AwsException("ConflictException", "An active data subscription with the same dataset, delivery "
                    + "method, and destination already exists for the caller.", 409);
        }
        if (active.size() >= MAX_ACTIVE_PER_DATASET) {
            throw new AwsException("ServiceQuotaExceededException", "Creating the data subscription would exceed the "
                    + "per-dataset subscription quota for the caller.", 402);
        }
        String keyArn = JsonNodes.asText(request.path("kmsKeyArn"));
        writeAccessCheck(AwsArnUtils.parse(bucketArn).resource(), keyArn, accountId);

        String family = datasetArn.resource().substring(0, datasetArn.resource().indexOf(DATASET_SEGMENT));
        String arn = AwsArnUtils.Arn.global(datasetArn.partition(), "aws-marketplace", accountId,
                family + "/DataSubscription/ds-" + UUID.randomUUID().toString().replace("-", "").substring(0, 15)).toString();
        Instant now = clock.instant();
        ObjectNode subscription = mapper.createObjectNode();
        subscription.put("dataSubscriptionIdentifier", arn);
        subscription.put("datasetIdentifier", dataset);
        subscription.set("deliveryMethod", request.path("deliveryMethod"));
        subscription.put("s3Arn", bucketArn);
        subscription.put("kmsKeyArn", keyArn);
        subscription.put("createTimestamp", now.toString());
        subscription.put("deliveryStatus", CREATED);
        subscription.set("tags", request.path("tags").isObject() ? request.path("tags").deepCopy()
                : mapper.createObjectNode());
        subscriptions.put(arn, subscription);
        if (clientToken != null) {
            ObjectNode used = mapper.createObjectNode().put("arn", arn).put("usedAt", now.toString());
            used.set("request", request.deepCopy());
            clientTokens.put(clientToken, used);
        }
        return identifier(arn);
    }

    public ObjectNode get(JsonNode request) {
        MarketplaceReportingRequestShapes.check("GetDataSubscription", request);
        ObjectNode response = require(request, "dataSubscriptionIdentifier");
        response.remove("tags");
        for (String member : List.of("createTimestamp", "deleteTimestamp")) {
            if (response.has(member)) {
                response.put(member, EpochSeconds.fromInstant(instant(response, member)));
            }
        }
        return response;
    }

    /** Lists the subscriptions that are not deleted, in the order they were created. */
    public ObjectNode list(JsonNode request, String accountId) {
        MarketplaceReportingRequestShapes.check("ListDataSubscriptions", request);
        PaginatedResult<JsonNode> page = Pagination.paginate(active(),
                MarketplaceDataSubscriptionService::creationOrder,
                JsonNodes.asInt(request.path("maxResults"), MAX_PAGE), JsonNodes.asText(request.path("nextToken"), null),
                "ListDataSubscriptions:" + accountId, token -> badRequest("nextToken is invalid."));
        ObjectNode response = mapper.createObjectNode();
        ArrayNode summaries = response.putArray("dataSubscriptions");
        for (JsonNode subscription : page.items()) {
            ObjectNode summary = summaries.addObject();
            summary.set("dataSubscriptionIdentifier", subscription.path("dataSubscriptionIdentifier"));
            summary.set("datasetIdentifier", subscription.path("datasetIdentifier"));
        }
        if (page.nextToken() != null) {
            response.put("nextToken", page.nextToken());
        }
        return response;
    }

    /** Deletes a subscription, which keeps its details for a later read. Deleting it again changes nothing. */
    public synchronized void delete(JsonNode request) {
        MarketplaceReportingRequestShapes.check("DeleteDataSubscription", request);
        ObjectNode subscription = require(request, "dataSubscriptionIdentifier");
        if (isActive(subscription)) {
            subscription.put("deliveryStatus", DELETED);
            subscription.put("deleteTimestamp", clock.instant().toString());
            save(subscription);
        }
    }

    public ObjectNode listTags(JsonNode request) {
        MarketplaceReportingRequestShapes.check("ListTagsForResource", request);
        ObjectNode response = mapper.createObjectNode();
        response.set("tags", require(request, "resourceArn").path("tags"));
        return response;
    }

    public synchronized void tag(JsonNode request) {
        MarketplaceReportingRequestShapes.check("TagResource", request);
        requireNoReservedKeys(request.path("tags"));
        ObjectNode subscription = require(request, "resourceArn");
        ObjectNode tags = (ObjectNode) subscription.path("tags");
        request.path("tags").properties().forEach(tag -> tags.set(tag.getKey(), tag.getValue()));
        if (tags.size() > MAX_TAGS) {
            throw badRequest("A data subscription can have at most " + MAX_TAGS + " tags.");
        }
        save(subscription);
    }

    public synchronized void untag(JsonNode request) {
        MarketplaceReportingRequestShapes.check("UntagResource", request);
        ObjectNode subscription = require(request, "resourceArn");
        ObjectNode tags = (ObjectNode) subscription.path("tags");
        request.path("tagKeys").forEach(key -> tags.remove(JsonNodes.asText(key)));
        save(subscription);
    }

    /** The tags of the subscription the ARN names, read in place in the ARN's account; empty when it names none. */
    Map<String, String> storedTags(String arn) {
        Map<String, String> tags = new LinkedHashMap<>();
        if (!AwsArnUtils.isArnFor(arn, "aws-marketplace")) {
            return tags;
        }
        String accountId = AwsArnUtils.parse(arn).accountId();
        AccountAwareStorageBackend.readInAccount(subscriptions, accountId, arn).ifPresent(subscription -> subscription.path("tags").properties()
                .forEach(tag -> tags.put(tag.getKey(), JsonNodes.asText(tag.getValue()))));
        return tags;
    }

    /**
     * Writes the empty file AWS tests a destination with, encrypted with the subscription's key. Floci does not check
     * that the bucket's policy and the key's let the delivery principal write it.
     */
    private void writeAccessCheck(String bucket, String keyArn, String accountId) {
        String bucketRegion;
        try {
            if (!accountId.equals(s3Service.getBucketOwnerAccountId(bucket))) {
                throw s3Access(bucket, "it belongs to another account");
            }
            bucketRegion = s3Service.findBucketRegion(bucket).orElse(null);
        } catch (AwsException e) {
            throw "S3AccessException".equals(e.getErrorCode()) ? e : s3Access(bucket, e.getMessage());
        }
        requireUsableKey(keyArn, bucketRegion, accountId);
        try {
            s3Service.putObject(bucket, ACCESS_CHECK_KEY, new byte[0], "application/json", Map.of(),
                    new PutObjectOptions().withServerSideEncryption("aws:kms").withSseKmsKeyId(keyArn));
        } catch (AwsException e) {
            throw s3Access(bucket, e.getMessage());
        }
    }

    private void requireUsableKey(String keyArn, String bucketRegion, String accountId) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(keyArn);
        if (!accountId.equals(arn.accountId())) {
            throw kmsKeyAccess(keyArn, "it belongs to another account");
        }
        if (!arn.region().equals(bucketRegion)) {
            throw kmsKeyAccess(keyArn, "it is not in the Region of the destination bucket");
        }
        KmsKey key;
        try {
            key = kmsService.describeKey(keyArn, arn.region());
        } catch (AwsException e) {
            throw kmsKeyAccess(keyArn, e.getMessage());
        }
        if (key.getKeySpec() != KmsKeySpec.SYMMETRIC_DEFAULT || !"CUSTOMER".equals(key.getKeyManager())) {
            throw kmsKeyAccess(keyArn, "it is not a customer managed key for symmetric encryption");
        }
        kmsService.unusableError(keyArn).ifPresent(unusable -> {
            throw kmsKeyAccess(keyArn, unusable.getMessage());
        });
    }

    private List<JsonNode> active() {
        return subscriptions.scan(key -> true).stream()
                .filter(MarketplaceDataSubscriptionService::isActive)
                .toList();
    }

    private static boolean isActive(JsonNode subscription) {
        return !DELETED.equals(JsonNodes.asText(subscription.path("deliveryStatus")));
    }

    private static String creationOrder(JsonNode subscription) {
        return "%013d/%s".formatted(instant(subscription, "createTimestamp").toEpochMilli(),
                JsonNodes.asText(subscription.path("dataSubscriptionIdentifier")));
    }

    private static Instant instant(JsonNode node, String member) {
        return Instant.parse(JsonNodes.asText(node.path(member)));
    }

    private ObjectNode require(JsonNode request, String member) {
        return subscriptions.get(JsonNodes.asText(request.path(member)))
                .map(subscription -> (ObjectNode) subscription.deepCopy())
                .orElseThrow(() -> new AwsException("ResourceNotFoundException", "The requested data subscription does "
                        + "not exist or is not owned by the calling account.", 404));
    }

    private void save(ObjectNode subscription) {
        subscriptions.put(JsonNodes.asText(subscription.path("dataSubscriptionIdentifier")), subscription);
    }

    private ObjectNode identifier(String arn) {
        return mapper.createObjectNode().put("dataSubscriptionIdentifier", arn);
    }

    private static void requireNoReservedKeys(JsonNode tags) {
        if (tags.propertyStream().anyMatch(tag -> tag.getKey().startsWith("aws:"))) {
            throw badRequest("Tag keys beginning with aws: are reserved.");
        }
    }

    private static AwsException s3Access(String bucket, String reason) {
        return new AwsException("S3AccessException",
                "The destination S3 bucket " + bucket + " is not accessible: " + reason, 400);
    }

    private static AwsException kmsKeyAccess(String keyArn, String reason) {
        return new AwsException("KmsKeyAccessException", "The KMS key " + keyArn + " is not usable: " + reason, 400);
    }

    private static AwsException badRequest(String message) {
        return new AwsException("BadRequestException", message, 400);
    }

    @Override
    public void clear() {
        subscriptions.clear();
        clientTokens.clear();
    }
}
