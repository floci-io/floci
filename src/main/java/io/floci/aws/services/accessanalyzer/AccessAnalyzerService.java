package io.floci.aws.services.accessanalyzer;

import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.BoundedMaps;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SignedMarkers;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.accessanalyzer.model.Analyzer;
import io.floci.aws.services.accessanalyzer.model.ArchiveRule;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@ApplicationScoped
public class AccessAnalyzerService implements AccountPurgeable, Resettable, StoredResourceArns {
    private static final int MAX_ARCHIVE_RULES = 100;
    private static final int DEFAULT_PAGE = 100;
    private static final int MAX_PAGE = 1000;
    /** Deletes remembered, so that a repeat of one is told by its client token. */
    private static final int MAX_REMEMBERED_DELETES = 1000;

    private final AccountAwareStorageBackend<Analyzer> analyzers;
    private final RegionResolver regionResolver;
    private final Clock clock;
    private final SignedMarkers markers = new SignedMarkers();
    private final Map<List<String>, Boolean> deletes = BoundedMaps.leastRecentlyUsed(MAX_REMEMBERED_DELETES);

    @Inject
    public AccessAnalyzerService(StorageFactory storageFactory, RegionResolver regionResolver, Clock clock) {
        this.analyzers = storageFactory.create("accessanalyzer", "accessanalyzer-analyzers.json",
                new TypeReference<Map<String, Analyzer>>() {});
        this.regionResolver = regionResolver;
        this.clock = clock;
    }

    public synchronized Analyzer createAnalyzer(JsonNode request, String region) {
        AccessAnalyzerRequestShapes.check("CreateAnalyzer", request);
        String name = text(request, "analyzerName");
        String type = text(request, "type");
        String key = storageKey(region, name);
        if (analyzers.get(key).isPresent()) {
            throw new AwsException("ConflictException",
                    "Analyzer with the same name already exists", 409, resourceFields(name, "analyzer"));
        }

        List<Analyzer> inRegion = analyzers.scan(candidate -> candidate.startsWith(region + "::"));
        long sameType = inRegion.stream().filter(analyzer -> type.equals(analyzer.getType())).count();
        if (sameType >= analyzerLimit(type)) {
            throw new AwsException("ServiceQuotaExceededException",
                    "The analyzer quota for this account or organization in the Region has been exceeded.", 402,
                    resourceFields(name, "analyzer"));
        }

        Analyzer analyzer = new Analyzer();
        analyzer.setName(name);
        analyzer.setType(type);
        analyzer.setStatus("ACTIVE");
        analyzer.setCreatedAt(now().toString());
        analyzer.setArn(regionResolver.buildArn("access-analyzer", region, "analyzer/" + name));
        analyzer.setTags(readTags(request.get("tags")));
        if (request.hasNonNull("configuration")) {
            analyzer.setConfiguration(request.get("configuration").deepCopy());
        }
        for (JsonNode rule : request.path("archiveRules")) {
            addArchiveRule(analyzer, text(rule, "ruleName"), rule.get("filter"), null);
        }
        analyzers.put(key, analyzer);
        return analyzer;
    }

    public PaginatedResult<Analyzer> listAnalyzers(String region, String type, Integer maxResults, String nextToken) {
        String requestedType = type == null || type.isBlank() ? null : type;
        ObjectNode request = JsonNodeFactory.instance.objectNode();
        if (requestedType != null) {
            request.put("type", requestedType);
        }
        AccessAnalyzerRequestShapes.check("ListAnalyzers", request);
        List<Analyzer> matching = analyzers.scan(key -> key.startsWith(region + "::")).stream()
                .filter(analyzer -> requestedType == null || requestedType.equals(analyzer.getType()))
                .toList();
        return Pagination.paginate(matching, Analyzer::getName, maxResults, nextToken,
                DEFAULT_PAGE, MAX_PAGE, "ValidationException");
    }

    /** Deletes an analyzer with its archive rules. A repeat with the client token of that delete changes nothing. */
    public synchronized void deleteAnalyzer(String region, String analyzerName, String clientToken) {
        AccessAnalyzerRequestShapes.check("DeleteAnalyzer", named(analyzerName));
        List<String> delete = clientToken == null ? null
                : List.of(regionResolver.getAccountId(), region, analyzerName, clientToken);
        if (delete != null && deletes.containsKey(delete)) {
            return;
        }
        requireAnalyzer(region, analyzerName);
        analyzers.delete(storageKey(region, analyzerName));
        if (delete != null) {
            deletes.put(delete, Boolean.TRUE);
        }
    }

