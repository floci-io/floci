package io.floci.aws.services.configservice;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.configservice.model.AccountAggregationSource;
import io.floci.aws.services.configservice.model.AggregationAuthorization;
import io.floci.aws.services.configservice.model.Compliance;
import io.floci.aws.services.configservice.model.ComplianceByConfigRule;
import io.floci.aws.services.configservice.model.ComplianceByResource;
import io.floci.aws.services.configservice.model.ComplianceContributorCount;
import io.floci.aws.services.configservice.model.ComplianceSummary;
import io.floci.aws.services.configservice.model.ComplianceSummaryByResourceType;
import io.floci.aws.services.configservice.model.ConfigEvaluation;
import io.floci.aws.services.configservice.model.ConfigRule;
import io.floci.aws.services.configservice.model.ConfigRuleEvaluationStatus;
import io.floci.aws.services.configservice.model.ConfigurationAggregator;
import io.floci.aws.services.configservice.model.ConfigurationRecorder;
import io.floci.aws.services.configservice.model.ConfigurationRecorderStatus;
import io.floci.aws.services.configservice.model.ConformancePack;
import io.floci.aws.services.configservice.model.ConformancePackStatusDetail;
import io.floci.aws.services.configservice.model.DeliveryChannel;
import io.floci.aws.services.configservice.model.EvaluationModeConfiguration;
import io.floci.aws.services.configservice.model.EvaluationResult;
import io.floci.aws.services.configservice.model.EvaluationResultIdentifier;
import io.floci.aws.services.configservice.model.EvaluationResultQualifier;
import io.floci.aws.services.configservice.model.OrganizationAggregationSource;
import io.floci.aws.services.configservice.model.OrganizationConfigRule;
import io.floci.aws.services.configservice.model.OrganizationConfigRuleStatus;
import io.floci.aws.services.configservice.model.RetentionConfiguration;
import io.floci.core.storage.StorageBackedMap;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@ApplicationScoped
public class AwsConfigService {

    private static final String NO_SUCH_CONFIG_RULES_MESSAGE =
            "One or more ConfigRules provided in the request are invalid. Please check the configRule names.";
    private static final String NO_SUCH_RECORDER_BY_NAME_MESSAGE =
            "The name of the configuration recorder you entered cannot be found. "
                    + "Verify the configuration recorder name, and try again.";
    private static final String INVALID_NEXT_TOKEN_MESSAGE =
            "The specified next token is not valid. Specify the nextToken string that was returned "
                    + "in the previous response to get the next page of results.";
    private static final int RULE_CONTRIBUTOR_CAP = 25;
    private static final int RESOURCE_CONTRIBUTOR_CAP = 100;

    private final RegionResolver regionResolver;
    private final StorageFactory storageFactory;

    // region -> ruleName -> rule (nested)
    private Map<String, Map<String, ConfigRule>> configRules = new ConcurrentHashMap<>();
    // region -> packName -> pack (nested)
    private Map<String, Map<String, ConformancePack>> conformancePacks = new ConcurrentHashMap<>();
    // region -> ruleName -> organization config rule (nested)
    private Map<String, Map<String, OrganizationConfigRule>> organizationConfigRules = new ConcurrentHashMap<>();
    // region -> authorizationKey("accountId|region") -> authorization (nested)
    private Map<String, Map<String, AggregationAuthorization>> aggregationAuthorizations = new ConcurrentHashMap<>();
    // account|region -> aggregatorName -> aggregator (nested)
    private Map<String, Map<String, ConfigurationAggregator>> configurationAggregators = new ConcurrentHashMap<>();
    // region -> ruleName -> resourceKey("Type|Id") -> evaluation (doubly nested)
    private Map<String, Map<String, Map<String, ConfigEvaluation>>> evaluations = new ConcurrentHashMap<>();

    // region -> recorder / channel / retention (flat)
    private Map<String, ConfigurationRecorder> configurationRecorders = new ConcurrentHashMap<>();
    private Map<String, DeliveryChannel> deliveryChannels = new ConcurrentHashMap<>();
    private Map<String, RetentionConfiguration> retentionConfigurations = new ConcurrentHashMap<>();

    // Recorder runtime state is scoped by account and region, like the other stores.
    // Whether each recorder is recording, and when it last started and stopped: persisted with the
    // recorders themselves, so a restart does not silently stop recording (which Terraform's
    // aws_config_configuration_recorder_status then plans to restart on every refresh).
    private Map<String, Boolean> recorderRunning = new ConcurrentHashMap<>();
    private Map<String, Long> recorderLastStartTime = new ConcurrentHashMap<>();
    private Map<String, Long> recorderLastStopTime = new ConcurrentHashMap<>();

    // per-rule evaluation timing is transient runtime state, keyed account + region + ruleName
    private final ConcurrentHashMap<String, Long> ruleFirstActivatedTime = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> ruleLastInvokedTime = new ConcurrentHashMap<>();

    // guards the check-then-act between a rule's existence and its evaluations, keyed
    // account + region + ruleName, so DeleteConfigRule can't race PutEvaluations/PutExternalEvaluation
    // into recreating a deleted rule's evaluation bucket for a later same-named rule to inherit
    private final ConcurrentHashMap<String, Object> ruleLocks = new ConcurrentHashMap<>();

    // resourceArn -> {tagKey -> tagValue} (flat outer, mutable inner)
    private Map<String, Map<String, String>> tags = new ConcurrentHashMap<>();

    @Inject
    public AwsConfigService(RegionResolver regionResolver, StorageFactory storageFactory) {
        this.regionResolver = regionResolver;
        this.storageFactory = storageFactory;
    }

    @PostConstruct
    void initializeStorage() {
        if (storageFactory == null) {
            return; // keeps non-CDI unit tests working
        }
        this.configRules = storageBacked("config-rules.json",
                new TypeReference<Map<String, Map<String, ConfigRule>>>() {});
        this.conformancePacks = storageBacked("config-conformance-packs.json",
                new TypeReference<Map<String, Map<String, ConformancePack>>>() {});
        this.organizationConfigRules = storageBacked("config-organization-rules.json",
                new TypeReference<Map<String, Map<String, OrganizationConfigRule>>>() {});
        this.aggregationAuthorizations = storageBacked("config-aggregation-authorizations.json",
                new TypeReference<Map<String, Map<String, AggregationAuthorization>>>() {});
        this.configurationAggregators = storageBacked("config-aggregators.json",
                new TypeReference<Map<String, Map<String, ConfigurationAggregator>>>() {});
        this.evaluations = storageBacked("config-evaluations.json",
                new TypeReference<Map<String, Map<String, Map<String, ConfigEvaluation>>>>() {});
        this.configurationRecorders = storageBacked("config-recorders.json",
                new TypeReference<Map<String, ConfigurationRecorder>>() {});
        this.recorderRunning = storageBacked("config-recorder-running.json",
                new TypeReference<Map<String, Boolean>>() {});
        this.recorderLastStartTime = storageBacked("config-recorder-last-start.json",
                new TypeReference<Map<String, Long>>() {});
        this.recorderLastStopTime = storageBacked("config-recorder-last-stop.json",
                new TypeReference<Map<String, Long>>() {});
        this.deliveryChannels = storageBacked("config-delivery-channels.json",
                new TypeReference<Map<String, DeliveryChannel>>() {});
        this.retentionConfigurations = storageBacked("config-retention.json",
                new TypeReference<Map<String, RetentionConfiguration>>() {});
        this.tags = storageBacked("config-tags.json",
                new TypeReference<Map<String, Map<String, String>>>() {});
        normalizeRegionMaps(configRules);
        normalizeRegionMaps(conformancePacks);
        normalizeRegionMaps(organizationConfigRules);
        normalizeRegionMaps(aggregationAuthorizations);
        normalizeRegionMaps(configurationAggregators);
        normalizeRegionMaps(tags);
        normalizeEvaluationMaps();
    }

    private <V> Map<String, V> storageBacked(String fileName, TypeReference<Map<String, V>> typeReference) {
        return new StorageBackedMap<>(storageFactory.create("config", fileName, typeReference));
    }

    /** After load, re-wrap persisted inner maps as {@link ConcurrentHashMap} (Jackson deserializes
     *  them as plain maps) so per-key mutation stays thread-safe. */
    private <V> void normalizeRegionMaps(Map<String, Map<String, V>> resources) {
        for (Map.Entry<String, Map<String, V>> entry : new ArrayList<>(resources.entrySet())) {
            if (!(entry.getValue() instanceof ConcurrentHashMap)) {
                resources.put(entry.getKey(), new ConcurrentHashMap<>(entry.getValue()));
            }
        }
    }

    /** Same as {@link #normalizeRegionMaps} but for the doubly nested evaluations map. */
    private void normalizeEvaluationMaps() {
        for (Map.Entry<String, Map<String, Map<String, ConfigEvaluation>>> regionEntry
                : new ArrayList<>(evaluations.entrySet())) {
            Map<String, Map<String, ConfigEvaluation>> ruleMaps = new ConcurrentHashMap<>();
            for (Map.Entry<String, Map<String, ConfigEvaluation>> ruleEntry : regionEntry.getValue().entrySet()) {
                ruleMaps.put(ruleEntry.getKey(), new ConcurrentHashMap<>(ruleEntry.getValue()));
            }
            evaluations.put(regionEntry.getKey(), ruleMaps);
        }
    }

