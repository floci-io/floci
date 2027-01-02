package io.floci.aws.services.networkfirewall;

import io.floci.aws.core.common.AvailabilityZones;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.iam.IamService;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

@ApplicationScoped
public class NetworkFirewallService {

    private static final String NOT_FOUND_MESSAGE =
            "No object with the provided name or resource identifier was found";
    private static final int MAX_TAGS_PER_RESOURCE = 50;
    private static final int TAG_PAGE_SIZE = 100;
    private static final Pattern TAGGABLE_RESOURCE =
            Pattern.compile("(firewall|firewall-policy|stateless-rulegroup|stateful-rulegroup)/.+");
    private static final int AVAILABILITY_ZONES_PER_REGION = 6;
    private static final Set<String> RULE_GROUP_TYPES =
            Set.of("STATELESS", "STATEFUL", "STATEFUL_DOMAIN");
    private static final Set<String> LOG_TYPES = Set.of("ALERT", "FLOW", "TLS");
    private static final Set<String> LOG_DESTINATION_TYPES =
            Set.of("S3", "CloudWatchLogs", "KinesisDataFirehose");

    /**
     * The response members an UpdateRuleGroup or UpdateFirewallPolicy request can set (botocore
     * 2020-11-12). Capacity and Tags have no update member, and the name and a rule group's type
     * can't change, so everything outside these sets carries over from the stored resource.
     */
    private static final Set<String> RULE_GROUP_UPDATE_FIELDS =
            Set.of("Description", "EncryptionConfiguration", "SourceMetadata", "SummaryConfiguration");
    private static final Set<String> FIREWALL_POLICY_UPDATE_FIELDS =
            Set.of("Description", "EncryptionConfiguration");

    /** What {@code DescribeRuleGroupMetadata} returns of a rule group's response. */
    private static final List<String> RULE_GROUP_METADATA =
            List.of("RuleGroupArn", "RuleGroupName", "Description", "Type", "Capacity", "LastModifiedTime");
    private static final List<String> FIREWALL_METADATA =
            List.of("FirewallArn", "FirewallPolicyArn", "Description", "TransitGatewayAttachmentId");

    private final ObjectMapper objectMapper;
    private final StorageBackend<String, ObjectNode> ruleGroups;
    private final StorageBackend<String, ObjectNode> firewallPolicies;
    private final StorageBackend<String, ObjectNode> firewalls;
    private final StorageBackend<String, ObjectNode> loggingConfigurations;
    private final NetworkFirewallResourcePolicies resourcePolicies;
    private final Clock clock;

    @Inject
    public NetworkFirewallService(ObjectMapper objectMapper, StorageFactory storageFactory, Clock clock,
                                  IamService iamService) {
        this(objectMapper,
                storageFactory.create("networkfirewall", "network-firewall-rule-groups.json",
                        new TypeReference<Map<String, ObjectNode>>() {}),
                storageFactory.create("networkfirewall", "network-firewall-policies.json",
                        new TypeReference<Map<String, ObjectNode>>() {}),
                storageFactory.create("networkfirewall", "network-firewall-firewalls.json",
                        new TypeReference<Map<String, ObjectNode>>() {}),
                storageFactory.create("networkfirewall", "network-firewall-logging.json",
                        new TypeReference<Map<String, ObjectNode>>() {}),
                new NetworkFirewallResourcePolicies(
                        storageFactory.create("networkfirewall", "network-firewall-resource-policies.json",
                                new TypeReference<Map<String, String>>() {}),
                        storageFactory.create("networkfirewall", "network-firewall-resource-policy-principals.json",
                                new TypeReference<Map<String, Map<String, String>>>() {}),
                        objectMapper, iamService), clock);
    }

    public NetworkFirewallService(ObjectMapper objectMapper, StorageFactory storageFactory, Clock clock) {
        this(objectMapper,
                storageFactory.create("networkfirewall", "network-firewall-rule-groups.json",
                        new TypeReference<Map<String, ObjectNode>>() {}),
                storageFactory.create("networkfirewall", "network-firewall-policies.json",
                        new TypeReference<Map<String, ObjectNode>>() {}),
                storageFactory.create("networkfirewall", "network-firewall-firewalls.json",
                        new TypeReference<Map<String, ObjectNode>>() {}),
                storageFactory.create("networkfirewall", "network-firewall-logging.json",
                        new TypeReference<Map<String, ObjectNode>>() {}),
                new NetworkFirewallResourcePolicies(
                        storageFactory.create("networkfirewall", "network-firewall-resource-policies.json",
                                new TypeReference<Map<String, String>>() {}), objectMapper), clock);
    }

    NetworkFirewallService(ObjectMapper objectMapper,
                           StorageBackend<String, ObjectNode> ruleGroups,
                           StorageBackend<String, ObjectNode> firewallPolicies,
                           StorageBackend<String, ObjectNode> firewalls,
                           StorageBackend<String, ObjectNode> loggingConfigurations,
                           NetworkFirewallResourcePolicies resourcePolicies,
                           Clock clock) {
        this.objectMapper = objectMapper;
        this.ruleGroups = ruleGroups;
        this.firewallPolicies = firewallPolicies;
        this.firewalls = firewalls;
        this.loggingConfigurations = loggingConfigurations;
        this.resourcePolicies = resourcePolicies;
        this.clock = clock;
    }

    /** @see #updateRuleGroup for why this is synchronized. */
    public synchronized ObjectNode createRuleGroup(JsonNode request, String region, String accountId) {
        checkCreateTags(request);
        return createNamed(request, "RuleGroupName", "RuleGroup", "RuleGroupResponse",
                "RuleGroupArn", "RuleGroupId", ruleGroupArn(request, region, accountId), ruleGroups, region);
    }

    public ObjectNode describeRuleGroup(String arn, String name, String region) {
        return describeNamed(ruleGroups, arn, name, "RuleGroup", region);
    }

    /**
     * Rule group and firewall policy create, update and delete share the service lock. An update
     * reads the stored resource, checks the request and its UpdateToken against it and writes the
     * replacement back, so without a common lock a delete landing in between is undone by that
     * write, and two updates carrying the same token can both pass the token check.
     */
    public synchronized ObjectNode updateRuleGroup(JsonNode request, String region) {
        String type = textOrNull(request, "Type");
        if (type != null) {
            requireEnum(type, RULE_GROUP_TYPES, "Type");
        }
        ObjectNode existing = requireForUpdate(ruleGroups, request, "RuleGroupArn", "RuleGroupName",
                "RuleGroup", "RuleGroupResponse", region);
        String storedType = JsonNodes.asText(existing.path("RuleGroupResponse").path("Type"), null);
        if (type != null && storedType != null && !storedType.equals(type)) {
            throw new AwsException("InvalidRequestException",
                    "You can't change the type of a rule group after you create it.", 400);
        }
        boolean hasRules = request.hasNonNull("Rules");
        if (request.hasNonNull("RuleGroup") == hasRules) {
            throw new AwsException("InvalidRequestException",
                    "You must provide either RuleGroup or Rules, but not both.", 400);
        }
        ObjectNode replacement = replacementOf(existing, request, "RuleGroup", "RuleGroupResponse",
                RULE_GROUP_UPDATE_FIELDS);
        // CreateRuleGroup keeps a Suricata Rules string on the response in place of a RuleGroup,
        // so the update replaces whichever of the two the rule group was stored with.
        if (replacement.path("RuleGroupResponse") instanceof ObjectNode response) {
            if (hasRules) {
                response.put("Rules", textOrNull(request, "Rules"));
            } else {
                response.remove("Rules");
            }
        }
        if (JsonNodes.asBoolean(request.path("DryRun"), false)) {
            replacement.put("UpdateToken", JsonNodes.asText(existing.path("UpdateToken")));
        } else {
            ruleGroups.put(resourceArn(existing), replacement);
        }
        return replacement.deepCopy();
    }

