package io.floci.aws.services.servicequotas;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.ServiceQuotasStartupValidator;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.zip.CRC32;

/**
 * Service Quotas emulation backed by a generated in-memory catalog.
 *
 * <p>Every service code resolves to a quota list: a curated set with real AWS
 * quota codes where tooling depends on them (CodeBuild's {@code L-2DC20C30}
 * "Concurrently running builds", Lambda's {@code L-B99A9384} "Concurrent
 * executions"), plus a deterministic generic set for any other service code.
 * Unmodeled values are deliberately generous so local pipelines that gate on
 * quota headroom never stall on a limit the emulator does not enforce.
 * Applied EC2 Standard On-Demand vCPU and VPC security group rule values use local
 * configuration; AWS defaults retain their catalog values.
 *
 * @see <a href="https://docs.aws.amazon.com/servicequotas/2019-06-24/apireference/Welcome.html">Service Quotas API</a>
 */
@ApplicationScoped
public class ServiceQuotasService {

    private static final double GENERIC_QUOTA_VALUE = 5000.0;
    private static final int MAX_TAGS = 50;
    private static final String CASE_OPENED = "CASE_OPENED";
    /** The key that orders requests from the newest on, those of one second by their ID. */
    private static final Function<ObjectNode, String> NEWEST_FIRST = requested -> "%019d/%s".formatted(
            Long.MAX_VALUE - requested.path("Created").longValue(), text(requested, "Id"));
    private static final Set<String> OPEN_STATUSES = Set.of("PENDING", CASE_OPENED);
    private static final Pattern SERVICE_CODE_PATTERN =
            Pattern.compile("[a-zA-Z][a-zA-Z0-9-]{1,63}");

    private static final Map<String, String> SERVICE_NAMES = Map.ofEntries(
            Map.entry("codebuild", "AWS CodeBuild"),
            Map.entry("codepipeline", "AWS CodePipeline"),
            Map.entry("lambda", "AWS Lambda"),
            Map.entry("cloudformation", "AWS CloudFormation"),
            Map.entry("organizations", "AWS Organizations"),
            Map.entry("iam", "AWS Identity and Access Management (IAM)"),
            Map.entry("kms", "AWS Key Management Service (AWS KMS)"),
            Map.entry("s3", "Amazon Simple Storage Service (Amazon S3)"),
            Map.entry("sns", "Amazon Simple Notification Service (Amazon SNS)"),
            Map.entry("sqs", "Amazon Simple Queue Service (Amazon SQS)"),
            Map.entry("ec2", "Amazon Elastic Compute Cloud (Amazon EC2)"),
            Map.entry("vpc", "Amazon Virtual Private Cloud (Amazon VPC)"),
            Map.entry("dynamodb", "Amazon DynamoDB"),
            Map.entry("logs", "Amazon CloudWatch Logs"),
            Map.entry("events", "Amazon EventBridge (CloudWatch Events)"));

    private static final Map<String, List<QuotaDefinition>> CURATED_QUOTAS = Map.of(
            "codebuild", List.of(
                    new QuotaDefinition("L-2DC20C30", "Concurrently running builds", GENERIC_QUOTA_VALUE, false)),
            "lambda", List.of(
                    new QuotaDefinition("L-B99A9384", "Concurrent executions", GENERIC_QUOTA_VALUE, false)),
            "organizations", List.of(
                    new QuotaDefinition("L-E619E033", "Maximum number of accounts", 50.0, true)),
            "ec2", List.of(
                    new QuotaDefinition("L-1216C47A",
                            "Running On-Demand Standard (A, C, D, H, I, M, R, T, Z) instances", 5.0, false)),
            // AWS default values: tooling such as Terraform's aws_servicequotas_service_quota
            // compares its desired value against these before requesting an increase.
            "vpc", List.of(
                    new QuotaDefinition("L-FE5A380F", "NAT gateways per Availability Zone", 5.0, false),
                    new QuotaDefinition("L-2AEEBF1A", "Rules per network ACL", 20.0, false),
                    new QuotaDefinition("L-0EA8095F", "Inbound or outbound rules per security group", 60.0, false)));