    /** {@link StorageBackedMap} only flushes on a top-level put, so an in-place mutation of an
     *  inner map must be written back by re-putting the outer entry. */
    private <V> void persistRegion(Map<String, Map<String, V>> resources, String region) {
        Map<String, V> regionResources = resources.get(region);
        if (regionResources != null) {
            resources.put(region, regionResources);
        }
    }

    // --- Config Rules ---

    public ConfigRule putConfigRule(String region, ConfigRule requested) {
        return putConfigRule(region, requested, null);
    }

    /** Put is an upsert, and request tags are applied at creation only: the PutConfigRule model
     *  (config/2014-11-12) says a later Put with different Tags is treated as idempotent and leaves
     *  the tags alone, which TagResource/UntagResource change instead. The get-then-put runs under
     *  the lock delete takes, so a delete cannot land between them and orphan the creation tags. */
    public ConfigRule putConfigRule(String region, ConfigRule requested, List<Map<String, String>> tagList) {
        String ruleName = ruleNamed(region, requested);
        if (ruleName == null) {
            throw new AwsException("InvalidParameterValueException",
                    "ConfigRuleName must be specified.", 400);
        }
        synchronized (lockFor(ruleKey(region, ruleName))) {
            return storeConfigRule(region, requested, ruleName, tagList);
        }
    }

    /**
     * The name of the rule a put acts on. The PutConfigRule reference lets an update name its rule by
     * {@code ConfigRuleName}, {@code ConfigRuleId} or {@code ConfigRuleArn}, and requires the name only of a new
     * rule: a put giving an ARN or an id acts on the stored rule it names, the ARN first, and that rule keeps its
     * name; one giving neither is the rule of its name. An ARN or id naming no rule is refused, so a put never acts
     * on another rule than the one it names.
     */
    private String ruleNamed(String region, ConfigRule requested) {
        String arn = requested.configRuleArn();
        String id = requested.configRuleId();
        if (isBlank(arn) && isBlank(id)) {
            return requested.configRuleName();
        }
        boolean byArn = !isBlank(arn);
        return configRules.getOrDefault(region, Map.of()).values().stream()
                .filter(rule -> byArn ? arn.equals(rule.configRuleArn()) : id.equals(rule.configRuleId()))
                .map(ConfigRule::configRuleName)
                .findFirst()
                .orElseThrow(() -> new AwsException("InvalidParameterValueException", byArn
                        ? "The ConfigRuleArn " + arn + " does not name a config rule in this account and Region."
                        : "The ConfigRuleId " + id + " does not name a config rule in this account and Region.", 400));
    }

    private ConfigRule storeConfigRule(String region, ConfigRule requested, String ruleName,
                                       List<Map<String, String>> tagList) {
        Map<String, ConfigRule> store = rulesFor(region);
        ConfigRule existing = store.get(ruleName);
        String ruleId;
        String ruleArn;
        String state;
        if (existing != null) {
            ruleId = existing.configRuleId();
            ruleArn = existing.configRuleArn();
            state = existing.configRuleState();
        } else {
            ruleId = "config-rule-" + shortId();
            ruleArn = AwsArnUtils.Arn.of("config", region, regionResolver.getAccountId(),
                    "config-rule/" + ruleId).toString();
            state = isBlank(requested.configRuleState()) ? "ACTIVE" : requested.configRuleState();
            ruleFirstActivatedTime.putIfAbsent(ruleKey(region, ruleName), now());
        }
        List<EvaluationModeConfiguration> evaluationModes =
                requested.evaluationModes() == null || requested.evaluationModes().isEmpty()
                        ? List.of(new EvaluationModeConfiguration("DETECTIVE"))
                        : requested.evaluationModes();
        ConfigRule rule = new ConfigRule(ruleName, ruleArn, ruleId, requested.description(),
                requested.scope(), requested.source(), requested.inputParameters(),
                requested.maximumExecutionFrequency(), state, requested.createdBy(), evaluationModes);
        // Tags first: a later Put finds the rule and skips them, so a rule stored before its tags
        // and then a failed tag write could never get them back. This way a failed tag write leaves
        // no rule and the retry creates both.
        if (existing == null && tagList != null && !tagList.isEmpty()) {
            applyTags(ruleArn, tagList);
        }
        store.put(ruleName, rule);
        persistRegion(configRules, region);
        return rule;
    }

    private static AwsException noSuchConfigRule(String ruleName) {
        return new AwsException("NoSuchConfigRuleException",
                "The ConfigRule '" + ruleName + "' provided in the request is invalid. "
                        + "Please check the configRule name.", 400);
    }

    public void deleteConfigRule(String region, String ruleName) {
        if (isBlank(ruleName)) {
            throw noSuchConfigRule(ruleName);
        }
        synchronized (lockFor(ruleKey(region, ruleName))) {
            Map<String, ConfigRule> store = rulesFor(region);
            ConfigRule removed = store.remove(ruleName);
            if (removed == null) {
                throw noSuchConfigRule(ruleName);
            }
            persistRegion(configRules, region);
            tags.remove(removed.configRuleArn());
            Map<String, Map<String, ConfigEvaluation>> regionEvaluations = evaluations.get(region);
            if (regionEvaluations != null && regionEvaluations.remove(ruleName) != null) {
                persistRegion(evaluations, region);
            }
            ruleFirstActivatedTime.remove(ruleKey(region, ruleName));
            ruleLastInvokedTime.remove(ruleKey(region, ruleName));
        }
    }

    public List<ConfigRule> describeConfigRules(String region, List<String> ruleNames) {
        return describeConfigRules(region, ruleNames, false);
    }

    /** {@code namedNotFound}: a missing rule is reported by name (evaluation status) rather than as "one or more". */
    private List<ConfigRule> describeConfigRules(String region, List<String> ruleNames, boolean namedNotFound) {
        Map<String, ConfigRule> store = rulesFor(region);
        List<ConfigRule> result = new ArrayList<>();
        if (ruleNames == null || ruleNames.isEmpty()) {
            result.addAll(store.values());
        } else {
            for (String name : ruleNames) {
                ConfigRule rule = store.get(name);
                if (rule == null) {
                    throw namedNotFound ? noSuchConfigRule(name)
                            : new AwsException("NoSuchConfigRuleException", NO_SUCH_CONFIG_RULES_MESSAGE, 400);
                }
                result.add(rule);
            }
        }
        result.sort(Comparator.comparing(ConfigRule::configRuleName));
        return result;
    }

    public Paged<ConfigRule> describeConfigRulesPaged(String region, List<String> ruleNames, String nextToken) {
        return paginate(describeConfigRules(region, ruleNames), null, nextToken, 25);
    }

    public Paged<ConfigRuleEvaluationStatus> describeConfigRuleEvaluationStatus(String region,
            List<String> ruleNames, Integer limit, String nextToken) {
        List<ConfigRuleEvaluationStatus> statuses = new ArrayList<>();
        for (ConfigRule rule : describeConfigRules(region, ruleNames, true)) {
            String key = ruleKey(region, rule.configRuleName());
            Map<String, ConfigEvaluation> ruleEvaluations =
                    evaluationsFor(region).getOrDefault(rule.configRuleName(), Map.of());
            Long lastEvaluationTime = ruleEvaluations.values().stream()
                    .map(ConfigEvaluation::resultRecordedTime)
                    .filter(Objects::nonNull)
                    .max(Long::compareTo)
                    .orElse(ruleLastInvokedTime.get(key));
            boolean evaluationStarted = !ruleEvaluations.isEmpty() || ruleLastInvokedTime.containsKey(key);
            statuses.add(new ConfigRuleEvaluationStatus(
                    rule.configRuleName(), rule.configRuleArn(), rule.configRuleId(),
                    evaluationStarted, ruleFirstActivatedTime.get(key),
                    lastEvaluationTime, lastEvaluationTime));
        }
        return paginate(statuses, limit, nextToken, 150);
    }

    public void startConfigRulesEvaluation(String region, List<String> ruleNames) {
        Map<String, ConfigRule> store = rulesFor(region);
        for (String name : ruleNames) {
            if (!store.containsKey(name)) {
                throw noSuchConfigRule(name);
            }
        }
        for (String name : ruleNames) {
            ruleLastInvokedTime.put(ruleKey(region, name), now());
        }
    }

    // --- Evaluations ---

    public void putEvaluations(String region, String resultToken, List<ConfigEvaluation> newEvaluations,
            boolean testMode) {
        if (isBlank(resultToken)) {
            throw new AwsException("InvalidResultTokenException",
                    "The specified ResultToken is not valid.", 400);
        }
        newEvaluations.forEach(this::validateEvaluation);
        if (testMode) {
            return;
        }
        int separator = resultToken.indexOf(':');
        String ruleName = separator > 0 ? resultToken.substring(0, separator) : resultToken;
        synchronized (lockFor(ruleKey(region, ruleName))) {
            if (isBlank(ruleName) || !rulesFor(region).containsKey(ruleName)) {
                throw new AwsException("InvalidResultTokenException", "Result Token provided is invalid", 400);
            }
            storeEvaluations(region, ruleName, newEvaluations);
        }
    }