    /** @see #updateRuleGroup for why this is synchronized. */
    public synchronized ObjectNode deleteRuleGroup(String arn, String name, String region) {
        deleteRequired(ruleGroups, arn, name, "RuleGroup", region);
        return objectMapper.createObjectNode();
    }

    /** The rule group without its rules, as {@code DescribeRuleGroupMetadata} returns it. */
    public ObjectNode describeRuleGroupMetadata(String arn, String name, String region) {
        ObjectNode stored = require(ruleGroups, arn, name, "RuleGroup", "ResourceArn", "ResourceName", region);
        JsonNode response = stored.path("RuleGroupResponse");
        ObjectNode metadata = objectMapper.createObjectNode();
        for (String member : RULE_GROUP_METADATA) {
            if (response.hasNonNull(member)) {
                metadata.set(member, response.get(member).deepCopy());
            }
        }
        JsonNode options = stored.path("RuleGroup").path("StatefulRuleOptions");
        if (options.isObject()) {
            metadata.set("StatefulRuleOptions", options.deepCopy());
        }
        return metadata;
    }

    /**
     * Those of the sid, msg and metadata of each rule of a stateful rule group that its
     * {@code SummaryConfiguration} selects. A group that selects none has an empty summary.
     */
    public ObjectNode describeRuleGroupSummary(String arn, String name, String type, String region) {
        ObjectNode stored = require(ruleGroups, arn, name, "RuleGroup", "ResourceArn", "ResourceName", region);
        JsonNode response = stored.path("RuleGroupResponse");
        if ("STATELESS".equals(type) || "STATELESS".equals(textOrNull(response, "Type"))) {
            throw new AwsException("InvalidRequestException",
                    "A summary is available for stateful rule groups only.", 400);
        }
        ObjectNode result = objectMapper.createObjectNode();
        result.put("RuleGroupName", textOrNull(response, "RuleGroupName"));
        if (response.hasNonNull("Description")) {
            result.put("Description", textOrNull(response, "Description"));
        }
        JsonNode selected = response.path("SummaryConfiguration").path("RuleOptions");
        JsonNode source = stored.path("RuleGroup").path("RulesSource");
        String rules = textOrNull(response, "Rules");
        ArrayNode summaries = result.putObject("Summary").putArray("RuleSummaries");
        if (!selected.isEmpty()) {
            SuricataRuleSummaries.add(summaries, rules != null ? rules : textOrNull(source, "RulesString"),
                    source.path("StatefulRules"), Set.copyOf(JsonNodes.asTexts(selected)));
        }
        return result;
    }

    public ObjectNode describeFirewallMetadata(String arn, String region) {
        ObjectNode firewall = require(firewalls, arn, null, "Firewall", "FirewallArn", "FirewallName", region);
        ObjectNode status = (ObjectNode) firewallResponse(firewall, region).path("FirewallStatus");
        ObjectNode metadata = objectMapper.createObjectNode();
        for (String member : FIREWALL_METADATA) {
            if (firewall.hasNonNull(member)) {
                metadata.set(member, firewall.get(member).deepCopy());
            }
        }
        metadata.set("Status", status.path("Status"));
        ObjectNode zones = metadata.putObject("SupportedAvailabilityZones");
        Map<String, String> addressTypes = new HashMap<>();
        for (JsonNode mapping : firewall.path("SubnetMappings")) {
            addressTypes.put(textOrNull(mapping, "SubnetId"), textOrNull(mapping, "IPAddressType"));
        }
        for (Map.Entry<String, JsonNode> zone : status.path("SyncStates").properties()) {
            String type = addressTypes.get(textOrNull(zone.getValue().path("Attachment"), "SubnetId"));
            zones.putObject(zone.getKey()).put("IPAddressType", type == null ? "IPV4" : type);
        }
        return metadata;
    }

    public synchronized ObjectNode putResourcePolicy(String resourceArn, String policy, String region) {
        requireResource(resourceArn, region);
        resourcePolicies.put(resourceArn, policy);
        return objectMapper.createObjectNode();
    }

    public ObjectNode describeResourcePolicy(String resourceArn, String region) {
        requireResource(resourceArn, region);
        return objectMapper.createObjectNode().put("Policy",
                resourcePolicies.get(resourceArn).orElseThrow(NetworkFirewallService::notFound));
    }

    public synchronized ObjectNode deleteResourcePolicy(String resourceArn, String region) {
        describeResourcePolicy(resourceArn, region);
        resourcePolicies.delete(resourceArn);
        return objectMapper.createObjectNode();
    }

    /** Refuses an ARN that names no rule group, firewall policy or firewall of the Region. */
    private void requireResource(String arn, String region) {
        if (!inRegion(arn, region)
                || Stream.of(ruleGroups, firewallPolicies, firewalls).noneMatch(store -> store.get(arn).isPresent())) {
            throw notFound();
        }
    }

    public ObjectNode listRuleGroups(String type, String region) {
        return listNamed(ruleGroups, "RuleGroups", "Arn", "Name", type, "Type", region);
    }

    /** @see #updateRuleGroup for why this is synchronized. */
    public synchronized ObjectNode createFirewallPolicy(JsonNode request, String region, String accountId) {
        checkCreateTags(request);
        String name = requiredText(request, "FirewallPolicyName");
        String arn = arn(region, accountId, "firewall-policy", name);
        return createNamed(request, "FirewallPolicyName", "FirewallPolicy", "FirewallPolicyResponse",
                "FirewallPolicyArn", "FirewallPolicyId", arn, firewallPolicies, region);
    }

    public ObjectNode describeFirewallPolicy(String arn, String name, String region) {
        return describeNamed(firewallPolicies, arn, name, "FirewallPolicy", region);
    }