    private static final List<String> GENERIC_QUOTA_NAMES = List.of(
            "Resources per Region",
            "Rate of requests per second",
            "Concurrent operations");

    private final ObjectMapper objectMapper;
    private final int standardOnDemandVcpus;
    private final int rulesPerSecurityGroup;
    private final AccountAwareStorageBackend<ObjectNode> requestedQuotaStore;
    private final AccountAwareStorageBackend<Map<String, String>> tagStore;
    private final Object openRequestLock = new Object();

    @Inject
    public ServiceQuotasService(StorageFactory storageFactory, ObjectMapper objectMapper, EmulatorConfig config) {
        this.objectMapper = objectMapper;
        this.standardOnDemandVcpus = config.services().servicequotas().standardOnDemandVcpus();
        this.rulesPerSecurityGroup = config.services().servicequotas().rulesPerSecurityGroup();
        ServiceQuotasStartupValidator.validateStandardOnDemandVcpus(standardOnDemandVcpus);
        ServiceQuotasStartupValidator.validateRulesPerSecurityGroup(rulesPerSecurityGroup);
        this.requestedQuotaStore = storageFactory.create("servicequotas",
                "servicequotas-requested-changes.json",
                new TypeReference<Map<String, ObjectNode>>() {});
        this.tagStore = storageFactory.create("servicequotas", "servicequotas-tags.json",
                new TypeReference<Map<String, Map<String, String>>>() {});
    }

    public ObjectNode listServiceQuotas(String serviceCode, String quotaCodeFilter, String appliedAtLevel,
                                        String nextToken, Integer maxResults, String region, String accountId) {
        return listQuotas(serviceCode, quotaCodeFilter, appliedAtLevel, nextToken, maxResults, region, accountId, true);
    }

    public ObjectNode listAwsDefaultServiceQuotas(String serviceCode, String quotaCodeFilter, String nextToken,
                                                  Integer maxResults, String region, String accountId) {
        return listQuotas(serviceCode, quotaCodeFilter, null, nextToken, maxResults, region, accountId, false);
    }

    public ObjectNode listServices(String nextToken, Integer maxResults) {
        List<String> serviceCodes = new ArrayList<>(SERVICE_NAMES.keySet());
        serviceCodes.sort(String::compareToIgnoreCase);
        Page<String> page = paginate(serviceCodes, "ListServices", nextToken, maxResults);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode array = response.putArray("Services");
        for (String code : page.items()) {
            ObjectNode service = objectMapper.createObjectNode();
            service.put("ServiceCode", code);
            service.put("ServiceName", SERVICE_NAMES.getOrDefault(code, code));
            array.add(service);
        }
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return response;
    }

    private ObjectNode listQuotas(String serviceCode, String quotaCodeFilter, String appliedAtLevel,
                                  String nextToken, Integer maxResults, String region, String accountId, boolean applied) {
        requireServiceCode(serviceCode);
        List<QuotaDefinition> quotas = quotasFor(serviceCode);
        if (quotaCodeFilter != null && !quotaCodeFilter.isEmpty()) {
            quotas = quotas.stream().filter(q -> q.quotaCode().equals(quotaCodeFilter)).toList();
        }
        // Filter by QuotaAppliedAtLevel: ACCOUNT, RESOURCE, or ALL (exact match per AppliedLevelEnum)
        if (appliedAtLevel != null && !appliedAtLevel.isBlank()) {
            if (!"ALL".equals(appliedAtLevel) && !"ACCOUNT".equals(appliedAtLevel) && !"RESOURCE".equals(appliedAtLevel)) {
                throw new AwsException("IllegalArgumentException",
                        "Invalid value for QuotaAppliedAtLevel: " + appliedAtLevel + ". Valid values: ACCOUNT, RESOURCE, ALL.", 400);
            }
            if (!"ALL".equals(appliedAtLevel)) {
                quotas = quotas.stream()
                        .filter(q -> appliedAtLevel.equalsIgnoreCase(q.appliedAtLevel()))
                        .toList();
            }
        }
        String listing = String.join("/", applied ? "ListServiceQuotas" : "ListAWSDefaultServiceQuotas", accountId,
                region, serviceCode, quotaCodeFilter, appliedAtLevel);
        Page<QuotaDefinition> page = paginate(quotas, listing, nextToken, maxResults);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode array = response.putArray("Quotas");
        for (QuotaDefinition quota : page.items()) {
            array.add(quotaNode(serviceCode, quota, region, accountId, applied));
        }
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return response;
    }