    public void putExternalEvaluation(String region, String ruleName, ConfigEvaluation evaluation) {
        validateEvaluation(evaluation);
        synchronized (lockFor(ruleKey(region, ruleName))) {
            ConfigRule rule = requireRule(region, ruleName);
            if (rule.source() == null || !"AWS".equals(rule.source().owner())
                    || !"AWS_CONFIG_PROCESS_CHECK".equals(rule.source().sourceIdentifier())) {
                throw new AwsException("InvalidParameterValueException",
                        "This API can only be applied to rules with sourceIdentifier as "
                                + "AWS_CONFIG_PROCESS_CHECK.", 400);
            }
            storeEvaluations(region, ruleName, List.of(evaluation));
        }
    }

    public void deleteEvaluationResults(String region, String ruleName) {
        synchronized (lockFor(ruleKey(region, ruleName))) {
            requireRule(region, ruleName);
            Map<String, Map<String, ConfigEvaluation>> regionEvaluations = evaluations.get(region);
            if (regionEvaluations != null && regionEvaluations.remove(ruleName) != null) {
                persistRegion(evaluations, region);
            }
        }
    }

    private void validateEvaluation(ConfigEvaluation evaluation) {
        if (evaluation == null || isBlank(evaluation.complianceResourceType())
                || isBlank(evaluation.complianceResourceId()) || isBlank(evaluation.complianceType())
                || evaluation.orderingTimestamp() == null) {
            throw new AwsException("InvalidParameterValueException",
                    "Each evaluation must specify ComplianceResourceType, ComplianceResourceId, "
                            + "ComplianceType and OrderingTimestamp.", 400);
        }
    }

    private void storeEvaluations(String region, String ruleName, List<ConfigEvaluation> newEvaluations) {
        long recordedTime = now();
        Map<String, ConfigEvaluation> ruleEvaluations = evaluationsFor(region)
                .computeIfAbsent(ruleName, r -> new ConcurrentHashMap<>());
        for (ConfigEvaluation evaluation : newEvaluations) {
            String key = resourceKey(evaluation.complianceResourceType(), evaluation.complianceResourceId());
            ruleEvaluations.compute(key, (ignoredKey, current) -> {
                if (current != null && current.orderingTimestamp() != null
                        && evaluation.orderingTimestamp() < current.orderingTimestamp()) {
                    return current;
                }
                return new ConfigEvaluation(
                        evaluation.complianceResourceType(),
                        evaluation.complianceResourceId(),
                        evaluation.complianceType(),
                        evaluation.annotation(),
                        evaluation.orderingTimestamp(),
                        recordedTime,
                        recordedTime);
            });
        }
        ruleLastInvokedTime.put(ruleKey(region, ruleName), recordedTime);
        persistRegion(evaluations, region);
    }

    // --- Compliance ---

    public Compliance complianceForRule(String region, String ruleName) {
        List<ConfigEvaluation> applicable = evaluationsFor(region)
                .getOrDefault(ruleName, Map.of()).values().stream()
                .filter(e -> !"NOT_APPLICABLE".equals(e.complianceType()))
                .toList();
        if (applicable.isEmpty()) {
            return new Compliance("INSUFFICIENT_DATA", null);
        }
        long nonCompliant = applicable.stream()
                .filter(e -> "NON_COMPLIANT".equals(e.complianceType()))
                .count();
        if (nonCompliant > 0) {
            return new Compliance("NON_COMPLIANT", contributorCount(nonCompliant, RULE_CONTRIBUTOR_CAP));
        }
        if (applicable.stream().anyMatch(e -> "INSUFFICIENT_DATA".equals(e.complianceType()))) {
            return new Compliance("INSUFFICIENT_DATA", null);
        }
        return new Compliance("COMPLIANT", null);
    }

    public Paged<ComplianceByConfigRule> describeComplianceByConfigRule(String region, List<String> ruleNames,
            List<String> complianceTypes, String nextToken) {
        List<ComplianceByConfigRule> entries = new ArrayList<>();
        for (ConfigRule rule : describeConfigRules(region, ruleNames)) {
            Compliance compliance = complianceForRule(region, rule.configRuleName());
            if (matchesComplianceFilter(complianceTypes, compliance.complianceType())) {
                entries.add(new ComplianceByConfigRule(rule.configRuleName(), compliance));
            }
        }
        return paginate(entries, null, nextToken, 25);
    }

    public Paged<ComplianceByResource> describeComplianceByResource(String region, String resourceType,
            String resourceId, List<String> complianceTypes, Integer limit, String nextToken) {
        if (!isBlank(resourceId) && isBlank(resourceType)) {
            throw new AwsException("InvalidParameterValueException",
                    "ResourceType must be specified when ResourceId is provided.", 400);
        }
        List<ComplianceByResource> entries = new ArrayList<>();
        for (List<ConfigEvaluation> resourceEvaluations
                : groupEvaluationsByResource(region, resourceType, resourceId).values()) {
            ConfigEvaluation first = resourceEvaluations.get(0);
            Compliance compliance = complianceForResource(resourceEvaluations);
            if (matchesComplianceFilter(complianceTypes, compliance.complianceType())) {
                entries.add(new ComplianceByResource(first.complianceResourceType(),
                        first.complianceResourceId(), compliance));
            }
        }
        entries.sort(Comparator.comparing(ComplianceByResource::resourceType)
                .thenComparing(ComplianceByResource::resourceId));
        return paginate(entries, limit, nextToken, 10);
    }

    public Paged<EvaluationResult> getComplianceDetailsByConfigRule(String region, String ruleName,
            List<String> complianceTypes, Integer limit, String nextToken) {
        requireRule(region, ruleName);
        List<EvaluationResult> results = evaluationsFor(region)
                .getOrDefault(ruleName, Map.of()).values().stream()
                .filter(e -> matchesComplianceFilter(complianceTypes, e.complianceType()))
                .sorted(Comparator.comparing(ConfigEvaluation::complianceResourceType)
                        .thenComparing(ConfigEvaluation::complianceResourceId))
                .map(e -> toEvaluationResult(ruleName, e))
                .collect(Collectors.toList());
        return paginate(results, limit, nextToken, 10);
    }

    public Paged<EvaluationResult> getComplianceDetailsByResource(String region, String resourceType,
            String resourceId, List<String> complianceTypes, String nextToken) {
        if (isBlank(resourceType) || isBlank(resourceId)) {
            throw new AwsException("InvalidParameterValueException",
                    "ResourceType and ResourceId must be specified.", 400);
        }
        String key = resourceKey(resourceType, resourceId);
        List<EvaluationResult> results = new ArrayList<>();
        evaluationsFor(region).forEach((ruleName, ruleEvaluations) -> {
            ConfigEvaluation evaluation = ruleEvaluations.get(key);
            if (evaluation != null && matchesComplianceFilter(complianceTypes, evaluation.complianceType())) {
                results.add(toEvaluationResult(ruleName, evaluation));
            }
        });
        results.sort(Comparator.comparing(r ->
                r.evaluationResultIdentifier().evaluationResultQualifier().configRuleName()));
        return paginate(results, null, nextToken, 10);
    }

    public ComplianceSummary getComplianceSummaryByConfigRule(String region) {
        long compliant = 0;
        long nonCompliant = 0;
        for (String ruleName : rulesFor(region).keySet()) {
            String complianceType = complianceForRule(region, ruleName).complianceType();
            if ("COMPLIANT".equals(complianceType)) {
                compliant++;
            } else if ("NON_COMPLIANT".equals(complianceType)) {
                nonCompliant++;
            }
        }
        return new ComplianceSummary(contributorCount(compliant, RULE_CONTRIBUTOR_CAP),
                contributorCount(nonCompliant, RULE_CONTRIBUTOR_CAP), now());
    }

    public List<ComplianceSummaryByResourceType> getComplianceSummaryByResourceType(String region,
            List<String> resourceTypes) {
        Map<String, long[]> countsByType = new HashMap<>();
        for (List<ConfigEvaluation> resourceEvaluations
                : groupEvaluationsByResource(region, null, null).values()) {
            String type = resourceEvaluations.get(0).complianceResourceType();
            String complianceType = complianceForResource(resourceEvaluations).complianceType();
            long[] counts = countsByType.computeIfAbsent(type, t -> new long[2]);
            if ("COMPLIANT".equals(complianceType)) {
                counts[0]++;
            } else if ("NON_COMPLIANT".equals(complianceType)) {
                counts[1]++;
            }
        }
        long timestamp = now();
        if (resourceTypes == null || resourceTypes.isEmpty()) {
            long compliant = countsByType.values().stream().mapToLong(c -> c[0]).sum();
            long nonCompliant = countsByType.values().stream().mapToLong(c -> c[1]).sum();
            return List.of(new ComplianceSummaryByResourceType(null, new ComplianceSummary(
                    contributorCount(compliant, RESOURCE_CONTRIBUTOR_CAP),
                    contributorCount(nonCompliant, RESOURCE_CONTRIBUTOR_CAP), timestamp)));
        }
        List<ComplianceSummaryByResourceType> result = new ArrayList<>();
        for (String type : resourceTypes) {
            long[] counts = countsByType.getOrDefault(type, new long[2]);
            result.add(new ComplianceSummaryByResourceType(type, new ComplianceSummary(
                    contributorCount(counts[0], RESOURCE_CONTRIBUTOR_CAP),
                    contributorCount(counts[1], RESOURCE_CONTRIBUTOR_CAP), timestamp)));
        }
        return result;
    }