    /** @see #updateRuleGroup for why this is synchronized. */
    public synchronized ObjectNode updateFirewallPolicy(JsonNode request, String region) {
        ObjectNode existing = requireForUpdate(firewallPolicies, request, "FirewallPolicyArn",
                "FirewallPolicyName", "FirewallPolicy", "FirewallPolicyResponse", region);
        requireObject(request, "FirewallPolicy");
        ObjectNode replacement = replacementOf(existing, request, "FirewallPolicy", "FirewallPolicyResponse",
                FIREWALL_POLICY_UPDATE_FIELDS);
        if (JsonNodes.asBoolean(request.path("DryRun"), false)) {
            replacement.put("UpdateToken", JsonNodes.asText(existing.path("UpdateToken")));
        } else {
            firewallPolicies.put(resourceArn(existing), replacement);
        }
        return replacement.deepCopy();
    }

    /** @see #updateRuleGroup for why this is synchronized. */
    public synchronized ObjectNode deleteFirewallPolicy(String arn, String name, String region) {
        deleteRequired(firewallPolicies, arn, name, "FirewallPolicy", region);
        return objectMapper.createObjectNode();
    }

    public ObjectNode listFirewallPolicies(String region) {
        return listNamed(firewallPolicies, "FirewallPolicies", "Arn", "Name", null, null, region);
    }

    public ObjectNode createFirewall(JsonNode request, String region, String accountId) {
        checkCreateTags(request);
        String name = requiredText(request, "FirewallName");
        String firewallArn = arn(region, accountId, "firewall", name);
        ensureUnique(firewalls, firewallArn, name, "Firewall", region);

        ObjectNode firewall = copyObject(request);
        firewall.remove("UpdateToken");
        firewall.put("FirewallArn", firewallArn);
        firewall.put("FirewallId", deterministicHex(firewallArn, 32));
        firewall.put("FirewallName", name);
        firewall.put("FirewallPolicyChangeProtection", JsonNodes.asBoolean(request.path("FirewallPolicyChangeProtection"), true));
        firewall.put("SubnetChangeProtection", JsonNodes.asBoolean(request.path("SubnetChangeProtection"), true));
        firewall.put("DeleteProtection", JsonNodes.asBoolean(request.path("DeleteProtection"), true));
        firewall.put("AvailabilityZoneChangeProtection",
                JsonNodes.asBoolean(request.path("AvailabilityZoneChangeProtection"), false));
        rotateToken(firewall);
        firewalls.put(firewallArn, firewall);
        return firewallResponse(firewall, region);
    }

    public synchronized ObjectNode describeFirewall(String firewallArn, String firewallName, String region,
                                                    String accountId) {
        requireIdentifier(firewallArn, firewallName);
        ObjectNode firewall = find(firewalls, firewallArn, firewallName, "FirewallArn", "FirewallName", region);
        if (firewall == null) {
            throw notFound();
        }
        ObjectNode response = firewallResponse(firewall, region);
        response.put("UpdateToken", ensureToken(firewall));
        return response;
    }

    /**
     * Each UpdateFirewall* operation models exactly one mutable field (botocore
     * 2020-11-12). Anything else in the raw request, including another operation's
     * field, or unmodeled members like SubnetMappings, must not be persisted, matching
     * AWS ignoring unmodeled request members and scoping each op to its own field.
     */
    private static final Map<String, String> UPDATE_ACTION_FIELDS = Map.of(
            "UpdateFirewallDescription", "Description",
            "UpdateFirewallDeleteProtection", "DeleteProtection",
            "UpdateSubnetChangeProtection", "SubnetChangeProtection",
            "UpdateFirewallPolicyChangeProtection", "FirewallPolicyChangeProtection",
            "UpdateAvailabilityZoneChangeProtection", "AvailabilityZoneChangeProtection",
            "UpdateFirewallAnalysisSettings", "EnabledAnalysisTypes",
            "UpdateFirewallEncryptionConfiguration", "EncryptionConfiguration");

    /**
     * Botocore documents omission as removal for UpdateFirewallDescription alone:
     * "If you omit this setting, Network Firewall removes the description for the
     * firewall." EnabledAnalysisTypes carries no equivalent statement, so an omitted
     * value there is preserved rather than inferring behaviour the model never states.
     */
    private static final Set<String> CLEARED_WHEN_OMITTED = Set.of("UpdateFirewallDescription");

    /**
     * Synchronized so that validating the caller's token against the firewall's current
     * one and rotating to a new token happen as a single atomic step. Without a common
     * lock, two overlapping calls can each read and match the same current token before
     * either commits its rotation, letting both changes apply when the second one should
     * have been rejected as stale. See {@link #associateSubnets} for the sibling case
     * this reuses the same lock for.
     */
    public synchronized ObjectNode updateFirewall(String action, JsonNode request, String region, String accountId) {
        String arn = textOrNull(request, "FirewallArn");
        String name = textOrNull(request, "FirewallName");
        ObjectNode existing = require(firewalls, arn, name, "Firewall", "FirewallArn", "FirewallName", region);
        requireCurrentToken(existing, request);
        String field = UPDATE_ACTION_FIELDS.get(action);
        JsonNode value = request.get(field);
        if (value != null) {
            existing.set(field, value.deepCopy());
        } else if (CLEARED_WHEN_OMITTED.contains(action)) {
            existing.remove(field);
        }
        String newToken = rotateToken(existing);
        firewalls.put(JsonNodes.asText(existing.path("FirewallArn")), existing);

        // Each UpdateFirewall* response is a flat {FirewallArn, FirewallName,
        // <field>, UpdateToken} shape (botocore 2020-11-12) -- distinct from
        // CreateFirewall/DescribeFirewall's nested {Firewall, FirewallStatus}
        // envelope that firewallResponse() builds.
        ObjectNode response = objectMapper.createObjectNode();
        response.put("FirewallArn", JsonNodes.asText(existing.path("FirewallArn")));
        response.put("FirewallName", JsonNodes.asText(existing.path("FirewallName")));
        // Description and EnabledAnalysisTypes are optional on their own update ops
        // (botocore 2020-11-12 marks no required members), so a firewall created
        // without one has nothing to echo -- omit the member rather than serialising
        // the MissingNode that path() returns as an explicit null.
        JsonNode current = existing.get(field);
        if (current != null) {
            response.set(field, current.deepCopy());
        }
        response.put("UpdateToken", newToken);
        return response;
    }

    /** @see #associateSubnets for why this is synchronized. */
    public synchronized ObjectNode deleteFirewall(String arn, String name, String region) {
        ObjectNode existing = require(firewalls, arn, name, "Firewall", "FirewallArn", "FirewallName", region);
        String firewallArn = JsonNodes.asText(existing.path("FirewallArn"));
        if (JsonNodes.asBoolean(existing.path("DeleteProtection"), false)) {
            throw new AwsException("InvalidOperationException",
                    "Firewall has delete protection enabled: " + firewallArn, 400);
        }
        ObjectNode response = firewallResponse(existing, region);
        firewalls.delete(firewallArn);
        resourcePolicies.delete(firewallArn);
        loggingConfigurations.delete(firewallArn);
        return response;
    }

