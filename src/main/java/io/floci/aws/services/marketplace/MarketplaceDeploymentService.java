package io.floci.aws.services.marketplace;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.marketplace.model.MarketplaceDeploymentParameter;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.net.URISyntaxException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;

@ApplicationScoped
public class MarketplaceDeploymentService implements Resettable {
    private static final String CATALOG = "AWSMarketplace";
    private static final String DATA_AS_A_SERVICE = "data-as-a-service";
    private static final int DEFAULT_JOBS_PER_PAGE = 20;
    private static final int MAX_JOBS_PER_PAGE = 100;
    private static final Pattern PRODUCT_ID = Pattern.compile("[A-Za-z0-9_/-]{1,64}");
    private static final Pattern AGREEMENT_ID = Pattern.compile("[A-Za-z0-9_/-]{1,64}");
    private static final Pattern CLIENT_TOKEN = Pattern.compile("[a-zA-Z0-9/_+=.:@-]{32,64}");
    private static final Pattern PARAMETER_NAME = Pattern.compile("[a-zA-Z0-9/_+=.@-]{1,400}");
    private static final Pattern TAG_KEY = Pattern.compile("[a-zA-Z0-9/_+=.:@-]{1,128}");
    private static final Pattern TAG_VALUE = Pattern.compile("[a-zA-Z0-9/_+=.:@-]{1,256}");

    private final ObjectMapper mapper;
    private final AccountAwareStorageBackend<JsonNode> parameters;
    private final AccountAwareStorageBackend<JsonNode> idempotency;
    private final AccountAwareStorageBackend<JsonNode> configurations;
    private final AccountAwareStorageBackend<JsonNode> jobs;

    @Inject
    public MarketplaceDeploymentService(StorageFactory factory, ObjectMapper mapper) {
        this(mapper,
                factory.create("marketplace", "marketplace-deployment-parameters.json", type()),
                factory.create("marketplace", "marketplace-deployment-idempotency.json", type()),
                factory.create("marketplace", "marketplace-deployment-configurations.json", type()),
                factory.create("marketplace", "marketplace-deployment-configuration-jobs.json", type()));
    }

    MarketplaceDeploymentService(ObjectMapper mapper,
                                 AccountAwareStorageBackend<JsonNode> parameters,
                                 AccountAwareStorageBackend<JsonNode> idempotency,
                                 AccountAwareStorageBackend<JsonNode> configurations,
                                 AccountAwareStorageBackend<JsonNode> jobs) {
        this.mapper = mapper;
        this.parameters = parameters;
        this.idempotency = idempotency;
        this.configurations = configurations;
        this.jobs = jobs;
    }

    private static TypeReference<Map<String, JsonNode>> type() {
        return new TypeReference<>() {};
    }