    private Map<String, List<ConfigEvaluation>> groupEvaluationsByResource(String region,
            String resourceType, String resourceId) {
        Map<String, List<ConfigEvaluation>> byResource = new HashMap<>();
        for (Map<String, ConfigEvaluation> ruleEvaluations : evaluationsFor(region).values()) {
            for (ConfigEvaluation evaluation : ruleEvaluations.values()) {
                if (!isBlank(resourceType) && !resourceType.equals(evaluation.complianceResourceType())) {
                    continue;
                }
                if (!isBlank(resourceId) && !resourceId.equals(evaluation.complianceResourceId())) {
                    continue;
                }
                String key = resourceKey(evaluation.complianceResourceType(),
                        evaluation.complianceResourceId());
                byResource.computeIfAbsent(key, k -> new ArrayList<>()).add(evaluation);
            }
        }
        return byResource;
    }

    private Compliance complianceForResource(List<ConfigEvaluation> resourceEvaluations) {
        long nonCompliant = resourceEvaluations.stream()
                .filter(e -> "NON_COMPLIANT".equals(e.complianceType()))
                .count();
        if (nonCompliant > 0) {
            return new Compliance("NON_COMPLIANT", contributorCount(nonCompliant, RULE_CONTRIBUTOR_CAP));
        }
        if (resourceEvaluations.stream().anyMatch(e -> "INSUFFICIENT_DATA".equals(e.complianceType()))) {
            return new Compliance("INSUFFICIENT_DATA", null);
        }
        if (resourceEvaluations.stream().anyMatch(e -> "COMPLIANT".equals(e.complianceType()))) {
            return new Compliance("COMPLIANT", null);
        }
        return new Compliance("NOT_APPLICABLE", null);
    }

    private EvaluationResult toEvaluationResult(String ruleName, ConfigEvaluation evaluation) {
        return new EvaluationResult(
                new EvaluationResultIdentifier(
                        new EvaluationResultQualifier(ruleName, evaluation.complianceResourceType(),
                                evaluation.complianceResourceId(), "DETECTIVE"),
                        evaluation.orderingTimestamp()),
                evaluation.complianceType(),
                evaluation.resultRecordedTime(),
                evaluation.configRuleInvokedTime(),
                evaluation.annotation(),
                null);
    }

    private static boolean matchesComplianceFilter(List<String> complianceTypes, String complianceType) {
        return complianceTypes == null || complianceTypes.isEmpty() || complianceTypes.contains(complianceType);
    }

    private ComplianceContributorCount contributorCount(long count, int cap) {
        return new ComplianceContributorCount((int) Math.min(count, cap), count > cap);
    }

    private ConfigRule requireRule(String region, String ruleName) {
        ConfigRule rule = isBlank(ruleName) ? null : rulesFor(region).get(ruleName);
        if (rule == null) {
            throw noSuchConfigRule(ruleName);
        }
        return rule;
    }

    // --- Configuration Recorder ---

    /** Put is an upsert, and request tags are applied at creation only, as for config rules: the
     *  PutConfigurationRecorder model says a later Put with different Tags leaves them unchanged.
     *  A Put under another name replaces the recorder, so it gets a new ARN and the old one's tags
     *  go. A recorder saved before recorders had an ARN gets one on its next Put. */
    public void putConfigurationRecorder(String region, ConfigurationRecorder recorder,
                                         List<Map<String, String>> tagList) {
        String name = (recorder.name() == null || recorder.name().isEmpty()) ? "default" : recorder.name();
        synchronized (lockFor(recorderLockKey(region))) {
            ConfigurationRecorder existing = configurationRecorders.get(region);
            boolean created = existing == null || !existing.name().equals(name);
            String arn = created || existing.arn() == null
                    ? AwsArnUtils.Arn.of("config", region, regionResolver.getAccountId(),
                            "configuration-recorder/" + name + "/" + shortId()).toString()
                    : existing.arn();
            // Tags before the recorder, as storeConfigRule does: a retry after a failed tag write
            // finds no recorder and creates both.
            if (created && tagList != null && !tagList.isEmpty()) {
                applyTags(arn, tagList);
            }
            configurationRecorders.put(region, new ConfigurationRecorder(arn, name, recorder.roleARN(),
                    recorder.recordingGroup(), recorder.recordingMode()));
            if (created && existing != null) {
                tags.remove(existing.arn());
            }
        }
    }

    public List<ConfigurationRecorder> describeConfigurationRecorders(String region, List<String> names, String arn) {
        validateConfigurationRecorderNames(names);
        ConfigurationRecorder recorder = configurationRecorders.get(region);
        requireRecorderArn(arn, recorder);
        if (recorder == null) {
            if (names != null && !names.isEmpty()) {
                throw new AwsException("NoSuchConfigurationRecorderException",
                        NO_SUCH_RECORDER_BY_NAME_MESSAGE, 400);
            }
            return Collections.emptyList();
        }
        if (names != null && !names.isEmpty()) {
            for (String name : names) {
                if (!name.equals(recorder.name())) {
                    throw new AwsException("NoSuchConfigurationRecorderException",
                            NO_SUCH_RECORDER_BY_NAME_MESSAGE, 400);
                }
            }
        }
        return List.of(recorder);
    }

    private static void validateConfigurationRecorderNames(List<String> names) {
        if (names != null && names.size() > 1) {
            throw new AwsException("ValidationException",
                    "You have specified more than one configuration recorder.", 400);
        }
    }

    private static void requireRecorderArn(String arn, ConfigurationRecorder recorder) {
        if (arn != null && (recorder == null || !arn.equals(recorder.arn()))) {
            throw new AwsException("NoSuchConfigurationRecorderException",
                    "Cannot find configuration recorder with the specified ARN.", 400);
        }
    }

    public void deleteConfigurationRecorder(String region, String name) {
        synchronized (lockFor(recorderLockKey(region))) {
            ConfigurationRecorder recorder = configurationRecorders.get(region);
            if (recorder == null || !recorder.name().equals(name)) {
                throw new AwsException("NoSuchConfigurationRecorderException",
                        NO_SUCH_RECORDER_BY_NAME_MESSAGE, 400);
            }
            configurationRecorders.remove(region);
            tags.remove(recorder.arn());
            recorderRunning.remove(runtimeKey(region));
            recorderLastStartTime.remove(runtimeKey(region));
            recorderLastStopTime.remove(runtimeKey(region));
        }
    }

    private String recorderLockKey(String region) {
        return "configuration-recorder|" + runtimeKey(region);
    }

    public void startConfigurationRecorder(String region, String name) {
        synchronized (lockFor(recorderLockKey(region))) {
            ConfigurationRecorder recorder = configurationRecorders.get(region);
            if (recorder == null || !recorder.name().equals(name)) {
                throw new AwsException("NoSuchConfigurationRecorderException",
                        NO_SUCH_RECORDER_BY_NAME_MESSAGE, 400);
            }
            if (!deliveryChannels.containsKey(region)) {
                throw new AwsException("NoAvailableDeliveryChannelException",
                        "Delivery channel is not available to start configuration recorder.", 400);
            }
            recorderRunning.put(runtimeKey(region), true);
            recorderLastStartTime.put(runtimeKey(region), now());
        }
    }

    public void stopConfigurationRecorder(String region, String name) {
        ConfigurationRecorder recorder = configurationRecorders.get(region);
        if (recorder == null || !recorder.name().equals(name)) {
            throw new AwsException("NoSuchConfigurationRecorderException",
                    NO_SUCH_RECORDER_BY_NAME_MESSAGE, 400);
        }
        recorderRunning.put(runtimeKey(region), false);
        recorderLastStopTime.put(runtimeKey(region), now());
    }

    public List<ConfigurationRecorderStatus> describeConfigurationRecorderStatus(String region, List<String> names,
                                                                                 String arn) {
        validateConfigurationRecorderNames(names);
        ConfigurationRecorder recorder = configurationRecorders.get(region);
        requireRecorderArn(arn, recorder);
        if (recorder == null) {
            if (names != null && !names.isEmpty()) {
                throw new AwsException("NoSuchConfigurationRecorderException",
                        NO_SUCH_RECORDER_BY_NAME_MESSAGE, 400);
            }
            return Collections.emptyList();
        }
        if (names != null && !names.isEmpty()) {
            for (String name : names) {
                if (!name.equals(recorder.name())) {
                    throw new AwsException("NoSuchConfigurationRecorderException",
                            NO_SUCH_RECORDER_BY_NAME_MESSAGE, 400);
                }
            }
        }
        ConfigurationRecorderStatus status = new ConfigurationRecorderStatus(
                recorder.arn(),
                recorder.name(),
                recorderRunning.getOrDefault(runtimeKey(region), false),
                recorderLastStartTime.containsKey(runtimeKey(region)) ? "SUCCESS" : "Pending",
                recorderLastStartTime.get(runtimeKey(region)),
                recorderLastStopTime.get(runtimeKey(region)));
        return List.of(status);
    }