    /**
     * The four association operations are synchronized because {@link #mappingsOf}
     * hands out a detached copy and {@link #storeAndRespond} replaces the whole
     * field with it: the read-modify-write is only atomic under a common lock, and
     * without one the later of two overlapping calls silently discards the earlier
     * caller's mapping.
     */
    public synchronized ObjectNode associateSubnets(JsonNode request, String region) {
        ObjectNode firewall = firewallForChange(request, "SubnetChangeProtection", "subnet", region);
        ArrayNode requestedMappings = requiredArray(request, "SubnetMappings");
        ArrayNode mappings = mappingsOf(firewall, "SubnetMappings");
        for (JsonNode requested : requestedMappings) {
            addMapping(mappings, "SubnetId", requiredText(requested, "SubnetId"), requested);
        }
        return storeAndRespond(firewall, "SubnetMappings", mappings);
    }

    /** @see #associateSubnets for why this is synchronized. */
    public synchronized ObjectNode disassociateSubnets(JsonNode request, String region) {
        ObjectNode firewall = firewallForChange(request, "SubnetChangeProtection", "subnet", region);
        ArrayNode requestedIds = requiredArray(request, "SubnetIds");
        ArrayNode mappings = mappingsOf(firewall, "SubnetMappings");
        for (JsonNode subnetId : requestedIds) {
            removeMapping(mappings, "SubnetId", JsonNodes.asText(subnetId));
        }
        return storeAndRespond(firewall, "SubnetMappings", mappings);
    }

    /** @see #associateSubnets for why this is synchronized. */
    public synchronized ObjectNode associateAvailabilityZones(JsonNode request, String region) {
        ObjectNode firewall =
                firewallForChange(request, "AvailabilityZoneChangeProtection", "Availability Zone", region);
        ArrayNode requestedMappings = requiredArray(request, "AvailabilityZoneMappings");
        ArrayNode mappings = mappingsOf(firewall, "AvailabilityZoneMappings");
        for (JsonNode requested : requestedMappings) {
            addMapping(mappings, "AvailabilityZone", requiredText(requested, "AvailabilityZone"), requested);
        }
        return storeAndRespond(firewall, "AvailabilityZoneMappings", mappings);
    }

    /** @see #associateSubnets for why this is synchronized. */
    public synchronized ObjectNode disassociateAvailabilityZones(JsonNode request, String region) {
        ObjectNode firewall =
                firewallForChange(request, "AvailabilityZoneChangeProtection", "Availability Zone", region);
        ArrayNode requestedMappings = requiredArray(request, "AvailabilityZoneMappings");
        ArrayNode mappings = mappingsOf(firewall, "AvailabilityZoneMappings");
        for (JsonNode requested : requestedMappings) {
            removeMapping(mappings, "AvailabilityZone", requiredText(requested, "AvailabilityZone"));
        }
        return storeAndRespond(firewall, "AvailabilityZoneMappings", mappings);
    }

    private ObjectNode firewallForChange(JsonNode request, String protectionField, String protectedResource,
                                         String region) {
        ObjectNode firewall = require(firewalls, textOrNull(request, "FirewallArn"),
                textOrNull(request, "FirewallName"), "Firewall", "FirewallArn", "FirewallName", region);
        requireCurrentToken(firewall, request);
        if (JsonNodes.asBoolean(firewall.path(protectionField), false)) {
            throw new AwsException("InvalidOperationException",
                    "Firewall has " + protectedResource + " change protection enabled: "
                            + JsonNodes.asText(firewall.path("FirewallArn")), 400);
        }
        return firewall;
    }

    /**
     * botocore 2020-11-12 marks UpdateToken optional on every UpdateFirewall, Associate and
     * Disassociate request: omitting it makes an unconditional change, while supplying it
     * asks Network Firewall to check it against the firewall's current token and fail with
     * InvalidTokenException on a mismatch. See the UpdateFirewallDescription documentation
     * for this exact contract.
     */
    private void requireCurrentToken(ObjectNode firewall, JsonNode request) {
        String providedToken = textOrNull(request, "UpdateToken");
        if (providedToken != null) {
            requireMatchingToken(firewall, providedToken);
        }
    }

    private static void requireMatchingToken(JsonNode stored, String providedToken) {
        if (!providedToken.equals(JsonNodes.asText(stored.path("UpdateToken"), null))) {
            throw new AwsException("InvalidTokenException",
                    "The token you provided is stale or isn't valid for the operation.", 400);
        }
    }

    /**
     * Generates a fresh UpdateToken and stores it directly on the firewall so the next
     * mutating call can be checked against it. The token is never a member of the modeled
     * Firewall shape, so {@link #firewallResponse} strips it before nesting that object
     * under a response's {@code Firewall} field.
     */
    private String rotateToken(ObjectNode firewall) {
        String token = UUID.randomUUID().toString();
        firewall.put("UpdateToken", token);
        return token;
    }

    /**
     * A firewall persisted before UpdateToken support was added has no such field, so
     * {@code UpdateToken}'s default read is {@code null} here, matching the default
     * {@link #requireCurrentToken} compares against. Backfilling a real token on first
     * describe, rather than exposing an empty string, keeps the describe-then-submit
     * flow working for those firewalls the same way it does for ones created after
     * this change. Like every other {@link #rotateToken} caller, the backfilled token
     * is written through {@code firewalls.put} so a persistent or hybrid storage
     * backend records it; otherwise the token handed to the caller could be lost on
     * restart and a later conditional call carrying it would be rejected as stale.
     */
    private String ensureToken(ObjectNode firewall) {
        String token = JsonNodes.asText(firewall.path("UpdateToken"), null);
        if (token == null || token.isEmpty()) {
            token = rotateToken(firewall);
            firewalls.put(JsonNodes.asText(firewall.path("FirewallArn")), firewall);
        }
        return token;
    }

    /**
     * Returns a DETACHED copy of the firewall's mapping array so per-element
     * validation can reject mid-loop without mutating stored state; the copy is
     * attached and persisted only by {@link #storeAndRespond}.
     */
    private ArrayNode mappingsOf(ObjectNode firewall, String field) {
        JsonNode existing = firewall.path(field);
        return existing.isArray() ? ((ArrayNode) existing).deepCopy() : objectMapper.createArrayNode();
    }

    private void addMapping(ArrayNode mappings, String memberField, String member, JsonNode mapping) {
        for (JsonNode existing : mappings) {
            if (member.equals(JsonNodes.asText(existing.path(memberField), null))) {
                return;
            }
        }
        mappings.add(mapping.deepCopy());
    }

    private void removeMapping(ArrayNode mappings, String memberField, String member) {
        for (int index = mappings.size() - 1; index >= 0; index--) {
            if (member.equals(JsonNodes.asText(mappings.get(index).path(memberField), null))) {
                mappings.remove(index);
            }
        }
    }