    public ObjectNode getServiceQuota(String serviceCode, String quotaCode, String region, String accountId) {
        return getQuota(serviceCode, quotaCode, region, accountId, true);
    }

    public ObjectNode getAwsDefaultServiceQuota(String serviceCode, String quotaCode, String region, String accountId) {
        return getQuota(serviceCode, quotaCode, region, accountId, false);
    }

    private ObjectNode getQuota(String serviceCode, String quotaCode, String region, String accountId, boolean applied) {
        requireServiceCode(serviceCode);
        if (quotaCode == null || quotaCode.isEmpty()) {
            throw new AwsException("IllegalArgumentException",
                    "Invalid input: QuotaCode must not be empty.", 400);
        }
        QuotaDefinition quota = requireQuota(serviceCode, quotaCode);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("Quota", quotaNode(serviceCode, quota, region, accountId, applied));
        return response;
    }

    Optional<QuotaDefinition> findQuota(String serviceCode, String quotaCode) {
        return quotasFor(serviceCode).stream().filter(quota -> quota.quotaCode().equals(quotaCode)).findFirst();
    }

    private QuotaDefinition requireQuota(String serviceCode, String quotaCode) {
        return findQuota(serviceCode, quotaCode).orElseThrow(() -> new AwsException("NoSuchResourceException",
                "The request failed because the specified service quota does not exist.", 400));
    }

    /** What a request in a quota template says of its quota. */
    ObjectNode requireQuotaNode(String serviceCode, String quotaCode) {
        return identityNode(serviceCode, requireQuota(serviceCode, quotaCode));
    }