    // --- Delivery Channel ---

    public void putDeliveryChannel(String region, DeliveryChannel channel) {
        if (!configurationRecorders.containsKey(region)) {
            throw new AwsException("NoAvailableConfigurationRecorderException",
                    "Configuration recorder is not available to put delivery channel.", 400);
        }
        String name = (channel.name() == null || channel.name().isEmpty()) ? "default" : channel.name();
        DeliveryChannel stored = new DeliveryChannel(name, channel.s3BucketName(), channel.s3KeyPrefix(),
                channel.s3KmsKeyArn(), channel.snsTopicARN(), channel.configSnapshotDeliveryProperties());
        deliveryChannels.put(region, stored);
    }

    public List<DeliveryChannel> describeDeliveryChannels(String region, List<String> names) {
        DeliveryChannel channel = deliveryChannels.get(region);
        if (names != null) {
            for (String name : names) {
                if (channel == null || !name.equals(channel.name())) {
                    throw noSuchDeliveryChannel(name);
                }
            }
        }
        return channel == null ? List.of() : List.of(channel);
    }

    public void deleteDeliveryChannel(String region, String name) {
        synchronized (lockFor(recorderLockKey(region))) {
            DeliveryChannel channel = deliveryChannels.get(region);
            if (channel == null || !channel.name().equals(name)) {
                throw noSuchDeliveryChannel(name);
            }
            if (recorderRunning.getOrDefault(runtimeKey(region), false)) {
                throw new AwsException("LastDeliveryChannelDeleteFailedException",
                        "Failed to delete last specified delivery channel with name '" + name
                                + "', because there is a running configuration recorder.", 400);
            }
            deliveryChannels.remove(region);
        }
    }

    private static AwsException noSuchDeliveryChannel(String name) {
        return new AwsException("NoSuchDeliveryChannelException",
                "Cannot find delivery channel with specified name '" + name + "'.", 400);
    }

    // --- Retention Configuration ---

    private static AwsException noSuchRetentionConfiguration(String name) {
        return new AwsException("NoSuchRetentionConfigurationException",
                "Cannot find retention configuration with specified name '" + name + "'.", 400);
    }

    public RetentionConfiguration putRetentionConfiguration(String region, Integer retentionPeriodInDays) {
        RetentionConfiguration configuration = new RetentionConfiguration("default", retentionPeriodInDays);
        retentionConfigurations.put(region, configuration);
        return configuration;
    }

    public List<RetentionConfiguration> describeRetentionConfigurations(String region, List<String> names) {
        RetentionConfiguration configuration = retentionConfigurations.get(region);
        if (names != null && !names.isEmpty()) {
            for (String name : names) {
                if (configuration == null || !configuration.name().equals(name)) {
                    throw noSuchRetentionConfiguration(name);
                }
            }
        }
        return configuration == null ? Collections.emptyList() : List.of(configuration);
    }

    public void deleteRetentionConfiguration(String region, String name) {
        RetentionConfiguration configuration = retentionConfigurations.get(region);
        if (configuration == null || !configuration.name().equals(name)) {
            throw noSuchRetentionConfiguration(name);
        }
        retentionConfigurations.remove(region);
    }

    // --- Conformance Packs ---

    public ConformancePack putConformancePack(String region, String packName,
                                              String templateS3Uri, String templateBody) {
        return putConformancePack(region,
                new ConformancePack(packName, null, null, templateS3Uri, templateBody, null, null, null), null);
    }

    /** Put on an existing pack is a get-then-put, so it runs under the lock delete takes. Unlocked,
     *  a delete landing between the get and the put would remove the pack and its tags, and the
     *  put would then re-insert it under its old ARN: a successful delete, a pack that survives,
     *  and tags silently gone. An update replaces the members the pack was put with, and request
     *  tags are applied at creation only: the PutConformancePack reference says a later Put with
     *  different Tags leaves them unchanged. */
    public ConformancePack putConformancePack(String region, ConformancePack requested,
                                              List<Map<String, String>> tagList) {
        String packName = requested.conformancePackName();
        synchronized (lockFor(conformancePackLockKey(region, packName))) {
            Map<String, ConformancePack> store = packsFor(region);
            ConformancePack existing = store.get(packName);
            if (existing != null) {
                ConformancePack updated = new ConformancePack(existing.conformancePackName(),
                        existing.conformancePackArn(), existing.conformancePackId(), requested.templateS3Uri(),
                        requested.templateBody(), requested.deliveryS3Bucket(), requested.deliveryS3KeyPrefix(),
                        requested.conformancePackInputParameters());
                store.put(packName, updated);
                persistRegion(conformancePacks, region);
                return updated;
            }
            String packId = "conformance-pack-" + shortId();
            String packArn = AwsArnUtils.Arn.of("config", region, regionResolver.getAccountId(),
                    "conformance-pack/" + packName + "/" + packId).toString();
            ConformancePack pack = new ConformancePack(packName, packArn, packId, requested.templateS3Uri(),
                    requested.templateBody(), requested.deliveryS3Bucket(), requested.deliveryS3KeyPrefix(),
                    requested.conformancePackInputParameters());
            // Tags before the pack, as storeConfigRule does: a retry after a failed tag write finds
            // no pack and creates both.
            if (tagList != null && !tagList.isEmpty()) {
                applyTags(packArn, tagList);
            }
            store.put(packName, pack);
            persistRegion(conformancePacks, region);
            return pack;
        }
    }

    public void deleteConformancePack(String region, String packName) {
        synchronized (lockFor(conformancePackLockKey(region, packName))) {
            Map<String, ConformancePack> store = packsFor(region);
            ConformancePack removed = store.remove(packName);
            if (removed == null) {
                throw new AwsException("NoSuchConformancePackException",
                        "Conformance pack '" + packName + "' does not exist.", 400);
            }
            persistRegion(conformancePacks, region);
            tags.remove(removed.conformancePackArn());
        }
    }

    private static String conformancePackLockKey(String region, String packName) {
        return "conformance-pack|" + region + "|" + packName;
    }

    public List<ConformancePack> describeConformancePacks(String region, List<String> names) {
        Map<String, ConformancePack> store = packsFor(region);
        List<ConformancePack> result = new ArrayList<>();
        if (names == null || names.isEmpty()) {
            result.addAll(store.values());
        } else {
            for (String name : names) {
                ConformancePack pack = store.get(name);
                if (pack == null) {
                    throw new AwsException("NoSuchConformancePackException",
                            "Conformance pack '" + name + "' does not exist.", 400);
                }
                result.add(pack);
            }
        }
        result.sort(Comparator.comparing(ConformancePack::conformancePackName));
        return result;
    }

    public Paged<ConformancePack> describeConformancePacksPaged(String region, List<String> names,
            Integer limit, String nextToken) {
        return paginate(describeConformancePacks(region, names), limit, nextToken, 20);
    }

    public Paged<ConformancePackStatusDetail> describeConformancePackStatus(String region, List<String> names,
            Integer limit, String nextToken) {
        List<ConformancePackStatusDetail> result = new ArrayList<>();
        for (ConformancePack pack : describeConformancePacks(region, names)) {
            result.add(new ConformancePackStatusDetail(
                    pack.conformancePackName(),
                    pack.conformancePackId(),
                    pack.conformancePackArn(),
                    "CREATE_SUCCESSFUL",
                    now()));
        }
        return paginate(result, limit, nextToken, 20);
    }

    // --- Organization Config Rules ---

    /** Put is an upsert keyed by name; an update keeps the rule's ARN.
     *
     *  <p>Lenient by design: real AWS requires the caller to be the management (or delegated
     *  administrator) account of an Organizations organization with all features enabled. Floci
     *  does not consult Organizations, so the rule is stored in any account and deploys nothing. */
    public OrganizationConfigRule putOrganizationConfigRule(String region, String ruleName,
            JsonNode managedMetadata, JsonNode customMetadata, JsonNode customPolicyMetadata,
            List<String> excludedAccounts, List<Map<String, String>> tagList) {
        if (isBlank(ruleName)) {
            throw new AwsException("InvalidParameterValueException",
                    "OrganizationConfigRuleName must be specified.", 400);
        }
        long metadataBlocks = Stream.of(managedMetadata, customMetadata, customPolicyMetadata)
                .filter(n -> n != null && !n.isNull()).count();
        if (metadataBlocks != 1) {
            throw new AwsException("InvalidParameterValueException",
                    "Exactly one of OrganizationManagedRuleMetadata, OrganizationCustomRuleMetadata or "
                            + "OrganizationCustomPolicyRuleMetadata must be specified.", 400);
        }
        // One lock for the read of the existing rule, the ARN choice, the write and the delete, as
        // for conformance packs: unlocked, two first puts could return different ARNs and a put
        // racing a delete could restore the rule under its old ARN with its tags gone.
        synchronized (lockFor(organizationRuleLockKey(region, ruleName))) {
            Map<String, OrganizationConfigRule> store = organizationRulesFor(region);
            OrganizationConfigRule existing = store.get(ruleName);
            String ruleArn = existing != null ? existing.organizationConfigRuleArn()
                    : AwsArnUtils.Arn.of("config", region, regionResolver.getAccountId(),
                            "organization-config-rule/" + ruleName + "-" + shortId()).toString();
            OrganizationConfigRule rule = new OrganizationConfigRule(ruleName, ruleArn,
                    nullIfJsonNull(managedMetadata), nullIfJsonNull(customMetadata),
                    withoutPolicyText(customPolicyMetadata), excludedAccounts, now(), existing != null);
            // Request tags are applied at creation only, before the rule, as for conformance packs.
            if (existing == null && tagList != null && !tagList.isEmpty()) {
                applyTags(ruleArn, tagList);
            }
            store.put(ruleName, rule);
            persistRegion(organizationConfigRules, region);
            return rule;
        }
    }