    private ObjectNode storeAndRespond(ObjectNode firewall, String field, ArrayNode mappings) {
        String firewallArn = JsonNodes.asText(firewall.path("FirewallArn"));
        firewall.set(field, mappings);
        String newToken = rotateToken(firewall);
        firewalls.put(firewallArn, firewall);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("FirewallArn", firewallArn);
        response.put("FirewallName", JsonNodes.asText(firewall.path("FirewallName")));
        response.set(field, mappings.deepCopy());
        response.put("UpdateToken", newToken);
        return response;
    }

    public ObjectNode listFirewalls(JsonNode request, String region) {
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode result = response.putArray("Firewalls");
        List<String> vpcIds = request != null && request.path("VpcIds").isArray()
                ? StreamSupport.stream(request.path("VpcIds").spliterator(), false)
                        .map(JsonNodes::asText).toList()
                : List.of();
        firewalls.scan(key -> inRegion(key, region)).stream()
                .filter(firewall -> vpcIds.isEmpty() || vpcIds.contains(JsonNodes.asText(firewall.path("VpcId"))))
                .sorted(Comparator.comparing(firewall -> JsonNodes.asText(firewall.path("FirewallName"))))
                .forEach(firewall -> result.add(objectMapper.createObjectNode()
                        .put("FirewallArn", JsonNodes.asText(firewall.path("FirewallArn")))
                        .put("FirewallName", JsonNodes.asText(firewall.path("FirewallName")))));
        return response;
    }

    public ObjectNode putLoggingConfiguration(JsonNode request, String region) {
        String arn = resolveFirewallArn(request, region);
        ObjectNode existing = require(firewalls, arn, textOrNull(request, "FirewallName"),
                "Firewall", "FirewallArn", "FirewallName", region);
        validateLoggingConfiguration(request.path("LoggingConfiguration"));
        ObjectNode stored = objectMapper.createObjectNode();
        stored.put("FirewallArn", JsonNodes.asText(existing.path("FirewallArn")));
        stored.put("FirewallName", JsonNodes.asText(existing.path("FirewallName")));
        stored.set("LoggingConfiguration", request.path("LoggingConfiguration").deepCopy());
        if (request.has("EnableMonitoringDashboard")) {
            stored.set("EnableMonitoringDashboard", request.get("EnableMonitoringDashboard").deepCopy());
        }
        loggingConfigurations.put(JsonNodes.asText(existing.path("FirewallArn")), stored);
        return stored.deepCopy();
    }

    /**
     * The whole LoggingConfiguration is stored verbatim, so the two enums inside each
     * LogDestinationConfig have to be checked here: LogType (ALERT/FLOW/TLS) and LogDestinationType
     * (S3/CloudWatchLogs/KinesisDataFirehose, case-sensitive as the model spells them).
     */
    private void validateLoggingConfiguration(JsonNode loggingConfiguration) {
        if (loggingConfiguration == null || !loggingConfiguration.isObject()) {
            return;
        }
        for (JsonNode config : loggingConfiguration.path("LogDestinationConfigs")) {
            requireEnum(textOrNull(config, "LogType"), LOG_TYPES, "LogType");
            requireEnum(textOrNull(config, "LogDestinationType"), LOG_DESTINATION_TYPES,
                    "LogDestinationType");
        }
    }

    public ObjectNode describeLoggingConfiguration(String arn, String name, String region) {
        ObjectNode firewall = require(firewalls, arn, name, "Firewall", "FirewallArn", "FirewallName", region);
        ObjectNode logging = loggingConfigurations.get(JsonNodes.asText(firewall.path("FirewallArn"))).orElse(null);
        if (logging == null) {
            ObjectNode empty = objectMapper.createObjectNode();
            empty.put("FirewallArn", JsonNodes.asText(firewall.path("FirewallArn")));
            empty.put("FirewallName", JsonNodes.asText(firewall.path("FirewallName")));
            empty.set("LoggingConfiguration", objectMapper.createObjectNode()
                    .set("LogDestinationConfigs", objectMapper.createArrayNode()));
            return empty;
        }
        return logging.deepCopy();
    }

    public ObjectNode deleteLoggingConfiguration(String arn, String name, String region) {
        ObjectNode firewall = require(firewalls, arn, name, "Firewall", "FirewallArn", "FirewallName", region);
        loggingConfigurations.delete(JsonNodes.asText(firewall.path("FirewallArn")));
        return objectMapper.createObjectNode();
    }

    public synchronized ObjectNode tagResource(String arn, JsonNode tags, String region) {
        checkTags(tags);
        return mutateTags(arn, region, list -> {
            for (JsonNode tag : tags) {
                removeKey(list, JsonNodes.asText(tag.path("Key")));
                list.add(tag.deepCopy());
            }
        });
    }

    private static void checkCreateTags(JsonNode request) {
        if (request.hasNonNull("Tags")) {
            checkTags(request.get("Tags"));
            checkTagLimit(request.get("Tags").size());
        } else if (request instanceof ObjectNode object) {
            object.remove("Tags"); // a JSON null means no tags, so it must not be stored as a null member
        }
    }

    private static void checkTagLimit(int count) {
        if (count > MAX_TAGS_PER_RESOURCE) {
            throw new AwsException("InvalidRequestException", "A resource can have at most "
                    + MAX_TAGS_PER_RESOURCE + " tags; this request would leave it with " + count + ".", 400);
        }
    }

    private static void checkTags(JsonNode tags) {
        if (tags == null || !tags.isArray() || tags.isEmpty() || tags.size() > 200) {
            throw new AwsException("InvalidRequestException", "Tags is required, with 1 to 200 entries.", 400);
        }
        for (JsonNode tag : tags) {
            JsonNode value = tag.path("Value");
            if (!validTagString(tag.path("Key"), 1, 128) || !validTagString(value, 0, 256)) {
                throw new AwsException("InvalidRequestException",
                        "Each tag needs a Key of 1 to 128 characters and a Value of at most 256.", 400);
            }
        }
    }

    public synchronized ObjectNode untagResource(String arn, JsonNode tagKeys, String region) {
        if (tagKeys == null || !tagKeys.isArray() || tagKeys.isEmpty() || tagKeys.size() > 200) {
            throw new AwsException("InvalidRequestException", "TagKeys is required, with 1 to 200 entries.", 400);
        }
        for (JsonNode key : tagKeys) {
            if (!validTagString(key, 1, 128)) {
                throw new AwsException("InvalidRequestException",
                        "Each tag key must be 1 to 128 characters.", 400);
            }
        }
        return mutateTags(arn, region, list -> {
            for (JsonNode key : tagKeys) {
                removeKey(list, JsonNodes.asText(key));
            }
        });
    }

    private static final Pattern ONE_LINE = Pattern.compile("^.*$");