    public synchronized ObjectNode putDeploymentParameter(String catalog, String productId,
                                                          JsonNode request, String region, String accountId) {
        validateRegion(region);
        validateProduct(catalog, productId);
        String agreementId = requireText(request, "agreementId", 1, 64);
        if (!AGREEMENT_ID.matcher(agreementId).matches()) {
            throw validation("agreementId contains unsupported characters.");
        }
        JsonNode input = request.get("deploymentParameter");
        if (input == null || !input.isObject()) {
            throw validation("deploymentParameter is required.");
        }
        String name = requireText(input, "name", 1, 400);
        if (!PARAMETER_NAME.matcher(name).matches()) {
            throw validation("deploymentParameter.name contains unsupported characters.");
        }
        String secret = requireText(input, "secretString", 1, 15000);
        String clientToken = clientToken(request);
        Instant expiration = parseExpiration(request.get("expirationDate"));
        Map<String, String> requestedTags = parseTags(request.get("tags"));
        MarketplaceDeploymentParameter parameter = new MarketplaceDeploymentParameter(
                catalog, productId, agreementId, name, secret, expiration, requestedTags);

        String logicalKey = parameter.catalog() + "/" + parameter.productId() + "/"
                + parameter.agreementId() + "/" + parameter.name();
        if (clientToken != null) {
            JsonNode replay = idempotency.get(clientToken).orElse(null);
            if (replay != null) {
                if (!logicalKey.equals(JsonNodes.asText(replay.path("logicalKey")))
                        || !replay.path("request").equals(request)) {
                    throw new AwsException("ConflictException",
                            "clientToken was already used with different request parameters.", 409);
                }
                ObjectNode current = parameters.get(logicalKey)
                        .filter(JsonNode::isObject)
                        .map(value -> (ObjectNode) value.deepCopy())
                        .orElse(null);
                String replayId = JsonNodes.asText(replay.path("response").path("deploymentParameterId"));
                if (current != null && !isExpired(current)
                        && replayId.equals(JsonNodes.asText(current.path("deploymentParameterId")))) {
                    return response((ObjectNode) replay.path("response").deepCopy());
                }
                if (current != null && isExpired(current)) {
                    parameters.delete(logicalKey);
                }
                idempotency.delete(clientToken);
            }
        }

        ObjectNode existing = parameters.get(logicalKey)
                .filter(JsonNode::isObject)
                .map(value -> (ObjectNode) value.deepCopy())
                .orElse(null);
        if (existing != null && isExpired(existing)) {
            parameters.delete(logicalKey);
            existing = null;
        }
        boolean create = existing == null;
        ObjectNode record = create ? mapper.createObjectNode() : existing;
        String id = create ? "dp-" + compactId() : JsonNodes.asText(record.path("deploymentParameterId"));
        String arn = create
                ? AwsArnUtils.Arn.of("aws-marketplace", region, accountId,
                    "DeploymentParameter:catalogs/" + catalog + "/products/" + productId + "/" + id).toString()
                : JsonNodes.asText(record.path("resourceArn"));

        record.put("catalog", parameter.catalog());
        record.put("productId", parameter.productId());
        record.put("agreementId", parameter.agreementId());
        record.put("deploymentParameterId", id);
        record.put("resourceArn", arn);
        record.put("name", parameter.name());
        record.put("secretString", parameter.secretString());
        record.put("updatedAt", Instant.now().toString());
        if (parameter.expirationDate() != null) {
            record.put("expirationDate", parameter.expirationDate().toString());
        } else {
            record.remove("expirationDate");
        }
        if (create) {
            record.set("tags", tagsNode(parameter.tags()));
            record.put("createdAt", Instant.now().toString());
        }
        parameters.put(logicalKey, record);

        ObjectNode output = response(record);
        if (clientToken != null) {
            ObjectNode replay = mapper.createObjectNode();
            replay.put("logicalKey", logicalKey);
            replay.set("request", request.deepCopy());
            replay.set("response", output.deepCopy());
            idempotency.put(clientToken, replay);
        }
        return output;
    }

    /**
     * Publishes a deployment configuration. The job is over by the time it is next read, since Floci has nothing to
     * wait for, but it is answered as AWS answers it, in progress.
     */
    public synchronized ObjectNode startConfigurationJob(DeliveryOption option, JsonNode request,
                                                         String region, String accountId) {
        validateRegion(region);
        validateOption(option);
        JsonNode configuration = requireConfiguration(request.get("configuration"));
        Map<String, String> tags = parseTags(request.get("tags"));
        String clientToken = clientToken(request);
        JsonNode original = clientToken == null ? null : idempotency.get(jobTokenKey(clientToken))
                .flatMap(started -> jobs.get(JsonNodes.asText(started.path("jobKey"))))
                .orElse(null);
        if (original != null) {
            if (!option.key().equals(JsonNodes.asText(original.path("deliveryOption")))
                    || !configuration.equals(original.path("configuration"))
                    || !tags.equals(tagsMap(original.path("tags")))) {
                throw new AwsException("ConflictException",
                        "clientToken was already used with different request parameters.", 409);
            }
            return startedJob(original);
        }

        ObjectNode active = configurations.get(option.key())
                .map(value -> (ObjectNode) value.deepCopy())
                .orElse(null);
        if (active != null && !tags.isEmpty()) {
            throw validation("Tags can be applied only by the request that creates the deployment configuration. "
                    + "Use TagResource to change the tags of an existing one.");
        }
        if (active == null) {
            active = mapper.createObjectNode();
            active.put("deliveryOption", option.key());
            active.put("resourceArn", AwsArnUtils.Arn.of("aws-marketplace", region, accountId,
                    "DeploymentConfiguration:" + option.key()).toString());
            active.set("tags", tagsNode(tags));
        }
        active.set("configuration", configuration);
        int number = JsonNodes.asInt(active.path("jobsStarted"), 0) + 1;
        active.put("jobsStarted", number);
        configurations.put(option.key(), active);

        String now = Instant.now().toString();
        ObjectNode job = mapper.createObjectNode();
        job.put("jobId", UUID.randomUUID().toString().replace("-", ""));
        job.put("deliveryOption", option.key());
        job.set("configuration", configuration);
        job.set("tags", tagsNode(tags));
        job.put("createdAt", now);
        job.put("endedAt", now);
        job.put("configurationArn", JsonNodes.asText(active.path("resourceArn")));
        String jobKey = jobPrefix(option) + "%012d".formatted(number);
        jobs.put(jobKey, job);
        if (clientToken != null) {
            idempotency.put(jobTokenKey(clientToken), mapper.createObjectNode().put("jobKey", jobKey));
        }
        return startedJob(job);
    }