    private static String organizationRuleLockKey(String region, String ruleName) {
        return "organization-config-rule|" + region + "|" + ruleName;
    }

    /** The rule's tags go with it, so a later rule of the same name starts untagged. */
    public void deleteOrganizationConfigRule(String region, String ruleName) {
        synchronized (lockFor(organizationRuleLockKey(region, ruleName))) {
            OrganizationConfigRule removed = organizationRulesFor(region).remove(ruleName);
            if (removed == null) {
                throw noSuchOrganizationConfigRule(ruleName);
            }
            persistRegion(organizationConfigRules, region);
            tags.remove(removed.organizationConfigRuleArn());
        }
    }

    public List<OrganizationConfigRule> describeOrganizationConfigRules(String region, List<String> names) {
        return storedOrganizationConfigRules(region, names).stream().map(OrganizationConfigRule::withoutUpdated).toList();
    }

    private List<OrganizationConfigRule> storedOrganizationConfigRules(String region, List<String> names) {
        Map<String, OrganizationConfigRule> store = organizationRulesFor(region);
        List<OrganizationConfigRule> result = new ArrayList<>();
        if (names == null || names.isEmpty()) {
            result.addAll(store.values());
        } else {
            for (String name : names) {
                OrganizationConfigRule rule = store.get(name);
                if (rule == null) {
                    throw noSuchOrganizationConfigRule(name);
                }
                result.add(rule);
            }
        }
        result.sort(Comparator.comparing(OrganizationConfigRule::organizationConfigRuleName));
        return result;
    }

    public Paged<OrganizationConfigRule> describeOrganizationConfigRulesPaged(String region, List<String> names,
            Integer limit, String nextToken) {
        return paginateUnlessNamed(describeOrganizationConfigRules(region, names), names, limit, nextToken);
    }

    /** The model documents Limit and NextToken as applying only when every organization rule is
     *  requested: naming rules returns all of them in one page. */
    private <T> Paged<T> paginateUnlessNamed(List<T> items, List<String> names, Integer limit, String nextToken) {
        return names != null && !names.isEmpty() ? new Paged<>(items, null) : paginate(items, limit, nextToken, 100);
    }

    /** Nothing is deployed to member accounts, so a stored rule reports CREATE_SUCCESSFUL, or
     *  UPDATE_SUCCESSFUL once a later put has replaced it. */
    public Paged<OrganizationConfigRuleStatus> describeOrganizationConfigRuleStatuses(String region,
            List<String> names, Integer limit, String nextToken) {
        List<OrganizationConfigRuleStatus> result = new ArrayList<>();
        for (OrganizationConfigRule rule : storedOrganizationConfigRules(region, names)) {
            result.add(new OrganizationConfigRuleStatus(rule.organizationConfigRuleName(),
                    Boolean.TRUE.equals(rule.updated()) ? "UPDATE_SUCCESSFUL" : "CREATE_SUCCESSFUL",
                    rule.lastUpdateTime()));
        }
        return paginateUnlessNamed(result, names, limit, nextToken);
    }

    private static AwsException noSuchOrganizationConfigRule(String ruleName) {
        return new AwsException("NoSuchOrganizationConfigRuleException",
                "Organization config rule '" + ruleName + "' does not exist.", 400);
    }

    private static JsonNode nullIfJsonNull(JsonNode node) {
        return node == null || node.isNull() ? null : node;
    }

    /** DescribeOrganizationConfigRules returns the custom policy metadata without PolicyText
     *  (shape OrganizationCustomPolicyRuleMetadataNoPolicy), so it is not stored. */
    private static JsonNode withoutPolicyText(JsonNode node) {
        if (!(nullIfJsonNull(node) instanceof ObjectNode obj)) {
            return nullIfJsonNull(node);
        }
        ObjectNode copy = obj.deepCopy();
        copy.remove("PolicyText");
        return copy;
    }

    // --- Aggregation Authorizations ---

    /** Put is an upsert, and request tags are applied at creation only. A Put that finds the
     *  authorization already there ignores its Tags, leaving whatever TagResource/UntagResource
     *  last set, so re-putting with a different tag set is not a way to retag.
     *
     *  <p>The get-then-put runs under the same lock delete takes, because idempotency that is
     *  only probable is not idempotency: two concurrent Puts for one account/Region would
     *  otherwise both find nothing and both create, and the second would overwrite the first's
     *  CreationTime and re-apply creation tags over a set TagResource may already have changed. */
    public AggregationAuthorization putAggregationAuthorization(String region, String authorizedAccountId,
            String authorizedAwsRegion, List<Map<String, String>> tagList) {
        requireAuthorizedAwsRegion(authorizedAwsRegion);
        synchronized (lockFor(authorizationLockKey(region, authorizedAccountId, authorizedAwsRegion))) {
            Map<String, AggregationAuthorization> store = authorizationsFor(region);
            String key = authorizationKey(authorizedAccountId, authorizedAwsRegion);
            AggregationAuthorization existing = store.get(key);
            if (existing != null) {
                return existing;
            }
            AggregationAuthorization authorization = new AggregationAuthorization(
                    aggregationAuthorizationArn(region, authorizedAccountId, authorizedAwsRegion),
                    authorizedAccountId, authorizedAwsRegion, now());
            store.put(key, authorization);
            persistRegion(aggregationAuthorizations, region);
            if (tagList != null && !tagList.isEmpty()) {
                applyTags(authorization.aggregationAuthorizationArn(), tagList);
            }
            return authorization;
        }
    }

    public Paged<AggregationAuthorization> describeAggregationAuthorizations(String region, Integer limit,
            String nextToken) {
        Comparator<AggregationAuthorization> byAuthorizedTarget =
                Comparator.comparing(AggregationAuthorization::authorizedAccountId)
                        .thenComparing(AggregationAuthorization::authorizedAwsRegion);
        List<AggregationAuthorization> result = new ArrayList<>(authorizationsFor(region).values());
        result.sort(byAuthorizedTarget);
        return paginate(result, limit, nextToken, 100);
    }

    /** The Config model declares no "not found" error for this operation, so deleting an
     *  authorization that is not there succeeds. Only the parameters are validated.
     *
     *  <p>The ARN is derived from the key rather than read off the removed entry, and its tags are
     *  dropped whether or not an entry was there. Put reuses that same deterministic ARN, so a
     *  delete that removed the authorization but did not reach the tags would otherwise leave them
     *  to resurface on the next put, and the retry that should clean them up would find the
     *  authorization already gone. */
    public void deleteAggregationAuthorization(String region, String authorizedAccountId,
            String authorizedAwsRegion) {
        requireAuthorizedAwsRegion(authorizedAwsRegion);
        synchronized (lockFor(authorizationLockKey(region, authorizedAccountId, authorizedAwsRegion))) {
            Map<String, AggregationAuthorization> store = authorizationsFor(region);
            AggregationAuthorization removed =
                    store.remove(authorizationKey(authorizedAccountId, authorizedAwsRegion));
            if (removed != null) {
                persistRegion(aggregationAuthorizations, region);
            }
            tags.remove(aggregationAuthorizationArn(region, authorizedAccountId, authorizedAwsRegion));
        }
    }

    private String aggregationAuthorizationArn(String region, String authorizedAccountId,
            String authorizedAwsRegion) {
        return AwsArnUtils.Arn.of("config", region, regionResolver.getAccountId(),
                "aggregation-authorization/" + authorizedAccountId + "/" + authorizedAwsRegion).toString();
    }

    private static void requireAuthorizedAwsRegion(String authorizedAwsRegion) {
        if (isBlank(authorizedAwsRegion)) {
            throw new AwsException("InvalidParameterValueException",
                    "AuthorizedAwsRegion must be specified.", 400);
        }
    }

    // --- Configuration Aggregators ---