    private static boolean validTagString(JsonNode node, int min, int max) {
        return node.isString() && JsonNodes.asText(node).length() >= min && JsonNodes.asText(node).length() <= max
                && ONE_LINE.matcher(JsonNodes.asText(node)).matches(); // TagKey/TagValue pattern ^.*$
    }

    private static void removeKey(ArrayNode tags, String key) {
        for (int i = tags.size() - 1; i >= 0; i--) {
            if (JsonNodes.asText(tags.get(i).path("Key")).equals(key)) {
                tags.remove(i);
            }
        }
    }

    /**
     * One page of the tags the ARN names, paged on the tag key. The bounds a request must respect are
     * the modeled ones, which {@link NetworkFirewallRequestShapes} answers before this runs; what is
     * left here is {@code InvalidRequestException} for a token this listing did not mint. A resource
     * holds at most {@value #MAX_TAGS_PER_RESOURCE} tags, so only a {@code MaxResults} below that cuts
     * a page.
     */
    public synchronized ObjectNode listTagsForResource(String arn, Integer maxResults, String nextToken,
                                                       String region) {
        requireResourceArn(arn, region);
        ArrayNode held = null;
        for (StorageBackend<String, ObjectNode> store : List.of(ruleGroups, firewallPolicies, firewalls)) {
            ObjectNode stored = store.get(arn).orElse(null);
            if (stored != null) {
                held = (ArrayNode) tagHolder(stored).withArray("Tags").deepCopy();
                break;
            }
        }
        if (held == null) {
            throw notFound();
        }
        // The cursor carries the occurrence within its key, not just the key: a create request can
        // repeat a tag key (checkCreateTags validates each tag but not the set, while TagResource
        // collapses repeats through removeKey), and Pagination resumes strictly after the cursor, so
        // a key-only cursor would let a page ending on the first "k0" skip past the second one.
        Map<String, Integer> seen = new LinkedHashMap<>();
        List<Map.Entry<JsonNode, String>> entries = new ArrayList<>();
        held.forEach(tag -> {
            String key = JsonNodes.asText(tag.path("Key"));
            entries.add(Map.entry(tag, key + "#" + seen.merge(key, 1, Integer::sum)));
        });
        PaginatedResult<Map.Entry<JsonNode, String>> page = Pagination.paginate(entries,
                Map.Entry::getValue, tagPageSize(maxResults), nextToken, "ListTagsForResource:" + arn,
                token -> new AwsException("InvalidRequestException", "Invalid pagination token.", 400));
        ObjectNode result = objectMapper.createObjectNode();
        ArrayNode tags = result.putArray("Tags");
        page.items().forEach(entry -> tags.add(entry.getKey()));
        if (page.nextToken() != null) {
            result.put("NextToken", page.nextToken());
        }
        return result;
    }

    /**
     * {@code MaxResults} as a page size. The modeled 0 to 100 is what
     * {@link NetworkFirewallRequestShapes} holds the member to; what is settled here is the reading AWS
     * gives the two ends the model cannot express, an absent member and a {@code MaxResults} of 0 each
     * asking for a whole page, which the pager's shared bound of at least 1 would otherwise refuse.
     */
    private static int tagPageSize(Integer maxResults) {
        return maxResults == null || maxResults == 0 ? TAG_PAGE_SIZE : maxResults;
    }

    /**
     * The tags Network Firewall keeps on the firewall, firewall policy or rule group {@code arn} names, in the account
     * and Region the ARN names, as {@link #listTagsForResource} lists them; none for an ARN naming nothing it keeps
     * tags on. IAM reads them for an {@code aws:ResourceTag} condition, so the read leaves the stores as they are.
     */
    public Map<String, String> storedTags(String arn) {
        if (AwsArnUtils.resourceIfArnFor(arn, "network-firewall")
                .filter(resource -> TAGGABLE_RESOURCE.matcher(resource).matches()).isEmpty()) {
            return Map.of();
        }
        String accountId = AwsArnUtils.parse(arn).accountId();
        for (StorageBackend<String, ObjectNode> store : List.of(ruleGroups, firewallPolicies, firewalls)) {
            Optional<ObjectNode> stored = AccountAwareStorageBackend.readInAccount(store, accountId, arn);
            if (stored.isPresent()) {
                Map<String, String> tags = new LinkedHashMap<>();
                for (JsonNode tag : tagHolder(stored.get()).path("Tags")) {
                    tags.put(JsonNodes.asText(tag.path("Key")), JsonNodes.asText(tag.path("Value"), ""));
                }
                return tags;
            }
        }
        return Map.of();
    }

    private ObjectNode mutateTags(String arn, String region, Consumer<ArrayNode> change) {
        requireResourceArn(arn, region);
        for (StorageBackend<String, ObjectNode> store : List.of(ruleGroups, firewallPolicies, firewalls)) {
            ObjectNode stored = store.get(arn).orElse(null);
            if (stored != null) {
                ObjectNode holder = tagHolder(stored);
                // edit a copy: in-memory storage returns the live node, and a refused write must leave it untouched
                ArrayNode tags = holder.withArray("Tags").deepCopy();
                change.accept(tags);
                checkTagLimit(tags.size());
                holder.set("Tags", tags);
                store.put(arn, stored);
                return objectMapper.createObjectNode();
            }
        }
        throw notFound();
    }

    private static void requireResourceArn(String arn, String region) {
        if (arn == null || arn.isBlank()) {
            throw new AwsException("InvalidRequestException", "ResourceArn is required.", 400);
        }
        if (!AwsArnUtils.resourceIfArnFor(arn, "network-firewall")
                .filter(resource -> TAGGABLE_RESOURCE.matcher(resource).matches()).isPresent()) {
            throw new AwsException("InvalidRequestException",
                    "ResourceArn does not name a firewall, firewall policy or rule group: " + arn, 400);
        }
        if (!inRegion(arn, region)) {
            throw notFound();
        }
    }

    /** Rule groups and policies keep tags on their *Response member, a firewall on itself. */
    private static ObjectNode tagHolder(ObjectNode stored) {
        for (String field : List.of("RuleGroupResponse", "FirewallPolicyResponse")) {
            if (stored.path(field) instanceof ObjectNode response) {
                return response;
            }
        }
        return stored;
    }

    public ObjectNode findFirewall(String arn) {
        return firewalls.get(arn).map(ObjectNode::deepCopy).orElse(null);
    }

    private ObjectNode createNamed(JsonNode request, String nameField, String requestBodyField,
                                   String responseField, String arnField, String idField,
                                   String resourceArn, StorageBackend<String, ObjectNode> store,
                                   String region) {
        String name = requiredText(request, nameField);
        ensureUnique(store, resourceArn, name, requestBodyField, region);
        ObjectNode responseInfo = copyObject(request);
        JsonNode body = responseInfo.remove(requestBodyField);
        responseInfo.remove("UpdateToken");
        responseInfo.remove("DryRun");
        responseInfo.put(arnField, resourceArn);
        responseInfo.put(idField, deterministicHex(resourceArn, 32));
        responseInfo.put(nameField, name);
        responseInfo.put("ResourceArn", resourceArn);
        responseInfo.put("ResourceName", name);
        putModifiedNow(responseInfo);
        ObjectNode stored = objectMapper.createObjectNode();
        if (body != null && !body.isMissingNode()) {
            stored.set(requestBodyField, body.deepCopy());
        }
        stored.set(responseField, responseInfo);
        stored.put("UpdateToken", UUID.randomUUID().toString());
        if (!JsonNodes.asBoolean(request.path("DryRun"), false)) {
            store.put(resourceArn, stored);
        }
        return stored.deepCopy();
    }