    public synchronized void createArchiveRule(String region, String analyzerName, JsonNode request) {
        AccessAnalyzerRequestShapes.check("CreateArchiveRule", request);
        Analyzer analyzer = requireAnalyzer(region, analyzerName);
        String ruleName = text(request, "ruleName");
        String clientToken = text(request, "clientToken");
        ArchiveRule existing = analyzer.getArchiveRules().get(ruleName);
        if (existing != null && clientToken != null && clientToken.equals(existing.creationToken())
                && request.get("filter").equals(existing.createdWith())) {
            return;
        }
        addArchiveRule(analyzer, ruleName, request.get("filter"), clientToken);
        analyzers.put(storageKey(region, analyzerName), analyzer);
    }

    public synchronized ArchiveRule getArchiveRule(String region, String analyzerName, String ruleName) {
        AccessAnalyzerRequestShapes.check("GetArchiveRule", named(analyzerName, ruleName));
        return requireArchiveRule(requireAnalyzer(region, analyzerName), ruleName);
    }

    /** Replaces a rule's filter. AWS applies the new filter under a client token it has seen before too. */
    public synchronized void updateArchiveRule(String region, String analyzerName, String ruleName,
                                               JsonNode request) {
        AccessAnalyzerRequestShapes.check("UpdateArchiveRule", request);
        Analyzer analyzer = requireAnalyzer(region, analyzerName);
        ArchiveRule changed = requireArchiveRule(analyzer, ruleName)
                .withFilter(request.get("filter").deepCopy(), now());
        putArchiveRule(analyzer, changed);
        analyzers.put(storageKey(region, analyzerName), analyzer);
    }

    /** Deletes a rule. AWS answers the delete of a rule that is already gone like the first. */
    public synchronized void deleteArchiveRule(String region, String analyzerName, String ruleName) {
        AccessAnalyzerRequestShapes.check("DeleteArchiveRule", named(analyzerName, ruleName));
        Analyzer analyzer = requireAnalyzer(region, analyzerName);
        Map<String, ArchiveRule> rules = new LinkedHashMap<>(analyzer.getArchiveRules());
        if (rules.remove(ruleName) != null) {
            analyzer.setArchiveRules(Collections.unmodifiableMap(rules));
            analyzers.put(storageKey(region, analyzerName), analyzer);
        }
    }

    /**
     * The rules of an analyzer by name. An analyzer that is not there has none: the operation does not list
     * {@code ResourceNotFoundException} among its errors.
     */
    public synchronized PaginatedResult<ArchiveRule> listArchiveRules(String region, String analyzerName,
                                                                      Integer maxResults, String nextToken) {
        AccessAnalyzerRequestShapes.check("ListArchiveRules", named(analyzerName));
        List<ArchiveRule> rules = analyzers.get(storageKey(region, analyzerName))
                .map(analyzer -> List.copyOf(analyzer.getArchiveRules().values()))
                .orElse(List.of());
        int limit = Pagination.checkPageSize(maxResults, DEFAULT_PAGE, MAX_PAGE, "ValidationException");
        return Pagination.slice(rules, ArchiveRule::ruleName, limit, nextToken, markers,
                regionResolver.getAccountId() + ":" + region + ":" + analyzerName,
                token -> AccessAnalyzerRequestShapes.invalid("Invalid nextToken"));
    }

    private void addArchiveRule(Analyzer analyzer, String ruleName, JsonNode filter, String clientToken) {
        if (analyzer.getArchiveRules().containsKey(ruleName)) {
            throw new AwsException("ConflictException", "Archive rule with the same name already exists", 409,
                    resourceFields(ruleName, "archive-rule"));
        }
        if (analyzer.getArchiveRules().size() >= MAX_ARCHIVE_RULES) {
            throw new AwsException("ServiceQuotaExceededException",
                    "The archive rule quota for this analyzer has been exceeded.", 402,
                    resourceFields(ruleName, "archive-rule"));
        }
        Instant created = now();
        JsonNode stored = filter.deepCopy();
        putArchiveRule(analyzer, new ArchiveRule(ruleName, stored, created, created, stored, clientToken));
    }

    private static void putArchiveRule(Analyzer analyzer, ArchiveRule rule) {
        Map<String, ArchiveRule> rules = new LinkedHashMap<>(analyzer.getArchiveRules());
        rules.put(rule.ruleName(), rule);
        analyzer.setArchiveRules(Collections.unmodifiableMap(rules));
    }

    private static ArchiveRule requireArchiveRule(Analyzer analyzer, String ruleName) {
        ArchiveRule rule = analyzer.getArchiveRules().get(ruleName);
        if (rule == null) {
            throw archiveRuleNotFound(ruleName);
        }
        return rule;
    }

    synchronized Map<String, String> listTags(String region, String arn) {
        return new LinkedHashMap<>(analyzerOf(region, arn).getTags());
    }

    synchronized void tagAnalyzer(String region, String arn, Map<String, String> added) {
        Analyzer analyzer = analyzerOf(region, arn);
        requireValidTags(added);
        Map<String, String> tags = new LinkedHashMap<>(analyzer.getTags());
        tags.putAll(added);
        analyzer.setTags(tags);
        analyzers.put(storageKey(region, analyzer.getName()), analyzer);
    }