    /** Put is an upsert: a second Put with the same name keeps the ARN and CreationTime and moves
     *  LastUpdatedTime. Tags apply at creation only, like the other taggable Config resources.
     *  ConfigRequestShapes has checked the model's name, account id and RoleArn constraints; what is
     *  left is the source rules, in the order the reference checks them: exactly one source kind, then
     *  each source's region selection, then AggregatorFilters (stored and echoed as given, only
     *  checked for carrying ResourceType or ServicePrincipal). */
    public ConfigurationAggregator putConfigurationAggregator(String region, String name,
            List<AccountAggregationSource> accountSources, OrganizationAggregationSource orgSource,
            List<Map<String, String>> tagList, JsonNode filters) {
        boolean hasAccounts = accountSources != null && !accountSources.isEmpty();
        if (hasAccounts && orgSource != null) {
            throw invalidAggregator("The configuration aggregator cannot be created because your request "
                    + "contains both the AccountAggregationSource and the OrganizationAggregationSource. "
                    + "Include only one aggregation source and try again.");
        }
        if (!hasAccounts && orgSource == null) {
            throw invalidAggregator("The configuration aggregator cannot be created because your request "
                    + "is missing both the AccountAggregationSource and the OrganizationAggregationSource. "
                    + "Include one aggregation source and try again.");
        }
        if (hasAccounts) {
            accountSources.forEach(s -> checkAggregatedRegions(s.allAwsRegions(), s.awsRegions()));
        } else {
            checkAggregatedRegions(orgSource.allAwsRegions(), orgSource.awsRegions());
        }
        if (filters != null && !filters.hasNonNull("ResourceType") && !filters.hasNonNull("ServicePrincipal")) {
            throw invalidAggregator("AggregatorFilters requires either ResourceType or ServicePrincipal");
        }
        synchronized (lockFor(aggregatorLockKey(region, name))) {
            Map<String, ConfigurationAggregator> store = aggregatorsFor(region);
            ConfigurationAggregator existing = store.get(name);
            long now = now();
            ConfigurationAggregator aggregator = existing != null
                    ? new ConfigurationAggregator(name, existing.configurationAggregatorArn(),
                            hasAccounts ? accountSources : null, orgSource, existing.creationTime(), now, filters)
                    : new ConfigurationAggregator(name,
                            AwsArnUtils.Arn.of("config", region, regionResolver.getAccountId(),
                                    "config-aggregator/config-aggregator-" + shortId()).toString(),
                            hasAccounts ? accountSources : null, orgSource, now, now, filters);
            if (existing == null && tagList != null && !tagList.isEmpty()) {
                applyTags(aggregator.configurationAggregatorArn(), tagList);
            }
            store.put(name, aggregator);
            persistRegion(configurationAggregators, runtimeKey(region));
            return aggregator;
        }
    }

    public Paged<ConfigurationAggregator> describeConfigurationAggregators(String region, List<String> names,
            Integer limit, String nextToken) {
        Map<String, ConfigurationAggregator> store = aggregatorsFor(region);
        List<ConfigurationAggregator> result = new ArrayList<>();
        if (names == null || names.isEmpty()) {
            result.addAll(store.values());
        } else {
            for (String name : names) {
                ConfigurationAggregator aggregator = store.get(name);
                if (aggregator == null) {
                    throw noSuchAggregator(name);
                }
                result.add(aggregator);
            }
        }
        result.sort(Comparator.comparing(ConfigurationAggregator::configurationAggregatorName));
        return paginate(result, limit, nextToken, 100);
    }

    private static void checkAggregatedRegions(Boolean allAwsRegions, List<String> awsRegions) {
        boolean all = Boolean.TRUE.equals(allAwsRegions);
        boolean listed = awsRegions != null && !awsRegions.isEmpty();
        if (all && listed) {
            throw invalidAggregator("Your configuration aggregator contains a list of regions and also "
                    + "specifies the use of all regions. You must choose one of these options.");
        }
        if (!all && !listed) {
            throw invalidAggregator("Your request does not specify any regions. Select AWS Config-supported "
                    + "regions and try again.");
        }
    }

    private static AwsException invalidAggregator(String message) {
        return new AwsException("InvalidParameterValueException", message, 400);
    }

    public void deleteConfigurationAggregator(String region, String name) {
        synchronized (lockFor(aggregatorLockKey(region, name))) {
            ConfigurationAggregator removed = aggregatorsFor(region).remove(name);
            if (removed == null) {
                throw noSuchAggregator(name);
            }
            persistRegion(configurationAggregators, runtimeKey(region));
            tags.remove(removed.configurationAggregatorArn());
        }
    }

    private static AwsException noSuchAggregator(String name) {
        return new AwsException("NoSuchConfigurationAggregatorException",
                "The configuration aggregator does not exist. Check the configuration aggregator name and try again.",
                400);
    }

    private Map<String, ConfigurationAggregator> aggregatorsFor(String region) {
        return configurationAggregators.computeIfAbsent(runtimeKey(region), r -> new ConcurrentHashMap<>());
    }

    private String aggregatorLockKey(String region, String name) {
        return "config-aggregator|" + runtimeKey(region) + "|" + name;
    }

    // --- Tagging ---

    /** TagResource, UntagResource and ListTagsForResource each model ResourceNotFoundException.
     *  For the kinds Floci stores (config rules, conformance packs, aggregation authorizations,
     *  configuration recorders) the ARN must name a resource that exists in the caller's account
     *  and the request Region, so a deleted resource, or one in another account, Region or
     *  partition, is not found. The check and the tag write run under the lock that resource's
     *  delete takes, so a delete cannot land between them and leave an orphan tag entry for a
     *  resource that is gone. ARNs of kinds Floci does not model are passed through unchecked,
     *  as before. */
    public void tagResource(String region, String arn, List<Map<String, String>> tagList) {
        onTaggableResource(region, arn, () -> {
            applyTags(arn, tagList);
            return null;
        });
    }

    public void untagResource(String region, String arn, List<String> tagKeys) {
        onTaggableResource(region, arn, () -> {
            Map<String, String> tagMap = tags.get(arn);
            if (tagMap != null) {
                tagKeys.forEach(tagMap::remove);
                tags.put(arn, tagMap); // write back the in-place inner-map mutation
            }
            return null;
        });
    }

    public List<Map<String, String>> listTagsForResource(String region, String arn) {
        return onTaggableResource(region, arn, () -> storedTags(arn).entrySet().stream()
                .map(e -> Map.of("Key", e.getKey(), "Value", e.getValue()))
                .collect(Collectors.toList()));
    }

    /** The Regions this service keeps rule, pack or authorization state for, and the locks it keeps; tests read this to
     *  see that a read of a resource it does not hold ({@link #heldTags}) leaves neither behind. */
    String heldState() {
        return configRules.keySet() + " " + conformancePacks.keySet() + " " + aggregationAuthorizations.keySet()
                + " " + ruleLocks.size();
    }

    /** Tags as stored, with no existence check. Callers that already hold the resource's lock
     *  (creation tags on Put) write through {@link #applyTags}; tests read through this to see
     *  whether a delete reached the tags, which the API itself can no longer observe. */
    Map<String, String> storedTags(String arn) {
        return tags.getOrDefault(arn, Map.of());
    }

    void applyTags(String arn, List<Map<String, String>> tagList) {
        Map<String, String> tagMap = tags.computeIfAbsent(arn, k -> new ConcurrentHashMap<>());
        for (Map<String, String> t : tagList) {
            tagMap.put(t.get("Key"), t.get("Value"));
        }
        tags.put(arn, tagMap); // write back the in-place inner-map mutation
    }

    /**
     * The tags of the rule, conformance pack, aggregation authorization or configuration recorder the ARN names, by
     * key, the kinds whose resource this service holds and checks before it tags one; empty for any other kind, whose
     * tags {@code TagResource} keeps without a resource behind them, and for a resource this service does not hold. The
     * resource is found without creating any Region's state, and its lock, the one its tag changes hold, is taken only
     * once it is found, so an ARN of any Region leaves nothing behind and a concurrent change is seen whole.
     */
    public Map<String, String> heldTags(String region, String arn) {
        String resource = AwsArnUtils.resourceIfArnFor(arn, "config").orElse("");
        String[] parts = resource.split("/", -1);
        String lockKey = switch (parts[0]) {
            case "config-rule" -> {
                Map<String, ConfigRule> rules = configRules.get(region);
                yield rules == null ? null : rules.values().stream()
                        .filter(rule -> arn.equals(rule.configRuleArn()))
                        .map(rule -> ruleKey(region, rule.configRuleName()))
                        .findFirst().orElse(null);
            }
            case "conformance-pack" -> {
                Map<String, ConformancePack> packs = conformancePacks.get(region);
                String packName = parts.length > 1 ? parts[1] : "";
                ConformancePack pack = packs == null ? null : packs.get(packName);
                yield pack != null && arn.equals(pack.conformancePackArn())
                        ? conformancePackLockKey(region, packName) : null;
            }
            case "organization-config-rule" -> {
                Map<String, OrganizationConfigRule> rules = organizationConfigRules.get(region);
                yield rules == null ? null : rules.values().stream()
                        .filter(rule -> arn.equals(rule.organizationConfigRuleArn()))
                        .map(rule -> organizationRuleLockKey(region, rule.organizationConfigRuleName()))
                        .findFirst().orElse(null);
            }
            case "aggregation-authorization" -> {
                Map<String, AggregationAuthorization> authorizations = aggregationAuthorizations.get(region);
                String authorizedAccountId = parts.length == 3 ? parts[1] : "";
                String authorizedAwsRegion = parts.length == 3 ? parts[2] : "";
                AggregationAuthorization authorization = authorizations == null ? null
                        : authorizations.get(authorizationKey(authorizedAccountId, authorizedAwsRegion));
                yield authorization != null && arn.equals(authorization.aggregationAuthorizationArn())
                        ? authorizationLockKey(region, authorizedAccountId, authorizedAwsRegion) : null;
            }
            case "configuration-recorder" -> {
                ConfigurationRecorder recorder = configurationRecorders.get(region);
                yield recorder != null && arn.equals(recorder.arn()) ? recorderLockKey(region) : null;
            }
            case "config-aggregator" -> {
                Map<String, ConfigurationAggregator> aggregators = configurationAggregators.get(runtimeKey(region));
                yield aggregators == null ? null : aggregators.values().stream()
                        .filter(a -> arn.equals(a.configurationAggregatorArn()))
                        .map(a -> aggregatorLockKey(region, a.configurationAggregatorName()))
                        .findFirst().orElse(null);
            }
            default -> null;
        };
        if (lockKey == null) {
            return Map.of();
        }
        synchronized (lockFor(lockKey)) {
            return new LinkedHashMap<>(tags.getOrDefault(arn, Map.of()));
        }
    }