    /**
     * Resolves the rule group or firewall policy an update targets. The ARN alone is enough, which
     * is how Terraform updates; a name sent alongside it must be the stored one, since the name
     * can't change. The required UpdateToken must match the stored token, or the resource has
     * changed since the caller read it.
     */
    private ObjectNode requireForUpdate(StorageBackend<String, ObjectNode> store, JsonNode request,
                                        String arnField, String nameField, String kind, String responseField,
                                        String region) {
        String requestedName = textOrNull(request, nameField);
        ObjectNode existing = require(store, textOrNull(request, arnField), requestedName, kind,
                "ResourceArn", "ResourceName", region);
        String storedName = JsonNodes.asText(existing.path(responseField).path(nameField), null);
        if (requestedName != null && !requestedName.isBlank() && !requestedName.equals(storedName)) {
            throw new AwsException("InvalidRequestException",
                    "The " + kind + " ARN does not match the requested name.", 400);
        }
        requireMatchingToken(existing, requiredText(request, "UpdateToken"));
        return existing;
    }

    /**
     * Builds the replacement without touching the store, so a request rejected after this point
     * still leaves the stored resource as it was. The request replaces the definition in
     * {@code bodyField} and whichever of {@code updateFields} it carries; everything else, the
     * ARN, name, type, capacity and tags included, carries over from {@code existing}.
     */
    private ObjectNode replacementOf(ObjectNode existing, JsonNode request, String bodyField,
                                     String responseField, Set<String> updateFields) {
        ObjectNode replacement = existing.deepCopy();
        JsonNode body = request.get(bodyField);
        if (body == null || body.isNull()) {
            replacement.remove(bodyField);
        } else {
            replacement.set(bodyField, body.deepCopy());
        }
        ObjectNode response = replacement.path(responseField) instanceof ObjectNode stored
                ? stored
                : replacement.putObject(responseField);
        for (String field : updateFields) {
            JsonNode value = request.get(field);
            if (value != null && !value.isNull()) {
                response.set(field, value.deepCopy());
            }
        }
        putModifiedNow(response);
        replacement.put("UpdateToken", UUID.randomUUID().toString());
        return replacement;
    }

    private void putModifiedNow(ObjectNode response) {
        response.put("LastModifiedTime", EpochSeconds.fromInstant(clock.instant()));
    }

    private ObjectNode describeNamed(StorageBackend<String, ObjectNode> store, String arn, String name,
                                     String bodyField, String region) {
        ObjectNode stored = require(store, arn, name, bodyField, "ResourceArn", "ResourceName", region);
        return stored.deepCopy();
    }

    private ObjectNode listNamed(StorageBackend<String, ObjectNode> store, String responseField,
                                 String arnField, String nameField, String filter, String filterField,
                                 String region) {
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode array = response.putArray(responseField);
        store.scan(key -> inRegion(key, region)).stream()
                .map(this::resourceMetadata)
                .filter(node -> filter == null || filter.equals(JsonNodes.asText(node.path(filterField))))
                .sorted(Comparator.comparing(node -> JsonNodes.asText(node.path("ResourceName"))))
                .forEach(node -> array.add(objectMapper.createObjectNode()
                        .put(arnField, JsonNodes.asText(node.path("ResourceArn")))
                        .put(nameField, JsonNodes.asText(node.path("ResourceName")))));
        return response;
    }

    private JsonNode resourceMetadata(JsonNode stored) {
        if (stored.hasNonNull("ResourceArn")) {
            return stored;
        }
        for (JsonNode child : stored) {
            if (child.isObject() && child.hasNonNull("ResourceArn")) {
                return child;
            }
        }
        return objectMapper.createObjectNode();
    }

    /**
     * UpdateToken is stored directly on the firewall so {@link #requireCurrentToken} can
     * read it back, but botocore's Firewall shape has no such member, so the nested
     * {@code Firewall} view built here must have it stripped.
     */
    private ObjectNode firewallResponse(ObjectNode firewall, String region) {
        ObjectNode response = objectMapper.createObjectNode();
        ObjectNode firewallView = firewall.deepCopy();
        firewallView.remove("UpdateToken");
        response.set("Firewall", firewallView);
        ObjectNode status = response.putObject("FirewallStatus");
        status.put("ConfigurationSyncStateSummary", "IN_SYNC");
        status.put("Status", "READY");
        ObjectNode syncStates = status.putObject("SyncStates");
        JsonNode mappings = firewall.path("SubnetMappings");
        // Only a firewall created without any SubnetMappings gets synthetic endpoints; once the
        // field exists, disassociating every subnet must leave the sync states empty.
        if (mappings.isArray()) {
            int index = 0;
            for (JsonNode mapping : mappings) {
                addAttachment(syncStates, region + (char) ('a' + index++),
                        JsonNodes.asText(mapping.path("SubnetId")), JsonNodes.asText(firewall.path("FirewallArn")));
            }
        } else {
            for (int index = 0; index < AVAILABILITY_ZONES_PER_REGION; index++) {
                String availabilityZone = AvailabilityZones.name(region, index + 1);
                String subnetId = "subnet-" + deterministicHex(
                        JsonNodes.asText(firewall.path("FirewallArn")) + "|subnet|" + availabilityZone, 17);
                addAttachment(syncStates, availabilityZone, subnetId, JsonNodes.asText(firewall.path("FirewallArn")));
            }
        }
        return response;
    }

    private void addAttachment(ObjectNode syncStates, String availabilityZone, String subnetId, String arn) {
        ObjectNode attachment = syncStates.putObject(availabilityZone).putObject("Attachment");
        attachment.put("EndpointId", "vpce-" + deterministicHex(arn + "|" + availabilityZone, 17));
        attachment.put("Status", "READY");
        attachment.put("SubnetId", subnetId);
    }

    /**
     * botocore 2020-11-12 models no {@code *AlreadyExist*} shape for CreateFirewall,
     * CreateRuleGroup or CreateFirewallPolicy: their only modeled client-fault error for
     * a name collision is InvalidRequestException, so that is what a typed SDK client can
     * actually deserialize here.
     */
    private void ensureUnique(StorageBackend<String, ObjectNode> store, String arn, String name, String kind,
                              String region) {
        if (store.get(arn).isPresent() || find(store, null, name, "ResourceArn", "ResourceName", region) != null) {
            throw new AwsException("InvalidRequestException", kind + " already exists: " + name, 400);
        }
    }