    synchronized void untagAnalyzer(String region, String arn, List<String> tagKeys) {
        Analyzer analyzer = analyzerOf(region, arn);
        Map<String, String> tags = new LinkedHashMap<>(analyzer.getTags());
        tagKeys.forEach(tags::remove);
        analyzer.setTags(tags);
        analyzers.put(storageKey(region, analyzer.getName()), analyzer);
    }

    /** The analyzer of the request's account and Region whose ARN is {@code arn}. */
    private Analyzer analyzerOf(String region, String arn) {
        String name = AwsArnUtils.parse(arn).resourceId();
        return analyzers.get(storageKey(region, name))
                .filter(analyzer -> arn.equals(analyzer.getArn()))
                .orElseThrow(() -> analyzerNotFound(name));
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.SECONDS);
    }

    @Override
    public String namespace() {
        return "access-analyzer";
    }

    /** A request names an analyzer by its name, which its ARN carries whole, so there is nothing to find. */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    /**
     * The tags of the analyzer whose ARN is {@code arn}, in the request's account, where the handlers read: an ARN of
     * another account names none. Read in place under the Region the ARN names and the analyzer's name, an analyzer
     * stored before storage was account-aware included, and matched on the whole ARN.
     */
    @Override
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "access-analyzer")) {
            return Map.of();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        if (!parsed.accountId().equals(regionResolver.getAccountId()) || !parsed.resource().startsWith("analyzer/")) {
            return Map.of();
        }
        Map<String, String> tags = AccountAwareStorageBackend.readInAccount(analyzers, parsed.accountId(),
                        storageKey(parsed.region(), parsed.resource().substring("analyzer/".length())))
                .filter(analyzer -> arn.equals(analyzer.getArn()))
                .map(Analyzer::getTags)
                .orElse(Map.of());
        return new LinkedHashMap<>(tags);
    }

    private static int analyzerLimit(String type) {
        return switch (type) {
            case "ORGANIZATION", "ORGANIZATION_UNUSED_ACCESS" -> 5;
            case "ACCOUNT", "ACCOUNT_UNUSED_ACCESS", "ACCOUNT_INTERNAL_ACCESS",
                    "ORGANIZATION_INTERNAL_ACCESS" -> 1;
            default -> throw new IllegalArgumentException("Unsupported analyzer type: " + type);
        };
    }

    @Override
    public synchronized void purgeAccount(String accountId) {
        deletes.keySet().removeIf(delete -> delete.getFirst().equals(accountId));
    }

    @Override
    public void clear() {
        analyzers.clear();
        deletes.clear();
    }

    private static Map<String, String> readTags(JsonNode node) {
        Map<String, String> tags = new LinkedHashMap<>();
        if (node != null && !node.isNull()) {
            node.properties().forEach(entry -> tags.put(entry.getKey(), entry.getValue().stringValue(null)));
        }
        requireValidTags(tags);
        return tags;
    }

    private static void requireValidTags(Map<String, String> tags) {
        tags.forEach((key, value) -> {
            if (key.isEmpty() || key.length() > 128 || key.startsWith("aws:") || value.length() > 256) {
                throw AccessAnalyzerRequestShapes.invalid("tags contain an invalid key or value.");
            }
        });
    }

    private static String text(JsonNode request, String field) {
        JsonNode node = request == null ? null : request.get(field);
        return node != null && node.isString() ? node.stringValue(null) : null;
    }

    private static String storageKey(String region, String analyzerName) {
        return region + "::" + analyzerName;
    }

    public synchronized Analyzer getAnalyzer(String region, String analyzerName) {
        AccessAnalyzerRequestShapes.check("GetAnalyzer", named(analyzerName));
        return requireAnalyzer(region, analyzerName);
    }

    private Analyzer requireAnalyzer(String region, String analyzerName) {
        return analyzers.get(storageKey(region, analyzerName)).orElseThrow(() -> analyzerNotFound(analyzerName));
    }

    private static ObjectNode named(String analyzerName) {
        return JsonNodeFactory.instance.objectNode().put("analyzerName", analyzerName);
    }

    private static ObjectNode named(String analyzerName, String ruleName) {
        return named(analyzerName).put("ruleName", ruleName);
    }

    private static AwsException analyzerNotFound(String analyzerName) {
        return new AwsException("ResourceNotFoundException", "Analyzer not found", 404,
                resourceFields(analyzerName, "analyzer"));
    }

    private static AwsException archiveRuleNotFound(String ruleName) {
        return new AwsException("ResourceNotFoundException", "Archive rule not found", 404,
                resourceFields(ruleName, "archive-rule"));
    }

    private static Map<String, Object> resourceFields(String resourceId, String resourceType) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("resourceType", resourceType);
        if (resourceId != null) {
            fields.put("resourceId", resourceId);
        }
        return fields;
    }
}