    public ObjectNode getConfigurationJob(DeliveryOption option, String jobId, String region) {
        validateRegion(region);
        validateOption(option);
        JsonNode job = jobs.scan(key -> key.startsWith(jobPrefix(option))).stream()
                .filter(candidate -> jobId.equals(JsonNodes.asText(candidate.path("jobId"))))
                .findFirst()
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "Deployment configuration job " + jobId + " was not found.", 404));
        ObjectNode response = jobSummary(job, "SUCCEEDED");
        response.put("endedAt", JsonNodes.asText(job.path("endedAt")));
        response.put("configurationArn", JsonNodes.asText(job.path("configurationArn")));
        return response;
    }

    /** The jobs started for a delivery option, newest first. */
    public ObjectNode listConfigurationJobs(DeliveryOption option, String maxResults, String nextToken,
                                            String region, String accountId) {
        validateRegion(region);
        validateOption(option);
        if (nextToken != null && nextToken.isEmpty()) {
            throw validation("nextToken is invalid.");
        }
        List<String> keys = jobs.keys().stream()
                .filter(key -> key.startsWith(jobPrefix(option)))
                .sorted(Comparator.reverseOrder())
                .toList();
        Integer requested = Pagination.parseMaxResults(maxResults, "ValidationException");
        Pagination.validatePageSize(requested, DEFAULT_JOBS_PER_PAGE, MAX_JOBS_PER_PAGE, "ValidationException");
        PaginatedResult<String> page = Pagination.paginate(keys, key -> key,
                requested == null ? DEFAULT_JOBS_PER_PAGE : requested, nextToken,
                accountId + "/" + option.key(),
                token -> validation("nextToken is invalid."), Comparator.reverseOrder());
        ObjectNode response = mapper.createObjectNode();
        ArrayNode summaries = response.putArray("jobs");
        page.items().forEach(key -> jobs.get(key).ifPresent(job -> summaries.add(jobSummary(job, "SUCCEEDED"))));
        if (page.nextToken() != null) {
            response.put("nextToken", page.nextToken());
        }
        return response;
    }

    public ObjectNode getConfiguration(DeliveryOption option, String region) {
        validateRegion(region);
        validateOption(option);
        JsonNode active = configurations.get(option.key())
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "The product and delivery option have no active deployment configuration.", 404));
        ObjectNode response = mapper.createObjectNode();
        response.set("configuration", active.path("configuration").deepCopy());
        return response;
    }

    private ObjectNode startedJob(JsonNode job) {
        return jobSummary(job, "IN_PROGRESS");
    }

    private ObjectNode jobSummary(JsonNode job, String status) {
        ObjectNode response = mapper.createObjectNode();
        response.put("jobId", JsonNodes.asText(job.path("jobId")));
        response.put("status", status);
        response.set("configuration", job.path("configuration").deepCopy());
        response.put("createdAt", JsonNodes.asText(job.path("createdAt")));
        return response;
    }

    private JsonNode requireConfiguration(JsonNode configuration) {
        if (configuration == null || !configuration.isObject() || configuration.size() != 1
                || !configuration.path("dataAsAService").isObject()) {
            throw validation("configuration must have exactly one member, dataAsAService.");
        }
        String url = requireText(configuration.get("dataAsAService"), "fulfillmentUrl", 1, 2048);
        if (!isHttpsUrl(url)) {
            throw validation("fulfillmentUrl must be a valid URI that uses the HTTPS scheme.");
        }
        ObjectNode result = mapper.createObjectNode();
        result.putObject("dataAsAService").put("fulfillmentUrl", url);
        return result;
    }

    private static boolean isHttpsUrl(String value) {
        try {
            URI uri = new URI(value);
            return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null;
        } catch (URISyntaxException e) {
            return false;
        }
    }

    /**
     * What the keys of a delivery option's jobs start with, before the number each was started as. No product ID has a
     * {@code #}, so the keys of one product never start as another's do.
     */
    private static String jobPrefix(DeliveryOption option) {
        return option.key() + "#";
    }

    /** A job's client token, apart from a deployment parameter's: neither can have a {@code #}. */
    private static String jobTokenKey(String clientToken) {
        return "job#" + clientToken;
    }

    /**
     * The tags of the deployment configuration or unexpired deployment parameter an ARN names, read in place in the
     * ARN's account, which IAM's {@code aws:ResourceTag} keys take; empty for any other ARN or one the service does not hold.
     */
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "aws-marketplace")) {
            return Map.of();
        }
        String accountId = AwsArnUtils.parse(arn).accountId();
        return Stream.of(parameters, configurations)
                .flatMap(store -> AccountAwareStorageBackend.readAllInAccount(store, accountId, key -> true).stream())
                .filter(record -> arn.equals(JsonNodes.asText(record.path("resourceArn"))) && !isExpired(record))
                .findFirst()
                .map(record -> tagsMap(record.path("tags")))
                .orElse(Map.of());
    }

    public ObjectNode listTagsForResource(String resourceArn, String region) {
        validateRegion(region);
        ObjectNode record = requireByArn(resourceArn);
        ObjectNode response = mapper.createObjectNode();
        response.set("tags", record.path("tags").deepCopy());
        return response;
    }

    public synchronized void tagResource(String resourceArn, JsonNode request, String region) {
        validateRegion(region);
        ObjectNode record = requireByArn(resourceArn);
        Map<String, String> merged = tagsMap(record.path("tags"));
        merged.putAll(parseTags(request.get("tags")));
        if (merged.size() > 50) {
            throw validation("A resource can have at most 50 tags.");
        }
        record.set("tags", tagsNode(merged));
        saveRecord(record);
    }

    public synchronized void untagResource(String resourceArn, List<String> tagKeys, String region) {
        validateRegion(region);
        ObjectNode record = requireByArn(resourceArn);
        if (tagKeys == null || tagKeys.isEmpty()) {
            throw validation("tagKeys is required.");
        }
        Map<String, String> existing = tagsMap(record.path("tags"));
        for (String key : tagKeys) {
            if (key == null || key.isBlank()) {
                throw validation("tagKeys entries must be non-empty strings.");
            }
            existing.remove(key);
        }
        record.set("tags", tagsNode(existing));
        saveRecord(record);
    }

    private ObjectNode requireByArn(String resourceArn) {
        if (resourceArn == null || resourceArn.isBlank()) {
            throw validation("resourceArn is required.");
        }
        return Stream.of(parameters, configurations)
                .flatMap(store -> store.scan(key -> true).stream())
                .filter(record -> resourceArn.equals(JsonNodes.asText(record.path("resourceArn"))) && !isExpired(record))
                .findFirst()
                .map(record -> (ObjectNode) record.deepCopy())
                .orElseThrow(() -> notFound(resourceArn));
    }

    private void saveRecord(ObjectNode record) {
        if (record.has("deliveryOption")) {
            configurations.put(JsonNodes.asText(record.path("deliveryOption")), record);
            return;
        }
        String key = JsonNodes.asText(record.path("catalog")) + "/" + JsonNodes.asText(record.path("productId"))
                + "/" + JsonNodes.asText(record.path("agreementId")) + "/" + JsonNodes.asText(record.path("name"));
        record.put("updatedAt", Instant.now().toString());
        parameters.put(key, record);
    }

    private boolean isExpired(JsonNode record) {
        String value = JsonNodes.asText(record.path("expirationDate"), null);
        return value != null && Instant.parse(value).isBefore(Instant.now());
    }

    private ObjectNode response(ObjectNode record) {
        ObjectNode out = mapper.createObjectNode();
        out.put("agreementId", JsonNodes.asText(record.path("agreementId")));
        out.put("deploymentParameterId", JsonNodes.asText(record.path("deploymentParameterId")));
        out.put("resourceArn", JsonNodes.asText(record.path("resourceArn")));
        out.set("tags", record.path("tags").deepCopy());
        return out;
    }

    private Map<String, String> parseTags(JsonNode value) {
        Map<String, String> result = new LinkedHashMap<>();
        if (value == null || value.isNull()) {
            return result;
        }
        if (!value.isObject()) {
            throw validation("tags must be an object.");
        }
        if (value.size() > 50) {
            throw validation("tags can contain at most 50 entries.");
        }
        value.properties().iterator().forEachRemaining(entry -> {
            if (!TAG_KEY.matcher(entry.getKey()).matches()) {
                throw validation("Tag key contains unsupported characters or length.");
            }
            if (!entry.getValue().isString() || !TAG_VALUE.matcher(JsonNodes.asText(entry.getValue())).matches()) {
                throw validation("Tag value contains unsupported characters or length.");
            }
            result.put(entry.getKey(), JsonNodes.asText(entry.getValue()));
        });
        return result;
    }

    private ObjectNode tagsNode(Map<String, String> values) {
        ObjectNode node = mapper.createObjectNode();
        values.forEach(node::put);
        return node;
    }

    private static Map<String, String> tagsMap(JsonNode node) {
        Map<String, String> result = new LinkedHashMap<>();
        if (node != null && node.isObject()) {
            node.properties().iterator().forEachRemaining(entry -> result.put(entry.getKey(), JsonNodes.asText(entry.getValue())));
        }
        return result;
    }

    private static Instant parseExpiration(JsonNode value) {
        if (value == null || value.isNull()) {
            return null;
        }
        if (value.isNumber()) {
            double seconds = JsonNodes.asDouble(value, 0.0);
            long millis = Math.round(seconds * 1000.0d);
            return Instant.ofEpochMilli(millis);
        }
        if (value.isString()) {
            try {
                return Instant.parse(JsonNodes.asText(value));
            } catch (DateTimeParseException e) {
                throw validation("expirationDate must be a valid timestamp.");
            }
        }
        throw validation("expirationDate must be a valid timestamp.");
    }

    private static String requireText(JsonNode node, String field, int min, int max) {
        String value = optionalText(node, field);
        if (value == null) {
            throw validation(field + " is required.");
        }
        if (value.length() < min || value.length() > max) {
            throw validation(field + " must be between " + min + " and " + max + " characters.");
        }
        return value;
    }

    private static String optionalText(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isString() || JsonNodes.asText(value).isBlank()) {
            throw validation(field + " must be a non-empty string.");
        }
        return JsonNodes.asText(value);
    }

    private static void validateRegion(String region) {
        if (region != null && !region.isBlank() && !"us-east-1".equals(region)) { // partition-literal: AWS Marketplace is commercial-only and AWS pins its APIs to these regions
            throw validation("AWS Marketplace Deployment Service is available only in us-east-1."); // partition-literal: AWS's message text
        }
    }

    private static void validateProduct(String catalog, String productId) {
        if (!CATALOG.equals(catalog)) {
            throw validation("catalog must be AWSMarketplace.");
        }
        if (productId == null || !PRODUCT_ID.matcher(productId).matches()) {
            throw validation("productId must match [A-Za-z0-9_/-]+ and be at most 64 characters.");
        }
    }

    private static void validateOption(DeliveryOption option) {
        validateProduct(option.catalog(), option.productId());
        if (!DATA_AS_A_SERVICE.equals(option.type())) {
            throw validation("deliveryOptionType must be " + DATA_AS_A_SERVICE + ".");
        }
    }

    private static String clientToken(JsonNode request) {
        String clientToken = optionalText(request, "clientToken");
        if (clientToken != null && !CLIENT_TOKEN.matcher(clientToken).matches()) {
            throw validation("clientToken must be 32 to 64 characters and match the AWS Marketplace token pattern.");
        }
        return clientToken;
    }

    private static String compactId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 20);
    }

    private static AwsException validation(String message) {
        return new AwsException("ValidationException", message, 400);
    }

    private static AwsException notFound(String resourceArn) {
        return new AwsException("ResourceNotFoundException",
                "Resource " + resourceArn + " was not found.", 404);
    }

    @Override
    public void clear() {
        parameters.clear();
        idempotency.clear();
        configurations.clear();
        jobs.clear();
    }

    /** The product and delivery option a deployment configuration belongs to, as a request's path names them. */
    public record DeliveryOption(String catalog, String productId, String type) {
        String key() {
            return "catalogs/" + catalog + "/products/" + productId + "/delivery-options/" + type;
        }
    }
}