    private ObjectNode require(StorageBackend<String, ObjectNode> store, String arn, String name,
                               String kind, String arnField, String nameField, String region) {
        requireIdentifier(arn, name);
        ObjectNode result = find(store, arn, name, arnField, nameField, region);
        if (result == null) {
            throw notFound();
        }
        return result;
    }

    /**
     * The resource an ARN, or else a name, names in {@code region}. Each is stored under its ARN, which names the
     * Region it was created in; Network Firewall resources are Regional, so another Region's ARN or name finds
     * nothing, as AWS answers it with {@code ResourceNotFoundException}. A request giving an ARN names that resource:
     * its name is not looked up instead, so it never reaches another resource of the same name.
     */
    private ObjectNode find(StorageBackend<String, ObjectNode> store, String arn, String name,
                            String arnField, String nameField, String region) {
        if (arn != null && !arn.isBlank()) {
            return inRegion(arn, region) ? store.get(arn).orElse(null) : null;
        }
        if (name == null || name.isBlank()) {
            return null;
        }
        return store.scan(key -> inRegion(key, region)).stream()
                .filter(node -> containsValue(node, nameField, name))
                .findFirst().orElse(null);
    }

    private boolean containsValue(JsonNode node, String field, String expected) {
        if (expected.equals(JsonNodes.asText(node.path(field), null))) {
            return true;
        }
        for (JsonNode child : node) {
            if (child.isObject() && expected.equals(JsonNodes.asText(child.path(field), null))) {
                return true;
            }
        }
        return false;
    }

    private void deleteRequired(StorageBackend<String, ObjectNode> store, String arn, String name, String kind,
                                String region) {
        ObjectNode stored = require(store, arn, name, kind, "ResourceArn", "ResourceName", region);
        store.delete(resourceArn(stored));
        resourcePolicies.delete(resourceArn(stored));
    }

    private String resourceArn(JsonNode stored) {
        if (stored.hasNonNull("ResourceArn")) {
            return JsonNodes.asText(stored.path("ResourceArn"));
        }
        for (JsonNode child : stored) {
            if (child.isObject() && child.hasNonNull("ResourceArn")) {
                return JsonNodes.asText(child.path("ResourceArn"));
            }
        }
        throw new IllegalStateException("Stored Network Firewall resource has no ARN");
    }

    /**
     * The model enumerates {@code Type} as STATELESS, STATEFUL or STATEFUL_DOMAIN, and the value is
     * both persisted and folded into the ARN. Only STATELESS gets the stateless ARN prefix; the two
     * stateful variants share {@code stateful-rulegroup}, as AWS does. Left unchecked, any unmodelled
     * value silently fell through to the stateful prefix and was stored as a rule group AWS would
     * have rejected.
     */
    private String ruleGroupArn(JsonNode request, String region, String accountId) {
        String type = requiredText(request, "Type");
        requireEnum(type, RULE_GROUP_TYPES, "Type");
        String prefix = "STATELESS".equals(type) ? "stateless-rulegroup" : "stateful-rulegroup";
        return arn(region, accountId, prefix, requiredText(request, "RuleGroupName"));
    }

    private static void requireEnum(String value, Set<String> allowed, String field) {
        if (!allowed.contains(value)) {
            throw new AwsException("InvalidRequestException",
                    field + " must be one of " + allowed + ".", 400);
        }
    }

    private String resolveFirewallArn(JsonNode request, String region) {
        String arn = textOrNull(request, "FirewallArn");
        if (arn != null) {
            return arn;
        }
        String name = textOrNull(request, "FirewallName");
        ObjectNode firewall = find(firewalls, null, name, "FirewallArn", "FirewallName", region);
        return firewall == null ? null : JsonNodes.asText(firewall.path("FirewallArn"));
    }

    private ObjectNode copyObject(JsonNode request) {
        if (request == null || !request.isObject()) {
            throw new AwsException("InvalidRequestException", "A JSON request object is required.", 400);
        }
        return ((ObjectNode) request).deepCopy();
    }

    private static String requiredText(JsonNode request, String field) {
        String value = textOrNull(request, field);
        if (value == null || value.isBlank()) {
            throw new AwsException("InvalidRequestException", field + " is required.", 400);
        }
        return value;
    }

    private static ArrayNode requiredArray(JsonNode request, String field) {
        JsonNode value = request == null ? null : request.get(field);
        if (value == null || !value.isArray() || value.isEmpty()) {
            throw new AwsException("InvalidRequestException", field + " is required.", 400);
        }
        return (ArrayNode) value;
    }

    private static void requireObject(JsonNode request, String field) {
        JsonNode value = request == null ? null : request.get(field);
        if (!(value instanceof ObjectNode)) {
            throw new AwsException("InvalidRequestException", field + " is required.", 400);
        }
    }

    private static void requireIdentifier(String arn, String name) {
        if ((arn == null || arn.isBlank()) && (name == null || name.isBlank())) {
            throw new AwsException("InvalidRequestException",
                    "Either a resource name or ARN must be specified.", 400);
        }
    }

    private static AwsException notFound() {
        return new AwsException("ResourceNotFoundException", NOT_FOUND_MESSAGE, 400);
    }

    /** Whether a stored resource's key, its ARN, names {@code region}. */
    private static boolean inRegion(String arn, String region) {
        return region != null && AwsArnUtils.parseIfArnIn(arn, "network-firewall", region).isPresent();
    }

    private static String arn(String region, String accountId, String type, String name) {
        return AwsArnUtils.Arn.of("network-firewall", region, accountId, type + "/" + name).toString();
    }

    static String textOrNull(JsonNode request, String field) {
        JsonNode value = request == null ? null : request.get(field);
        return value == null || value.isNull() ? null : JsonNodes.asText(value);
    }

    static String deterministicHex(String value, int length) {
        return Digests.sha256Hex(value).substring(0, length);
    }

    /** @see #associateSubnets for why this is synchronized. */
    public synchronized ObjectNode associateFirewallPolicy(JsonNode request, String region, String accountId) {
        String policyArn = requiredText(request, "FirewallPolicyArn");
        ObjectNode firewall =
                firewallForChange(request, "FirewallPolicyChangeProtection", "firewall policy", region);
        require(firewallPolicies, policyArn, null, "FirewallPolicy", "ResourceArn", "ResourceName", region);
        String firewallArn = JsonNodes.asText(firewall.path("FirewallArn"));
        firewall.put("FirewallPolicyArn", policyArn);
        String newToken = rotateToken(firewall);
        firewalls.put(firewallArn, firewall);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("FirewallArn", firewallArn);
        response.put("FirewallName", JsonNodes.asText(firewall.path("FirewallName")));
        response.put("FirewallPolicyArn", policyArn);
        response.put("UpdateToken", newToken);
        return response;
    }
}