    private <T> T onTaggableResource(String region, String arn, Supplier<T> action) {
        String resource = AwsArnUtils.resourceIfArnFor(arn, "config").orElse("");
        String[] parts = resource.split("/", -1);
        String lockKey;
        BooleanSupplier exists;
        switch (parts[0]) {
            case "conformance-pack" -> {
                String packName = parts.length > 1 ? parts[1] : "";
                lockKey = conformancePackLockKey(region, packName);
                exists = () -> {
                    ConformancePack pack = packsFor(region).get(packName);
                    return pack != null && arn.equals(pack.conformancePackArn());
                };
            }
            case "organization-config-rule" -> {
                // The ARN carries the name and an id, so the name is found by ARN, as for rules.
                String ruleName = organizationRulesFor(region).values().stream()
                        .filter(rule -> arn.equals(rule.organizationConfigRuleArn()))
                        .map(OrganizationConfigRule::organizationConfigRuleName)
                        .findFirst().orElse("");
                lockKey = organizationRuleLockKey(region, ruleName);
                exists = () -> {
                    OrganizationConfigRule rule = organizationRulesFor(region).get(ruleName);
                    return rule != null && arn.equals(rule.organizationConfigRuleArn());
                };
            }
            case "aggregation-authorization" -> {
                String authorizedAccountId = parts.length == 3 ? parts[1] : "";
                String authorizedAwsRegion = parts.length == 3 ? parts[2] : "";
                lockKey = authorizationLockKey(region, authorizedAccountId, authorizedAwsRegion);
                exists = () -> {
                    AggregationAuthorization authorization = authorizationsFor(region)
                            .get(authorizationKey(authorizedAccountId, authorizedAwsRegion));
                    return authorization != null && arn.equals(authorization.aggregationAuthorizationArn());
                };
            }
            case "config-aggregator" -> {
                // An aggregator ARN carries its id, not its name, and the lock is keyed by name.
                String aggregatorName = aggregatorsFor(region).values().stream()
                        .filter(a -> arn.equals(a.configurationAggregatorArn()))
                        .map(ConfigurationAggregator::configurationAggregatorName)
                        .findFirst().orElse("");
                lockKey = aggregatorLockKey(region, aggregatorName);
                exists = () -> {
                    ConfigurationAggregator a = aggregatorsFor(region).get(aggregatorName);
                    return a != null && arn.equals(a.configurationAggregatorArn());
                };
            }
            case "config-rule" -> {
                // A rule ARN carries its id, not its name, and the rule lock is keyed by name.
                String ruleName = rulesFor(region).values().stream()
                        .filter(rule -> arn.equals(rule.configRuleArn()))
                        .map(ConfigRule::configRuleName)
                        .findFirst().orElse("");
                lockKey = ruleKey(region, ruleName);
                exists = () -> {
                    ConfigRule rule = rulesFor(region).get(ruleName);
                    return rule != null && arn.equals(rule.configRuleArn());
                };
            }
            case "configuration-recorder" -> {
                lockKey = recorderLockKey(region);
                exists = () -> {
                    ConfigurationRecorder recorder = configurationRecorders.get(region);
                    return recorder != null && arn.equals(recorder.arn());
                };
            }
            default -> {
                return action.get();
            }
        }
        synchronized (lockFor(lockKey)) {
            if (!exists.getAsBoolean()) {
                throw new AwsException("ResourceNotFoundException",
                        "Resource " + arn + " does not exist for account " + regionResolver.getAccountId(), 400);
            }
            return action.get();
        }
    }

    // --- Pagination ---

    public record Paged<T>(List<T> items, String nextToken) {}

    /** Offset-as-NextToken pagination over a pre-sorted list. A null or zero limit falls back to
     *  the default page size; ConfigRequestShapes has already checked the limit's modeled range. */
    private <T> Paged<T> paginate(List<T> items, Integer limit, String nextToken, int defaultPageSize) {
        int pageSize = limit == null || limit == 0 ? defaultPageSize : limit;
        int offset = 0;
        if (nextToken != null && !nextToken.isEmpty()) {
            try {
                offset = Integer.parseInt(nextToken);
            } catch (NumberFormatException e) {
                throw new AwsException("InvalidNextTokenException", INVALID_NEXT_TOKEN_MESSAGE, 400);
            }
            if (offset < 0 || offset > items.size()) {
                throw new AwsException("InvalidNextTokenException", INVALID_NEXT_TOKEN_MESSAGE, 400);
            }
        }
        int end = Math.min(offset + pageSize, items.size());
        List<T> page = new ArrayList<>(items.subList(offset, end));
        return new Paged<>(page, end < items.size() ? String.valueOf(end) : null);
    }

    /**
     * The ARN the Region's config rule, configuration recorder, conformance pack or configuration aggregator of the name is stored under, which
     * carries the id the service minted for it; empty for a name it holds none of, any other type, or a recorder saved
     * before recorders had an ARN. Reads the stores without adding a Region to them.
     */
    public Optional<String> storedArn(String type, String region, String name) {
        return switch (type) {
            case "ConfigRule" -> Optional.ofNullable(configRules.getOrDefault(region, Map.of()).get(name))
                    .map(ConfigRule::configRuleArn);
            case "ConfigurationRecorder" -> Optional.ofNullable(configurationRecorders.get(region))
                    .filter(recorder -> recorder.name().equals(name)).map(ConfigurationRecorder::arn);
            case "ConformancePack" -> Optional.ofNullable(conformancePacks.getOrDefault(region, Map.of()).get(name))
                    .map(ConformancePack::conformancePackArn);
            case "OrganizationConfigRule" -> Optional.ofNullable(
                    organizationConfigRules.getOrDefault(region, Map.of()).get(name))
                    .map(OrganizationConfigRule::organizationConfigRuleArn);
            case "ConfigurationAggregator" -> Optional.ofNullable(
                    configurationAggregators.getOrDefault(runtimeKey(region), Map.of()).get(name))
                    .map(ConfigurationAggregator::configurationAggregatorArn);
            default -> Optional.empty();
        };
    }

    // --- Helpers ---

    private Map<String, ConfigRule> rulesFor(String region) {
        return configRules.computeIfAbsent(region, r -> new ConcurrentHashMap<>());
    }

    private Map<String, ConformancePack> packsFor(String region) {
        return conformancePacks.computeIfAbsent(region, r -> new ConcurrentHashMap<>());
    }

    private Map<String, OrganizationConfigRule> organizationRulesFor(String region) {
        return organizationConfigRules.computeIfAbsent(region, r -> new ConcurrentHashMap<>());
    }

    private Map<String, AggregationAuthorization> authorizationsFor(String region) {
        return aggregationAuthorizations.computeIfAbsent(region, r -> new ConcurrentHashMap<>());
    }

    private static String authorizationKey(String authorizedAccountId, String authorizedAwsRegion) {
        return authorizedAccountId + "|" + authorizedAwsRegion;
    }

    /** Aggregation authorizations share {@link #ruleLocks} with the config rules, so their keys
     *  are namespaced apart. A config rule name cannot contain '|', but making the two key spaces
     *  disjoint by construction costs nothing and does not depend on that staying true. */
    private String authorizationLockKey(String region, String authorizedAccountId,
            String authorizedAwsRegion) {
        return "aggregation-authorization|" + runtimeKey(region) + "|"
                + authorizationKey(authorizedAccountId, authorizedAwsRegion);
    }

    private Map<String, Map<String, ConfigEvaluation>> evaluationsFor(String region) {
        return evaluations.computeIfAbsent(region, r -> new ConcurrentHashMap<>());
    }

    private static String resourceKey(String resourceType, String resourceId) {
        return resourceType + "|" + resourceId;
    }

    private String runtimeKey(String region) {
        return regionResolver.getAccountId() + "|" + region;
    }

    private String ruleKey(String region, String ruleName) {
        return runtimeKey(region) + "|" + ruleName;
    }

    private Object lockFor(String key) {
        return ruleLocks.computeIfAbsent(key, k -> new Object());
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static long now() {
        return System.currentTimeMillis() / 1000;
    }

    private static String shortId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }
}