    /** What every answer about a quota says of it: its service, code, name and unit. */
    private ObjectNode identityNode(String serviceCode, QuotaDefinition quota) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("ServiceCode", serviceCode);
        node.put("ServiceName", SERVICE_NAMES.getOrDefault(serviceCode, serviceCode));
        node.put("QuotaCode", quota.quotaCode());
        node.put("QuotaName", quota.quotaName());
        node.put("Unit", "None");
        node.put("GlobalQuota", quota.globalQuota());
        return node;
    }

    List<QuotaDefinition> quotasFor(String serviceCode) {
        List<QuotaDefinition> quotas = new ArrayList<>(CURATED_QUOTAS.getOrDefault(serviceCode, List.of()));
        for (String name : GENERIC_QUOTA_NAMES) {
            quotas.add(new QuotaDefinition(
                    syntheticQuotaCode(serviceCode, name), name, GENERIC_QUOTA_VALUE,
                    "organizations".equals(serviceCode)));
        }
        return quotas;
    }

    /**
     * Deterministic {@code L-XXXXXXXX} code for generated quotas so that a code
     * observed in {@code ListServiceQuotas} always resolves in {@code GetServiceQuota}.
     */
    static String syntheticQuotaCode(String serviceCode, String quotaName) {
        CRC32 crc = new CRC32();
        crc.update((serviceCode + "/" + quotaName).getBytes(StandardCharsets.UTF_8));
        return "L-%08X".formatted(crc.getValue());
    }

    private ObjectNode quotaNode(String serviceCode, QuotaDefinition quota, String region, String accountId,
                                  boolean applied) {
        ObjectNode node = identityNode(serviceCode, quota);
        node.put("QuotaArn", quotaArn(serviceCode, quota.quotaCode(), region, accountId));
        double value = applied && "ec2".equals(serviceCode) && "L-1216C47A".equals(quota.quotaCode())
                ? standardOnDemandVcpus : quota.value();
        if (applied && "vpc".equals(serviceCode) && "L-0EA8095F".equals(quota.quotaCode())) {
            value = rulesPerSecurityGroup;
        }
        node.put("Value", value);
        node.put("Adjustable", true);
        node.put("QuotaAppliedAtLevel", quota.appliedAtLevel());
        return node;
    }

    /**
     * Unknown-but-well-formed service codes deliberately generate a quota catalog, which makes the
     * shape check load-bearing: without it a code that cannot name any service — {@code "!!!"} —
     * comes back with invented quotas instead of an error. The model constrains ServiceCode to at
     * most 63 characters matching {@code [a-zA-Z][a-zA-Z0-9-]{1,63}} (the pattern's own minimum of
     * two characters is the binding one, the shape's {@code min: 1} notwithstanding).
     */
    private static void requireServiceCode(String serviceCode) {
        if (serviceCode == null || serviceCode.isEmpty()) {
            throw new AwsException("IllegalArgumentException",
                    "Invalid input: ServiceCode must not be empty.", 400);
        }
        if (serviceCode.length() > 63 || !SERVICE_CODE_PATTERN.matcher(serviceCode).matches()) {
            throw new AwsException("IllegalArgumentException",
                    "Invalid input: ServiceCode must match [a-zA-Z][a-zA-Z0-9-]{1,63} "
                            + "and be at most 63 characters.", 400);
        }
    }

    /** The page a request asks for; {@code listing} names what is listed, and a token of another one is refused. */
    private static <T> Page<T> paginate(List<T> items, String listing, String nextToken, Integer maxResults) {
        requireMaxResults(maxResults);
        int start = decodeToken(listing, nextToken);
        if (start < 0 || start > items.size()) {
            throw invalidToken();
        }
        int end = (maxResults == null) ? items.size() : Math.min(items.size(), start + maxResults);
        String next = (end < items.size()) ? encodeToken(listing, end) : null;
        return new Page(items.subList(start, end), next);
    }

    /**
     * Hands {@code each} the page of {@code items}, in the order of their {@code key}s, that the request asks for and
     * puts the next page's token, if any. The token names the last item returned, so the next page goes on after it
     * whatever was added or deleted in between; as with {@link #paginate}, one of another {@code listing} is refused.
     */
    static <T> void addPage(ObjectNode response, List<T> items, Function<T, String> key, String listing,
                            JsonNode request, Consumer<T> each) {
        JsonNode maxResults = request.path("MaxResults");
        addPage(response, items, key, listing, JsonNodes.asText(request.path("NextToken"), null),
                maxResults.isNumber() ? JsonNodes.intValue(maxResults) : null, each);
    }

    private static <T> void addPage(ObjectNode response, List<T> items, Function<T, String> key, String listing,
                                    String nextToken, Integer maxResults, Consumer<T> each) {
        requireMaxResults(maxResults);
        String after = nextToken == null ? "" : keyAfter(listing, nextToken);
        List<T> rest = items.stream().filter(item -> key.apply(item).compareTo(after) > 0)
                .sorted(Comparator.comparing(key)).toList();
        List<T> page = maxResults == null || rest.size() <= maxResults ? rest : rest.subList(0, maxResults);
        page.forEach(each);
        if (page.size() < rest.size()) {
            response.put("NextToken", Base64Url.encode(listing + ":" + key.apply(page.getLast())));
        }
    }

    /** The key of the item a token of {@code listing} was given after. */
    private static String keyAfter(String listing, String token) {
        try {
            String decoded = Base64Url.decode(token);
            if (decoded.startsWith(listing + ":")) {
                return decoded.substring(listing.length() + 1);
            }
        } catch (IllegalArgumentException ignored) {
            // Not a token Floci gave, as one of another listing is not.
        }
        throw invalidToken();
    }

    private static void requireMaxResults(Integer maxResults) {
        if (maxResults != null && (maxResults < 1 || maxResults > 100)) {
            throw new AwsException("IllegalArgumentException",
                    "Invalid input: MaxResults must be between 1 and 100.", 400);
        }
    }

    private static AwsException invalidToken() {
        return new AwsException("InvalidPaginationTokenException", "Invalid NextToken.", 400);
    }

    private static String encodeToken(String listing, int offset) {
        return Base64Url.encode(listing + ":" + offset);
    }

    private static int decodeToken(String listing, String token) {
        if (token == null) {
            return 0;
        }
        if (token.isEmpty()) {
            return -1;
        }
        try {
            String decoded = Base64Url.decode(token);
            int offset = decoded.lastIndexOf(':');
            return offset >= 0 && decoded.substring(0, offset).equals(listing)
                    ? Integer.parseInt(decoded.substring(offset + 1)) : -1;
        } catch (IllegalArgumentException e) {
            return -1;
        }
    }

    public ObjectNode listRequestedServiceQuotaChangeHistoryByQuota(String serviceCode, String quotaCode,
                                                                    String nextToken, Integer maxResults,
                                                                    String region, String accountId) {
        requireServiceCode(serviceCode);
        if (quotaCode == null || quotaCode.isBlank()) {
            throw new AwsException("IllegalArgumentException", "Invalid input: QuotaCode must not be empty.", 400);
        }
        requireQuota(serviceCode, quotaCode);
        String listing = String.join("/", "ListRequestedServiceQuotaChangeHistoryByQuota", accountId, region,
                serviceCode, quotaCode);
        return history(accountId, region, requested -> serviceCode.equals(text(requested, "ServiceCode"))
                && quotaCode.equals(text(requested, "QuotaCode")), listing, nextToken, maxResults);
    }

    /** The stored requests that match the request's filters, newest first. */
    public ObjectNode listRequestedServiceQuotaChangeHistory(JsonNode request, String region, String accountId) {
        ServiceQuotasRequestShapes.check("ListRequestedServiceQuotaChangeHistory", request);
        String serviceCode = JsonNodes.asText(request.path("ServiceCode"), null);
        String status = JsonNodes.asText(request.path("Status"), null);
        String level = JsonNodes.asText(request.path("QuotaRequestedAtLevel"), "ACCOUNT");
        String listing = String.join("/", "ListRequestedServiceQuotaChangeHistory", accountId, region, serviceCode,
                status, level);
        JsonNode maxResults = request.path("MaxResults");
        return history(accountId, region, requested ->
                        (serviceCode == null || serviceCode.equals(text(requested, "ServiceCode")))
                                && (status == null || status.equals(text(requested, "Status")))
                                && ("ALL".equals(level) || level.equals(text(requested, "QuotaRequestedAtLevel"))),
                listing, JsonNodes.asText(request.path("NextToken"), null),
                maxResults.isNumber() ? JsonNodes.intValue(maxResults) : null);
    }

    /** The page of the account's requests in {@code region} that {@code filter} accepts, newest first. */
    private ObjectNode history(String accountId, String region, Predicate<ObjectNode> filter, String listing,
                               String nextToken, Integer maxResults) {
        List<ObjectNode> matching = requestedQuotaStore.scanForAccount(accountId, key -> key.startsWith(region + "/"))
                .stream().filter(filter).toList();
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode array = response.putArray("RequestedQuotas");
        addPage(response, matching, NEWEST_FIRST, listing, nextToken, maxResults,
                requested -> array.add(requested.deepCopy()));
        return response;
    }

    /** Marks a pending request as having a support case. Floci has no Support service to read the case from. */
    public ObjectNode createSupportCase(JsonNode request, String region, String accountId) {
        ServiceQuotasRequestShapes.check("CreateSupportCase", request);
        String key = region + "/" + text(request, "RequestId");
        synchronized (openRequestLock) {
            ObjectNode requested = requestedQuotaStore.getForAccount(accountId, key)
                    .orElseThrow(ServiceQuotasService::noSuchRequest).deepCopy();
            if (CASE_OPENED.equals(text(requested, "Status"))) {
                throw new AwsException("ResourceAlreadyExistsException",
                        "The quota increase request already has a support case.", 400);
            }
            Instant now = Instant.now();
            requested.put("Status", CASE_OPENED);
            requested.put("CaseId", "case-" + accountId + "-" + now.atZone(ZoneOffset.UTC).getYear() + "-"
                    + UUID.randomUUID().toString().replace("-", "").substring(0, 16));
            requested.put("LastUpdated", now.getEpochSecond());
            requestedQuotaStore.putForAccount(accountId, key, requested);
        }
        return objectMapper.createObjectNode();
    }

    public ObjectNode listTagsForResource(JsonNode request, String region, String accountId) {
        ServiceQuotasRequestShapes.check("ListTagsForResource", request);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode array = response.putArray("Tags");
        tagStore.getForAccount(accountId, taggedQuota(request, region, accountId)).orElse(Map.of())
                .forEach((key, value) -> array.addObject().put("Key", key).put("Value", value));
        return response;
    }

    public ObjectNode tagResource(JsonNode request, String region, String accountId) {
        ServiceQuotasRequestShapes.check("TagResource", request);
        String quota = taggedQuota(request, region, accountId);
        synchronized (tagStore) {
            Map<String, String> tags = new LinkedHashMap<>(tagStore.getForAccount(accountId, quota).orElse(Map.of()));
            for (JsonNode tag : request.path("Tags")) {
                String key = text(tag, "Key");
                if (key.toLowerCase(Locale.ROOT).startsWith("aws:")) {
                    throw new AwsException("IllegalArgumentException",
                            "Invalid input: tag keys beginning with aws: are reserved.", 400);
                }
                tags.put(key, text(tag, "Value"));
            }
            if (tags.size() > MAX_TAGS) {
                throw new AwsException("TooManyTagsException",
                        "You've exceeded the number of tags allowed for a resource.", 400);
            }
            tagStore.putForAccount(accountId, quota, tags);
        }
        return objectMapper.createObjectNode();
    }

    public ObjectNode untagResource(JsonNode request, String region, String accountId) {
        ServiceQuotasRequestShapes.check("UntagResource", request);
        String quota = taggedQuota(request, region, accountId);
        synchronized (tagStore) {
            Map<String, String> tags = new LinkedHashMap<>(tagStore.getForAccount(accountId, quota).orElse(Map.of()));
            request.path("TagKeys").forEach(key -> tags.remove(JsonNodes.asText(key)));
            tagStore.putForAccount(accountId, quota, tags);
        }
        return objectMapper.createObjectNode();
    }

    /** The ARN of the quota a tag request names, which must be one of the caller's in this Region. */
    private String taggedQuota(JsonNode request, String region, String accountId) {
        String arn = text(request, "ResourceARN");
        if (AwsArnUtils.isArnFor(arn, "servicequotas")) {
            AwsArnUtils.Arn quota = AwsArnUtils.parse(arn);
            if (findQuota(quota.resourceType(), quota.resourceId()).isPresent()
                    && arn.equals(quotaArn(quota.resourceType(), quota.resourceId(), region, accountId))) {
                return arn;
            }
        }
        throw new AwsException("NoSuchResourceException", "The specified resource does not exist.", 400);
    }

    private static String quotaArn(String serviceCode, String quotaCode, String region, String accountId) {
        return AwsArnUtils.Arn.of("servicequotas", region, accountId, serviceCode + "/" + quotaCode).toString();
    }

    private static String text(JsonNode node, String field) {
        return JsonNodes.asText(node.path(field));
    }

    private static AwsException noSuchRequest() {
        return new AwsException("NoSuchResourceException",
                "The request failed because the specified request ID does not exist.", 400);
    }

    record QuotaDefinition(String quotaCode, String quotaName, double value, boolean globalQuota, String appliedAtLevel) {
        public QuotaDefinition(String quotaCode, String quotaName, double value, boolean globalQuota) {
            this(quotaCode, quotaName, value, globalQuota, "ACCOUNT");
        }
    }

    private record Page<T>(List<T> items, String nextToken) {
    }

    public ObjectNode requestServiceQuotaIncrease(String serviceCode, String quotaCode, Double desiredValue,
                                                  String contextId, String region, String accountId) {
        requireServiceCode(serviceCode);
        if (quotaCode == null || quotaCode.isEmpty()) {
            throw new AwsException("IllegalArgumentException",
                    "Invalid input: QuotaCode must not be empty.", 400);
        }
        if (desiredValue == null) {
            throw new AwsException("IllegalArgumentException",
                    "Invalid input: DesiredValue must not be null.", 400);
        }
        if (desiredValue < 0 || desiredValue > 10000000000.0) {
            throw new AwsException("IllegalArgumentException",
                    "Invalid input: DesiredValue must be between 0 and 10000000000.", 400);
        }
        QuotaDefinition quota = requireQuota(serviceCode, quotaCode);

        String id = UUID.randomUUID().toString();

        long now = Instant.now().getEpochSecond();

        ObjectNode requestedQuota = identityNode(serviceCode, quota);
        requestedQuota.put("Id", id);
        requestedQuota.put("QuotaArn", quotaArn(serviceCode, quotaCode, region, accountId));
        requestedQuota.put("DesiredValue", desiredValue);
        requestedQuota.put("Status", "PENDING");
        requestedQuota.put("Requester", "floci-emulator");
        requestedQuota.put("QuotaRequestedAtLevel", contextId == null ? "ACCOUNT" : "RESOURCE");
        requestedQuota.put("Created", now);
        requestedQuota.put("LastUpdated", now);
        if (contextId != null) {
            ObjectNode context = objectMapper.createObjectNode();
            context.put("ContextId", contextId);
            context.put("ContextScope", "RESOURCE");
            requestedQuota.set("QuotaContext", context);
        }

        storeOpenRequest(accountId, region, serviceCode, quotaCode, id, requestedQuota);

        ObjectNode response = objectMapper.createObjectNode();
        response.set("RequestedQuota", requestedQuota);
        return response;
    }

    /**
     * AWS allows only one open increase request per quota, so the duplicate check and the
     * write must stand or fall as a unit: concurrent callers for the same quota must not
     * both pass the check.
     */
    private void storeOpenRequest(String accountId, String region, String serviceCode, String quotaCode,
                                  String id, ObjectNode requestedQuota) {
        synchronized (openRequestLock) {
            boolean hasOpen = requestedQuotaStore.scanForAccount(accountId, key -> key.startsWith(region + "/"))
                    .stream().anyMatch(r -> serviceCode.equals(JsonNodes.asText(r.path("ServiceCode")))
                            && quotaCode.equals(JsonNodes.asText(r.path("QuotaCode")))
                            && OPEN_STATUSES.contains(text(r, "Status")));
            if (hasOpen) {
                throw new AwsException("ResourceAlreadyExistsException",
                        "Only one open service quota increase request is allowed per quota.", 400);
            }
            requestedQuotaStore.putForAccount(accountId, region + "/" + id, requestedQuota.deepCopy());
        }
    }

    public ObjectNode getRequestedServiceQuotaChange(String requestId, String region, String accountId) {
        if (requestId == null || requestId.isEmpty()) {
            throw new AwsException("IllegalArgumentException",
                    "Invalid input: RequestId must not be empty.", 400);
        }
        ObjectNode requestedQuota = requestedQuotaStore.getForAccount(accountId, region + "/" + requestId)
                .orElseThrow(ServiceQuotasService::noSuchRequest);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("RequestedQuota", requestedQuota.deepCopy());
        return response;
    }
}
